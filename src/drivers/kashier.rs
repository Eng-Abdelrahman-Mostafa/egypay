//! Kashier: payment sessions (hosted checkout), session inquiry, refund and void through the
//! orders API, `x-kashier-signature` webhooks and signed redirects.
//!
//! Credentials: `secret_key` (the `Authorization` header), `api_key` (the "Payment API key":
//! the `api-key` header and the key of every Kashier signature). Options: `merchant_id`,
//! `base_url` (`https://api.kashier.io`), `fep_url` (`https://fep.kashier.io`).
//!
//! A refund or void targets Kashier's order id and, optionally, one of its transactions, so the
//! transaction id this driver reports is `"{kashierOrderId}:{transactionId}"`, or just the order id
//! when Kashier gives no transaction id (an inquiry); without one Kashier refunds the order's pay
//! transaction.

use async_trait::async_trait;
use serde_json::{Value, json};

use crate::checkout::{Checkout, CheckoutAction, CheckoutRequest};
use crate::config::DriverConfig;
use crate::error::{Error, Operation, Result};
use crate::gateway::{
    Capabilities, ConfigKeys, Gateway, IncomingRequest, Inquiry, OperationResult, OperationStatus,
    PaymentRef, RefundRequest, ReturnOutcome, WebhookEvent, WebhookKind, value_text,
};
use crate::http::{Http, first_text, text};
use crate::method::{BnplProvider, PaymentMethod, WalletProvider};
use crate::money::{Currency, Money};
use crate::signature::{hex_eq, hmac_sha256_hex, rfc3986};
use crate::status::PaymentStatus;

/// The webhook signature header.
pub const SIGNATURE_HEADER: &str = "x-kashier-signature";

/// The redirect parameters Kashier signs, in order.
pub const REDIRECT_FIELDS: [&str; 10] = [
    "paymentStatus",
    "cardDataToken",
    "maskedCard",
    "merchantOrderId",
    "orderId",
    "cardBrand",
    "orderReference",
    "transactionId",
    "amount",
    "currency",
];

fn api(config: &DriverConfig) -> String {
    config.base_url("https://test-api.kashier.io", "https://api.kashier.io")
}

fn fep(config: &DriverConfig) -> String {
    config
        .get("fep_url")
        .map_or_else(
            || {
                if config.mode.is_live() {
                    "https://fep.kashier.io".to_owned()
                } else {
                    "https://test-fep.kashier.io".to_owned()
                }
            },
            str::to_owned,
        )
        .trim_end_matches('/')
        .to_owned()
}

/// The order hash Kashier's hosted page and Direct API check:
/// `hex(HMAC_SHA256(api_key, "/?payment={mid}.{order}.{amount}.{currency}"))`, with
/// `.{customer_reference}` appended when the payment saves or uses a card token.
#[must_use]
pub fn order_hash(
    api_key: &str,
    merchant_id: &str,
    order: &str,
    amount: &str,
    currency: &str,
    customer_reference: Option<&str>,
) -> String {
    let mut path = format!("/?payment={merchant_id}.{order}.{amount}.{currency}");
    if let Some(reference) = customer_reference {
        path.push('.');
        path.push_str(reference);
    }
    hmac_sha256_hex(api_key.as_bytes(), path.as_bytes())
}

/// The webhook fields that must be in `signatureKeys`: everything the pipeline uses to locate and
/// settle the payment. A webhook that doesn't sign them is rejected.
pub const SIGNED_WEBHOOK_KEYS: [&str; 5] = [
    "amount",
    "currency",
    "kashierOrderId",
    "merchantOrderId",
    "status",
];

/// The string a webhook is signed over: `data.signatureKeys` sorted, `key=rfc3986(value)` joined
/// with `&`.
#[must_use]
pub fn webhook_signature_string(data: &Value) -> String {
    let mut keys: Vec<String> = data
        .get("signatureKeys")
        .and_then(Value::as_array)
        .map(|keys| {
            keys.iter()
                .filter_map(|k| k.as_str().map(str::to_owned))
                .collect()
        })
        .unwrap_or_default();
    keys.sort();
    keys.iter()
        .map(|key| {
            format!(
                "{key}={}",
                rfc3986(&data.get(key).map(signed_text).unwrap_or_default())
            )
        })
        .collect::<Vec<_>>()
        .join("&")
}

