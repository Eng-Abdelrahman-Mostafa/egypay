//! MyFatoorah: the hosted payment page (`POST /v3/payments`), invoice inquiry
//! (`GET /v3/invoices/…`), refunds (`POST /v3/refunds`), the methods and service charges
//! `InitiatePayment` lists for an amount (fed into the payment picker), and version 2 webhooks
//! signed with `MyFatoorah-Signature`.
//!
//! Credentials: `api_key` (the `Authorization: Bearer` token) and `webhook_secret` (the secret
//! the webhook v2 signature is keyed with, from the portal's webhook settings). Options:
//! `country` (the live host: `EGY` (default) `api-eg.myfatoorah.com`; `KWT`, `BHR`, `OMN`, `JOR`
//! `api.myfatoorah.com`; `SAU` `api-sa…`; `ARE` `api-ae…`; `QAT` `api-qa…`; every country tests
//! on `apitest.myfatoorah.com`) and `base_url`.
//!
//! The webhook signature covers the invoice id, the invoice and transaction statuses and the
//! payment id, but **not** the amount, so [`Capabilities::signature_covers_outcome`] is `false`:
//! a verified webhook only says which invoice to ask about, and the payment settles from the
//! invoice inquiry. The browser return carries an unsigned `paymentId`; the return URL also
//! carries your reference, which only triggers that inquiry.
//!
//! When the merchant's portal charges the service charge to the customer, MyFatoorah adds it on
//! its page; whether the paid invoice then reports the amount with it is not documented, so set
//! `amount_policy=at_least` for that setup (an `exact` policy refuses a larger amount).
//! A refund is a request MyFatoorah's finance team reviews: it starts `pending`.

use async_trait::async_trait;
use serde_json::{Value, json};

use crate::checkout::{Checkout, CheckoutAction, CheckoutRequest};
use crate::config::DriverConfig;
use crate::error::{Error, Operation, Result};
use crate::gateway::{
    Capabilities, ConfigKeys, Gateway, IncomingRequest, Inquiry, OperationResult, OperationStatus,
    PaymentRef, ProviderMethod, RefundRequest, WebhookEvent, WebhookKind,
};
use crate::http::{Http, HttpResponse, first_text, text};
use crate::method::PaymentMethod;
use crate::money::{Currency, Money};
use crate::signature::{exact_eq, hmac_sha256_base64};
use crate::status::PaymentStatus;

/// The webhook signature header.
pub const SIGNATURE_HEADER: &str = "myfatoorah-signature";

/// The webhook version header (only `v2` is accepted).
pub const VERSION_HEADER: &str = "myfatoorah-webhook-version";

/// The test host every country shares.
pub const TEST_HOST: &str = "https://apitest.myfatoorah.com";

/// The live API host for a country (ISO 3166 alpha-3), as MyFatoorah's library configures it.
///
/// # Errors
///
/// [`Error::Config`] for a country MyFatoorah doesn't serve.
pub fn live_host(country: &str) -> Result<&'static str> {
    match country.to_ascii_uppercase().as_str() {
        "EGY" => Ok("https://api-eg.myfatoorah.com"),
        "KWT" | "BHR" | "OMN" | "JOR" => Ok("https://api.myfatoorah.com"),
        "SAU" => Ok("https://api-sa.myfatoorah.com"),
        "ARE" => Ok("https://api-ae.myfatoorah.com"),
        "QAT" => Ok("https://api-qa.myfatoorah.com"),
        other => Err(Error::Config(format!(
            "MyFatoorah has no API host for country `{other}` (EGY, KWT, BHR, OMN, JOR, SAU, ARE, QAT)"
        ))),
    }
}

fn base(config: &DriverConfig) -> Result<String> {
    if let Some(url) = config.get("base_url") {
        return Ok(url.trim_end_matches('/').to_owned());
    }
    if !config.mode.is_live() {
        return Ok(TEST_HOST.to_owned());
    }
    Ok(live_host(config.get("country").unwrap_or("EGY"))?.to_owned())
}

/// A JSON value as PHP's `sprintf('%s', …)` writes it into the signed string (the way
/// MyFatoorah's library builds it): `null` and `false` are empty, `true` is `1`, whole floats
/// have no fraction.
fn php_text(value: &Value) -> String {
    match value {
        Value::Null | Value::Bool(false) => String::new(),
        Value::Bool(true) => "1".into(),
        Value::String(text) => text.clone(),
        Value::Number(number) => {
            if let Some(float) = number.as_f64()
                && number.as_i64().is_none()
                && number.as_u64().is_none()
                && float.fract() == 0.0
                && float.abs() < 1e15
            {
                #[allow(clippy::cast_possible_truncation)]
                return (float as i64).to_string();
            }
            number.to_string()
        }
        other => other.to_string(),
    }
}

