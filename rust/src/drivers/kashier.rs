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
//!
//! Saved cards: a checkout with `save_card` asks the payment session to save the card
//! (`saveCard`, option `save_card_mode`: `forced` by default, or `optional`) under the customer's
//! id as Kashier's customer reference. Kashier sends the token on the webhook outside the signed
//! keys, so this driver never takes it from there: once an inquiry finds the payment paid, it
//! reads the card from Kashier's transaction record (secret key) and keeps it only if the
//! customer's saved-card list (`Kashier-Hash`) holds it. A saved card is charged with the
//! pay-with-token API (`interactionSource` option `token_interaction_source`, `MOTO` by default);
//! the charge settles on creation, or asks for 3-D Secure. A charge has no session: its
//! provider reference is Kashier's order id, and its inquiry reads the transaction record by
//! your reference.

use async_trait::async_trait;
use serde_json::{Value, json};

use crate::checkout::{Checkout, CheckoutAction, CheckoutRequest};
use crate::config::DriverConfig;
use crate::error::{Error, Operation, Result};
use crate::gateway::{
    Capabilities, CardToken, ConfigKeys, Gateway, IncomingRequest, Inquiry, OperationResult,
    OperationStatus, PaymentRef, RefundRequest, ReturnOutcome, WebhookEvent, WebhookKind,
    value_text,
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

/// The `Kashier-Hash` of the saved-card (tokenization) API:
/// `hex(HMAC_SHA256(api_key, "/?tokenization={mid}.{customer_reference}"))`.
#[must_use]
pub fn tokenization_hash(api_key: &str, merchant_id: &str, customer_reference: &str) -> String {
    hmac_sha256_hex(
        api_key.as_bytes(),
        format!("/?tokenization={merchant_id}.{customer_reference}").as_bytes(),
    )
}

/// Whether `value` is a Kashier order id (a UUID) rather than a payment session id (a 24-digit
/// hex id): a saved-card charge has no session, and its provider reference is the order id.
#[must_use]
pub fn is_order_id(value: &str) -> bool {
    let parts: Vec<&str> = value.split('-').collect();
    parts.len() == 5
        && parts
            .iter()
            .zip([8, 4, 4, 4, 12])
            .all(|(part, len)| part.len() == len && part.chars().all(|c| c.is_ascii_hexdigit()))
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

fn wants_saved_card(request: &CheckoutRequest) -> bool {
    request.options.get("save_card").and_then(Value::as_bool) == Some(true)
}

/// The customer reference a saved card lives under: the customer's own id.
fn customer_reference(request: &CheckoutRequest) -> Result<String> {
    request
        .customer
        .id
        .clone()
        .filter(|id| !id.is_empty())
        .ok_or_else(|| Error::InvalidRequest("a Kashier saved card needs the customer's id".into()))
}

/// A Kashier order status (the reconciliation vocabulary) as a payment status.
fn order_status_of(raw: &str) -> PaymentStatus {
    match raw.to_ascii_uppercase().as_str() {
        "CAPTURED" => PaymentStatus::Paid,
        "INITIATED" | "PENDING" | "AUTHENTICATION_INITIATED" => PaymentStatus::Pending,
        other => status_of(other),
    }
}

/// The inquiry a transaction record (the transactions API) answers.
fn transaction_inquiry(record: &Value, payment: &PaymentRef) -> Inquiry {
    let raw_status =
        first_text(record, &["/lastStatus", "/status"]).unwrap_or_else(|| "UNKNOWN".into());
    let status = if raw_status.eq_ignore_ascii_case("Approved") {
        PaymentStatus::Paid
    } else if raw_status.eq_ignore_ascii_case("Rejected") {
        PaymentStatus::Failed
    } else {
        order_status_of(&raw_status)
    };
    let mut inquiry = Inquiry::new(status, raw_status);
    inquiry.reference = Some(payment.reference.clone());
    let order = first_text(record, &["/id", "/order/orderId"]);
    inquiry.provider_reference = order.clone();
    inquiry.transaction_id = match (order, text(record, "/transactionId")) {
        (Some(order), Some(transaction)) => Some(format!("{order}:{transaction}")),
        (Some(order), None) => Some(order),
        _ => None,
    };
    let currency = text(record, "/currency");
    inquiry.amount = ["/totalCapturedAmount", "/totalAuthorizedAmount", "/amount"]
        .iter()
        .find_map(|pointer| amount_of(record, pointer, currency.clone()).filter(|m| m.minor > 0));
    inquiry.refunded =
        amount_of(record, "/totalRefundedAmount", currency).filter(|money| money.minor > 0);
    inquiry.method = method_of(record);
    inquiry.raw = crate::secret::redacted(record, &[]);
    inquiry
}

/// The saved card `token` names in a Retrieve-tokens answer for `customer`, with the brand from
/// the payment's transaction record; `None` when the customer's list doesn't hold it.
fn saved_card_of(body: &Value, token: &str, customer: &str, record: &Value) -> Option<CardToken> {
    let methods = body
        .pointer("/response/paymentMethods")
        .and_then(Value::as_array)?;
    let saved = methods.iter().find(|method| {
        text(method, "/card/cardToken").as_deref() == Some(token)
            && text(method, "/customer/reference").is_none_or(|owner| owner == customer)
    })?;
    let mut card = CardToken::new(token);
    let number = first_text(saved, &["/card/number"])
        .or_else(|| text(record, "/sourceOfFunds/cardInfo/maskedCard"))
        .unwrap_or_default();
    let digits: String = number.chars().filter(char::is_ascii_digit).collect();
    if digits.len() >= 4 {
        card.last_four = Some(digits[digits.len() - 4..].to_owned());
    }
    card.brand = text(record, "/sourceOfFunds/cardInfo/cardBrand");
    card.expiry_month = text(saved, "/card/expiry/month").and_then(|m| m.parse().ok());
    card.expiry_year = text(saved, "/card/expiry/year")
        .and_then(|y| y.parse::<u16>().ok())
        .map(|y| if y < 100 { 2000 + y } else { y });
    Some(card)
}

/// The checkout a pay-with-token answer describes: settled on creation (`CAPTURED`), held
/// (`AUTHORIZED`), waiting for 3-D Secure (`AUTHENTICATION_INITIATED` with a redirect URL), or
/// declined.
fn token_charge_checkout(
    config: &DriverConfig,
    request: &CheckoutRequest,
    http: &Http<'_>,
    sent: &Value,
    body: &Value,
) -> Result<Checkout> {
    let response = body.get("response").cloned().unwrap_or(Value::Null);
    let raw_status = text(&response, "/status")
        .or_else(|| text(body, "/status"))
        .unwrap_or_default()
        .to_ascii_uppercase();
    let order = text(&response, "/orderId");
    let redirect = first_text(
        &response,
        &["/authentication/redirectUrl", "/authentication/redirectURL"],
    );
    let (status, action) = match raw_status.as_str() {
        "CAPTURED" | "SUCCESS" => (
            PaymentStatus::Paid,
            CheckoutAction::AwaitApproval {
                channel: "saved_card".into(),
                qr_code: None,
            },
        ),
        "AUTHORIZED" => (
            PaymentStatus::Authorized,
            CheckoutAction::AwaitApproval {
                channel: "saved_card".into(),
                qr_code: None,
            },
        ),
        "AUTHENTICATION_INITIATED" | "PENDING" | "INITIATED" => match redirect {
            Some(url) => (
                PaymentStatus::RequiresAction,
                CheckoutAction::Redirect { url },
            ),
            None => (
                PaymentStatus::Pending,
                CheckoutAction::AwaitApproval {
                    channel: "saved_card".into(),
                    qr_code: None,
                },
            ),
        },
        "FAILURE" | "FAILED" | "DECLINED" | "REJECTED" | "ERROR" => {
            // Kashier answered and turned the charge down: nothing was taken.
            return Err(http.provider_error(
                &crate::http::HttpResponse {
                    status: 402,
                    body: body.clone(),
                    text: body.to_string(),
                },
                error_fields,
            ));
        }
        // An answer this driver doesn't know: not settled, not refused; reconciliation asks.
        _ => (
            PaymentStatus::Pending,
            CheckoutAction::AwaitApproval {
                channel: "saved_card".into(),
                qr_code: None,
            },
        ),
    };
    // What settles is what Kashier says it charged, not what was asked.
    let amount = if matches!(status, PaymentStatus::Paid | PaymentStatus::Authorized) {
        amount_of(&response, "/amount", text(&response, "/currency"))
            .ok_or_else(|| Error::decode(&config.name, "the token charge answer has no amount"))?
    } else {
        request.amount.clone()
    };
    Ok(Checkout {
        provider: config.name.clone(),
        reference: request.reference.clone(),
        provider_reference: order,
        status,
        action,
        amount,
        raw_request: http.redact(sent),
        raw_response: http.redact(body),
    })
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
            &[
                "merchant_id",
                "base_url",
                "fep_url",
                "save_card_mode",
                "token_interaction_source",
            ],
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
                Operation::ChargeSavedCard,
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
            currencies: crate::gateway::CurrencyFacts::default(),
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
        if wants_saved_card(request) {
            // Kashier saves the card under the customer reference: it must be the customer's
            // own id, the same one a later charge sends.
            let customer = customer_reference(request)?;
            body["customer"]["reference"] = Value::String(customer);
            let mode = config.get("save_card_mode").unwrap_or("forced");
            if !matches!(mode, "forced" | "optional") {
                return Err(Error::Config(format!(
                    "Kashier option save_card_mode must be `forced` or `optional`, not `{mode}`"
                )));
            }
            body["saveCard"] = Value::String(mode.to_owned());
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
        let mut inquiry = match payment
            .provider_reference
            .as_deref()
            .filter(|reference| !is_order_id(reference))
        {
            Some(session) => Self::inquire_session(config, payment, session).await?,
            // A saved-card charge (or a charge whose answer was lost): no session to ask.
            None => Self::inquire_transaction(config, payment).await?,
        };
        if matches!(
            inquiry.status,
            PaymentStatus::Paid | PaymentStatus::Authorized
        ) && let Some(customer) = payment.save_card_for.as_deref()
        {
            match Self::saved_card(config, payment, customer).await {
                Ok(card) => inquiry.card = card,
                Err(error) => {
                    tracing::warn!(reference = %payment.reference, error = %error, "egypay kashier saved card lookup failed");
                }
            }
        }
        Ok(inquiry)
    }

    async fn charge_saved_card(
        &self,
        config: &DriverConfig,
        request: &CheckoutRequest,
        token: &str,
    ) -> Result<Checkout> {
        let api_key = config.secret("api_key")?;
        let merchant_id = config.require("merchant_id")?;
        let customer = customer_reference(request)?;
        if token.is_empty() {
            return Err(Error::InvalidRequest("an empty Kashier card token".into()));
        }
        let amount = request.amount.to_decimal_string();
        let currency = request.amount.currency.code();
        let hash = order_hash(
            api_key.expose(),
            merchant_id,
            &request.reference,
            &amount,
            currency,
            Some(&customer),
        );
        let source = config.get("token_interaction_source").unwrap_or("MOTO");
        let mut reconciliation = json!({});
        if let Some(url) = &request.webhook_url {
            reconciliation["webhookUrl"] = Value::String(url.clone());
        }
        if let Some(url) = &request.return_url {
            reconciliation["merchantRedirect"] = Value::String(url.clone());
            reconciliation["redirect"] = Value::Bool(true);
        }
        let mut metadata = request.metadata.clone();
        metadata.insert("reference".into(), Value::String(request.reference.clone()));
        let mut order = json!({
            "reference": request.reference,
            "amount": amount,
            "currency": currency,
        });
        if let Some(description) = &request.description {
            order["description"] = Value::String(description.chars().take(119).collect());
        }
        let body = json!({
            "apiOperation": "PAY",
            "paymentMethod": {
                "type": "CARD",
                "card": {
                    "cardToken": token,
                    "enable3DS": request
                        .options
                        .get("enable_3ds")
                        .and_then(Value::as_bool)
                        .unwrap_or(false),
                },
            },
            "order": order,
            "customer": {"reference": customer},
            "interactionSource": source,
            "reconciliation": reconciliation,
            "metaData": metadata,
            "merchantId": merchant_id,
            "timestamp": crate::now().timestamp().as_millisecond().to_string(),
        });
        let http = Http::new(config);
        let response = http
            .post_json(
                &format!("{}/v3/orders", fep(config)),
                &[("Kashier-Hash", hash)],
                &body,
            )
            .await?;
        let response = http.ensure(response, error_fields)?;
        token_charge_checkout(config, request, &http, &body, &response.body)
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
    async fn inquire_session(
        config: &DriverConfig,
        payment: &PaymentRef,
        session: &str,
    ) -> Result<Inquiry> {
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

    /// The newest payment transaction Kashier recorded for `reference` (the transactions API
    /// matches the merchant order id partially: only an exact match counts).
    async fn find_transaction(config: &DriverConfig, reference: &str) -> Result<Option<Value>> {
        let http = Http::new(config);
        let response = http
            .get(
                &format!("{}/v2/aggregator/transactions", api(config)),
                &[(
                    "Authorization",
                    config.secret("secret_key")?.expose().to_owned(),
                )],
                &[
                    ("search", reference.to_owned()),
                    ("sortType", "-1".to_owned()),
                    ("limit", "50".to_owned()),
                ],
            )
            .await?;
        let response = http.ensure(response, error_fields)?;
        let records = response
            .body
            .get("body")
            .or_else(|| response.body.get("data"))
            .and_then(Value::as_array)
            .cloned()
            .unwrap_or_default();
        Ok(records.into_iter().find(|record| {
            text(record, "/merchantOrderId").as_deref() == Some(reference)
                && text(record, "/type").is_none_or(|kind| kind.eq_ignore_ascii_case("PAYMENT"))
        }))
    }

    /// A payment with no session (a saved-card charge), from Kashier's transaction record.
    async fn inquire_transaction(config: &DriverConfig, payment: &PaymentRef) -> Result<Inquiry> {
        let Some(record) = Self::find_transaction(config, &payment.reference).await? else {
            // Nothing recorded (yet): neither paid nor failed.
            let mut inquiry = Inquiry::new(PaymentStatus::Pending, "NOT_FOUND");
            inquiry.reference = Some(payment.reference.clone());
            return Ok(inquiry);
        };
        Ok(transaction_inquiry(&record, payment))
    }

    /// The card a paid payment saved: the token on Kashier's transaction record, kept only if
    /// the customer's saved-card list holds it (so a one-time token never becomes a saved card).
    async fn saved_card(
        config: &DriverConfig,
        payment: &PaymentRef,
        customer: &str,
    ) -> Result<Option<CardToken>> {
        let Some(record) = Self::find_transaction(config, &payment.reference).await? else {
            return Ok(None);
        };
        let Some(token) = text(&record, "/sourceOfFunds/cardInfo/cardDataToken") else {
            return Ok(None);
        };
        let api_key = config.secret("api_key")?;
        let merchant_id = config.require("merchant_id")?;
        let http = Http::new(config);
        let response = http
            .get(
                &format!("{}/v3/cards/customer", fep(config)),
                &[(
                    "Kashier-Hash",
                    tokenization_hash(api_key.expose(), merchant_id, customer),
                )],
                &[
                    ("customerReference", customer.to_owned()),
                    ("merchantId", merchant_id.to_owned()),
                ],
            )
            .await?;
        let response = http.ensure(response, error_fields)?;
        Ok(saved_card_of(&response.body, &token, customer, &record))
    }

    async fn operate(
        &self,
        config: &DriverConfig,
        payment: &PaymentRef,
        mut body: Value,
        amount: Money,
    ) -> Result<OperationResult> {
        // A saved-card charge settles on creation with only Kashier's order id.
        let composite = match (&payment.transaction_id, &payment.provider_reference) {
            (Some(id), _) if !id.is_empty() => id.as_str(),
            (_, Some(order)) if is_order_id(order) => order.as_str(),
            _ => payment.require_transaction_id(&config.name)?,
        };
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

    #[test]
    fn saved_card_hashes_follow_the_documented_code() {
        // The values Kashier's documented PHP `generateKashierOrderHash` prints for these inputs
        // (key `11111`): without a customer reference it is the documented vector.
        assert_eq!(
            order_hash("11111", "mid-0-1", "99", "20", "EGP", Some("cust-42")),
            "9e027fae1ac5d2fa42926b83a75a67151eecd3f88aeafa7d7e3f63f0b4653f05"
        );
        assert_eq!(
            tokenization_hash("11111", "mid-0-1", "cust-42"),
            "194f87b340d529d905fc450624a8e8e0e6f01e4d3c9ea3abd5bf03aa22c2ee3b"
        );
    }

    #[test]
    fn order_ids_are_told_from_session_ids() {
        assert!(is_order_id("00000000-0000-4000-8000-000000000008"));
        assert!(is_order_id("9ad06b17-755b-4e21-9774-aff3e2726ac9"));
        assert!(!is_order_id("507f1f77bcf86cd799439011"));
        assert!(!is_order_id("ks_1"));
        assert!(!is_order_id("9ad06b17-755b-4e21-9774-aff3e2726ac"));
    }

    fn charge_request() -> CheckoutRequest {
        CheckoutRequest::new(Money::egp(10_000))
            .reference("pay_tok")
            .customer(
                crate::checkout::Customer::new("Ada", "L", "a@example.com", "01000000000")
                    .id("cust-42"),
            )
    }

    #[test]
    fn token_charges_settle_from_what_kashier_charged() {
        let config = DriverConfig::new("kashier")
            .credential("api_key", "k")
            .credential("secret_key", "s");
        let http = Http::new(&config);
        let request = charge_request();
        let body = crate::testing::fixture("kashier/pay_with_token.json").unwrap();
        let checkout = token_charge_checkout(&config, &request, &http, &json!({}), &body).unwrap();
        assert_eq!(checkout.status, PaymentStatus::Paid);
        assert_eq!(checkout.amount, Money::egp(10_000));
        assert_eq!(
            checkout.provider_reference.as_deref(),
            Some("00000000-0000-4000-8000-000000000008")
        );

        let mut less = body.clone();
        less["response"]["amount"] = json!(50);
        let checkout = token_charge_checkout(&config, &request, &http, &json!({}), &less).unwrap();
        assert_eq!(
            checkout.amount,
            Money::egp(5_000),
            "the charged amount, not the asked one"
        );

        let mut three_ds = body.clone();
        three_ds["response"]["status"] = json!("AUTHENTICATION_INITIATED");
        three_ds["response"]["authentication"] =
            json!({"redirectUrl": "https://checkout.kashier.io/3dsRedirect/x"});
        let checkout =
            token_charge_checkout(&config, &request, &http, &json!({}), &three_ds).unwrap();
        assert_eq!(checkout.status, PaymentStatus::RequiresAction);
        assert_eq!(
            checkout.link(),
            Some("https://checkout.kashier.io/3dsRedirect/x")
        );

        let mut declined = body.clone();
        declined["response"]["status"] = json!("FAILURE");
        let error =
            token_charge_checkout(&config, &request, &http, &json!({}), &declined).unwrap_err();
        assert!(!error.is_ambiguous(), "a decline took nothing");

        let mut unknown = body;
        unknown["response"]["status"] = json!("SOMETHING_NEW");
        let checkout =
            token_charge_checkout(&config, &request, &http, &json!({}), &unknown).unwrap();
        assert_eq!(checkout.status, PaymentStatus::Pending);
    }

    #[test]
    fn a_saved_card_must_be_in_the_customers_list() {
        let list = crate::testing::fixture("kashier/cards_customer.json").unwrap();
        let record = &crate::testing::fixture("kashier/transactions.json").unwrap()["body"][0];
        let card = saved_card_of(
            &list,
            "00000000-0000-4000-8000-000000000001",
            "01000000000",
            record,
        )
        .unwrap();
        assert_eq!(card.last_four.as_deref(), Some("2346"));
        assert_eq!(card.brand.as_deref(), Some("Mastercard"));
        assert_eq!((card.expiry_month, card.expiry_year), (Some(6), Some(2025)));
        // A one-time token (not in the list) and another customer's card are not saved cards.
        assert!(
            saved_card_of(
                &list,
                "00000000-0000-4000-8000-00000000ffff",
                "01000000000",
                record
            )
            .is_none()
        );
        assert!(
            saved_card_of(
                &list,
                "00000000-0000-4000-8000-000000000001",
                "someone-else",
                record
            )
            .is_none()
        );
    }

    #[test]
    fn transaction_records_answer_inquiries() {
        let record = &crate::testing::fixture("kashier/transactions.json").unwrap()["body"][0];
        let inquiry =
            transaction_inquiry(record, &PaymentRef::new("0000000000", Money::egp(10_500)));
        assert_eq!(inquiry.status, PaymentStatus::Paid);
        assert_eq!(inquiry.amount, Some(Money::egp(10_500)));
        assert_eq!(
            inquiry.transaction_id.as_deref(),
            Some("00000000-0000-4000-8000-000000000002:TX-XXXXXXXXXX")
        );
        assert!(
            !inquiry
                .raw
                .to_string()
                .contains("00000000-0000-4000-8000-000000000001"),
            "the card token is redacted from the stored inquiry"
        );
        let mut failed = record.clone();
        failed["lastStatus"] = json!("FAILED");
        failed["status"] = json!("Rejected");
        assert_eq!(
            transaction_inquiry(&failed, &PaymentRef::new("0000000000", Money::egp(10_500))).status,
            PaymentStatus::Failed
        );
    }
}
