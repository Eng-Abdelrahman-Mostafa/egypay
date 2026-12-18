//! Stripe: hosted Checkout Sessions, PaymentIntent inquiry, refunds, manual capture and
//! cancellation, saved cards charged off-session, and `Stripe-Signature` webhooks (disputes
//! included).
//!
//! Credentials: `secret_key` (`sk_test_…`/`rk_test_…` in sandbox mode, `sk_live_…`/`rk_live_…`
//! in live mode: a key that contradicts the mode is refused) and `webhook_secret` (the
//! endpoint's `whsec_…`; several, comma-separated, while rolling it). Options: `base_url`,
//! `api_version` (the `Stripe-Version` header, default [`API_VERSION`]), `ui_mode`
//! (`hosted_page`, the default, or `embedded_page`), `capture` (`manual` holds the money for a
//! later capture), `adaptive_pricing` (`false` turns Stripe's own currency localisation off for
//! the session), `account_country` (`AE` allows the three-decimal currencies),
//! `webhook_tolerance` (seconds, default [`DEFAULT_TOLERANCE`], checked in both directions).
//!
//! **Availability:** Stripe onboards businesses only in its supported countries
//! (<https://stripe.com/global>); Egypt is not one. The driver works for whatever supported-country
//! entity the application owner has; EGP is a presentment currency Stripe accepts everywhere.
//!
//! Webhook endpoints must send **snapshot** events (the full object), with an API version of the
//! same release train as [`API_VERSION`]: the signature then covers the amount, and a verified
//! `checkout.session.*` or `payment_intent.*` event settles the payment directly. Thin events are
//! refused as a configuration error.

use async_trait::async_trait;
use serde_json::Value;
#[cfg(test)]
use serde_json::json;

use crate::checkout::{Checkout, CheckoutAction, CheckoutRequest, Language};
use crate::config::{DriverConfig, Mode};
use crate::error::{Error, Operation, Result};
use crate::gateway::{
    Capabilities, CardToken, ConfigKeys, CurrencyFacts, Dispute, Gateway, IncomingRequest, Inquiry,
    OperationResult, OperationStatus, PaymentRef, RefundRequest, ReturnOutcome, WebhookEvent,
    WebhookKind,
};
use crate::http::{Http, first_text, text};
use crate::method::PaymentMethod;
use crate::money::{Currency, Money};
use crate::signature::{hex_eq, hmac_sha256_hex};
use crate::status::PaymentStatus;

/// The webhook signature header.
pub const SIGNATURE_HEADER: &str = "stripe-signature";

/// The API version egypay is written against (sent as `Stripe-Version`).
pub const API_VERSION: &str = "2026-12-16.endive";

/// The replay window, in seconds (Stripe's libraries use 300).
pub const DEFAULT_TOLERANCE: u64 = 300;

/// The query parameter egypay adds to the success URL; Stripe replaces the literal
/// `{CHECKOUT_SESSION_ID}` with the session id.
pub const RETURN_SESSION_PARAM: &str = "session_id";

const HOST: &str = "https://api.stripe.com";

/// Currencies Stripe charges without decimals (its wire amount is whole units).
const ZERO_DECIMAL: &[&str] = &[
    "BIF", "CLP", "DJF", "GNF", "JPY", "KMF", "KRW", "MGA", "PYG", "RWF", "VND", "VUV", "XAF",
    "XOF", "XPF",
];
/// Sent as two-decimal amounts whose decimals must be `00`.
const TWO_DECIMAL_WHOLE: &[&str] = &["ISK", "UGX"];
/// Three-decimal currencies (UAE accounts only).
const THREE_DECIMAL: &[&str] = &["BHD", "JOD", "KWD", "OMR", "TND"];

fn base(config: &DriverConfig) -> String {
    config.base_url(HOST, HOST)
}

/// Refuse a key whose prefix contradicts the configured mode, so a sandbox config can never
/// charge live (and the reverse).
fn secret_key(config: &DriverConfig) -> Result<String> {
    let key = config.secret("secret_key")?.expose().to_owned();
    let live = key.starts_with("sk_live_") || key.starts_with("rk_live_");
    let test = key.starts_with("sk_test_") || key.starts_with("rk_test_");
    let expected_live = config.mode == Mode::Live;
    if (expected_live && test) || (!expected_live && live) {
        return Err(Error::NotConfigured {
            driver: config.name.clone(),
            missing: format!(
                "a {} secret_key (the key's prefix contradicts the mode)",
                if expected_live { "live" } else { "test" }
            ),
        });
    }
    Ok(key)
}

fn headers(config: &DriverConfig) -> Result<Vec<(&'static str, String)>> {
    Ok(vec![
        ("Authorization", format!("Bearer {}", secret_key(config)?)),
        (
            "Stripe-Version",
            config.get("api_version").unwrap_or(API_VERSION).to_owned(),
        ),
    ])
}

fn with_key(config: &DriverConfig, key: String) -> Result<Vec<(&'static str, String)>> {
    let mut headers = headers(config)?;
    headers.push(("Idempotency-Key", key));
    Ok(headers)
}

/// The exponent Stripe's wire amounts use for `currency`.
#[must_use]
pub fn wire_exponent(currency: &str) -> u32 {
    let code = currency.to_ascii_uppercase();
    if ZERO_DECIMAL.contains(&code.as_str()) {
        0
    } else if THREE_DECIMAL.contains(&code.as_str()) {
        3
    } else {
        2
    }
}