/// A value as Kashier's Node servers write it into the signed string: whole numbers without a
/// fraction (`100.0` is `100`), everything else as [`value_text`].
fn signed_text(value: &Value) -> String {
    if let Value::Number(number) = value
        && number.as_i64().is_none()
        && number.as_u64().is_none()
        && let Some(float) = number.as_f64()
        && float.fract() == 0.0
        && float.abs() < 1e15
    {
        #[allow(clippy::cast_possible_truncation)]
        return (float as i64).to_string();
    }
    value_text(value)
}

fn headers(config: &DriverConfig) -> Result<Vec<(&'static str, String)>> {
    Ok(vec![
        (
            "Authorization",
            config.secret("secret_key")?.expose().to_owned(),
        ),
        ("api-key", config.secret("api_key")?.expose().to_owned()),
    ])
}

fn allowed_methods(methods: &[PaymentMethod]) -> Option<String> {
    if methods.is_empty() {
        return None;
    }
    let mut out: Vec<String> = Vec::new();
    for method in methods {
        let value = match method {
            PaymentMethod::Card | PaymentMethod::Meeza => "card".to_owned(),
            PaymentMethod::Wallet { .. } => "wallet".to_owned(),
            PaymentMethod::BankInstallments => "bank_installments".to_owned(),
            PaymentMethod::Bnpl {
                provider: BnplProvider::Valu,
            } => "bnpl[valu]".to_owned(),
            PaymentMethod::Bnpl { .. } => "bnpl".to_owned(),
            PaymentMethod::ApplePay => "apple_pay".to_owned(),
            PaymentMethod::InstaPay => "instapay".to_owned(),
            PaymentMethod::Other { value } => value.clone(),
            _ => continue,
        };
        if !out.contains(&value) {
            out.push(value);
        }
    }
    (!out.is_empty()).then(|| out.join(","))
}

/// Normalise a Kashier session or transaction status.
#[must_use]
pub fn status_of(raw: &str) -> PaymentStatus {
    match raw.to_ascii_uppercase().as_str() {
        "PAID" | "SUCCESS" | "SUCCESSFUL" | "CAPTURED" => PaymentStatus::Paid,
        "AUTHORIZED" => PaymentStatus::Authorized,
        "REFUNDED" => PaymentStatus::Refunded,
        "PARTIALLY_REFUNDED" => PaymentStatus::PartiallyRefunded,
        "VOIDED" | "REVERSED" => PaymentStatus::Voided,
        "FAILED" | "FAILURE" | "REJECTED" => PaymentStatus::Failed,
        "EXPIRED" | "ABANDONED" => PaymentStatus::Expired,
        "CANCELLED" | "CANCELED" => PaymentStatus::Cancelled,
        _ => PaymentStatus::Pending,
    }
}

fn method_of(data: &Value) -> Option<PaymentMethod> {
    let method = text(data, "/method")?.to_ascii_lowercase();
    Some(match method.as_str() {
        "card" => PaymentMethod::Card,
        "wallet" => PaymentMethod::Wallet {
            provider: WalletProvider::Any,
        },
        "bank_installments" | "installments" => PaymentMethod::BankInstallments,
        "valu" => PaymentMethod::VALU,
        "bnpl" => PaymentMethod::Bnpl {
            provider: BnplProvider::Any,
        },
        other => PaymentMethod::other(other),
    })
}

fn error_fields(body: &Value) -> (Option<String>, Option<String>) {
    (
        first_text(body, &["/status", "/error/code", "/response/code"]),
        first_text(
            body,
            &[
                "/message",
                "/error/message",
                "/response/message",
                "/messages/en",
            ],
        ),
    )
}

fn amount_of(value: &Value, pointer: &str, currency: Option<String>) -> Option<Money> {
    let currency = currency
        .and_then(|code| Currency::new(&code).ok())
        .unwrap_or(Currency::EGP);
    Money::from_json_major(value.pointer(pointer)?, currency).ok()
}