/// The signed fields of a version 2 webhook, in MyFatoorah's order, per event code.
fn signed_fields(code: i64) -> Option<&'static [&'static str]> {
    Some(match code {
        1 => &[
            "Invoice.Id",
            "Invoice.Status",
            "Transaction.Status",
            "Transaction.PaymentId",
            "Invoice.ExternalIdentifier",
        ],
        2 => &[
            "Refund.Id",
            "Refund.Status",
            "Amount.ValueInBaseCurrency",
            "ReferencedInvoice.Id",
        ],
        3 => &[
            "Deposit.Reference",
            "Deposit.ValueInBaseCurrency",
            "Deposit.NumberOfTransactions",
        ],
        4 => &["Supplier.Code", "KycDecision.Status"],
        5 => &[
            "Recurring.Id",
            "Recurring.Status",
            "Recurring.InitialInvoiceId",
        ],
        _ => return None,
    })
}

fn field<'a>(data: &'a Value, path: &str) -> Option<&'a Value> {
    path.split('.').try_fold(data, |value, key| value.get(key))
}

/// The string a version 2 webhook is signed over: the event's fields in MyFatoorah's order,
/// `Name=value` joined with `,` (a missing or `null` value is empty). `None` for an event code
/// MyFatoorah doesn't document.
#[must_use]
pub fn webhook_signature_string(code: i64, data: &Value) -> Option<String> {
    let fields = signed_fields(code)?;
    Some(
        fields
            .iter()
            .map(|name| {
                format!(
                    "{name}={}",
                    field(data, name).map(php_text).unwrap_or_default()
                )
            })
            .collect::<Vec<_>>()
            .join(","),
    )
}

/// The `MyFatoorah-Signature` of a version 2 webhook: `base64(HMAC_SHA256(secret, string))`.
#[must_use]
pub fn webhook_signature(secret: &str, code: i64, data: &Value) -> Option<String> {
    webhook_signature_string(code, data)
        .map(|string| hmac_sha256_base64(secret.as_bytes(), string.as_bytes()))
}

fn error_fields(body: &Value) -> (Option<String>, Option<String>) {
    let validation = body
        .get("ValidationErrors")
        .or_else(|| body.get("FieldsErrors"))
        .and_then(Value::as_array)
        .map(|errors| {
            errors
                .iter()
                .map(|error| {
                    format!(
                        "{}: {}",
                        text(error, "/Name").unwrap_or_default(),
                        text(error, "/Error").unwrap_or_default()
                    )
                })
                .collect::<Vec<_>>()
                .join("; ")
        })
        .filter(|message| !message.is_empty());
    let message = validation.or_else(|| first_text(body, &["/Data/ErrorMessage", "/Message"]));
    (
        first_text(body, &["/Data/ErrorCode", "/ErrorCode"]),
        message,
    )
}

/// The response if it is 2xx and `IsSuccess` isn't `false` (MyFatoorah's own success test).
fn ensure_ok(http: &Http<'_>, response: HttpResponse) -> Result<HttpResponse> {
    let response = http.ensure(response, error_fields)?;
    let refused = match response.body.get("IsSuccess") {
        Some(Value::Bool(ok)) => !ok,
        Some(Value::String(ok)) => !ok.eq_ignore_ascii_case("true"),
        _ => false,
    };
    if refused {
        return Err(http.provider_error(&response, error_fields));
    }
    Ok(response)
}

fn bearer(config: &DriverConfig) -> Result<Vec<(&'static str, String)>> {
    Ok(vec![(
        "Authorization",
        format!("Bearer {}", config.secret("api_key")?.expose()),
    )])
}

fn number(money: &Money) -> Result<Value> {
    serde_json::from_str(&money.to_decimal_string())
        .map_err(|error| Error::InvalidRequest(error.to_string()))
}

/// The `PaymentMethod` value `POST /v3/payments` takes for a method; `None` shows every method
/// the account has enabled.
fn v3_method(method: &PaymentMethod) -> Option<String> {
    match method {
        PaymentMethod::Card => Some("CARD".into()),
        PaymentMethod::ApplePay => Some("APPLE_PAY".into()),
        PaymentMethod::Other { value } => Some(value.to_ascii_uppercase()),
        _ => None,
    }
}

/// The method an `InitiatePayment` code selects, when `POST /v3/payments` can target it.
fn method_of_code(code: &str) -> Option<PaymentMethod> {
    match code.to_ascii_lowercase().as_str() {
        "vm" => Some(PaymentMethod::Card),
        "ap" => Some(PaymentMethod::ApplePay),
        "gp" => Some(PaymentMethod::other("GOOGLE_PAY")),
        "kn" => Some(PaymentMethod::other("KNET")),
        _ => None,
    }
}

fn method_of_name(name: &str) -> PaymentMethod {
    let upper = name.to_ascii_uppercase().replace([' ', '_'], "");
    if upper.contains("VISA") || upper.contains("MASTER") || upper == "CARD" {
        PaymentMethod::Card
    } else if upper.contains("APPLEPAY") {
        PaymentMethod::ApplePay
    } else {
        PaymentMethod::other(name.to_ascii_lowercase())
    }
}