/// An egypay amount as Stripe's wire integer.
///
/// # Errors
///
/// [`Error::InvalidRequest`] when the amount can't be expressed (an ISK/UGX amount in fractions).
pub fn to_wire(money: &Money) -> Result<i64> {
    let code = money.currency.code();
    let iso = money.currency.exponent();
    let wire = wire_exponent(code);
    let minor = if wire >= iso {
        money
            .minor
            .checked_mul(10_i64.pow(wire - iso))
            .ok_or_else(|| Error::InvalidRequest("amount too large".into()))?
    } else {
        let factor = 10_i64.pow(iso - wire);
        if money.minor % factor != 0 {
            return Err(Error::InvalidRequest(format!(
                "Stripe takes {code} in whole units"
            )));
        }
        money.minor / factor
    };
    if TWO_DECIMAL_WHOLE.contains(&code) && minor % 100 != 0 {
        return Err(Error::InvalidRequest(format!(
            "Stripe takes {code} in whole units"
        )));
    }
    Ok(minor)
}

/// A Stripe wire integer as an egypay amount.
#[must_use]
pub fn from_wire(amount: i64, currency: &Currency) -> Money {
    let iso = currency.exponent();
    let wire = wire_exponent(currency.code());
    let minor = if wire >= iso {
        amount / 10_i64.pow(wire - iso)
    } else {
        amount.saturating_mul(10_i64.pow(iso - wire))
    };
    Money::new(minor, currency.clone())
}

fn currency_of(value: &Value, fallback: &Currency) -> Currency {
    text(value, "/currency")
        .and_then(|code| Currency::new(&code.to_ascii_uppercase()).ok())
        .unwrap_or_else(|| fallback.clone())
}

fn money_at(value: &Value, pointer: &str, fallback: &Currency) -> Option<Money> {
    let amount = value.pointer(pointer).and_then(Value::as_i64)?;
    Some(from_wire(amount, &currency_of(value, fallback)))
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

/// A `Stripe-Signature` header for `body` signed at `timestamp` with `secret`.
#[must_use]
pub fn signature_header(secret: &str, timestamp: i64, body: &[u8]) -> String {
    let t = timestamp.to_string();
    format!(
        "t={t},v1={}",
        hmac_sha256_hex(secret.as_bytes(), &signed_payload(&t, body))
    )
}

/// The timestamp and the `v1` signatures of a `Stripe-Signature` header (`v0` and other entries
/// are ignored). `None` without a numeric `t`; an empty list without any `v1`.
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
    Some((timestamp?, signatures))
}

/// Verify a `Stripe-Signature` header over `body` with any of `secrets` at `now` (unix seconds),
/// rejecting timestamps more than `tolerance` seconds away in either direction (`0`: no check).
/// Returns the signed timestamp.
///
/// # Errors
///
/// [`Error::MissingSignature`] (no header, or no `v1`), [`Error::InvalidSignature`],
/// [`Error::StaleCallback`].
pub fn verify_signature(
    driver: &str,
    header: Option<&str>,
    body: &[u8],
    secrets: &[&str],
    now: i64,
    tolerance: u64,
) -> Result<i64> {
    let header = header
        .filter(|value| !value.trim().is_empty())
        .ok_or_else(|| Error::missing_signature(driver))?;
    let (timestamp, signatures) =
        parse_signature_header(header).ok_or_else(|| Error::invalid_signature(driver))?;
    if signatures.is_empty() {
        return Err(Error::missing_signature(driver));
    }
    let payload = signed_payload(&timestamp, body);
    let matched = secrets.iter().filter(|s| !s.is_empty()).any(|secret| {
        let expected = hmac_sha256_hex(secret.as_bytes(), &payload);
        signatures
            .iter()
            .any(|candidate| hex_eq(&expected, candidate))
    });
    if !matched {
        return Err(Error::invalid_signature(driver));
    }
    let signed_at: i64 = timestamp
        .parse()
        .map_err(|_| Error::invalid_signature(driver))?;
    if tolerance > 0 && now.abs_diff(signed_at) > tolerance {
        return Err(Error::StaleCallback {
            driver: driver.to_owned(),
        });
    }
    Ok(signed_at)
}

fn tolerance(config: &DriverConfig) -> u64 {
    config
        .get("webhook_tolerance")
        .and_then(|value| value.trim().parse().ok())
        .unwrap_or(DEFAULT_TOLERANCE)
}

/// The Stripe `payment_method_types` value of a method.
///
/// # Errors
///
/// [`Error::InvalidRequest`] for a method Stripe Checkout doesn't name.
pub fn method_type(method: &PaymentMethod) -> Result<String> {
    Ok(match method {
        PaymentMethod::Card | PaymentMethod::ApplePay | PaymentMethod::GooglePay => {
            "card".to_owned()
        }
        PaymentMethod::Link => "link".to_owned(),
        PaymentMethod::PayPal => "paypal".to_owned(),
        PaymentMethod::Other { value } => value.clone(),
        other => {
            return Err(Error::InvalidRequest(format!(
                "Stripe Checkout doesn't offer {other}"
            )));
        }
    })
}

fn method_of(kind: &str, wallet: Option<&str>) -> PaymentMethod {
    match (kind, wallet) {
        ("card", Some("apple_pay")) => PaymentMethod::ApplePay,
        ("card", Some("google_pay")) => PaymentMethod::GooglePay,
        ("card", _) => PaymentMethod::Card,
        ("link", _) => PaymentMethod::Link,
        ("paypal", _) => PaymentMethod::PayPal,
        (other, _) => PaymentMethod::other(other),
    }
}

fn charge_method(charge: &Value) -> Option<PaymentMethod> {
    let kind = text(charge, "/payment_method_details/type")?;
    let wallet = text(charge, "/payment_method_details/card/wallet/type");
    Some(method_of(&kind, wallet.as_deref()))
}

/// The status of a PaymentIntent. `session` says whether it belongs to a Checkout Session (the
/// customer may retry a failed attempt on the page, so it stays pending).
#[must_use]
pub fn intent_status(status: &str, session: bool) -> PaymentStatus {
    match status {
        "succeeded" => PaymentStatus::Paid,
        "requires_capture" => PaymentStatus::Authorized,
        "canceled" => PaymentStatus::Cancelled,
        "requires_action" => PaymentStatus::RequiresAction,
        "requires_payment_method" if !session => PaymentStatus::Failed,
        _ => PaymentStatus::Pending,
    }
}