/// The outcome of a refund, void or capture answer. Kashier documents two shapes: `response.result`
/// with the resulting *order* state in `response.status` (`PARTIALLY_REFUNDED`, `CANCELLED`, ...),
/// or `response.status` holding the transaction's own outcome (`SUCCESS`). The top-level `status`
/// only says the request was processed, so it decides only when the response says neither.
#[must_use]
pub fn operation_status(body: &Value) -> OperationStatus {
    let of = |value: &str| match value.to_ascii_uppercase().as_str() {
        "SUCCESS" => Some(OperationStatus::Succeeded),
        "PENDING" | "REFUND_PENDING" | "INITIATED" => Some(OperationStatus::Pending),
        "FAILURE" | "FAILED" | "DECLINED" | "ERROR" | "REJECTED" => Some(OperationStatus::Failed),
        _ => None,
    };
    if let Some(result) = text(body, "/response/result") {
        return of(&result).unwrap_or(OperationStatus::Failed);
    }
    if let Some(outcome) = text(body, "/response/status").and_then(|status| of(&status)) {
        return outcome;
    }
    text(body, "/status")
        .and_then(|status| of(&status))
        .unwrap_or(OperationStatus::Failed)
}

/// Kashier.
#[derive(Debug, Clone, Copy, Default)]
pub struct Kashier;