fn with_reference(url: &str, reference: &str) -> String {
    let separator = if url.contains('?') { '&' } else { '?' };
    format!("{url}{separator}reference={reference}")
}

/// The inquiry an invoice (`GET /v3/invoices/…`) answers, after checking it is this payment's.
///
/// # Errors
///
/// [`Error::Decode`] when the invoice is another payment's or has no status.
pub fn invoice_inquiry(driver: &str, body: &Value, payment: &PaymentRef) -> Result<Inquiry> {
    let data = body.get("Data").unwrap_or(&Value::Null);
    let invoice = data.get("Invoice").unwrap_or(&Value::Null);
    let id = text(invoice, "/Id").ok_or_else(|| Error::decode(driver, "the invoice has no Id"))?;
    // The answer must be about this payment: the stored invoice id, and the reference sent as
    // the external identifier.
    if payment
        .provider_reference
        .as_deref()
        .is_some_and(|stored| stored != id)
    {
        return Err(Error::decode(
            driver,
            format!(
                "asked for invoice {:?}, MyFatoorah answered {id}",
                payment.provider_reference
            ),
        ));
    }
    if let Some(external) = text(invoice, "/ExternalIdentifier")
        && external != payment.reference
    {
        return Err(Error::decode(
            driver,
            format!(
                "the invoice belongs to `{external}`, not `{}`",
                payment.reference
            ),
        ));
    }
    let raw_status = text(invoice, "/Status")
        .ok_or_else(|| Error::decode(driver, "the invoice has no Status"))?
        .to_ascii_uppercase();
    let transactions = data
        .get("Transactions")
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();
    let with_status = |wanted: &str| {
        transactions.iter().find(|transaction| {
            text(transaction, "/Status").is_some_and(|status| status.eq_ignore_ascii_case(wanted))
        })
    };
    let success = with_status("SUCCESS");
    let authorized = with_status("AUTHORIZE");
    let last = transactions.last();
    // Paid only with a successful transaction, as MyFatoorah's own library decides.
    let (status, transaction) = if raw_status == "PAID" && success.is_some() {
        (PaymentStatus::Paid, success)
    } else if let Some(authorized) = authorized.filter(|_| raw_status != "CANCELED") {
        (PaymentStatus::Authorized, Some(authorized))
    } else if matches!(raw_status.as_str(), "CANCELED" | "CANCELLED" | "EXPIRED") {
        (PaymentStatus::Expired, last)
    } else if last
        .and_then(|transaction| text(transaction, "/Status"))
        .is_some_and(|status| status.eq_ignore_ascii_case("FAILED"))
    {
        (PaymentStatus::Failed, last)
    } else {
        (PaymentStatus::Pending, last)
    };
    let mut inquiry = Inquiry::new(status, raw_status);
    inquiry.reference = Some(payment.reference.clone());
    inquiry.provider_reference = Some(id);
    inquiry.transaction_id = transaction.and_then(|transaction| text(transaction, "/PaymentId"));
    inquiry.method = transaction
        .and_then(|transaction| text(transaction, "/PaymentMethod"))
        .map(|name| method_of_name(&name));
    let amount = data.get("Amount").unwrap_or(&Value::Null);
    let money = |value: &str, currency: &str| {
        let currency = Currency::new(&text(amount, currency)?).ok()?;
        Money::from_json_major(amount.get(value)?, currency).ok()
    };
    // The order was created in the payment's currency (`DisplayCurrency`); the base currency
    // only answers when it is the same one.
    inquiry.amount = money("ValueInDisplayCurrency", "/DisplayCurrency")
        .filter(|money| money.currency == payment.amount.currency)
        .or_else(|| money("ValueInBaseCurrency", "/BaseCurrency"));
    inquiry.raw = crate::secret::redacted(body, &[]);
    Ok(inquiry)
}

/// The refunded total a `GetRefundStatus` answer reports: refunds in the `Refunded` state, in
/// the account's base currency.
#[must_use]
pub fn refunded_total(body: &Value) -> Option<Money> {
    let results = body
        .pointer("/Data/RefundStatusResult")
        .and_then(Value::as_array)?;
    let mut total: Option<Money> = None;
    for refund in results {
        if !text(refund, "/RefundStatus").is_some_and(|s| s.eq_ignore_ascii_case("Refunded")) {
            continue;
        }
        let currency = Currency::new(&text(refund, "/BaseCurrency")?).ok()?;
        let value = refund
            .get("RefundAmount")
            .or_else(|| refund.get("Amount"))?;
        let money = Money::from_json_major(value, currency).ok()?;
        total = Some(match total {
            None => money,
            Some(sum) if sum.currency == money.currency => {
                Money::new(sum.minor.saturating_add(money.minor), sum.currency)
            }
            Some(_) => return None,
        });
    }
    total
}