/// The status of a Checkout Session (with its expanded PaymentIntent, when there is one).
#[must_use]
pub fn session_status(session: &Value) -> PaymentStatus {
    let status = text(session, "/status").unwrap_or_default();
    let paid = text(session, "/payment_status").unwrap_or_default();
    let intent = session.get("payment_intent").filter(|v| v.is_object());
    let mut result = match (status.as_str(), paid.as_str()) {
        (_, "paid") => PaymentStatus::Paid,
        ("expired", _) => PaymentStatus::Expired,
        _ => PaymentStatus::Pending,
    };
    if let Some(intent) = intent {
        match text(intent, "/status").unwrap_or_default().as_str() {
            "requires_capture" if result != PaymentStatus::Paid => {
                result = PaymentStatus::Authorized;
            }
            "canceled" if result != PaymentStatus::Paid => result = PaymentStatus::Cancelled,
            "succeeded" => result = PaymentStatus::Paid,
            _ => {}
        }
    }
    result
}

/// A paid charge's refund progress.
fn refunded_status(charge: &Value, status: PaymentStatus) -> PaymentStatus {
    if status != PaymentStatus::Paid {
        return status;
    }
    let amount = charge.get("amount").and_then(Value::as_i64).unwrap_or(0);
    let refunded = charge
        .get("amount_refunded")
        .and_then(Value::as_i64)
        .unwrap_or(0);
    match refunded {
        0 => status,
        r if amount > 0 && r >= amount => PaymentStatus::Refunded,
        _ => PaymentStatus::PartiallyRefunded,
    }
}

/// The saved card a PaymentIntent set up for later off-session charges.
fn saved_card(intent: &Value) -> Option<CardToken> {
    if text(intent, "/setup_future_usage").as_deref() != Some("off_session") {
        return None;
    }
    let customer = first_text(intent, &["/customer/id", "/customer"])?;
    let method = intent.get("payment_method")?;
    let id = if method.is_object() {
        text(method, "/id")?
    } else {
        method.as_str()?.to_owned()
    };
    let mut card = CardToken::new(id).provider_customer(customer);
    if let Some(details) = method.get("card") {
        card.last_four = text(details, "/last4");
        card.brand = text(details, "/brand");
        card.expiry_month = details
            .get("exp_month")
            .and_then(Value::as_u64)
            .and_then(|m| u8::try_from(m).ok());
        card.expiry_year = details
            .get("exp_year")
            .and_then(Value::as_u64)
            .and_then(|y| u16::try_from(y).ok());
    }
    Some(card)
}

fn error_fields(body: &Value) -> (Option<String>, Option<String>) {
    (
        first_text(body, &["/error/decline_code", "/error/code", "/error/type"]),
        text(body, "/error/message"),
    )
}

fn return_url_with_session(url: &str) -> String {
    let separator = if url.contains('?') { '&' } else { '?' };
    format!("{url}{separator}{RETURN_SESSION_PARAM}={{CHECKOUT_SESSION_ID}}")
}

fn cancel_url(url: &str) -> String {
    let separator = if url.contains('?') { '&' } else { '?' };
    format!("{url}{separator}cancelled=1")
}

/// Inquiry fields from a PaymentIntent (expanded `latest_charge` and `payment_method`).
fn read_intent(inquiry: &mut Inquiry, intent: &Value, fallback: &Currency) {
    inquiry.transaction_id = text(intent, "/id");
    let charge = intent.get("latest_charge").filter(|v| v.is_object());
    if inquiry.status == PaymentStatus::Paid {
        inquiry.amount = money_at(intent, "/amount_received", fallback);
        if let Some(charge) = charge {
            inquiry.status = refunded_status(charge, inquiry.status);
            inquiry.refunded = money_at(charge, "/amount_refunded", fallback)
                .filter(|refunded| refunded.minor > 0);
        }
    }
    if let Some(charge) = charge {
        inquiry.method = charge_method(charge);
        inquiry.payer_country = text(charge, "/payment_method_details/card/country");
        if let Some(balance) = charge.get("balance_transaction").filter(|v| v.is_object())
            && let (Some(net), Some(currency)) = (
                balance.get("net").and_then(Value::as_i64),
                text(balance, "/currency")
                    .and_then(|c| Currency::new(&c.to_ascii_uppercase()).ok()),
            )
        {
            inquiry.settled = Some(from_wire(net, &currency));
        }
    }
    if let Some(details) = intent.get("presentment_details")
        && let (Some(amount), Some(currency)) = (
            details.get("presentment_amount").and_then(Value::as_i64),
            text(details, "/presentment_currency")
                .and_then(|c| Currency::new(&c.to_ascii_uppercase()).ok()),
        )
    {
        inquiry.customer_paid = Some(from_wire(amount, &currency));
    }
    inquiry.card = saved_card(intent);
}

/// Stripe.
#[derive(Debug, Clone, Copy, Default)]
pub struct Stripe;

impl Stripe {
    async fn session_intent(&self, config: &DriverConfig, session: &str) -> Result<Option<String>> {
        let http = Http::new(config);
        let response = http
            .get(
                &format!("{}/v1/checkout/sessions/{session}", base(config)),
                &headers(config)?,
                &[],
            )
            .await?;
        let response = http.ensure(response, error_fields)?;
        Ok(first_text(
            &response.body,
            &["/payment_intent/id", "/payment_intent"],
        ))
    }