#[async_trait]
impl Gateway for Kashier {
    fn name(&self) -> &'static str {
        "kashier"
    }

    fn config_keys(&self) -> ConfigKeys {
        ConfigKeys::new(
            &["secret_key", "api_key"],
            &["merchant_id", "base_url", "fep_url"],
            &["secret_key", "api_key", "merchant_id"],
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
                Operation::Return,
            ],
            methods: vec![
                "card",
                "wallet",
                "bank_installments",
                "bnpl",
                "apple_pay",
                "meeza",
                "instapay",
            ],
            signature_covers_outcome: true,
            signed_timestamp: false,
            partial_refunds: true,
        }
    }

    async fn checkout(&self, config: &DriverConfig, request: &CheckoutRequest) -> Result<Checkout> {
        let headers = headers(config)?;
        let merchant_id = config.require("merchant_id")?;
        let return_url = request.return_url.clone().ok_or_else(|| {
            Error::InvalidRequest("Kashier needs a return URL (merchantRedirect)".into())
        })?;
        let seconds = i64::try_from(request.expires_in.unwrap_or(3_600)).unwrap_or(3_600);
        let expire_at = crate::now()
            .timestamp()
            .checked_add(laravel::time::SignedDuration::from_secs(seconds))
            .map_err(|error| Error::InvalidRequest(error.to_string()))?;
        let mut metadata = request.metadata.clone();
        metadata.insert("reference".into(), Value::String(request.reference.clone()));
        let mut body = json!({
            "expireAt": expire_at.to_string(),
            "maxFailureAttempts": 3,
            "paymentType": "credit",
            "amount": request.amount.to_decimal_string(),
            "currency": request.amount.currency.code(),
            "order": request.reference,
            "merchantId": merchant_id,
            "merchantRedirect": return_url,
            "type": "one-time",
            "display": request.language.code(),
            "interactionSource": "ECOMMERCE",
            "customer": {
                "email": request.customer.email,
                "reference": request.customer.id.clone().unwrap_or_else(|| request.reference.clone()),
            },
            "metaData": metadata,
        });
        if let Some(url) = &request.webhook_url {
            body["serverWebhook"] = Value::String(url.clone());
        }
        if let Some(methods) = allowed_methods(&request.methods) {
            body["allowedMethods"] = Value::String(methods);
        }
        if let Some(description) = &request.description {
            body["description"] = Value::String(description.chars().take(119).collect());
        }
        let http = Http::new(config);
        let response = http
            .post_json(
                &format!("{}/v3/payment/sessions", api(config)),
                &headers,
                &body,
            )
            .await?;
        let response = http.ensure(response, error_fields)?;
        let session = first_text(&response.body, &["/_id", "/data/_id", "/id"])
            .ok_or_else(|| Error::decode(&config.name, "the session has no _id"))?;
        let url = first_text(&response.body, &["/sessionUrl", "/data/sessionUrl"])
            .ok_or_else(|| Error::decode(&config.name, "the session has no sessionUrl"))?;
        Ok(Checkout {
            provider: config.name.clone(),
            reference: request.reference.clone(),
            provider_reference: Some(session.clone()),
            status: PaymentStatus::Pending,
            action: CheckoutAction::HostedSession {
                session_id: session,
                url,
                script_url: None,
                public_key: None,
            },
            amount: request.amount.clone(),
            raw_request: http.redact(&body),
            raw_response: http.redact(&response.body),
        })
    }

    async fn inquire(&self, config: &DriverConfig, payment: &PaymentRef) -> Result<Inquiry> {
        let session = payment.require_provider_reference(&config.name)?;
        let http = Http::new(config);
        let response = http
            .get(
                &format!("{}/v3/payment/sessions/{session}/payment", api(config)),
                &headers(config)?,
                &[],
            )
            .await?;
        let response = http.ensure(response, error_fields)?;
        let body = response
            .body
            .get("data")
            .cloned()
            .unwrap_or(response.body.clone());
        let raw_status = text(&body, "/status").unwrap_or_else(|| "UNKNOWN".into());
        let mut inquiry = Inquiry::new(status_of(&raw_status), raw_status);
        inquiry.reference = first_text(&body, &["/merchantOrderId", "/order"])
            .or_else(|| Some(payment.reference.clone()));
        inquiry.provider_reference = Some(session.to_owned());
        // The documented session payment carries Kashier's `orderId` ("NA" until there is one)
        // and no transaction id: a refund then targets the order's pay transaction.
        let order = text(&body, "/kashierOrderId")
            .or_else(|| text(&body, "/orderId"))
            .filter(|order| !order.eq_ignore_ascii_case("NA"));
        inquiry.transaction_id = match (order, text(&body, "/transactionId")) {
            (Some(order), Some(transaction)) => Some(format!("{order}:{transaction}")),
            (Some(order), None) => Some(order),
            _ => None,
        };
        inquiry.amount = amount_of(&body, "/amount", text(&body, "/currency"));
        inquiry.method = method_of(&body);
        inquiry.raw = http.redact(&response.body);
        Ok(inquiry)
    }

    async fn refund(
        &self,
        config: &DriverConfig,
        payment: &PaymentRef,
        request: &RefundRequest,
    ) -> Result<OperationResult> {
        let amount: Value = serde_json::from_str(&request.amount.to_decimal_string())
            .map_err(|error| Error::InvalidRequest(error.to_string()))?;
        self.operate(
            config,
            payment,
            json!({
                "apiOperation": "REFUND",
                "reason": request.reason.clone().unwrap_or_else(|| "Refund".into()),
                "transaction": {"amount": amount},
            }),
            request.amount.clone(),
        )
        .await
    }

    async fn void(&self, config: &DriverConfig, payment: &PaymentRef) -> Result<OperationResult> {
        self.operate(
            config,
            payment,
            json!({"apiOperation": "VOID", "transaction": {}}),
            payment.amount.clone(),
        )
        .await
    }

    fn parse_webhook(
        &self,
        config: &DriverConfig,
        request: &IncomingRequest,
    ) -> Result<WebhookEvent> {
        let api_key = config.secret("api_key")?;
        let received = request
            .header_value(SIGNATURE_HEADER)
            .ok_or_else(|| Error::missing_signature(&config.name))?
            .to_owned();
        let payload = request.json(&config.name)?;
        let data = payload
            .get("data")
            .ok_or_else(|| Error::decode(&config.name, "the webhook has no `data`"))?;
        if data
            .get("signatureKeys")
            .and_then(Value::as_array)
            .is_none_or(Vec::is_empty)
        {
            // Without the signed key list nothing can be verified: fail closed.
            return Err(Error::missing_signature(&config.name));
        }
        let expected = hmac_sha256_hex(
            api_key.expose().as_bytes(),
            webhook_signature_string(data).as_bytes(),
        );
        if !hex_eq(&expected, &received) {
            return Err(Error::invalid_signature(&config.name));
        }
        // Everything used to locate or settle the payment must be signed.
        let signed: Vec<&str> = data
            .get("signatureKeys")
            .and_then(Value::as_array)
            .map(|keys| keys.iter().filter_map(Value::as_str).collect())
            .unwrap_or_default();
        if !SIGNED_WEBHOOK_KEYS.iter().all(|key| signed.contains(key)) {
            return Err(Error::missing_signature(&config.name));
        }
        let event_name = text(&payload, "/event")
            .unwrap_or_else(|| "pay".into())
            .to_ascii_lowercase();
        let outcome = text(data, "/status")
            .unwrap_or_default()
            .to_ascii_uppercase();
        let (kind, status) = match (event_name.as_str(), outcome.as_str()) {
            ("refund", "SUCCESS") => (WebhookKind::Refund, PaymentStatus::Refunded),
            ("partial_refund", "SUCCESS") => {
                (WebhookKind::Refund, PaymentStatus::PartiallyRefunded)
            }
            ("void" | "reversal", "SUCCESS") => (WebhookKind::Void, PaymentStatus::Voided),
            // A failed or pending refund/void leaves the payment as it was.
            ("refund" | "partial_refund", _) => (WebhookKind::Refund, PaymentStatus::Paid),
            ("void" | "reversal", _) => (WebhookKind::Void, PaymentStatus::Paid),
            // A successful `reject` turns the payment down (an instalment or BNPL application).
            ("reject", "SUCCESS") => (WebhookKind::Payment, PaymentStatus::Failed),
            ("authorize", "SUCCESS") => (WebhookKind::Payment, PaymentStatus::Authorized),
            (_, "SUCCESS") => (WebhookKind::Payment, PaymentStatus::Paid),
            (_, "FAILURE") => (WebhookKind::Payment, PaymentStatus::Failed),
            (_, other) => (WebhookKind::Payment, status_of(other)),
        };
        let transaction = text(data, "/transactionId").unwrap_or_default();
        let mut event = WebhookEvent::new(
            &config.name,
            status,
            format!("{event_name}:{outcome}"),
            format!("{transaction}:{event_name}:{outcome}"),
        );
        event.kind = kind;
        event.reference = text(data, "/merchantOrderId");
        event.provider_reference = text(data, "/kashierOrderId");
        event.transaction_id = event
            .provider_reference
            .as_ref()
            .map(|order| format!("{order}:{transaction}"));
        event.amount = amount_of(data, "/amount", text(data, "/currency"));
        event.method = method_of(data);
        event.raw = crate::secret::redacted(&payload, &config.secret_values());
        Ok(event)
    }

    fn verify_return(
        &self,
        config: &DriverConfig,
        request: &IncomingRequest,
    ) -> Result<ReturnOutcome> {
        let api_key = config.secret("api_key")?;
        let fields = request.fields();
        let received = fields
            .get("signature")
            .cloned()
            .ok_or_else(|| Error::missing_signature(&config.name))?;
        let message = REDIRECT_FIELDS
            .iter()
            .map(|key| {
                format!(
                    "{key}={}",
                    // Absent is `null`; present but empty stays empty (the docs' sample).
                    fields.get(*key).map_or("null", String::as_str)
                )
            })
            .collect::<Vec<_>>()
            .join("&");
        if !hex_eq(
            &hmac_sha256_hex(api_key.expose().as_bytes(), message.as_bytes()),
            &received,
        ) {
            return Err(Error::invalid_signature(&config.name));
        }
        Ok(ReturnOutcome {
            reference: fields.get("merchantOrderId").cloned(),
            provider_reference: fields.get("orderId").cloned(),
            verified: true,
        })
    }
}

