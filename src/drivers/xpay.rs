//! XPay (xpay.app): hosted Checkout Sessions (cards, ValU, Fawry reference, Apple Pay), session
//! inquiry, refunds, cancelling an uncaptured payment, and `XPay-Signature` webhooks.
//!
//! Credentials: `secret_key` (`sk_test_…` / `sk_live_…`, sent as `Authorization: Bearer`) and
//! `webhook_secret` (the endpoint's `whsec_…` signing secret). Options: `base_url`
//! (`https://api.xpay.app`), `api_version` (the `X-API-Version` header, default
//! [`API_VERSION`]), `webhook_tolerance` (seconds a webhook's signed timestamp may be off,
//! default [`DEFAULT_TOLERANCE`], `0` turns the check off).
//!
//! XPay has one host for test and live: the key decides (`sk_test_` or `sk_live_`). Webhook
//! endpoints are registered in the XPay dashboard (or with `POST /webhook-endpoints`), not per
//! payment: point one at `https://your-app/egypay/webhooks/xpay`. The signature covers the whole
//! raw body and a timestamp, so a verified `checkout.session.*` event settles the payment
//! directly. Amounts are in minor units (piasters for EGP).

use async_trait::async_trait;
use serde_json::{Value, json};

use crate::checkout::{Checkout, CheckoutAction, CheckoutRequest, Language};
use crate::config::DriverConfig;
use crate::error::{Error, Operation, Result};
use crate::gateway::{
    Capabilities, ConfigKeys, Gateway, IncomingRequest, Inquiry, OperationResult, OperationStatus,
    PaymentRef, RefundRequest, ReturnOutcome, WebhookEvent, WebhookKind,
};
use crate::http::{Http, first_text, text};
use crate::method::{BnplProvider, PaymentMethod};
use crate::money::{Currency, Money};
use crate::signature::{hex_eq, hmac_sha256_hex};
use crate::status::PaymentStatus;

/// The webhook signature header: `t=<unix seconds>,v1=<hex>`.
pub const SIGNATURE_HEADER: &str = "xpay-signature";

/// The API version egypay is written against (sent as `X-API-Version`).
pub const API_VERSION: &str = "2026-12-10";

/// The replay window XPay's webhook docs ask receivers to enforce, in seconds.
pub const DEFAULT_TOLERANCE: u64 = 300;

/// The query parameter egypay adds to the return URL; XPay replaces the literal
/// `{CHECKOUT_SESSION_ID}` with the session id.
pub const RETURN_SESSION_PARAM: &str = "session_id";

const HOST: &str = "https://api.xpay.app";

fn base(config: &DriverConfig) -> String {
    config.base_url(HOST, HOST)
}

fn headers(config: &DriverConfig) -> Result<Vec<(&'static str, String)>> {
    Ok(vec![
        (
            "Authorization",
            format!("Bearer {}", config.secret("secret_key")?.expose()),
        ),
        (
            "X-API-Version",
            config.get("api_version").unwrap_or(API_VERSION).to_owned(),
        ),
    ])
}

/// The string a webhook is signed over: `"{t}.{raw body}"`.
#[must_use]
pub fn signed_payload(timestamp: &str, body: &[u8]) -> Vec<u8> {
    let mut payload = Vec::with_capacity(timestamp.len() + 1 + body.len());
    payload.extend_from_slice(timestamp.as_bytes());
    payload.push(b'.');
    payload.extend_from_slice(body);
    payload
}

/// The `XPay-Signature` header for `body` signed at `timestamp` with `secret`.
#[must_use]
pub fn signature_header(secret: &str, timestamp: i64, body: &[u8]) -> String {
    let t = timestamp.to_string();
    format!(
        "t={t},v1={}",
        hmac_sha256_hex(secret.as_bytes(), &signed_payload(&t, body))
    )
}