    async fn intent_id(&self, config: &DriverConfig, payment: &PaymentRef) -> Result<String> {
        if let Some(id) = payment.transaction_id.clone().filter(|id| !id.is_empty()) {
            return Ok(id);
        }
        let reference = payment.require_provider_reference(&config.name)?;
        if reference.starts_with("pi_") {
            return Ok(reference.to_owned());
        }
        self.session_intent(config, reference)
            .await?
            .ok_or_else(|| Error::InvalidState {
                reference: payment.reference.clone(),
                status: "without a PaymentIntent yet".into(),
                operation: "refunded or captured".into(),
            })
    }

    async fn post(
        &self,
        config: &DriverConfig,
        path: &str,
        form: &[(String, String)],
        key: String,
    ) -> Result<Value> {
        let http = Http::new(config);
        let response = http
            .post_form(
                &format!("{}{path}", base(config)),
                &with_key(config, key)?,
                form,
            )
            .await?;
        Ok(http.ensure(response, error_fields)?.body)
    }
}

fn operation_status(status: &str) -> OperationStatus {
    match status {
        "succeeded" | "canceled" => OperationStatus::Succeeded,
        "failed" => OperationStatus::Failed,
        _ => OperationStatus::Pending,
    }
}

#[async_trait]
impl Gateway for Stripe {
    fn name(&self) -> &'static str {
        "stripe"
    }

    fn config_keys(&self) -> ConfigKeys {
        ConfigKeys::new(
            &["secret_key", "webhook_secret"],
            &[
                "base_url",
                "api_version",
                "ui_mode",
                "capture",
                "adaptive_pricing",
                "account_country",
                "publishable_key",
                "webhook_tolerance",
            ],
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
                Operation::Capture,
                Operation::Cancel,
                Operation::Webhook,
                Operation::Return,
                Operation::ChargeSavedCard,
            ],
            methods: vec!["card", "apple_pay", "google_pay", "link"],
            signature_covers_outcome: true,
            signed_timestamp: true,
            partial_refunds: true,
            // Stripe presents most ISO currencies (EGP and SAR everywhere); the minimums are
            // the documented ones (https://docs.stripe.com/currencies). Three-decimal amounts
            // are kept to multiples of 10, the safe choice until Stripe documents the rule.
            currencies: CurrencyFacts::default()
                .minimum("USD", 50)
                .minimum("EUR", 50)
                .minimum("GBP", 30)
                .minimum("AED", 200)
                .step("BHD", 10)
                .step("JOD", 10)
                .step("KWD", 10)
                .step("OMR", 10)
                .step("TND", 10),
        }
    }

    async fn checkout(&self, config: &DriverConfig, request: &CheckoutRequest) -> Result<Checkout> {
        let code = request.amount.currency.code();
        if THREE_DECIMAL.contains(&code)
            && !config
                .get("account_country")
                .is_some_and(|c| c.eq_ignore_ascii_case("AE"))
        {
            return Err(Error::InvalidRequest(format!(
                "Stripe takes {code} only on UAE accounts (account_country=AE)"
            )));
        }
        let currency = code.to_ascii_lowercase();
        let mut form: Vec<(String, String)> = vec![
            ("mode".into(), "payment".into()),
            ("client_reference_id".into(), request.reference.clone()),
            (
                "metadata[egypay_reference]".into(),
                request.reference.clone(),
            ),
            (
                "payment_intent_data[metadata][egypay_reference]".into(),
                request.reference.clone(),
            ),
            (
                "locale".into(),
                match request.language {
                    Language::Ar => "ar".into(),
                    _ => "en".into(),
                },
            ),
        ];
        // The lines must add up to the attempt's amount (a surcharge or a conversion breaks
        // the items' sum): one line for the whole amount then.
        let items = request.items_or_total();
        let sum: i64 = items
            .iter()
            .map(|item| {
                item.unit_price
                    .minor
                    .saturating_mul(i64::from(item.quantity))
            })
            .sum();
        let lines: Vec<(String, Money, u32)> = if sum == request.amount.minor
            && items
                .iter()
                .all(|item| item.unit_price.currency == request.amount.currency)
        {
            items
                .iter()
                .map(|item| (item.name.clone(), item.unit_price.clone(), item.quantity))
                .collect()
        } else {
            vec![(
                request
                    .description
                    .clone()
                    .unwrap_or_else(|| format!("Order {}", request.reference)),
                request.amount.clone(),
                1,
            )]
        };
        for (i, (name, price, quantity)) in lines.iter().enumerate() {
            let prefix = format!("line_items[{i}]");
            form.push((format!("{prefix}[quantity]"), quantity.to_string()));
            form.push((format!("{prefix}[price_data][currency]"), currency.clone()));
            form.push((
                format!("{prefix}[price_data][unit_amount]"),
                to_wire(price)?.to_string(),
            ));
            let name: String = name.chars().take(250).collect();
            form.push((
                format!("{prefix}[price_data][product_data][name]"),
                if name.trim().is_empty() {
                    request.reference.clone()
                } else {
                    name
                },
            ));
        }
        for (key, value) in &request.metadata {
            if let Some(value) = value.as_str()
                && key.len() <= 40
                && !key.starts_with("egypay_")
            {
                form.push((
                    format!("metadata[{key}]"),
                    value.chars().take(500).collect(),
                ));
            }
        }
        let embedded = config
            .get("ui_mode")
            .is_some_and(|mode| mode == "embedded_page" || mode == "embedded");
        if embedded {
            form.push(("ui_mode".into(), "embedded_page".into()));
            let url = request.return_url.clone().ok_or_else(|| {
                Error::InvalidRequest("an embedded Stripe Checkout needs a return URL".into())
            })?;
            form.push(("return_url".into(), return_url_with_session(&url)));
        } else if let Some(url) = &request.return_url {
            form.push(("success_url".into(), return_url_with_session(url)));
            form.push(("cancel_url".into(), cancel_url(url)));
        }
        let seconds = request
            .expires_in
            .unwrap_or(24 * 3600)
            .clamp(1800, 24 * 3600);
        let expires =
            crate::now().timestamp().as_second() + i64::try_from(seconds).unwrap_or(24 * 3600);
        form.push(("expires_at".into(), expires.to_string()));
        let provider_customer = request
            .options
            .get("provider_customer")
            .and_then(Value::as_str)
            .map(str::to_owned);
        let save = request
            .options
            .get("save_card")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        match &provider_customer {
            Some(customer) => form.push(("customer".into(), customer.clone())),
            None => {
                if !request.customer.email.is_empty() {
                    form.push(("customer_email".into(), request.customer.email.clone()));
                }
                if save {
                    form.push(("customer_creation".into(), "always".into()));
                }
            }
        }
        if save {
            form.push((
                "payment_intent_data[setup_future_usage]".into(),
                "off_session".into(),
            ));
        }
        if config.get("capture").is_some_and(|c| c == "manual") {
            form.push((
                "payment_intent_data[capture_method]".into(),
                "manual".into(),
            ));
        }
        if config
            .get("adaptive_pricing")
            .is_some_and(|v| matches!(v, "false" | "0" | "off"))
        {
            form.push(("adaptive_pricing[enabled]".into(), "false".into()));
        }
        let mut types: Vec<String> = Vec::new();
        for method in &request.methods {
            let kind = method_type(method)?;
            if !types.contains(&kind) {
                types.push(kind);
            }
        }
        for (i, kind) in types.iter().enumerate() {
            form.push((format!("payment_method_types[{i}]"), kind.clone()));
        }
        let http = Http::new(config);
        let response = http
            .post_form(
                &format!("{}/v1/checkout/sessions", base(config)),
                &with_key(config, format!("egypay:{}:checkout", request.reference))?,
                &form,
            )
            .await?;
        let response = http.ensure(response, error_fields)?;
        let session = text(&response.body, "/id")
            .ok_or_else(|| Error::decode(&config.name, "the session has no id"))?;
        let action = if embedded {
            CheckoutAction::HostedSession {
                session_id: text(&response.body, "/client_secret").unwrap_or_default(),
                url: String::new(),
                script_url: Some("https://js.stripe.com/v3/".into()),
                public_key: config.get("publishable_key").map(str::to_owned),
            }
        } else {
            CheckoutAction::Redirect {
                url: text(&response.body, "/url")
                    .ok_or_else(|| Error::decode(&config.name, "the session has no url"))?,
            }
        };
        let raw_request: serde_json::Map<String, Value> = form
            .iter()
            .map(|(k, v)| (k.clone(), Value::String(v.clone())))
            .collect();
        Ok(Checkout {
            provider: config.name.clone(),
            reference: request.reference.clone(),
            provider_reference: Some(session),
            status: PaymentStatus::Pending,
            action,
            amount: request.amount.clone(),
            raw_request: http.redact(&Value::Object(raw_request)),
            raw_response: http.redact(&response.body),
        })
    }

    async fn inquire(&self, config: &DriverConfig, payment: &PaymentRef) -> Result<Inquiry> {
        let id = payment.require_provider_reference(&config.name)?;
        let http = Http::new(config);
        let fallback = payment.amount.currency.clone();
        if id.starts_with("pi_") {
            let response = http
                .get(
                    &format!("{}/v1/payment_intents/{id}", base(config)),
                    &headers(config)?,
                    &[
                        ("expand[]", "latest_charge.balance_transaction".into()),
                        ("expand[]", "payment_method".into()),
                    ],
                )
                .await?;
            let intent = http.ensure(response, error_fields)?.body;
            let raw = text(&intent, "/status").unwrap_or_default();
            let mut inquiry = Inquiry::new(intent_status(&raw, false), raw);
            inquiry.reference = text(&intent, "/metadata/egypay_reference");
            inquiry.provider_reference = Some(id.to_owned());
            read_intent(&mut inquiry, &intent, &fallback);
            inquiry.raw = http.redact(&intent);
            return Ok(inquiry);
        }
        let response = http
            .get(
                &format!("{}/v1/checkout/sessions/{id}", base(config)),
                &headers(config)?,
                &[
                    ("expand[]", "payment_intent".into()),
                    (
                        "expand[]",
                        "payment_intent.latest_charge.balance_transaction".into(),
                    ),
                    ("expand[]", "payment_intent.payment_method".into()),
                ],
            )
            .await?;
        let session = http.ensure(response, error_fields)?.body;
        let raw = format!(
            "{}:{}",
            text(&session, "/status").unwrap_or_default(),
            text(&session, "/payment_status").unwrap_or_default()
        );
        let mut inquiry = Inquiry::new(session_status(&session), raw);
        inquiry.reference = first_text(
            &session,
            &["/metadata/egypay_reference", "/client_reference_id"],
        );
        inquiry.provider_reference = Some(id.to_owned());
        match session.get("payment_intent").filter(|v| v.is_object()) {
            Some(intent) => read_intent(&mut inquiry, intent, &fallback),
            None => {
                if inquiry.status == PaymentStatus::Paid {
                    inquiry.amount = money_at(&session, "/amount_total", &fallback);
                }
            }
        }
        inquiry.raw = http.redact(&session);
        Ok(inquiry)
    }

    async fn refund(
        &self,
        config: &DriverConfig,
        payment: &PaymentRef,
        request: &RefundRequest,
    ) -> Result<OperationResult> {
        let intent = self.intent_id(config, payment).await?;
        let mut form = vec![
            ("payment_intent".to_owned(), intent),
            ("amount".to_owned(), to_wire(&request.amount)?.to_string()),
            (
                "metadata[egypay_reference]".to_owned(),
                payment.reference.clone(),
            ),
            (
                "metadata[egypay_refund]".to_owned(),
                request.refund_reference.clone(),
            ),
        ];
        if let Some(reason) = request
            .reason
            .as_deref()
            .filter(|r| matches!(*r, "duplicate" | "fraudulent" | "requested_by_customer"))
        {
            form.push(("reason".to_owned(), reason.to_owned()));
        }
        let body = self
            .post(
                config,
                "/v1/refunds",
                &form,
                format!("egypay:{}:refund", request.refund_reference),
            )
            .await?;
        let status = match text(&body, "/status").unwrap_or_default().as_str() {
            "succeeded" => OperationStatus::Succeeded,
            "failed" | "canceled" => OperationStatus::Failed,
            _ => OperationStatus::Pending,
        };
        Ok(OperationResult {
            status,
            provider_id: text(&body, "/id"),
            amount: request.amount.clone(),
            raw: Http::new(config).redact(&body),
        })
    }

    async fn void(&self, config: &DriverConfig, payment: &PaymentRef) -> Result<OperationResult> {
        let intent = self.intent_id(config, payment).await?;
        let body = self
            .post(
                config,
                &format!("/v1/payment_intents/{intent}/cancel"),
                &[],
                format!("egypay:{}:cancel", payment.reference),
            )
            .await?;
        Ok(OperationResult {
            status: operation_status(&text(&body, "/status").unwrap_or_default()),
            provider_id: text(&body, "/id"),
            amount: payment.amount.clone(),
            raw: Http::new(config).redact(&body),
        })
    }

    async fn capture(
        &self,
        config: &DriverConfig,
        payment: &PaymentRef,
        amount: &Money,
    ) -> Result<OperationResult> {
        let intent = self.intent_id(config, payment).await?;
        let wire = to_wire(amount)?;
        let body = self
            .post(
                config,
                &format!("/v1/payment_intents/{intent}/capture"),
                &[("amount_to_capture".to_owned(), wire.to_string())],
                format!("egypay:{}:capture:{wire}", payment.reference),
            )
            .await?;
        Ok(OperationResult {
            status: operation_status(&text(&body, "/status").unwrap_or_default()),
            provider_id: text(&body, "/id"),
            amount: amount.clone(),
            raw: Http::new(config).redact(&body),
        })
    }

    async fn cancel(&self, config: &DriverConfig, payment: &PaymentRef) -> Result<OperationResult> {
        let id = payment.require_provider_reference(&config.name)?;
        if id.starts_with("pi_") {
            return self.void(config, payment).await;
        }
        let body = self
            .post(
                config,
                &format!("/v1/checkout/sessions/{id}/expire"),
                &[],
                format!("egypay:{}:cancel", payment.reference),
            )
            .await?;
        let expired = text(&body, "/status").as_deref() == Some("expired");
        Ok(OperationResult {
            status: if expired {
                OperationStatus::Succeeded
            } else {
                OperationStatus::Failed
            },
            provider_id: text(&body, "/id"),
            amount: payment.amount.clone(),
            raw: Http::new(config).redact(&body),
        })
    }

    async fn charge_saved_card(
        &self,
        _config: &DriverConfig,
        _request: &CheckoutRequest,
        _token: &str,
    ) -> Result<Checkout> {
        Err(Error::InvalidRequest(
            "a saved Stripe card needs its customer: charge it through the saved card".into(),
        ))
    }

    async fn charge_saved(
        &self,
        config: &DriverConfig,
        request: &CheckoutRequest,
        card: &CardToken,
    ) -> Result<Checkout> {
        let customer = card.provider_customer.clone().ok_or_else(|| {
            Error::InvalidRequest("a saved Stripe card needs its customer".into())
        })?;
        let form = vec![
            ("amount".to_owned(), to_wire(&request.amount)?.to_string()),
            (
                "currency".to_owned(),
                request.amount.currency.code().to_ascii_lowercase(),
            ),
            ("customer".to_owned(), customer),
            ("payment_method".to_owned(), card.token.clone()),
            ("off_session".to_owned(), "true".to_owned()),
            ("confirm".to_owned(), "true".to_owned()),
            (
                "metadata[egypay_reference]".to_owned(),
                request.reference.clone(),
            ),
            ("metadata[egypay_flow]".to_owned(), "off_session".to_owned()),
        ];
        let http = Http::new(config);
        let response = http
            .post_form(
                &format!("{}/v1/payment_intents", base(config)),
                &with_key(config, format!("egypay:{}:charge", request.reference))?,
                &form,
            )
            .await?;
        let response = http.ensure(response, error_fields)?;
        let intent = &response.body;
        let id = text(intent, "/id")
            .ok_or_else(|| Error::decode(&config.name, "the payment intent has no id"))?;
        let raw_request: serde_json::Map<String, Value> = form
            .iter()
            .map(|(k, v)| (k.clone(), Value::String(v.clone())))
            .collect();
        Ok(Checkout {
            provider: config.name.clone(),
            reference: request.reference.clone(),
            provider_reference: Some(id),
            status: intent_status(&text(intent, "/status").unwrap_or_default(), false),
            action: CheckoutAction::AwaitApproval {
                channel: "card".into(),
                qr_code: None,
            },
            amount: request.amount.clone(),
            raw_request: http.redact(&Value::Object(raw_request)),
            raw_response: http.redact(&response.body),
        })
    }

    fn parse_webhook(
        &self,
        config: &DriverConfig,
        request: &IncomingRequest,
    ) -> Result<WebhookEvent> {
        let secrets = config.secret("webhook_secret")?;
        let secrets: Vec<&str> = secrets.expose().split(',').map(str::trim).collect();
        let signed_at = verify_signature(
            &config.name,
            request.header_value(SIGNATURE_HEADER),
            &request.body,
            &secrets,
            crate::now().timestamp().as_second(),
            tolerance(config),
        )?;
        let event = request.json(&config.name)?;
        parse_event(config, &event, signed_at)
    }

    fn claims_webhook(&self, request: &IncomingRequest) -> bool {
        request.header_value(SIGNATURE_HEADER).is_some()
    }

    fn webhook_tolerance(&self) -> u64 {
        DEFAULT_TOLERANCE
    }

    fn verify_return(
        &self,
        _config: &DriverConfig,
        request: &IncomingRequest,
    ) -> Result<ReturnOutcome> {
        // The return is unsigned: it only names the session to ask about.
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

/// The release train of an API version (`2026-12-16.endive` → `endive`).
fn train(version: &str) -> &str {
    version.rsplit_once('.').map_or(version, |(_, train)| train)
}

/// Normalise a verified event.
fn parse_event(config: &DriverConfig, event: &Value, signed_at: i64) -> Result<WebhookEvent> {
    if text(event, "/object").as_deref() == Some("v2.core.event")
        || event.pointer("/data/object").is_none()
    {
        return Err(Error::Config(format!(
            "{}: a thin Stripe event; the webhook endpoint must send snapshot events",
            config.name
        )));
    }
    let pinned = config.get("api_version").unwrap_or(API_VERSION);
    if let Some(version) = text(event, "/api_version")
        && train(&version) != train(pinned)
    {
        return Err(Error::InvalidRequest(format!(
            "{}: the webhook endpoint renders events with API version {version}, not the {} release train egypay pins",
            config.name,
            train(pinned)
        )));
    }
    let id = text(event, "/id").unwrap_or_default();
    let kind_name = text(event, "/type").unwrap_or_default();
    let object = event.pointer("/data/object").unwrap_or(&Value::Null);
    let fallback = Currency::USD;
    let mut kind = WebhookKind::Payment;
    let status = match kind_name.as_str() {
        "checkout.session.completed" | "checkout.session.async_payment_succeeded" => {
            session_status(object)
        }
        "checkout.session.async_payment_failed" => PaymentStatus::Failed,
        "checkout.session.expired" => PaymentStatus::Expired,
        "payment_intent.succeeded"
        | "payment_intent.payment_failed"
        | "payment_intent.canceled"
        | "payment_intent.requires_action"
        | "payment_intent.amount_capturable_updated" => {
            // A failed attempt inside a Checkout Session can be retried on the page; only a
            // token charge (off-session) fails for good.
            let off_session =
                text(object, "/metadata/egypay_flow").as_deref() == Some("off_session");
            let raw = text(object, "/status").unwrap_or_default();
            if kind_name == "payment_intent.payment_failed" && off_session {
                PaymentStatus::Failed
            } else {
                intent_status(&raw, !off_session)
            }
        }
        "charge.refunded" => {
            kind = WebhookKind::Refund;
            refunded_status(object, PaymentStatus::Paid)
        }
        name if name.starts_with("refund.") => {
            kind = WebhookKind::Refund;
            PaymentStatus::Paid
        }
        name if name.starts_with("charge.dispute.") => {
            kind = WebhookKind::Dispute;
            PaymentStatus::Paid
        }
        _ => PaymentStatus::Pending,
    };
    let mut parsed = WebhookEvent::new(
        &config.name,
        status,
        kind_name.clone(),
        format!("stripe:{id}"),
    );
    if id.is_empty() {
        parsed.event_key = format!("stripe:{kind_name}:{signed_at}");
    }
    parsed.kind = kind;
    parsed.signed_at = Some(signed_at);
    match text(object, "/object").unwrap_or_default().as_str() {
        "checkout.session" => {
            parsed.reference = first_text(
                object,
                &["/metadata/egypay_reference", "/client_reference_id"],
            );
            parsed.provider_reference = text(object, "/id");
            parsed.transaction_id = first_text(object, &["/payment_intent/id", "/payment_intent"]);
            if status == PaymentStatus::Paid {
                parsed.amount = money_at(object, "/amount_total", &fallback);
            }
        }
        "payment_intent" => {
            parsed.reference = text(object, "/metadata/egypay_reference");
            parsed.transaction_id = text(object, "/id");
            if status == PaymentStatus::Paid {
                parsed.amount = money_at(object, "/amount_received", &fallback);
            } else if status == PaymentStatus::Authorized {
                parsed.amount = money_at(object, "/amount_capturable", &fallback);
            }
        }
        "charge" => {
            parsed.transaction_id = text(object, "/payment_intent");
            parsed.reference = text(object, "/metadata/egypay_reference");
            if kind == WebhookKind::Refund {
                parsed.amount = money_at(object, "/amount_refunded", &fallback);
            }
        }
        "refund" => {
            parsed.transaction_id = text(object, "/payment_intent");
            parsed.reference = text(object, "/metadata/egypay_reference");
        }
        "dispute" => {
            parsed.transaction_id = text(object, "/payment_intent");
            let mut dispute = Dispute::new(
                text(object, "/id").unwrap_or_default(),
                text(object, "/status").unwrap_or_default(),
            );
            dispute.reason = text(object, "/reason");
            parsed.dispute = Some(dispute);
            parsed.amount = money_at(object, "/amount", &fallback);
        }
        _ => {}
    }
    parsed.raw = crate::secret::redacted(event, &config.secret_values());
    Ok(parsed)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn config() -> DriverConfig {
        DriverConfig::new("stripe")
            .credential("secret_key", "sk_test_x")
            .credential("webhook_secret", "whsec_test_secret")
            .option("webhook_tolerance", "0")
    }

    fn event(kind: &str, object: &Value) -> Vec<u8> {
        json!({
            "id": "evt_1", "object": "event", "api_version": API_VERSION, "type": kind,
            "data": {"object": object}
        })
        .to_string()
        .into_bytes()
    }

    fn signed(body: Vec<u8>) -> IncomingRequest {
        let header = signature_header("whsec_test_secret", 1_614_000_000, &body);
        IncomingRequest::post(body).header("Stripe-Signature", header)
    }

    #[test]
    fn wire_amounts_follow_stripes_exponents() {
        let usd = Money::new(20_73, Currency::USD);
        assert_eq!(to_wire(&usd).unwrap(), 2073);
        let jpy = Money::new(500, Currency::new("JPY").unwrap());
        assert_eq!(to_wire(&jpy).unwrap(), 500);
        let kwd = Money::new(1_250, Currency::new("KWD").unwrap());
        assert_eq!(to_wire(&kwd).unwrap(), 1_250);
        assert_eq!(from_wire(2073, &Currency::USD), usd);
        assert_eq!(wire_exponent("isk"), 2);
    }

    #[test]
    fn a_key_that_contradicts_the_mode_is_refused() {
        let mut live = DriverConfig::new("stripe").credential("secret_key", "sk_test_x");
        live.mode = Mode::Live;
        assert!(matches!(
            secret_key(&live),
            Err(Error::NotConfigured { .. })
        ));
        let sandbox = DriverConfig::new("stripe").credential("secret_key", "sk_live_x");
        assert!(matches!(
            secret_key(&sandbox),
            Err(Error::NotConfigured { .. })
        ));
        assert!(secret_key(&config()).is_ok());
    }

    #[test]
    fn sessions_settle_from_snapshot_events() {
        let session = json!({
            "id": "cs_test_1", "object": "checkout.session", "status": "complete",
            "payment_status": "paid", "amount_total": 2073, "currency": "usd",
            "client_reference_id": "pay_x", "metadata": {"egypay_reference": "pay_x"},
            "payment_intent": "pi_1"
        });
        let parsed = Stripe
            .parse_webhook(
                &config(),
                &signed(event("checkout.session.completed", &session)),
            )
            .unwrap();
        assert_eq!(parsed.status, PaymentStatus::Paid);
        assert_eq!(parsed.reference.as_deref(), Some("pay_x"));
        assert_eq!(parsed.transaction_id.as_deref(), Some("pi_1"));
        assert_eq!(parsed.amount, Some(Money::new(2073, Currency::USD)));
        assert_eq!(parsed.event_key, "stripe:evt_1");
    }

    #[test]
    fn disputes_thin_events_and_other_trains() {
        let dispute = json!({"id": "dp_1", "object": "dispute", "status": "needs_response",
            "reason": "fraudulent", "payment_intent": "pi_1", "amount": 2073, "currency": "usd"});
        let parsed = Stripe
            .parse_webhook(
                &config(),
                &signed(event("charge.dispute.created", &dispute)),
            )
            .unwrap();
        assert_eq!(parsed.kind, WebhookKind::Dispute);
        assert_eq!(parsed.dispute.as_ref().unwrap().id, "dp_1");
        assert_eq!(parsed.transaction_id.as_deref(), Some("pi_1"));

        let thin = json!({"id": "evt_2", "object": "v2.core.event", "type": "x"})
            .to_string()
            .into_bytes();
        assert!(matches!(
            Stripe.parse_webhook(&config(), &signed(thin)),
            Err(Error::Config(_))
        ));
        let old = json!({"id": "evt_3", "object": "event", "api_version": "2025-01-27.acacia",
            "type": "checkout.session.completed", "data": {"object": {}}})
        .to_string()
        .into_bytes();
        assert!(matches!(
            Stripe.parse_webhook(&config(), &signed(old)),
            Err(Error::InvalidRequest(_))
        ));
    }

    #[test]
    fn several_secrets_while_rolling() {
        let config = DriverConfig::new("stripe")
            .credential("secret_key", "sk_test_x")
            .credential("webhook_secret", "whsec_old, whsec_test_secret")
            .option("webhook_tolerance", "0");
        let session = json!({"id": "cs_1", "object": "checkout.session", "status": "open",
            "payment_status": "unpaid"});
        assert!(
            Stripe
                .parse_webhook(
                    &config,
                    &signed(event("checkout.session.completed", &session))
                )
                .is_ok()
        );
    }

    #[test]
    fn statuses() {
        assert_eq!(intent_status("succeeded", true), PaymentStatus::Paid);
        assert_eq!(
            intent_status("requires_capture", true),
            PaymentStatus::Authorized
        );
        assert_eq!(
            intent_status("requires_payment_method", true),
            PaymentStatus::Pending
        );
        assert_eq!(
            intent_status("requires_payment_method", false),
            PaymentStatus::Failed
        );
        let session = json!({"status": "complete", "payment_status": "unpaid"});
        assert_eq!(session_status(&session), PaymentStatus::Pending);
        let expired = json!({"status": "expired", "payment_status": "unpaid"});
        assert_eq!(session_status(&expired), PaymentStatus::Expired);
        let charge = json!({"amount": 100, "amount_refunded": 40});
        assert_eq!(
            refunded_status(&charge, PaymentStatus::Paid),
            PaymentStatus::PartiallyRefunded
        );
    }

    #[test]
    fn a_saved_card_comes_with_its_customer() {
        let intent = json!({"id": "pi_1", "status": "succeeded", "setup_future_usage": "off_session",
            "customer": "cus_1", "payment_method": {"id": "pm_1", "card": {"last4": "4242",
            "brand": "visa", "exp_month": 12, "exp_year": 2030}}});
        let card = saved_card(&intent).unwrap();
        assert_eq!(card.token, "pm_1");
        assert_eq!(card.provider_customer.as_deref(), Some("cus_1"));
        assert_eq!(card.last_four.as_deref(), Some("4242"));
        let once = json!({"id": "pi_1", "customer": "cus_1", "payment_method": "pm_1"});
        assert!(saved_card(&once).is_none());
    }
}