impl Kashier {
    async fn operate(
        &self,
        config: &DriverConfig,
        payment: &PaymentRef,
        mut body: Value,
        amount: Money,
    ) -> Result<OperationResult> {
        let composite = payment.require_transaction_id(&config.name)?;
        let order = match composite.split_once(':') {
            Some((order, transaction)) => {
                body["transaction"]["targetTransactionId"] = Value::String(transaction.to_owned());
                order
            }
            // No transaction id: Kashier refunds (or voids) the order's pay transaction.
            None => composite,
        };
        let http = Http::new(config);
        let response = http
            .put_json(
                &format!("{}/v3/orders/{order}", fep(config)),
                &[(
                    "Authorization",
                    config.secret("secret_key")?.expose().to_owned(),
                )],
                &body,
            )
            .await?;
        let response = http.ensure(response, error_fields)?;
        Ok(OperationResult {
            status: operation_status(&response.body),
            provider_id: first_text(
                &response.body,
                &["/response/transactionId", "/transactionId"],
            ),
            amount,
            raw: http.redact(&response.body),
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn documented_order_hash_vector() {
        assert_eq!(
            order_hash("11111", "mid-0-1", "99", "20", "EGP", None),
            "606a8a1307d64caf4e2e9bb724738f115a8972c27eccb2a8acd9194c357e4bec"
        );
    }

    /// The data from Kashier's webhook documentation.
    pub(crate) fn documented_data() -> Value {
        json!({
            "amount": 1,
            "channel": "online | e-commerce",
            "currency": "EGP",
            "kashierOrderId": "9ad06b17-755b-4e21-9774-aff3e2726ac9",
            "merchantOrderId": "1653481557813",
            "method": "card",
            "orderReference": "TEST-ORD-38855",
            "status": "SUCCESS",
            "transactionId": "TX-249893963",
            "transactionResponseCode": "00",
            "signatureKeys": ["amount", "channel", "currency", "kashierOrderId", "merchantOrderId", "method", "orderReference", "status", "transactionId", "transactionResponseCode"]
        })
    }

    #[test]
    fn webhook_string_follows_the_documented_encoding() {
        assert_eq!(
            webhook_signature_string(&documented_data()),
            "amount=1&channel=online%20%7C%20e-commerce&currency=EGP&kashierOrderId=9ad06b17-755b-4e21-9774-aff3e2726ac9&merchantOrderId=1653481557813&method=card&orderReference=TEST-ORD-38855&status=SUCCESS&transactionId=TX-249893963&transactionResponseCode=00"
        );
        assert_eq!(
            hmac_sha256_hex(
                b"11111",
                webhook_signature_string(&documented_data()).as_bytes()
            ),
            "9610477b2255b2a8ef84fd89adfaa5f1305ff9c20324205851890f1ea03109f4"
        );
    }

    #[test]
    fn webhooks_verify_with_the_api_key_and_fail_closed() {
        let config = DriverConfig::new("kashier").credential("api_key", "11111");
        let data = documented_data();
        let signature = hmac_sha256_hex(b"11111", webhook_signature_string(&data).as_bytes());
        let body = json!({"event": "pay", "data": data}).to_string();
        let request = IncomingRequest::post(body.clone().into_bytes())
            .header(SIGNATURE_HEADER, signature.to_uppercase());
        let event = Kashier.parse_webhook(&config, &request).unwrap();
        assert_eq!(event.status, PaymentStatus::Paid);
        assert_eq!(event.reference.as_deref(), Some("1653481557813"));
        assert_eq!(event.amount, Some(Money::egp(100)));
        assert_eq!(
            event.transaction_id.as_deref(),
            Some("9ad06b17-755b-4e21-9774-aff3e2726ac9:TX-249893963")
        );

        let tampered =
            IncomingRequest::post(body.replace("\"amount\":1", "\"amount\":100").into_bytes())
                .header(SIGNATURE_HEADER, signature.clone());
        assert!(matches!(
            Kashier.parse_webhook(&config, &tampered),
            Err(Error::InvalidSignature { .. })
        ));
        let unsigned = IncomingRequest::post(body.clone().into_bytes());
        assert!(matches!(
            Kashier.parse_webhook(&config, &unsigned),
            Err(Error::MissingSignature { .. })
        ));
        let mut no_keys = documented_data();
        no_keys["signatureKeys"] = json!([]);
        let request = IncomingRequest::post(
            json!({"event": "pay", "data": no_keys})
                .to_string()
                .into_bytes(),
        )
        .header(SIGNATURE_HEADER, hmac_sha256_hex(b"11111", b""));
        assert!(matches!(
            Kashier.parse_webhook(&config, &request),
            Err(Error::MissingSignature { .. })
        ));

        // A valid signature that leaves the order reference unsigned is not enough.
        let mut partial = documented_data();
        partial["signatureKeys"] = json!(["amount", "currency", "kashierOrderId", "status"]);
        let request = IncomingRequest::post(
            json!({"event": "pay", "data": partial})
                .to_string()
                .into_bytes(),
        )
        .header(
            SIGNATURE_HEADER,
            hmac_sha256_hex(b"11111", webhook_signature_string(&partial).as_bytes()),
        );
        assert!(matches!(
            Kashier.parse_webhook(&config, &request),
            Err(Error::MissingSignature { .. })
        ));
    }

    #[test]
    fn refund_events_and_statuses() {
        let config = DriverConfig::new("kashier").credential("api_key", "k");
        let data = documented_data();
        let signature = hmac_sha256_hex(b"k", webhook_signature_string(&data).as_bytes());
        let request = IncomingRequest::post(
            json!({"event": "partial_refund", "data": data})
                .to_string()
                .into_bytes(),
        )
        .header(SIGNATURE_HEADER, signature);
        let event = Kashier.parse_webhook(&config, &request).unwrap();
        assert_eq!(event.kind, WebhookKind::Refund);
        assert_eq!(event.status, PaymentStatus::PartiallyRefunded);
        assert_eq!(status_of("ABANDONED"), PaymentStatus::Expired);
        assert_eq!(status_of("OPENED"), PaymentStatus::Pending);
        assert_eq!(
            allowed_methods(&[
                PaymentMethod::Card,
                PaymentMethod::VALU,
                PaymentMethod::Meeza
            ])
            .as_deref(),
            Some("card,bnpl[valu]")
        );
    }

    #[test]
    fn operation_outcomes_follow_the_result_not_the_order_state() {
        // The documented void: the order becomes CANCELLED, the operation succeeded.
        let void = json!({"response": {"apiOperation": "VOID", "status": "CANCELLED", "result": "SUCCESS"}, "status": "SUCCESS"});
        assert_eq!(operation_status(&void), OperationStatus::Succeeded);
        let partial = json!({"response": {"status": "PARTIALLY_REFUNDED", "result": "SUCCESS"}, "status": "SUCCESS"});
        assert_eq!(operation_status(&partial), OperationStatus::Succeeded);
        let refund = json!({"response": {"status": "SUCCESS"}, "status": "SUCCESS"});
        assert_eq!(operation_status(&refund), OperationStatus::Succeeded);
        let failed = json!({"response": {"result": "FAILURE"}, "status": "SUCCESS"});
        assert_eq!(operation_status(&failed), OperationStatus::Failed);
        // Processed, but the transaction itself failed.
        let declined = json!({"response": {"status": "FAILURE"}, "status": "SUCCESS"});
        assert_eq!(operation_status(&declined), OperationStatus::Failed);
        assert_eq!(operation_status(&json!({})), OperationStatus::Failed);
    }

    #[test]
    fn whole_numbers_sign_like_javascript() {
        let data =
            json!({"amount": 100.0, "currency": "EGP", "signatureKeys": ["amount", "currency"]});
        assert_eq!(webhook_signature_string(&data), "amount=100&currency=EGP");
        let data = json!({"amount": 1.5, "signatureKeys": ["amount"]});
        assert_eq!(webhook_signature_string(&data), "amount=1.5");
    }

    #[test]
    fn a_successful_reject_is_a_failed_payment() {
        let config = DriverConfig::new("kashier").credential("api_key", "k");
        let data = documented_data();
        let signature = hmac_sha256_hex(b"k", webhook_signature_string(&data).as_bytes());
        let request = IncomingRequest::post(
            json!({"event": "reject", "data": data})
                .to_string()
                .into_bytes(),
        )
        .header(SIGNATURE_HEADER, signature);
        let event = Kashier.parse_webhook(&config, &request).unwrap();
        assert_eq!(event.status, PaymentStatus::Failed);
    }

    #[test]
    fn redirects_verify() {
        let config = DriverConfig::new("kashier").credential("api_key", "k");
        let message = "paymentStatus=SUCCESS&cardDataToken=null&maskedCard=411111******1111&merchantOrderId=pay_1&orderId=o1&cardBrand=Visa&orderReference=TEST-1&transactionId=TX-1&amount=10.00&currency=EGP";
        let signature = hmac_sha256_hex(b"k", message.as_bytes());
        let query = format!(
            "paymentStatus=SUCCESS&maskedCard=411111******1111&merchantOrderId=pay_1&orderId=o1&cardBrand=Visa&orderReference=TEST-1&transactionId=TX-1&amount=10.00&currency=EGP&signature={signature}"
        );
        let outcome = Kashier
            .verify_return(&config, &IncomingRequest::get(&query))
            .unwrap();
        assert!(outcome.verified);
        assert_eq!(outcome.reference.as_deref(), Some("pay_1"));
        // An empty parameter is signed empty, an absent one as `null`.
        let message = message.replace("cardBrand=Visa", "cardBrand=");
        let signature = hmac_sha256_hex(b"k", message.as_bytes());
        let empty = format!(
            "paymentStatus=SUCCESS&maskedCard=411111******1111&merchantOrderId=pay_1&orderId=o1&cardBrand=&orderReference=TEST-1&transactionId=TX-1&amount=10.00&currency=EGP&signature={signature}"
        );
        assert!(
            Kashier
                .verify_return(&config, &IncomingRequest::get(&empty))
                .unwrap()
                .verified
        );
        let forged = query.replace("SUCCESS", "FAILURE");
        assert!(
            Kashier
                .verify_return(&config, &IncomingRequest::get(&forged))
                .is_err()
        );
    }
}