/// The methods an `InitiatePayment` answer lists, with their service charges.
#[must_use]
pub fn listed_methods(body: &Value, amount: &Money) -> Vec<ProviderMethod> {
    let methods = body
        .pointer("/Data/PaymentMethods")
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();
    let mut listed: Vec<ProviderMethod> = Vec::new();
    for entry in methods {
        let Some(code) = text(&entry, "/PaymentMethodCode") else {
            continue;
        };
        let Some(method) = method_of_code(&code) else {
            continue;
        };
        if listed.iter().any(|known| known.method == method) {
            continue;
        }
        let currency = text(&entry, "/CurrencyIso")
            .and_then(|code| Currency::new(&code).ok())
            .unwrap_or_else(|| amount.currency.clone());
        let charge = entry
            .get("ServiceCharge")
            .and_then(|value| Money::from_json_major(value, currency.clone()).ok())
            .unwrap_or_else(|| Money::new(0, currency.clone()));
        let total = entry
            .get("TotalAmount")
            .and_then(|value| Money::from_json_major(value, currency.clone()).ok())
            .unwrap_or_else(|| {
                Money::new(amount.minor.saturating_add(charge.minor), currency.clone())
            });
        let mut provider = ProviderMethod::new(
            method,
            code,
            first_text(&entry, &["/PaymentMethodEn", "/PaymentMethodAr"]).unwrap_or_default(),
            charge,
            total,
        );
        provider.image_url = text(&entry, "/ImageUrl");
        listed.push(provider);
    }
    listed
}

/// MyFatoorah.
#[derive(Debug, Clone, Copy, Default)]
pub struct MyFatoorah;