/// Split an `XPay-Signature` header into its timestamp and its `v1` signatures (several during a
/// secret rotation). `None` when either part is missing or the timestamp isn't digits.
#[must_use]
pub fn parse_signature_header(header: &str) -> Option<(String, Vec<String>)> {
    let mut timestamp = None;
    let mut signatures = Vec::new();
    for part in header.split(',') {
        let Some((key, value)) = part.trim().split_once('=') else {
            continue;
        };
        match key {
            "t" if !value.is_empty() && value.bytes().all(|b| b.is_ascii_digit()) => {
                timestamp = Some(value.to_owned());
            }
            "v1" if !value.is_empty() => signatures.push(value.to_ascii_lowercase()),
            _ => {}
        }
    }
    let timestamp = timestamp?;
    (!signatures.is_empty()).then_some((timestamp, signatures))
}

/// The XPay `paymentMethodTypes` value of a method: `card`, `fawry`, `valu` or `apple_pay`, the
/// documented values.
///
/// # Errors
///
/// [`Error::InvalidRequest`] for a method XPay doesn't offer.
pub fn method_type(method: &PaymentMethod) -> Result<String> {
    Ok(match method {
        PaymentMethod::Card => "card".to_owned(),
        PaymentMethod::FawryReference => "fawry".to_owned(),
        PaymentMethod::Bnpl {
            provider: BnplProvider::Valu | BnplProvider::Any,
        } => "valu".to_owned(),
        PaymentMethod::ApplePay => "apple_pay".to_owned(),
        PaymentMethod::Other { value } => value.clone(),
        other => {
            return Err(Error::InvalidRequest(format!(
                "XPay checkout sessions don't offer {other} (card, fawry, valu, apple_pay)"
            )));
        }
    })
}

fn method_of(value: &str) -> PaymentMethod {
    match value.to_ascii_lowercase().as_str() {
        "card" => PaymentMethod::Card,
        "fawry" => PaymentMethod::FawryReference,
        "valu" => PaymentMethod::VALU,
        "apple_pay" => PaymentMethod::ApplePay,
        other => PaymentMethod::other(other),
    }
}

/// The status of a Checkout Session: `paymentStatus` says whether the money arrived, `status`
/// whether the customer is done (`complete` + `unpaid` is a Fawry reference still to be paid).
#[must_use]
pub fn session_status(status: &str, payment_status: &str) -> PaymentStatus {
    match (
        status.to_ascii_lowercase().as_str(),
        payment_status.to_ascii_lowercase().as_str(),
    ) {
        (_, "paid") => PaymentStatus::Paid,
        ("expired", _) => PaymentStatus::Expired,
        _ => PaymentStatus::Pending,
    }
}

/// The status a session reports once its payment intent and latest charge are read: a
/// `requires_capture` intent is authorised, a `canceled` one cancelled, and refunds come from
/// the charge's `amountRefunded`.
fn settled_status(session: &Value) -> PaymentStatus {
    let mut status = session_status(
        &text(session, "/status").unwrap_or_default(),
        &text(session, "/paymentStatus").unwrap_or_default(),
    );
    let intent = session.pointer("/paymentIntent").unwrap_or(&Value::Null);
    match text(intent, "/status")
        .unwrap_or_default()
        .to_ascii_lowercase()
        .as_str()
    {
        // `2026-06-01` writes `UNCAPTURED`.
        "requires_capture" | "uncaptured" if status != PaymentStatus::Paid => {
            status = PaymentStatus::Authorized;
        }
        "canceled" | "cancelled" if status != PaymentStatus::Paid => {
            status = PaymentStatus::Cancelled;
        }
        _ => {}
    }
    if status == PaymentStatus::Paid {
        let charge = intent.pointer("/latestCharge").unwrap_or(&Value::Null);
        let amount = charge.get("amount").and_then(Value::as_i64).unwrap_or(0);
        let refunded = charge
            .get("amountRefunded")
            .and_then(Value::as_i64)
            .unwrap_or(0);
        if refunded > 0 {
            status = if amount > 0 && refunded >= amount {
                PaymentStatus::Refunded
            } else {
                PaymentStatus::PartiallyRefunded
            };
        }
    }
    status
}

fn currency_of(value: &Value, fallback: &Currency) -> Currency {
    text(value, "/currency")
        .and_then(|code| Currency::new(&code).ok())
        .unwrap_or_else(|| fallback.clone())
}