#[async_trait]
impl Gateway for MyFatoorah {
    fn name(&self) -> &'static str {
        "myfatoorah"
    }

    fn config_keys(&self) -> ConfigKeys {
        ConfigKeys::new(
            &["api_key", "webhook_secret"],
            &["country", "base_url"],
            &["api_key", "webhook_secret"],
        )
    }

    fn capabilities(&self) -> Capabilities {
        Capabilities {
            operations: vec![
                Operation::Checkout,
                Operation::Inquire,
                Operation::Refund,
                Operation::Webhook,
            ],
            methods: vec!["card", "apple_pay"],
            signature_covers_outcome: false,
            signed_timestamp: false,
            partial_refunds: true,
            currencies: crate::gateway::CurrencyFacts::default(),
        }
    }

    async fn checkout(&self, config: &DriverConfig, request: &CheckoutRequest) -> Result<Checkout> {
        let headers = bearer(config)?;
        let currency = request.amount.currency.code();
        let customer = &request.customer;
        let name = format!("{} {}", customer.first_name, customer.last_name)
            .trim()
            .to_owned();
        let mut customer_json = json!({"Reference": request.reference});
        if !name.is_empty() {
            customer_json["Name"] = Value::String(name);
        }
        if !customer.email.is_empty() {
            customer_json["Email"] = Value::String(customer.email.clone());
        }
        let mut urls = json!({});
        if let Some(url) = &request.return_url {
            urls["Redirection"] = Value::String(with_reference(url, &request.reference));
        }
        if let Some(url) = &request.webhook_url {
            urls["Webhook"] = Value::String(url.clone());
        }
        let mut body = json!({
            "Order": {
                "Amount": number(&request.amount)?,
                "Currency": currency,
                "ExternalIdentifier": request.reference,
            },
            "Customer": customer_json,
            "IntegrationUrls": urls,
            "Language": request.language.code().to_ascii_uppercase(),
        });
        if let Some(method) = request.primary_method().and_then(v3_method) {
            body["PaymentMethod"] = Value::String(method);
        }
        let http = Http::new(config);
        let response = http
            .post_json(&format!("{}/v3/payments", base(config)?), &headers, &body)
            .await?;
        let response = ensure_ok(&http, response)?;
        let data = response.body.get("Data").cloned().unwrap_or(Value::Null);
        let invoice = text(&data, "/InvoiceId")
            .ok_or_else(|| Error::decode(&config.name, "the payment has no InvoiceId"))?;
        let url = text(&data, "/PaymentURL")
            .ok_or_else(|| Error::decode(&config.name, "the payment has no PaymentURL"))?;
        Ok(Checkout {
            provider: config.name.clone(),
            reference: request.reference.clone(),
            provider_reference: Some(invoice),
            // Even a payment MyFatoorah reports complete settles only from the inquiry.
            status: PaymentStatus::Pending,
            action: CheckoutAction::Redirect { url },
            amount: request.amount.clone(),
            raw_request: http.redact(&body),
            raw_response: http.redact(&response.body),
        })
    }

    async fn inquire(&self, config: &DriverConfig, payment: &PaymentRef) -> Result<Inquiry> {
        let base = base(config)?;
        let url = match payment.provider_reference.as_deref() {
            Some(invoice) => format!("{base}/v3/invoices/{}", crate::signature::rfc3986(invoice)),
            // The create call's answer was lost: find the invoice by the reference sent as its
            // external identifier.
            None => format!(
                "{base}/v3/invoices/externalIdentifier/{}",
                crate::signature::rfc3986(&payment.reference)
            ),
        };
        let http = Http::new(config);
        let response = http.get(&url, &bearer(config)?, &[]).await?;
        let response = ensure_ok(&http, response)?;
        let mut inquiry = invoice_inquiry(&config.name, &response.body, payment)?;
        if matches!(
            inquiry.status,
            PaymentStatus::Paid | PaymentStatus::Authorized
        ) && let Some(invoice) = inquiry.provider_reference.clone()
        {
            // Refunds made since (by egypay or in the portal), as MyFatoorah reports them.
            match Self::refund_status(config, &invoice).await {
                Ok(refunded) => inquiry.refunded = refunded,
                Err(error) => {
                    tracing::warn!(reference = %payment.reference, error = %error, "egypay myfatoorah refund status failed");
                }
            }
        }
        Ok(inquiry)
    }

    async fn refund(
        &self,
        config: &DriverConfig,
        payment: &PaymentRef,
        request: &RefundRequest,
    ) -> Result<OperationResult> {
        let payment_id = payment.require_transaction_id(&config.name)?;
        let mut body = json!({
            "PaymentId": payment_id,
            "Amount": number(&request.amount)?,
            "ExternalIdentifier": request.refund_reference,
        });
        if let Some(reason) = &request.reason {
            body["Comment"] = Value::String(reason.clone());
        }
        let http = Http::new(config);
        let response = http
            .post_json(
                &format!("{}/v3/refunds", base(config)?),
                &bearer(config)?,
                &body,
            )
            .await?;
        let response = ensure_ok(&http, response)?;
        let refund = response
            .body
            .pointer("/Data/Refund")
            .cloned()
            .unwrap_or(Value::Null);
        // A refund is a request MyFatoorah reviews: it starts pending.
        let status = match text(&refund, "/Status")
            .unwrap_or_default()
            .to_ascii_uppercase()
            .as_str()
        {
            "REFUNDED" => OperationStatus::Succeeded,
            "CANCELED" | "CANCELLED" | "REJECTED" => OperationStatus::Failed,
            _ => OperationStatus::Pending,
        };
        Ok(OperationResult {
            status,
            provider_id: text(&refund, "/Id"),
            amount: request.amount.clone(),
            raw: http.redact(&response.body),
        })
    }

    async fn provider_methods(
        &self,
        config: &DriverConfig,
        amount: &Money,
    ) -> Result<Vec<ProviderMethod>> {
        let http = Http::new(config);
        let body = json!({
            "InvoiceAmount": number(amount)?,
            "CurrencyIso": amount.currency.code(),
        });
        let response = http
            .post_json_read_only(
                &format!("{}/v2/InitiatePayment", base(config)?),
                &bearer(config)?,
                &body,
            )
            .await?;
        let response = ensure_ok(&http, response)?;
        Ok(listed_methods(&response.body, amount))
    }

    fn parse_webhook(
        &self,
        config: &DriverConfig,
        request: &IncomingRequest,
    ) -> Result<WebhookEvent> {
        let received = request
            .header_value(SIGNATURE_HEADER)
            .ok_or_else(|| Error::missing_signature(&config.name))?
            .to_owned();
        let secret = config.secret("webhook_secret")?;
        if !request
            .header_value(VERSION_HEADER)
            .is_some_and(|version| version.trim().eq_ignore_ascii_case("v2"))
        {
            // Version 1 signs a different string; this driver verifies version 2 only.
            return Err(Error::missing_signature(&config.name));
        }
        let payload = request.json(&config.name)?;
        let code = payload
            .pointer("/Event/Code")
            .and_then(|code| code.as_i64().or_else(|| code.as_str()?.parse().ok()))
            .ok_or_else(|| Error::missing_signature(&config.name))?;
        let data = payload
            .get("Data")
            .filter(|data| data.is_object())
            .ok_or_else(|| Error::missing_signature(&config.name))?;
        let expected = webhook_signature(secret.expose(), code, data)
            .ok_or_else(|| Error::missing_signature(&config.name))?;
        if !exact_eq(&expected, &received) {
            return Err(Error::invalid_signature(&config.name));
        }
        let signed = |path: &str| field(data, path).map(php_text).filter(|v| !v.is_empty());
        let event = match code {
            1 => {
                let raw_status = signed("Transaction.Status")
                    .unwrap_or_default()
                    .to_ascii_uppercase();
                let status = match raw_status.as_str() {
                    "SUCCESS" => PaymentStatus::Paid,
                    "AUTHORIZE" => PaymentStatus::Authorized,
                    "FAILED" => PaymentStatus::Failed,
                    "CANCELED" | "CANCELLED" => PaymentStatus::Expired,
                    _ => PaymentStatus::Pending,
                };
                let invoice = signed("Invoice.Id");
                let payment_id = signed("Transaction.PaymentId");
                let mut event = WebhookEvent::new(
                    &config.name,
                    status,
                    raw_status.clone(),
                    format!(
                        "{}:{}:{raw_status}",
                        invoice.clone().unwrap_or_default(),
                        payment_id.clone().unwrap_or_default()
                    ),
                );
                // Only the signed invoice id locates the payment; the status is a hint the
                // invoice inquiry confirms.
                event.provider_reference = invoice;
                event.transaction_id = payment_id;
                event
            }
            2 => {
                let raw_status = signed("Refund.Status")
                    .unwrap_or_default()
                    .to_ascii_uppercase();
                let status = if raw_status == "REFUNDED" {
                    PaymentStatus::Refunded
                } else {
                    PaymentStatus::Paid
                };
                let mut event = WebhookEvent::new(
                    &config.name,
                    status,
                    format!("refund:{raw_status}"),
                    format!(
                        "refund:{}:{raw_status}",
                        signed("Refund.Id").unwrap_or_default()
                    ),
                );
                event.kind = WebhookKind::Refund;
                event.provider_reference = signed("ReferencedInvoice.Id");
                event
            }
            // Deposits, supplier KYC and recurring events are verified, then ignored: they
            // locate no payment.
            other => WebhookEvent::new(
                &config.name,
                PaymentStatus::Pending,
                format!("event:{other}"),
                format!("event:{other}:{expected}"),
            ),
        };
        let mut event = event;
        event.raw = crate::secret::redacted(&payload, &config.secret_values());
        Ok(event)
    }
}

impl MyFatoorah {
    async fn refund_status(config: &DriverConfig, invoice: &str) -> Result<Option<Money>> {
        let http = Http::new(config);
        let response = http
            .post_json_read_only(
                &format!("{}/v2/GetRefundStatus", base(config)?),
                &bearer(config)?,
                &json!({"Key": invoice, "KeyType": "InvoiceId"}),
            )
            .await?;
        // An invoice with no refunds may answer with a refusal: that is no refund.
        let Ok(response) = ensure_ok(&http, response) else {
            return Ok(None);
        };
        Ok(refunded_total(&response.body))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const SECRET: &str = "mf-webhook-secret";

    fn paid() -> Value {
        crate::testing::fixture("myfatoorah/webhook_paid.json").unwrap()
    }

    /// Signatures MyFatoorah's official PHP library (`myfatoorah/library` 2.2.11) produces for
    /// these bodies and secret `mf-webhook-secret`: its own `getV2DataModel` picks and orders the
    /// fields, and its own `checkSignatureValidationV2` accepts the signature.
    #[test]
    fn official_library_vectors() {
        let cases = [
            (paid(), "sWmCXrPmuecFl/yk4uofP6DcI80RJxL9DdG3+Q54hKY="),
            (
                {
                    // A numeric invoice id and a null external identifier (signed empty).
                    let mut body = paid();
                    body["Data"]["Invoice"]["Id"] = json!(6_409_988);
                    body["Data"]["Invoice"]["ExternalIdentifier"] = Value::Null;
                    body["Data"]["Transaction"]["PaymentId"] = json!("07076409988323998875");
                    body
                },
                "NwRpCRsTdF8N9VQgPfxk2yuizE9Dl/5TNjQnDMpb69I=",
            ),
            (
                crate::testing::fixture("myfatoorah/webhook_refund.json").unwrap(),
                "P4rNO47wfbIzKDfKUyJGsFs3XUod6eq/rF36TglD7N0=",
            ),
            (
                {
                    let mut body =
                        crate::testing::fixture("myfatoorah/webhook_refund.json").unwrap();
                    body["Data"]["Amount"]["ValueInBaseCurrency"] = json!(30.5);
                    body
                },
                "lrWUbthJby280FLxAwvIDxXC0bDL7ZdOb2P18UXbRXc=",
            ),
            (
                // A whole float is written without its fraction, as PHP writes it.
                json!({"Event": {"Code": 2}, "Data": {"Refund": {"Id": 1, "Status": "REFUNDED"}, "Amount": {"ValueInBaseCurrency": 30.0}, "ReferencedInvoice": {"Id": 5}}}),
                "SX0W8DB/9sNOOtFPHoGNTjvYJ2zVTV+ksiGLSzLzCkY=",
            ),
        ];
        for (body, expected) in cases {
            let code = body["Event"]["Code"].as_i64().unwrap();
            assert_eq!(
                webhook_signature(SECRET, code, &body["Data"]).unwrap(),
                expected
            );
        }
    }

    #[test]
    fn the_signed_string_follows_the_documentation() {
        // The payment-status string from MyFatoorah's webhook signature documentation.
        let data = json!({
            "Invoice": {"Id": 6_409_988, "Status": "PAID", "ExternalIdentifier": "asdqwd-f13sdf-fasjkz"},
            "Transaction": {"Status": "SUCCESS", "PaymentId": "07076409988323998875"},
        });
        assert_eq!(
            webhook_signature_string(1, &data).unwrap(),
            "Invoice.Id=6409988,Invoice.Status=PAID,Transaction.Status=SUCCESS,Transaction.PaymentId=07076409988323998875,Invoice.ExternalIdentifier=asdqwd-f13sdf-fasjkz"
        );
        let refund = json!({
            "Refund": {"Id": "111147", "Status": "REFUNDED"},
            "Amount": {"ValueInBaseCurrency": "30"},
            "ReferencedInvoice": {"Id": "5620277"},
        });
        assert_eq!(
            webhook_signature_string(2, &refund).unwrap(),
            "Refund.Id=111147,Refund.Status=REFUNDED,Amount.ValueInBaseCurrency=30,ReferencedInvoice.Id=5620277"
        );
        assert!(webhook_signature_string(9, &refund).is_none());
    }

    fn config() -> DriverConfig {
        DriverConfig::new("myfatoorah")
            .credential("api_key", "key")
            .credential("webhook_secret", SECRET)
    }

    fn signed(body: &Value, signature: &str) -> IncomingRequest {
        IncomingRequest::post(body.to_string().into_bytes())
            .header(SIGNATURE_HEADER, signature)
            .header(VERSION_HEADER, "v2")
    }

    #[test]
    fn webhooks_verify_locate_by_the_signed_invoice_and_fail_closed() {
        let body = paid();
        let signature = webhook_signature(SECRET, 1, &body["Data"]).unwrap();
        let event = MyFatoorah
            .parse_webhook(&config(), &signed(&body, &signature))
            .unwrap();
        assert_eq!(event.status, PaymentStatus::Paid);
        assert_eq!(event.provider_reference.as_deref(), Some("7323798"));
        assert_eq!(
            event.transaction_id.as_deref(),
            Some("07077323798392274173")
        );
        assert_eq!(event.reference, None);
        assert_eq!(event.amount, None, "the amount isn't signed");
        assert!(!MyFatoorah.capabilities().signature_covers_outcome);
        assert!(
            !event.raw.to_string().contains("TKN-2556b5b7"),
            "the card token is redacted"
        );

        // The amount is outside the signature: changing it keeps the signature valid, which is
        // why the payment settles only from the inquiry.
        let mut amount = body.clone();
        amount["Data"]["Amount"]["ValueInDisplayCurrency"] = json!("1");
        assert!(
            MyFatoorah
                .parse_webhook(&config(), &signed(&amount, &signature))
                .is_ok()
        );
        for (path, value) in [
            ("/Data/Invoice/Id", json!("7323799")),
            ("/Data/Transaction/Status", json!("FAILED")),
            ("/Data/Invoice/ExternalIdentifier", json!("pay_other")),
        ] {
            let mut forged = body.clone();
            *forged.pointer_mut(path).unwrap() = value;
            assert!(
                matches!(
                    MyFatoorah.parse_webhook(&config(), &signed(&forged, &signature)),
                    Err(Error::InvalidSignature { .. })
                ),
                "{path}"
            );
        }
        let unsigned = IncomingRequest::post(body.to_string().into_bytes());
        assert!(matches!(
            MyFatoorah.parse_webhook(&config(), &unsigned),
            Err(Error::MissingSignature { .. })
        ));
        let v1 = IncomingRequest::post(body.to_string().into_bytes())
            .header(SIGNATURE_HEADER, signature.clone())
            .header(VERSION_HEADER, "v1");
        assert!(matches!(
            MyFatoorah.parse_webhook(&config(), &v1),
            Err(Error::MissingSignature { .. })
        ));
        let no_secret = DriverConfig::new("myfatoorah").credential("api_key", "key");
        assert!(matches!(
            MyFatoorah.parse_webhook(&no_secret, &signed(&body, &signature)),
            Err(Error::NotConfigured { .. })
        ));
        // Another provider's body on the single callback URL is a signature failure.
        let other = IncomingRequest::post(br#"{"obj": {"id": 1}}"#.to_vec());
        assert!(matches!(
            MyFatoorah.parse_webhook(&config(), &other),
            Err(Error::MissingSignature { .. })
        ));
    }

    #[test]
    fn refund_and_other_events() {
        let body = crate::testing::fixture("myfatoorah/webhook_refund.json").unwrap();
        let signature = webhook_signature(SECRET, 2, &body["Data"]).unwrap();
        let event = MyFatoorah
            .parse_webhook(&config(), &signed(&body, &signature))
            .unwrap();
        assert_eq!(event.kind, WebhookKind::Refund);
        assert_eq!(event.status, PaymentStatus::Refunded);
        assert_eq!(event.provider_reference.as_deref(), Some("7323798"));

        let deposit = json!({"Event": {"Code": 3, "Name": "BALANCE_TRANSFERRED"}, "Data": {"Deposit": {"Reference": "D1", "ValueInBaseCurrency": "10", "NumberOfTransactions": 2}}});
        let signature = webhook_signature(SECRET, 3, &deposit["Data"]).unwrap();
        let event = MyFatoorah
            .parse_webhook(&config(), &signed(&deposit, &signature))
            .unwrap();
        assert_eq!(event.provider_reference, None, "locates no payment");
        assert_eq!(event.transaction_id, None);
    }

    fn payment() -> PaymentRef {
        PaymentRef::new("pay_fixture", Money::egp(10_000)).provider_reference("7323798")
    }

    #[test]
    fn invoices_settle_only_their_own_payment() {
        let body = crate::testing::fixture("myfatoorah/invoice.json").unwrap();
        let inquiry = invoice_inquiry("myfatoorah", &body, &payment()).unwrap();
        assert_eq!(inquiry.status, PaymentStatus::Paid);
        assert_eq!(inquiry.amount, Some(Money::egp(10_000)));
        assert_eq!(
            inquiry.transaction_id.as_deref(),
            Some("07077323798392274173")
        );
        assert_eq!(inquiry.method, Some(PaymentMethod::Card));

        let other = PaymentRef::new("pay_other", Money::egp(10_000)).provider_reference("7323798");
        assert!(invoice_inquiry("myfatoorah", &body, &other).is_err());
        let wrong_invoice =
            PaymentRef::new("pay_fixture", Money::egp(10_000)).provider_reference("1");
        assert!(invoice_inquiry("myfatoorah", &body, &wrong_invoice).is_err());

        // Paid needs a successful transaction; a failed attempt on a pending invoice fails.
        let mut pending = body.clone();
        pending["Data"]["Invoice"]["Status"] = json!("PENDING");
        pending["Data"]["Transactions"][0]["Status"] = json!("FAILED");
        assert_eq!(
            invoice_inquiry("myfatoorah", &pending, &payment())
                .unwrap()
                .status,
            PaymentStatus::Failed
        );
        let mut no_success = body.clone();
        no_success["Data"]["Transactions"][0]["Status"] = json!("INPROGRESS");
        assert_eq!(
            invoice_inquiry("myfatoorah", &no_success, &payment())
                .unwrap()
                .status,
            PaymentStatus::Pending
        );
        let mut canceled = pending;
        canceled["Data"]["Invoice"]["Status"] = json!("CANCELED");
        assert_eq!(
            invoice_inquiry("myfatoorah", &canceled, &payment())
                .unwrap()
                .status,
            PaymentStatus::Expired
        );
        // Another currency answers in it, so the amount check refuses to settle.
        let mut usd = body;
        usd["Data"]["Amount"]["DisplayCurrency"] = json!("USD");
        usd["Data"]["Amount"]["BaseCurrency"] = json!("KWD");
        assert_eq!(
            invoice_inquiry("myfatoorah", &usd, &payment())
                .unwrap()
                .amount
                .map(|money| money.currency.code().to_owned()),
            Some("KWD".to_owned())
        );
    }

    #[test]
    fn refunded_totals_and_listed_methods() {
        let body = json!({"Data": {"RefundStatusResult": [
            {"RefundId": 1, "RefundStatus": "Refunded", "RefundAmount": 10, "BaseCurrency": "EGP"},
            {"RefundId": 2, "RefundStatus": "Pending", "RefundAmount": 5, "BaseCurrency": "EGP"},
            {"RefundId": 3, "RefundStatus": "Refunded", "RefundAmount": "2.5", "BaseCurrency": "EGP"}
        ]}});
        assert_eq!(refunded_total(&body), Some(Money::egp(1_250)));
        assert_eq!(
            refunded_total(&json!({"Data": {"RefundStatusResult": []}})),
            None
        );

        let listed = listed_methods(
            &crate::testing::fixture("myfatoorah/initiate_payment.json").unwrap(),
            &Money::egp(10_000),
        );
        assert_eq!(listed.len(), 2, "MADA can't be targeted by the payment API");
        assert_eq!(listed[0].method, PaymentMethod::ApplePay);
        assert_eq!(listed[0].total, Money::egp(10_000));
        assert_eq!(listed[1].method, PaymentMethod::Card);
        assert_eq!(listed[1].total, Money::egp(10_250));
        assert_eq!(listed[1].service_charge, Money::egp(250));
    }

    #[test]
    fn hosts_per_country() {
        let config = config();
        assert_eq!(base(&config).unwrap(), TEST_HOST);
        let live = config.clone().mode(crate::config::Mode::Live);
        assert_eq!(base(&live).unwrap(), "https://api-eg.myfatoorah.com");
        assert_eq!(
            base(&live.clone().option("country", "sau")).unwrap(),
            "https://api-sa.myfatoorah.com"
        );
        assert!(base(&live.option("country", "XYZ")).is_err());
        assert_eq!(
            with_reference("https://shop.test/r?a=1", "pay_1"),
            "https://shop.test/r?a=1&reference=pay_1"
        );
    }
}