/// What the customer paid for the goods: `amountTotal` less a platform fee passed through to the
/// customer (`totalDetails.amountPlatformFee`), in minor units.
fn session_amount(session: &Value, fallback: &Currency) -> Option<Money> {
    let total = session.get("amountTotal").and_then(Value::as_i64)?;
    let fee = session
        .pointer("/totalDetails/amountPlatformFee")
        .and_then(Value::as_i64)
        .unwrap_or(0);
    Some(Money::new(total - fee, currency_of(session, fallback)))
}

fn session_method(session: &Value) -> Option<PaymentMethod> {
    first_text(
        session,
        &[
            "/paymentIntent/paymentMethod/type",
            "/paymentIntent/latestCharge/paymentMethodDetails/type",
        ],
    )
    .map(|kind| method_of(&kind))
}

fn error_fields(body: &Value) -> (Option<String>, Option<String>) {
    (
        first_text(body, &["/error/code", "/error/type"]),
        first_text(body, &["/error/message", "/message"]),
    )
}

fn return_url_with_session(url: &str) -> String {
    let separator = if url.contains('?') { '&' } else { '?' };
    format!("{url}{separator}{RETURN_SESSION_PARAM}={{CHECKOUT_SESSION_ID}}")
}

fn tolerance(config: &DriverConfig) -> u64 {
    config
        .get("webhook_tolerance")
        .and_then(|value| value.trim().parse().ok())
        .unwrap_or(DEFAULT_TOLERANCE)
}

/// XPay.
#[derive(Debug, Clone, Copy, Default)]
pub struct XPay;

#[async_trait]
impl Gateway for XPay {
    fn name(&self) -> &'static str {
        "xpay"
    }

    fn config_keys(&self) -> ConfigKeys {
        ConfigKeys::new(
            &["secret_key", "webhook_secret"],
            &["base_url", "api_version", "webhook_tolerance"],
            &["secret_key", "webhook_secret"],
        )
    }

    fn capabilities(&self) -> Capabilities {
        Capabilities {
            operations: vec![
                Operation::Checkout,
                Operation::Inquire,
                Operation::Refund,
                Operation::Void,
                Operation::Webhook,
            ],
            methods: vec!["card", "fawry_reference", "bnpl", "apple_pay"],
            signature_covers_outcome: true,
            signed_timestamp: true,
            partial_refunds: true,
            currencies: crate::gateway::CurrencyFacts::default(),
        }
    }

    async fn checkout(&self, config: &DriverConfig, request: &CheckoutRequest) -> Result<Checkout> {
        let headers = headers(config)?;
        let currency = request.amount.currency.code().to_owned();
        let mut types: Vec<String> = Vec::new();
        for method in &request.methods {
            let kind = method_type(method)?;
            if !types.contains(&kind) {
                types.push(kind);
            }
        }
        let mut metadata = request.metadata.clone();
        metadata.insert("reference".into(), Value::String(request.reference.clone()));
        let after_completion = request.return_url.as_ref().map_or_else(
            || json!({"type": "hosted_confirmation"}),
            |url| json!({"type": "redirect", "redirect": {"url": return_url_with_session(url)}}),
        );
        let customer = &request.customer;
        let mut details = serde_json::Map::new();
        let name = customer.full_name();
        if !name.trim().is_empty() {
            details.insert("name".into(), Value::String(name));
        }
        if !customer.email.is_empty() {
            details.insert("email".into(), Value::String(customer.email.clone()));
        }
        if !customer.phone.is_empty() {
            details.insert("phone".into(), Value::String(customer.phone.clone()));
        }
        let mut body = json!({
            "mode": "payment",
            "uiMode": "hosted",
            "currency": currency,
            "lineItems": request.items_or_total().iter().map(|item| json!({
                "quantity": item.quantity,
                "priceData": {
                    "currency": currency,
                    "unitAmount": item.unit_price.minor,
                    "productData": {"name": item.name.chars().take(255).collect::<String>()},
                },
            })).collect::<Vec<_>>(),
            "afterCompletion": after_completion,
            "locale": match request.language {
                Language::Ar => "ar",
                _ => "en",
            },
            "metadata": metadata,
        });
        if !details.is_empty() {
            body["customerDetails"] = Value::Object(details);
        }
        if let Some(id) = &customer.id {
            body["externalCustomerId"] = Value::String(id.clone());
        }
        if !types.is_empty() {
            body["paymentMethodTypes"] = json!(types);
        }
        if let Some(seconds) = request.expires_in {
            // XPay's minimum is 30 minutes.
            body["expiresAfterMinutes"] = json!(seconds.div_ceil(60).max(30));
        }
        let mut headers = headers;
        if let Some(key) = &request.idempotency_key {
            headers.push(("Idempotency-Key", key.clone()));
        }
        let http = Http::new(config);
        let response = http
            .post_json(
                &format!("{}/checkout/sessions", base(config)),
                &headers,
                &body,
            )
            .await?;
        let response = http.ensure(response, error_fields)?;
        let session = text(&response.body, "/id")
            .ok_or_else(|| Error::decode(&config.name, "the session has no id"))?;
        let url = text(&response.body, "/url")
            .ok_or_else(|| Error::decode(&config.name, "the session has no url"))?;
        Ok(Checkout {
            provider: config.name.clone(),
            reference: request.reference.clone(),
            provider_reference: Some(session),
            status: PaymentStatus::Pending,
            action: CheckoutAction::Redirect { url },
            amount: request.amount.clone(),
            raw_request: http.redact(&body),
            raw_response: http.redact(&response.body),
        })
    }

    async fn inquire(&self, config: &DriverConfig, payment: &PaymentRef) -> Result<Inquiry> {
        let session_id = payment.require_provider_reference(&config.name)?;
        let http = Http::new(config);
        let response = http
            .get(
                &format!("{}/checkout/sessions/{session_id}", base(config)),
                &headers(config)?,
                &[],
            )
            .await?;
        let response = http.ensure(response, error_fields)?;
        let session = &response.body;
        let raw_status = format!(
            "{}:{}",
            text(session, "/status").unwrap_or_default(),
            text(session, "/paymentStatus").unwrap_or_default()
        );
        let mut inquiry = Inquiry::new(settled_status(session), raw_status);
        inquiry.reference =
            text(session, "/metadata/reference").or_else(|| Some(payment.reference.clone()));
        inquiry.provider_reference = Some(session_id.to_owned());
        inquiry.transaction_id = first_text(session, &["/paymentIntentId", "/paymentIntent/id"]);
        inquiry.amount = session_amount(session, &payment.amount.currency);
        inquiry.method = session_method(session);
        inquiry.raw = http.redact(&response.body);
        Ok(inquiry)
    }

    async fn refund(
        &self,
        config: &DriverConfig,
        payment: &PaymentRef,
        request: &RefundRequest,
    ) -> Result<OperationResult> {
        let intent = payment.require_transaction_id(&config.name)?;
        let mut body = json!({
            "paymentIntentId": intent,
            "amount": request.amount.minor,
            "reason": "requested_by_customer",
            "metadata": {"reference": payment.reference, "refund": request.refund_reference},
        });
        if let Some(reason) = &request.reason {
            body["description"] = Value::String(reason.chars().take(500).collect());
        }
        let mut headers = headers(config)?;
        headers.push(("Idempotency-Key", request.refund_reference.clone()));
        let http = Http::new(config);
        let response = http
            .post_json(&format!("{}/refunds", base(config)), &headers, &body)
            .await?;
        let response = http.ensure(response, error_fields)?;
        let status = match text(&response.body, "/status")
            .unwrap_or_default()
            .to_ascii_lowercase()
            .as_str()
        {
            "succeeded" => OperationStatus::Succeeded,
            "failed" | "canceled" | "cancelled" => OperationStatus::Failed,
            _ => OperationStatus::Pending,
        };
        Ok(OperationResult {
            status,
            provider_id: text(&response.body, "/id"),
            amount: request.amount.clone(),
            raw: http.redact(&response.body),
        })
    }

    async fn void(&self, config: &DriverConfig, payment: &PaymentRef) -> Result<OperationResult> {
        let intent = payment.require_transaction_id(&config.name)?;
        let http = Http::new(config);
        let body = json!({"cancellationReason": "requested_by_customer"});
        let response = http
            .post_json(
                &format!("{}/payment-intents/{intent}/cancel", base(config)),
                &headers(config)?,
                &body,
            )
            .await?;
        let response = http.ensure(response, error_fields)?;
        let status = match text(&response.body, "/status")
            .unwrap_or_default()
            .to_ascii_lowercase()
            .as_str()
        {
            "canceled" | "cancelled" => OperationStatus::Succeeded,
            "processing" => OperationStatus::Pending,
            _ => OperationStatus::Failed,
        };
        Ok(OperationResult {
            status,
            provider_id: text(&response.body, "/id"),
            amount: payment.amount.clone(),
            raw: http.redact(&response.body),
        })
    }

    fn parse_webhook(
        &self,
        config: &DriverConfig,
        request: &IncomingRequest,
    ) -> Result<WebhookEvent> {
        let secret = config.secret("webhook_secret")?;
        let header = request
            .header_value(SIGNATURE_HEADER)
            .filter(|value| !value.trim().is_empty())
            .ok_or_else(|| Error::missing_signature(&config.name))?;
        let (timestamp, signatures) =
            parse_signature_header(header).ok_or_else(|| Error::invalid_signature(&config.name))?;
        let expected = hmac_sha256_hex(
            secret.expose().as_bytes(),
            &signed_payload(&timestamp, &request.body),
        );
        if !signatures
            .iter()
            .any(|candidate| hex_eq(&expected, candidate))
        {
            return Err(Error::invalid_signature(&config.name));
        }
        let signed_at: i64 = timestamp
            .parse()
            .map_err(|_| Error::invalid_signature(&config.name))?;
        let window = tolerance(config);
        if window > 0 && crate::now().timestamp().as_second().abs_diff(signed_at) > window {
            return Err(Error::StaleCallback {
                driver: config.driver.clone(),
            });
        }

        let event = request.json(&config.name)?;
        let id = text(&event, "/id").unwrap_or_default();
        let kind_name = text(&event, "/type").unwrap_or_default();
        let object = event.pointer("/data/object").unwrap_or(&Value::Null);
        let fallback = Currency::EGP;
        let (kind, status) = match kind_name.as_str() {
            "checkout.session.completed" | "checkout.session.async_payment_succeeded" => {
                (WebhookKind::Payment, settled_status(object))
            }
            "checkout.session.async_payment_failed" => {
                (WebhookKind::Payment, PaymentStatus::Failed)
            }
            "checkout.session.expired" => (WebhookKind::Payment, PaymentStatus::Expired),
            "payment_intent.canceled" => (WebhookKind::Payment, PaymentStatus::Cancelled),
            "charge.refunded" => {
                let amount = object.get("amount").and_then(Value::as_i64).unwrap_or(0);
                let refunded = object
                    .get("amountRefunded")
                    .and_then(Value::as_i64)
                    .unwrap_or(0);
                let status = if amount > 0 && refunded >= amount {
                    PaymentStatus::Refunded
                } else {
                    PaymentStatus::PartiallyRefunded
                };
                (WebhookKind::Refund, status)
            }
            // A refund that failed or is still in flight leaves the payment as it was.
            name if name.starts_with("refund.") => (WebhookKind::Refund, PaymentStatus::Paid),
            // Everything else (a failed attempt the customer may retry, customer and catalog
            // events) changes nothing.
            _ => (WebhookKind::Payment, PaymentStatus::Pending),
        };
        let mut parsed = WebhookEvent::new(&config.name, status, kind_name.clone(), id.clone());
        if id.is_empty() {
            parsed.event_key = format!("{kind_name}:{signed_at}");
        }
        parsed.kind = kind;
        parsed.signed_at = Some(signed_at);
        let object_kind = text(object, "/object").unwrap_or_default();
        match object_kind.as_str() {
            "checkout.session" => {
                parsed.reference = text(object, "/metadata/reference");
                parsed.provider_reference = text(object, "/id");
                parsed.transaction_id =
                    first_text(object, &["/paymentIntentId", "/paymentIntent/id"]);
                parsed.amount = session_amount(object, &fallback);
                parsed.method = session_method(object);
            }
            "payment_intent" => {
                parsed.reference = text(object, "/metadata/reference");
                parsed.provider_reference = text(object, "/checkoutSessionId");
                parsed.transaction_id = text(object, "/id");
            }
            "charge" => {
                parsed.transaction_id = text(object, "/paymentIntentId");
                if kind == WebhookKind::Refund {
                    parsed.amount = object
                        .get("amountRefunded")
                        .and_then(Value::as_i64)
                        .map(|minor| Money::new(minor, currency_of(object, &fallback)));
                }
            }
            "refund" => {
                parsed.transaction_id = text(object, "/paymentIntentId");
            }
            _ => {}
        }
        parsed.raw = crate::secret::redacted(&event, &config.secret_values());
        Ok(parsed)
    }

    fn verify_return(
        &self,
        _config: &DriverConfig,
        request: &IncomingRequest,
    ) -> Result<ReturnOutcome> {
        // XPay signs nothing on the return: it only tells egypay which session to ask about.
        let fields = request.fields();
        Ok(ReturnOutcome {
            reference: None,
            provider_reference: fields
                .get(RETURN_SESSION_PARAM)
                .filter(|id| !id.is_empty() && !id.contains('{'))
                .cloned(),
            verified: false,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn session(payment_status: &str) -> Value {
        json!({
            "id": "cs_test_a1",
            "object": "checkout.session",
            "status": "complete",
            "paymentStatus": payment_status,
            "currency": "EGP",
            "amountTotal": 10_000,
            "paymentIntentId": "pi_test_a1",
            "metadata": {"reference": "pay_x"}
        })
    }

    fn event(kind: &str, object: &Value) -> Vec<u8> {
        json!({
            "id": "evt_test_1",
            "object": "event",
            "api_version": API_VERSION,
            "created": "2026-12-17T10:00:00.000Z",
            "type": kind,
            "livemode": false,
            "data": {"object": object},
            "request": null
        })
        .to_string()
        .into_bytes()
    }

    fn config() -> DriverConfig {
        DriverConfig::new("xpay")
            .credential("secret_key", "sk_test_x")
            .credential("webhook_secret", "whsec_test")
    }

    fn signed(body: Vec<u8>, at: i64) -> IncomingRequest {
        let header = signature_header("whsec_test", at, &body);
        IncomingRequest::post(body).header("XPay-Signature", header)
    }

    /// The plugin's own test inputs (secret, body, time) run through XPay's official verifier
    /// (`XPayEG_Signature::verify` in xpay-for-woocommerce), which accepts this header.
    #[test]
    fn official_plugin_vector() {
        let body = br#"{"id":"evt_1","type":"checkout.session.completed","data":{"object":{"id":"cs_test_1"}}}"#;
        assert_eq!(
            signature_header("whsec_test_0123456789abcdef", 1_700_000_000, body),
            "t=1700000000,v1=d591dfe9896bddd144ff537a945968c9e885048fcd9bdb139353347257e2d0f7"
        );
    }

    #[test]
    fn the_signed_payload_is_timestamp_dot_raw_body() {
        // The documented scheme: HMAC-SHA256(secret, "{t}.{rawBody}"), hex.
        assert_eq!(signed_payload("1730000000", b"{}"), b"1730000000.{}");
        assert_eq!(
            signature_header("whsec_test", 1_730_000_000, b"{}"),
            format!(
                "t=1730000000,v1={}",
                hmac_sha256_hex(b"whsec_test", b"1730000000.{}")
            )
        );
        assert_eq!(
            parse_signature_header("t=1730000000, v1=AB,v1=cd,v0=x"),
            Some(("1730000000".into(), vec!["ab".into(), "cd".into()]))
        );
        assert_eq!(parse_signature_header("v1=ab"), None);
        assert_eq!(parse_signature_header("t=abc,v1=ab"), None);
        assert_eq!(parse_signature_header("t=1"), None);
    }

    #[test]
    fn webhooks_verify_over_the_raw_bytes_and_fail_closed() {
        let config = config().option("webhook_tolerance", "0");
        let body = event("checkout.session.completed", &session("paid"));
        let request = signed(body.clone(), 1_730_000_000);
        let parsed = XPay.parse_webhook(&config, &request).unwrap();
        assert_eq!(parsed.status, PaymentStatus::Paid);
        assert_eq!(parsed.kind, WebhookKind::Payment);
        assert_eq!(parsed.reference.as_deref(), Some("pay_x"));
        assert_eq!(parsed.provider_reference.as_deref(), Some("cs_test_a1"));
        assert_eq!(parsed.transaction_id.as_deref(), Some("pi_test_a1"));
        assert_eq!(parsed.amount, Some(Money::egp(10_000)));
        assert_eq!(parsed.event_key, "evt_test_1");
        assert_eq!(parsed.signed_at, Some(1_730_000_000));

        // The bytes are signed: re-serialised JSON, a changed amount, or a moved timestamp fail.
        let header = request.header_value(SIGNATURE_HEADER).unwrap().to_owned();
        let pretty =
            serde_json::to_vec_pretty(&serde_json::from_slice::<Value>(&body).unwrap()).unwrap();
        for forged in [
            IncomingRequest::post(pretty).header(SIGNATURE_HEADER, header.clone()),
            IncomingRequest::post(
                String::from_utf8(body.clone())
                    .unwrap()
                    .replace("10000", "1")
                    .into_bytes(),
            )
            .header(SIGNATURE_HEADER, header.clone()),
            IncomingRequest::post(body.clone()).header(
                SIGNATURE_HEADER,
                header.replace("t=1730000000", "t=1730000001"),
            ),
            IncomingRequest::post(body.clone()).header(SIGNATURE_HEADER, "t=1730000000"),
        ] {
            assert!(matches!(
                XPay.parse_webhook(&config, &forged),
                Err(Error::InvalidSignature { .. })
            ));
        }
        assert!(matches!(
            XPay.parse_webhook(&config, &IncomingRequest::post(body.clone())),
            Err(Error::MissingSignature { .. })
        ));
        // Signed with another endpoint's secret.
        let other = IncomingRequest::post(body.clone()).header(
            SIGNATURE_HEADER,
            signature_header("whsec_other", 1_730_000_000, &body),
        );
        assert!(XPay.parse_webhook(&config, &other).is_err());
        // During a rotation XPay sends one v1 per secret: any match is enough.
        let rotated = IncomingRequest::post(body.clone()).header(
            SIGNATURE_HEADER,
            format!(
                "t=1730000000,v1={},v1={}",
                hmac_sha256_hex(b"whsec_old", &signed_payload("1730000000", &body)),
                hmac_sha256_hex(b"whsec_test", &signed_payload("1730000000", &body)),
            ),
        );
        assert!(XPay.parse_webhook(&config, &rotated).is_ok());
    }

    #[test]
    fn stale_webhooks_are_refused_by_default() {
        let body = event("checkout.session.completed", &session("paid"));
        let old = signed(body.clone(), 1_730_000_000);
        assert!(matches!(
            XPay.parse_webhook(&config(), &old),
            Err(Error::StaleCallback { .. })
        ));
        let now = crate::now().timestamp().as_second();
        assert!(XPay.parse_webhook(&config(), &signed(body, now)).is_ok());
    }

    #[test]
    fn fawry_sessions_wait_for_the_async_event() {
        let config = config().option("webhook_tolerance", "0");
        let completed = XPay
            .parse_webhook(
                &config,
                &signed(event("checkout.session.completed", &session("unpaid")), 1),
            )
            .unwrap();
        assert_eq!(completed.status, PaymentStatus::Pending);
        let paid = XPay
            .parse_webhook(
                &config,
                &signed(
                    event("checkout.session.async_payment_succeeded", &session("paid")),
                    1,
                ),
            )
            .unwrap();
        assert_eq!(paid.status, PaymentStatus::Paid);
        let failed = XPay
            .parse_webhook(
                &config,
                &signed(
                    event("checkout.session.async_payment_failed", &session("unpaid")),
                    1,
                ),
            )
            .unwrap();
        assert_eq!(failed.status, PaymentStatus::Failed);
        let mut open = session("unpaid");
        open["status"] = json!("expired");
        let expired = XPay
            .parse_webhook(
                &config,
                &signed(event("checkout.session.expired", &open), 1),
            )
            .unwrap();
        assert_eq!(expired.status, PaymentStatus::Expired);
    }

    #[test]
    fn refunds_and_other_events() {
        let config = config().option("webhook_tolerance", "0");
        let charge = json!({
            "id": "ch_test_1", "object": "charge", "amount": 10_000, "amountRefunded": 2_500,
            "currency": "EGP", "status": "succeeded", "refunded": false, "paymentIntentId": "pi_test_a1"
        });
        let refund = XPay
            .parse_webhook(&config, &signed(event("charge.refunded", &charge), 1))
            .unwrap();
        assert_eq!(refund.kind, WebhookKind::Refund);
        assert_eq!(refund.status, PaymentStatus::PartiallyRefunded);
        assert_eq!(refund.transaction_id.as_deref(), Some("pi_test_a1"));
        assert_eq!(refund.amount, Some(Money::egp(2_500)));
        let other = XPay
            .parse_webhook(
                &config,
                &signed(event("customer.created", &json!({"object": "customer"})), 1),
            )
            .unwrap();
        assert_eq!(other.status, PaymentStatus::Pending);
    }

    #[test]
    fn session_statuses_and_amounts() {
        assert_eq!(session_status("open", "unpaid"), PaymentStatus::Pending);
        assert_eq!(session_status("complete", "unpaid"), PaymentStatus::Pending);
        assert_eq!(session_status("complete", "paid"), PaymentStatus::Paid);
        assert_eq!(session_status("expired", "unpaid"), PaymentStatus::Expired);
        let mut paid = session("paid");
        paid["paymentIntent"] = json!({"status": "succeeded", "latestCharge": {"amount": 10_000, "amountRefunded": 10_000}});
        assert_eq!(settled_status(&paid), PaymentStatus::Refunded);
        let mut held = session("unpaid");
        held["paymentIntent"] = json!({"status": "requires_capture"});
        assert_eq!(settled_status(&held), PaymentStatus::Authorized);
        // A platform fee passed through to the customer is not part of the price.
        let mut with_fee = session("paid");
        with_fee["amountTotal"] = json!(10_300);
        with_fee["totalDetails"] =
            json!({"amountDiscount": 0, "amountTax": 0, "amountPlatformFee": 300});
        assert_eq!(
            session_amount(&with_fee, &Currency::EGP),
            Some(Money::egp(10_000))
        );
    }

    #[test]
    fn methods_and_returns() {
        assert!(method_type(&PaymentMethod::Meeza).is_err());
        assert_eq!(method_type(&PaymentMethod::VALU).unwrap(), "valu");
        assert_eq!(
            method_type(&PaymentMethod::FawryReference).unwrap(),
            "fawry"
        );
        assert!(method_type(&PaymentMethod::InstaPay).is_err());
        assert_eq!(
            return_url_with_session("https://shop.test/r"),
            "https://shop.test/r?session_id={CHECKOUT_SESSION_ID}"
        );
        assert_eq!(
            return_url_with_session("https://shop.test/r?a=1"),
            "https://shop.test/r?a=1&session_id={CHECKOUT_SESSION_ID}"
        );
        let outcome = XPay
            .verify_return(&config(), &IncomingRequest::get("?session_id=cs_test_a1"))
            .unwrap();
        assert_eq!(outcome.provider_reference.as_deref(), Some("cs_test_a1"));
        assert!(!outcome.verified);
    }
}
