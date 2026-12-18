//! PayPal: Orders v2 (the PayPal wallet button flow), the capture that completes an approved
//! order, refunds, saved PayPal wallets (vault v3, opt-in) and webhooks verified locally against
//! PayPal's signing certificate.
//!
//! Credentials: `client_id`, `client_secret`. Options: `webhook_id` (the id of the webhook
//! PayPal shows for your endpoint: required, it is part of every signed message), `base_url`,
//! `verify` (`local`, the default, or `postback` to ask PayPal's verify API), `cert_hosts`
//! (comma-separated hosts the signing certificate may come from; default `api.paypal.com` live,
//! `api.sandbox.paypal.com` sandbox), `webhook_tolerance` (seconds a delivery's
//! transmission time may be off, default 4 days: PayPal redelivers for 3 days),
//! `accept_simulator` (sandbox only: accept the Webhooks Simulator's `WEBHOOK_ID`), `brand_name`,
//! `expires_in` (seconds before an unapproved order counts as expired, default 3 hours), `vault`
//! (`true` saves the PayPal wallet when the checkout asks to save it; only for merchant countries
//! PayPal vaults for).
//!
//! **Availability and currencies:** PayPal has no EGP. Route PayPal with a presentment currency it
//! takes (USD, EUR, GBP, …). A merchant account that doesn't hold the currency may keep payments
//! pending until accepted unless its receiving preferences convert automatically. PayPal offers
//! neither advanced card fields nor vaulting to Egypt-registered merchants; the driver is the
//! wallet flow, which works for any merchant entity PayPal onboards.
//!
//! An approved order isn't paid until the merchant captures it: egypay captures it once (the
//! return, the `CHECKOUT.ORDER.APPROVED` webhook and reconciliation all lead to the same claimed
//! completion), and never for an intent another attempt already paid.

use std::collections::HashMap;
use std::sync::{Mutex, OnceLock, PoisonError};

use async_trait::async_trait;
use base64::Engine as _;
use serde_json::{Value, json};

use crate::checkout::{Checkout, CheckoutAction, CheckoutRequest, Language};
use crate::config::{DriverConfig, Mode};
use crate::error::{Error, Operation, Result};
use crate::gateway::{
    Capabilities, CardToken, Completion, ConfigKeys, CurrencyFacts, Dispute, Gateway,
    IncomingRequest, Inquiry, OperationResult, OperationStatus, PaymentRef, RefundRequest,
    ReturnOutcome, WebhookEvent, WebhookKind,
};
use crate::http::{Http, HttpResponse, first_text, text};
use crate::keys::KeyStore;
use crate::method::PaymentMethod;
use crate::money::{Currency, Money};
use crate::status::PaymentStatus;

const LIVE: &str = "https://api-m.paypal.com";
const SANDBOX: &str = "https://api-m.sandbox.paypal.com";

/// The signing algorithm PayPal names in `paypal-auth-algo`.
pub const AUTH_ALGO: &str = "SHA256withRSA";

/// The webhook id the Webhooks Simulator signs with.
pub const SIMULATOR_WEBHOOK_ID: &str = "WEBHOOK_ID";

/// The default transmission-time window, in seconds (4 days: deliveries are retried for 3).
pub const DEFAULT_TOLERANCE: u64 = 4 * 24 * 3600;

/// The headers a PayPal webhook carries.
pub const HEADERS: [&str; 5] = [
    "paypal-transmission-id",
    "paypal-transmission-time",
    "paypal-transmission-sig",
    "paypal-cert-url",
    "paypal-auth-algo",
];

/// The currencies PayPal takes (<https://developer.paypal.com/reference/currency-codes/>; BRL, CNY
/// and MYR only for in-country accounts).
pub const CURRENCIES: [&str; 24] = [
    "AUD", "BRL", "CAD", "CNY", "CZK", "DKK", "EUR", "HKD", "HUF", "ILS", "JPY", "MYR", "MXN",
    "TWD", "NZD", "NOK", "PHP", "PLN", "GBP", "SGD", "SEK", "CHF", "THB", "USD",
];

/// Currencies PayPal takes without decimals.
const ZERO_DIGIT: [&str; 3] = ["HUF", "JPY", "TWD"];

fn base(config: &DriverConfig) -> String {
    config.base_url(SANDBOX, LIVE)
}

/// A PayPal amount (`"20.73"`, `"500"` for zero-digit currencies) from egypay minor units.
///
/// # Errors
///
/// [`Error::InvalidRequest`] for a currency PayPal doesn't take, or a fraction of a zero-digit one.
pub fn amount_value(money: &Money) -> Result<String> {
    let code = money.currency.code();
    if !CURRENCIES.contains(&code) {
        return Err(Error::InvalidRequest(format!(
            "PayPal doesn't take {code}; route it with a currency PayPal takes (USD, EUR, …)"
        )));
    }
    if ZERO_DIGIT.contains(&code) {
        let factor = 10_i64.pow(money.currency.exponent());
        if money.minor % factor != 0 {
            return Err(Error::InvalidRequest(format!(
                "PayPal takes {code} in whole units"
            )));
        }
        return Ok((money.minor / factor).to_string());
    }
    Ok(money.to_decimal_string())
}

/// An egypay amount from PayPal's `{currency_code, value}`.
#[must_use]
pub fn money_of(value: &Value) -> Option<Money> {
    let currency = Currency::new(&text(value, "/currency_code")?).ok()?;
    Money::from_decimal(&text(value, "/value")?, currency).ok()
}

/// The CRC-32 (IEEE) of the raw body, as PayPal's signed message writes it.
#[must_use]
pub fn crc32(body: &[u8]) -> u32 {
    crc32fast::hash(body)
}

/// The message PayPal signs: `{transmission_id}|{transmission_time}|{webhook_id}|{crc32}`.
#[must_use]
pub fn signed_message(
    transmission_id: &str,
    transmission_time: &str,
    webhook_id: &str,
    body: &[u8],
) -> String {
    format!(
        "{transmission_id}|{transmission_time}|{webhook_id}|{}",
        crc32(body)
    )
}

/// The certificate URL, rebuilt from its host and path, when it is on an allowed host and on
/// PayPal's certificate path (`https:` only, no port, no query). `None` otherwise: nothing is
/// fetched.
#[must_use]
pub fn trusted_cert_url(url: &str, hosts: &[String]) -> Option<String> {
    let parsed = url::Url::parse(url).ok()?;
    if parsed.scheme() != "https"
        || parsed.port().is_some()
        || parsed.query().is_some()
        || parsed.fragment().is_some()
        || !parsed.username().is_empty()
        || parsed.password().is_some()
    {
        return None;
    }
    let host = parsed.host_str()?.to_ascii_lowercase();
    if !hosts
        .iter()
        .any(|allowed| allowed.eq_ignore_ascii_case(&host))
    {
        return None;
    }
    let name = parsed
        .path()
        .strip_prefix("/v1/notifications/certs/CERT-")?;
    if name.is_empty()
        || !name
            .chars()
            .all(|c| c.is_ascii_alphanumeric() || c == '_' || c == '-')
    {
        return None;
    }
    Some(format!("https://{host}{}", parsed.path()))
}

fn cert_hosts(config: &DriverConfig) -> Vec<String> {
    match config.get("cert_hosts") {
        Some(list) if !list.trim().is_empty() => list
            .split(',')
            .map(|host| host.trim().to_ascii_lowercase())
            .filter(|host| !host.is_empty())
            .collect(),
        _ => vec![match config.mode {
            Mode::Live => "api.paypal.com".into(),
            Mode::Sandbox => "api.sandbox.paypal.com".into(),
        }],
    }
}

/// The RSA public key (PKCS#1 DER) of a PEM or DER certificate.
fn public_key(certificate: &[u8]) -> Option<Vec<u8>> {
    use x509_cert::der::Decode as _;
    let der = if certificate.starts_with(b"-----BEGIN") {
        let text = std::str::from_utf8(certificate).ok()?;
        let body: String = text
            .lines()
            .skip_while(|line| !line.starts_with("-----BEGIN CERTIFICATE"))
            .skip(1)
            .take_while(|line| !line.starts_with("-----END"))
            .collect::<Vec<_>>()
            .concat();
        base64::engine::general_purpose::STANDARD
            .decode(body.trim())
            .ok()?
    } else {
        certificate.to_vec()
    };
    let certificate = x509_cert::Certificate::from_der(&der).ok()?;
    Some(
        certificate
            .tbs_certificate
            .subject_public_key_info
            .subject_public_key
            .raw_bytes()
            .to_vec(),
    )
}

/// Verify `signature` (base64) over `message` with the certificate's RSA key (PKCS#1 v1.5,
/// SHA-256).
#[must_use]
pub fn verify_rsa(certificate: &[u8], message: &[u8], signature: &str) -> bool {
    let Some(key) = public_key(certificate) else {
        return false;
    };
    let Ok(signature) = base64::engine::general_purpose::STANDARD.decode(signature.trim()) else {
        return false;
    };
    ring::signature::UnparsedPublicKey::new(&ring::signature::RSA_PKCS1_2048_8192_SHA256, key)
        .verify(message, &signature)
        .is_ok()
}

/// The parts of a PayPal webhook signature, from its headers.
#[derive(Debug, Clone)]
pub struct Transmission {
    /// `paypal-transmission-id`.
    pub id: String,
    /// `paypal-transmission-time`.
    pub time: String,
    /// `paypal-transmission-sig`.
    pub signature: String,
    /// `paypal-cert-url`.
    pub cert_url: String,
    /// `paypal-auth-algo`.
    pub algorithm: String,
}

impl Transmission {
    /// The headers of `request`.
    ///
    /// # Errors
    ///
    /// [`Error::MissingSignature`] when one is missing or empty.
    pub fn from_request(driver: &str, request: &IncomingRequest) -> Result<Self> {
        let header = |name: &str| {
            request
                .header_value(name)
                .map(str::trim)
                .filter(|value| !value.is_empty())
                .map(str::to_owned)
                .ok_or_else(|| Error::missing_signature(driver))
        };
        Ok(Self {
            id: header(HEADERS[0])?,
            time: header(HEADERS[1])?,
            signature: header(HEADERS[2])?,
            cert_url: header(HEADERS[3])?,
            algorithm: header(HEADERS[4])?,
        })
    }
}

/// Check a delivery's headers, fetch the certificate through `keys` (only from an allowed URL)
/// and verify the signature over the raw body.
///
/// # Errors
///
/// [`Error::MissingSignature`], [`Error::InvalidSignature`] (wrong algorithm, certificate URL
/// not allowed, bad signature), [`Error::StaleCallback`], and the key store's error when the
/// certificate can't be fetched (the provider retries).
pub async fn verify_transmission(
    config: &DriverConfig,
    request: &IncomingRequest,
    keys: &dyn KeyStore,
    now: i64,
) -> Result<()> {
    let driver = config.name.as_str();
    let transmission = Transmission::from_request(driver, request)?;
    if transmission.algorithm != AUTH_ALGO {
        return Err(Error::invalid_signature(driver));
    }
    let webhook_id = config
        .get("webhook_id")
        .filter(|id| !id.is_empty())
        .ok_or_else(|| Error::NotConfigured {
            driver: driver.to_owned(),
            missing: "webhook_id".into(),
        })?;
    let window = config
        .get("webhook_tolerance")
        .and_then(|value| value.trim().parse().ok())
        .unwrap_or(DEFAULT_TOLERANCE);
    let sent: laravel::time::Timestamp = transmission
        .time
        .parse()
        .map_err(|_| Error::invalid_signature(driver))?;
    if window > 0 && now.abs_diff(sent.as_second()) > window {
        return Err(Error::StaleCallback {
            driver: config.driver.clone(),
        });
    }
    if config.get("verify") == Some("postback") {
        return postback(config, request, &transmission, webhook_id).await;
    }
    let url = trusted_cert_url(&transmission.cert_url, &cert_hosts(config))
        .ok_or_else(|| Error::invalid_signature(driver))?;
    let certificate = keys.fetch(driver, &url).await?;
    let mut ids = vec![webhook_id.to_owned()];
    if config.mode == Mode::Sandbox
        && config
            .get("accept_simulator")
            .is_some_and(|value| matches!(value, "true" | "1"))
    {
        ids.push(SIMULATOR_WEBHOOK_ID.to_owned());
    }
    let verified = ids.iter().any(|id| {
        let message = signed_message(&transmission.id, &transmission.time, id, &request.body);
        verify_rsa(&certificate, message.as_bytes(), &transmission.signature)
    });
    if verified {
        Ok(())
    } else {
        Err(Error::invalid_signature(driver))
    }
}

/// Ask PayPal's verify API, with the raw body spliced in as it was received.
async fn postback(
    config: &DriverConfig,
    request: &IncomingRequest,
    transmission: &Transmission,
    webhook_id: &str,
) -> Result<()> {
    let raw =
        std::str::from_utf8(&request.body).map_err(|_| Error::invalid_signature(&config.name))?;
    serde_json::from_str::<Value>(raw).map_err(|_| Error::invalid_signature(&config.name))?;
    let field = |value: &str| Value::String(value.to_owned()).to_string();
    let body = format!(
        "{{\"auth_algo\":{},\"cert_url\":{},\"transmission_id\":{},\"transmission_sig\":{},\"transmission_time\":{},\"webhook_id\":{},\"webhook_event\":{raw}}}",
        field(&transmission.algorithm),
        field(&transmission.cert_url),
        field(&transmission.id),
        field(&transmission.signature),
        field(&transmission.time),
        field(webhook_id),
    );
    let response = PayPal
        .call(config, |http, token| {
            let body = body.clone();
            async move {
                http.post_raw_json(
                    &format!("{}/v1/notifications/verify-webhook-signature", base(config)),
                    &[("Authorization", format!("Bearer {token}"))],
                    body,
                    true,
                )
                .await
            }
        })
        .await?;
    if text(&response.body, "/verification_status").as_deref() == Some("SUCCESS") {
        Ok(())
    } else {
        Err(Error::invalid_signature(&config.name))
    }
}

/// Cached OAuth tokens, by `(base URL, client id)`.
fn tokens() -> &'static Mutex<HashMap<String, (String, i64)>> {
    static TOKENS: OnceLock<Mutex<HashMap<String, (String, i64)>>> = OnceLock::new();
    TOKENS.get_or_init(|| Mutex::new(HashMap::new()))
}

fn error_fields(body: &Value) -> (Option<String>, Option<String>) {
    (
        first_text(body, &["/details/0/issue", "/name", "/error"]),
        first_text(
            body,
            &["/details/0/description", "/message", "/error_description"],
        ),
    )
}

/// The issue code of a PayPal error response.
fn issue(response: &HttpResponse) -> String {
    first_text(&response.body, &["/details/0/issue", "/name"]).unwrap_or_default()
}

fn payer_action(order: &Value) -> Option<String> {
    order
        .get("links")
        .and_then(Value::as_array)?
        .iter()
        .find(|link| {
            matches!(
                text(link, "/rel").as_deref(),
                Some("payer-action" | "approve")
            )
        })
        .and_then(|link| text(link, "/href"))
}

/// The status of an order (with its first capture, when there is one).
#[must_use]
pub fn order_status(order: &Value) -> PaymentStatus {
    let capture = order.pointer("/purchase_units/0/payments/captures/0");
    if let Some(capture) = capture {
        return capture_status(&text(capture, "/status").unwrap_or_default());
    }
    match text(order, "/status").unwrap_or_default().as_str() {
        "VOIDED" => PaymentStatus::Cancelled,
        _ => PaymentStatus::Pending,
    }
}

/// The status of a capture.
#[must_use]
pub fn capture_status(status: &str) -> PaymentStatus {
    match status {
        "COMPLETED" => PaymentStatus::Paid,
        "DECLINED" | "FAILED" => PaymentStatus::Failed,
        "PARTIALLY_REFUNDED" => PaymentStatus::PartiallyRefunded,
        "REFUNDED" => PaymentStatus::Refunded,
        _ => PaymentStatus::Pending,
    }
}

/// An inquiry from an order.
fn read_order(config: &DriverConfig, order: &Value, payment: &PaymentRef) -> Inquiry {
    let status_name = text(order, "/status").unwrap_or_default();
    let capture = order.pointer("/purchase_units/0/payments/captures/0");
    let mut status = order_status(order);
    let mut raw = status_name.clone();
    if let Some(capture) = capture {
        raw = format!(
            "{status_name}:{}",
            text(capture, "/status").unwrap_or_default()
        );
        if let Some(reason) = text(capture, "/status_details/reason") {
            raw = format!("{raw}:{reason}");
        }
    }
    // An order nobody approved in time is expired.
    if capture.is_none()
        && matches!(
            status_name.as_str(),
            "CREATED" | "PAYER_ACTION_REQUIRED" | "SAVED"
        )
        && let Some(created) =
            text(order, "/create_time").and_then(|t| t.parse::<laravel::time::Timestamp>().ok())
    {
        let limit = config
            .get("expires_in")
            .and_then(|v| v.trim().parse::<i64>().ok())
            .unwrap_or(3 * 3600);
        if crate::now().timestamp().as_second() - created.as_second() > limit {
            status = PaymentStatus::Expired;
        }
    }
    let mut inquiry = Inquiry::new(status, raw);
    inquiry.reference =
        text(order, "/purchase_units/0/custom_id").or_else(|| Some(payment.reference.clone()));
    inquiry.provider_reference = text(order, "/id");
    inquiry.method = Some(PaymentMethod::PayPal);
    if status_name == "APPROVED" && capture.is_none() {
        inquiry.completion = Some(Completion::Capture);
    }
    if let Some(capture) = capture {
        inquiry.transaction_id = text(capture, "/id");
        if matches!(
            status,
            PaymentStatus::Paid | PaymentStatus::PartiallyRefunded | PaymentStatus::Refunded
        ) {
            inquiry.amount = capture.get("amount").and_then(money_of);
            inquiry.settled = capture
                .pointer("/seller_receivable_breakdown/net_amount")
                .and_then(money_of);
        }
        if status == PaymentStatus::PartiallyRefunded || status == PaymentStatus::Refunded {
            let refunded: i64 = order
                .pointer("/purchase_units/0/payments/refunds")
                .and_then(Value::as_array)
                .map(|refunds| {
                    refunds
                        .iter()
                        .filter(|r| text(r, "/status").as_deref() == Some("COMPLETED"))
                        .filter_map(|r| r.get("amount").and_then(money_of))
                        .map(|m| m.minor)
                        .sum()
                })
                .unwrap_or(0);
            if let Some(amount) = &inquiry.amount
                && refunded > 0
            {
                inquiry.refunded = Some(Money::new(refunded, amount.currency.clone()));
            }
        }
    }
    inquiry.payer_country = first_text(
        order,
        &[
            "/payer/address/country_code",
            "/payment_source/paypal/address/country_code",
        ],
    );
    if let Some(vault) = order.pointer("/payment_source/paypal/attributes/vault")
        && text(vault, "/status").as_deref() == Some("VAULTED")
        && let Some(id) = text(vault, "/id")
    {
        let mut card = CardToken::new(id).kind("paypal");
        card.provider_customer = text(vault, "/customer/id");
        inquiry.card = Some(card);
    }
    inquiry.raw = Http::new(config).redact(order);
    inquiry
}

/// PayPal.
#[derive(Debug, Clone, Copy, Default)]
pub struct PayPal;

impl PayPal {
    async fn token(&self, config: &DriverConfig, fresh: bool) -> Result<String> {
        let client_id = config.secret("client_id")?.expose().to_owned();
        let secret = config.secret("client_secret")?;
        // Client ids aren't secret: the cache is keyed by the secret too, so a config with
        // someone else's client id and a wrong secret never borrows their token.
        let key = format!(
            "{}|{client_id}|{}",
            base(config),
            crate::signature::sha256_hex(secret.expose().as_bytes())
        );
        let now = crate::now().timestamp().as_second();
        if !fresh
            && let Some((token, expires)) = tokens()
                .lock()
                .unwrap_or_else(PoisonError::into_inner)
                .get(&key)
                .cloned()
            && expires > now
        {
            return Ok(token);
        }
        let basic = base64::engine::general_purpose::STANDARD
            .encode(format!("{client_id}:{}", secret.expose()));
        let http = Http::new(config);
        let response = http
            .post_form(
                &format!("{}/v1/oauth2/token", base(config)),
                &[("Authorization", format!("Basic {basic}"))],
                &[("grant_type".into(), "client_credentials".into())],
            )
            .await?;
        if response.status == 401 {
            return Err(Error::NotConfigured {
                driver: config.name.clone(),
                missing: "valid client_id/client_secret (PayPal refused them)".into(),
            });
        }
        let response = http.ensure(response, error_fields)?;
        let token = text(&response.body, "/access_token")
            .ok_or_else(|| Error::decode(&config.name, "no access token"))?;
        let lifetime = response
            .body
            .get("expires_in")
            .and_then(Value::as_i64)
            .unwrap_or(3600);
        tokens()
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .insert(key, (token.clone(), now + (lifetime - 300).max(60)));
        Ok(token)
    }

    /// A call with a bearer token; a `401` (PayPal refused before acting) refreshes the token
    /// and retries once.
    async fn call<'a, F, Fut>(&self, config: &'a DriverConfig, send: F) -> Result<HttpResponse>
    where
        F: Fn(Http<'a>, String) -> Fut,
        Fut: std::future::Future<Output = Result<HttpResponse>>,
    {
        let token = self.token(config, false).await?;
        let response = send(Http::new(config), token).await?;
        if response.status != 401 {
            return Ok(response);
        }
        let token = self.token(config, true).await?;
        send(Http::new(config), token).await
    }

    async fn get_order(&self, config: &DriverConfig, id: &str) -> Result<Value> {
        let url = format!("{}/v2/checkout/orders/{id}", base(config));
        let response = self
            .call(config, |http, token| {
                let url = url.clone();
                async move {
                    http.get(&url, &[("Authorization", format!("Bearer {token}"))], &[])
                        .await
                }
            })
            .await?;
        Ok(Http::new(config).ensure(response, error_fields)?.body)
    }

    async fn post(
        &self,
        config: &DriverConfig,
        path: &str,
        body: &Value,
        request_id: String,
    ) -> Result<HttpResponse> {
        let url = format!("{}{path}", base(config));
        self.call(config, |http, token| {
            let url = url.clone();
            let request_id = request_id.clone();
            async move {
                http.post_json(
                    &url,
                    &[
                        ("Authorization", format!("Bearer {token}")),
                        ("PayPal-Request-Id", request_id),
                        ("Prefer", "return=representation".to_owned()),
                    ],
                    body,
                )
                .await
            }
        })
        .await
    }

    fn order_body(config: &DriverConfig, request: &CheckoutRequest) -> Result<Value> {
        let mut unit = json!({
            "reference_id": "default",
            "custom_id": request.reference,
            "invoice_id": request.reference,
            "amount": {
                "currency_code": request.amount.currency.code(),
                "value": amount_value(&request.amount)?,
            },
        });
        if let Some(description) = &request.description {
            unit["description"] = Value::String(description.chars().take(127).collect());
        }
        let mut context = json!({
            "user_action": "PAY_NOW",
            "shipping_preference": "NO_SHIPPING",
            "locale": match request.language {
                Language::Ar => "ar-EG",
                _ => "en-US",
            },
        });
        if let Some(url) = &request.return_url {
            let separator = if url.contains('?') { '&' } else { '?' };
            context["return_url"] = Value::String(url.clone());
            context["cancel_url"] = Value::String(format!("{url}{separator}cancelled=1"));
        }
        if let Some(brand) = config.get("brand_name") {
            context["brand_name"] = Value::String(brand.chars().take(127).collect());
        }
        let mut paypal = json!({ "experience_context": context });
        let save = request
            .options
            .get("save_card")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        if save
            && config
                .get("vault")
                .is_some_and(|v| matches!(v, "true" | "1"))
        {
            let mut attributes = json!({
                "vault": {
                    "store_in_vault": "ON_SUCCESS",
                    "usage_type": "MERCHANT",
                    "customer_type": "CONSUMER",
                    "permit_multiple_payment_tokens": false,
                }
            });
            if let Some(customer) = request
                .options
                .get("provider_customer")
                .and_then(Value::as_str)
            {
                attributes["customer"] = json!({ "id": customer });
            }
            paypal["attributes"] = attributes;
        }
        Ok(json!({
            "intent": "CAPTURE",
            "purchase_units": [unit],
            "payment_source": { "paypal": paypal },
        }))
    }
}

#[async_trait]
impl Gateway for PayPal {
    fn name(&self) -> &'static str {
        "paypal"
    }

    fn config_keys(&self) -> ConfigKeys {
        ConfigKeys::new(
            &["client_id", "client_secret"],
            &[
                "webhook_id",
                "base_url",
                "verify",
                "cert_hosts",
                "webhook_tolerance",
                "accept_simulator",
                "brand_name",
                "expires_in",
                "vault",
                "account_country",
            ],
            &["client_id", "client_secret", "webhook_id"],
        )
    }

    fn capabilities(&self) -> Capabilities {
        Capabilities {
            operations: vec![
                Operation::Checkout,
                Operation::Inquire,
                Operation::Refund,
                Operation::Complete,
                Operation::Webhook,
                Operation::Return,
                Operation::ChargeSavedCard,
            ],
            methods: vec!["paypal"],
            signature_covers_outcome: true,
            signed_timestamp: true,
            partial_refunds: true,
            currencies: CurrencyFacts::currencies(&CURRENCIES)
                .step("HUF", 100)
                .step("TWD", 100),
        }
    }

    async fn checkout(&self, config: &DriverConfig, request: &CheckoutRequest) -> Result<Checkout> {
        let body = Self::order_body(config, request)?;
        let http = Http::new(config);
        let response = self
            .post(
                config,
                "/v2/checkout/orders",
                &body,
                format!("egypay:{}:create", request.reference),
            )
            .await?;
        if issue(&response) == "DUPLICATE_INVOICE_ID" {
            // An order for this reference may already exist: in doubt, never fail over.
            return Err(Error::Provider {
                driver: config.name.clone(),
                status: Some(409),
                code: Some("DUPLICATE_INVOICE_ID".into()),
                message: "PayPal already has an order for this reference".into(),
            });
        }
        let response = http.ensure(response, error_fields)?;
        let order = &response.body;
        let id = text(order, "/id").ok_or_else(|| Error::decode(&config.name, "no order id"))?;
        let url = payer_action(order)
            .ok_or_else(|| Error::decode(&config.name, "no payer-action link"))?;
        Ok(Checkout {
            provider: config.name.clone(),
            reference: request.reference.clone(),
            provider_reference: Some(id),
            status: PaymentStatus::Pending,
            action: CheckoutAction::Redirect { url },
            amount: request.amount.clone(),
            raw_request: http.redact(&body),
            raw_response: http.redact(order),
        })
    }

    async fn inquire(&self, config: &DriverConfig, payment: &PaymentRef) -> Result<Inquiry> {
        let id = payment.require_provider_reference(&config.name)?;
        let order = self.get_order(config, id).await?;
        Ok(read_order(config, &order, payment))
    }

    async fn complete(&self, config: &DriverConfig, payment: &PaymentRef) -> Result<Inquiry> {
        let id = payment.require_provider_reference(&config.name)?;
        let response = self
            .post(
                config,
                &format!("/v2/checkout/orders/{id}/capture"),
                &json!({}),
                format!("egypay:{}:complete", payment.reference),
            )
            .await?;
        if response.successful() {
            return Ok(read_order(config, &response.body, payment));
        }
        let issue = issue(&response);
        match issue.as_str() {
            // Already captured (by an earlier call), or not approved yet: what the order says.
            "ORDER_ALREADY_CAPTURED"
            | "ORDER_NOT_APPROVED"
            | "PAYER_ACTION_REQUIRED"
            | "INSTRUMENT_DECLINED" => self.inquire(config, payment).await,
            "TRANSACTION_REFUSED" | "MAX_NUMBER_OF_PAYMENT_ATTEMPTS_EXCEEDED" => {
                let mut inquiry = Inquiry::new(PaymentStatus::Failed, issue);
                inquiry.provider_reference = Some(id.to_owned());
                inquiry.raw = Http::new(config).redact(&response.body);
                Ok(inquiry)
            }
            // Another request is completing it: in doubt, retried with the same request id.
            "PREVIOUS_REQUEST_IN_PROGRESS"
            | "ORDER_COMPLETION_IN_PROGRESS"
            | "RESOURCE_CONFLICT" => Err(Error::Provider {
                driver: config.name.clone(),
                status: Some(409),
                code: Some(issue),
                message: "PayPal is still completing this order".into(),
            }),
            _ => Err(Http::new(config).provider_error(&response, error_fields)),
        }
    }

    async fn refund(
        &self,
        config: &DriverConfig,
        payment: &PaymentRef,
        request: &RefundRequest,
    ) -> Result<OperationResult> {
        let capture = match payment.transaction_id.clone().filter(|id| !id.is_empty()) {
            Some(id) => id,
            None => {
                let inquiry = self.inquire(config, payment).await?;
                inquiry.transaction_id.ok_or_else(|| Error::InvalidState {
                    reference: payment.reference.clone(),
                    status: "not captured".into(),
                    operation: "refunded".into(),
                })?
            }
        };
        let mut body = json!({
            "amount": {
                "currency_code": request.amount.currency.code(),
                "value": amount_value(&request.amount)?,
            },
            "invoice_id": request.refund_reference,
        });
        if let Some(reason) = &request.reason {
            body["note_to_payer"] = Value::String(reason.chars().take(255).collect());
        }
        let http = Http::new(config);
        let response = self
            .post(
                config,
                &format!("/v2/payments/captures/{capture}/refund"),
                &body,
                format!("egypay:{}:refund", request.refund_reference),
            )
            .await?;
        let response = http.ensure(response, error_fields)?;
        let status = match text(&response.body, "/status").unwrap_or_default().as_str() {
            "COMPLETED" => OperationStatus::Succeeded,
            "FAILED" | "CANCELLED" => OperationStatus::Failed,
            _ => OperationStatus::Pending,
        };
        Ok(OperationResult {
            status,
            provider_id: text(&response.body, "/id"),
            amount: request.amount.clone(),
            raw: http.redact(&response.body),
        })
    }

    async fn charge_saved_card(
        &self,
        _config: &DriverConfig,
        _request: &CheckoutRequest,
        _token: &str,
    ) -> Result<Checkout> {
        Err(Error::InvalidRequest(
            "charge a saved PayPal wallet through its saved card row".into(),
        ))
    }

    async fn charge_saved(
        &self,
        config: &DriverConfig,
        request: &CheckoutRequest,
        card: &CardToken,
    ) -> Result<Checkout> {
        let body = json!({
            "intent": "CAPTURE",
            "purchase_units": [{
                "reference_id": "default",
                "custom_id": request.reference,
                "invoice_id": request.reference,
                "amount": {
                    "currency_code": request.amount.currency.code(),
                    "value": amount_value(&request.amount)?,
                },
            }],
            "payment_source": { "paypal": { "vault_id": card.token } },
        });
        let http = Http::new(config);
        let response = self
            .post(
                config,
                "/v2/checkout/orders",
                &body,
                format!("egypay:{}:create", request.reference),
            )
            .await?;
        let response = http.ensure(response, error_fields)?;
        let order = &response.body;
        let id = text(order, "/id").ok_or_else(|| Error::decode(&config.name, "no order id"))?;
        Ok(Checkout {
            provider: config.name.clone(),
            reference: request.reference.clone(),
            provider_reference: Some(id),
            status: order_status(order),
            action: CheckoutAction::AwaitApproval {
                channel: "paypal".into(),
                qr_code: None,
            },
            amount: request.amount.clone(),
            raw_request: http.redact(&body),
            raw_response: http.redact(order),
        })
    }

    fn parse_webhook(
        &self,
        config: &DriverConfig,
        _request: &IncomingRequest,
    ) -> Result<WebhookEvent> {
        // Verification needs the signing certificate: only the async path verifies.
        Err(Error::Config(format!(
            "{}: PayPal webhooks are verified asynchronously",
            config.name
        )))
    }

    async fn verify_webhook(
        &self,
        config: &DriverConfig,
        request: &IncomingRequest,
        keys: &dyn KeyStore,
    ) -> Result<WebhookEvent> {
        let now = crate::now().timestamp().as_second();
        verify_transmission(config, request, keys, now).await?;
        let event = request.json(&config.name)?;
        let signed_at = request
            .header_value(HEADERS[1])
            .and_then(|t| t.trim().parse::<laravel::time::Timestamp>().ok())
            .map(|t| t.as_second());
        let mut parsed = parse_event(config, &event)?;
        parsed.signed_at = signed_at;
        Ok(parsed)
    }

    fn claims_webhook(&self, request: &IncomingRequest) -> bool {
        HEADERS
            .iter()
            .all(|name| request.header_value(name).is_some())
    }

    fn webhook_tolerance(&self) -> u64 {
        DEFAULT_TOLERANCE
    }

    fn verify_return(
        &self,
        _config: &DriverConfig,
        request: &IncomingRequest,
    ) -> Result<ReturnOutcome> {
        // PayPal returns `?token=<order id>&PayerID=…`, unsigned: it only names the order.
        let fields = request.fields();
        Ok(ReturnOutcome {
            reference: None,
            provider_reference: fields.get("token").filter(|id| !id.is_empty()).cloned(),
            verified: false,
        })
    }
}

/// The capture id in a refund's `up` link.
fn capture_of_refund(resource: &Value) -> Option<String> {
    resource
        .get("links")
        .and_then(Value::as_array)?
        .iter()
        .filter(|link| text(link, "/rel").as_deref() == Some("up"))
        .filter_map(|link| text(link, "/href"))
        .find_map(|href| {
            href.split("/captures/")
                .nth(1)
                .map(|rest| rest.trim_end_matches('/').to_owned())
        })
}

/// Normalise a verified event.
fn parse_event(config: &DriverConfig, event: &Value) -> Result<WebhookEvent> {
    let id = text(event, "/id").unwrap_or_default();
    let kind_name = text(event, "/event_type").unwrap_or_default();
    let resource = event.get("resource").unwrap_or(&Value::Null);
    let (kind, status) = match kind_name.as_str() {
        "PAYMENT.CAPTURE.COMPLETED" => (WebhookKind::Payment, PaymentStatus::Paid),
        "PAYMENT.CAPTURE.DECLINED" | "PAYMENT.CAPTURE.DENIED" => {
            (WebhookKind::Payment, PaymentStatus::Failed)
        }
        "PAYMENT.CAPTURE.REFUNDED" => (WebhookKind::Refund, PaymentStatus::PartiallyRefunded),
        "PAYMENT.REFUND.PENDING" | "PAYMENT.REFUND.FAILED" => {
            (WebhookKind::Refund, PaymentStatus::Paid)
        }
        "PAYMENT.CAPTURE.REVERSED" => (WebhookKind::Dispute, PaymentStatus::Paid),
        name if name.starts_with("CUSTOMER.DISPUTE.") => {
            (WebhookKind::Dispute, PaymentStatus::Paid)
        }
        // CHECKOUT.ORDER.APPROVED (a completion), PAYMENT.CAPTURE.PENDING and the rest.
        _ => (WebhookKind::Payment, PaymentStatus::Pending),
    };
    let mut parsed = WebhookEvent::new(
        &config.name,
        status,
        kind_name.clone(),
        format!("paypal:{id}"),
    );
    parsed.kind = kind;
    match kind_name.as_str() {
        "CHECKOUT.ORDER.APPROVED" => {
            parsed.provider_reference = text(resource, "/id");
            parsed.reference = text(resource, "/purchase_units/0/custom_id");
            parsed.completion = Some(Completion::Capture);
            parsed.payer_country = text(resource, "/payer/address/country_code");
        }
        // A reversal's resource is a refund (PayPal took the money back), like a refund's.
        "PAYMENT.CAPTURE.REVERSED" => {
            parsed.transaction_id = capture_of_refund(resource);
            parsed.reference = text(resource, "/custom_id");
            let mut dispute = Dispute::new(text(resource, "/id").unwrap_or_default(), "reversed");
            dispute.reason = first_text(resource, &["/status_details/reason", "/note_to_payer"]);
            parsed.dispute = Some(dispute);
            parsed.amount = resource.get("amount").and_then(money_of);
        }
        name if name.starts_with("CUSTOMER.DISPUTE.") => {
            parsed.transaction_id =
                text(resource, "/disputed_transactions/0/seller_transaction_id");
            let mut dispute = Dispute::new(
                text(resource, "/dispute_id").unwrap_or_default(),
                text(resource, "/status").unwrap_or_default(),
            );
            dispute.reason = text(resource, "/reason");
            parsed.dispute = Some(dispute);
        }
        _ if kind == WebhookKind::Refund => {
            parsed.transaction_id = capture_of_refund(resource);
            parsed.reference = text(resource, "/custom_id");
            parsed.amount = resource.get("amount").and_then(money_of);
        }
        name if name.starts_with("PAYMENT.CAPTURE.") => {
            parsed.transaction_id = text(resource, "/id");
            parsed.provider_reference = text(resource, "/supplementary_data/related_ids/order_id");
            parsed.reference = text(resource, "/custom_id");
            if status == PaymentStatus::Paid {
                parsed.amount = resource.get("amount").and_then(money_of);
            }
        }
        _ => {}
    }
    parsed.method = Some(PaymentMethod::PayPal);
    parsed.raw = crate::secret::redacted(event, &config.secret_values());
    Ok(parsed)
}

#[cfg(test)]
mod tests {
    use super::*;

    fn parse(kind: &str, resource: &Value) -> WebhookEvent {
        parse_event(
            &DriverConfig::new("paypal"),
            &json!({"id": "WH-1", "event_type": kind, "resource": resource}),
        )
        .unwrap()
    }

    #[test]
    fn events_map_to_kinds() {
        let up =
            json!([{"rel": "up", "href": "https://api-m.paypal.com/v2/payments/captures/CAP1"}]);
        let approved = parse(
            "CHECKOUT.ORDER.APPROVED",
            &json!({"id": "O1", "purchase_units": [{"custom_id": "pay_x"}]}),
        );
        assert_eq!(approved.completion, Some(Completion::Capture));
        assert_eq!(approved.status, PaymentStatus::Pending);
        assert_eq!(approved.provider_reference.as_deref(), Some("O1"));
        let paid = parse(
            "PAYMENT.CAPTURE.COMPLETED",
            &json!({"id": "CAP1", "custom_id": "pay_x",
                "amount": {"currency_code": "USD", "value": "1.00"},
                "supplementary_data": {"related_ids": {"order_id": "O1"}}}),
        );
        assert_eq!(paid.kind, WebhookKind::Payment);
        assert_eq!(paid.transaction_id.as_deref(), Some("CAP1"));
        assert_eq!(paid.amount, Some(Money::new(100, Currency::USD)));
        let refunded = parse(
            "PAYMENT.CAPTURE.REFUNDED",
            &json!({"id": "R1", "amount": {"currency_code": "USD", "value": "0.50"}, "links": up}),
        );
        assert_eq!(refunded.kind, WebhookKind::Refund);
        assert_eq!(refunded.transaction_id.as_deref(), Some("CAP1"));
        let reversed = parse(
            "PAYMENT.CAPTURE.REVERSED",
            &json!({"id": "R2", "amount": {"currency_code": "USD", "value": "1.00"}, "links": up}),
        );
        assert_eq!(reversed.kind, WebhookKind::Dispute);
        assert_eq!(reversed.transaction_id.as_deref(), Some("CAP1"));
        assert_eq!(reversed.dispute.unwrap().id, "R2");
        let declined = parse("PAYMENT.CAPTURE.DECLINED", &json!({"id": "CAP1"}));
        assert_eq!(declined.status, PaymentStatus::Failed);
    }

    #[test]
    fn amounts_render_with_paypals_digits() {
        assert_eq!(
            amount_value(&Money::new(20_73, Currency::USD)).unwrap(),
            "20.73"
        );
        let jpy = Money::new(500, Currency::new("JPY").unwrap());
        assert_eq!(amount_value(&jpy).unwrap(), "500");
        let huf = Money::new(150_000, Currency::new("HUF").unwrap());
        assert_eq!(amount_value(&huf).unwrap(), "1500");
        let odd = Money::new(150_050, Currency::new("HUF").unwrap());
        assert!(amount_value(&odd).is_err());
        assert!(amount_value(&Money::egp(100_00)).is_err());
        assert_eq!(
            money_of(&json!({"currency_code": "USD", "value": "20.73"})),
            Some(Money::new(20_73, Currency::USD))
        );
    }

    #[test]
    fn the_crc_and_message_match_the_reference() {
        assert_eq!(crc32(b"123456789"), 3_421_780_262);
        assert_eq!(crc32(b"{}"), 2_745_614_147);
        assert_eq!(crc32(b"{\"a\":1}\n"), 1_961_403_206);
        assert_eq!(
            signed_message("id", "2026-12-18T10:00:00Z", "WH", b"{}"),
            "id|2026-12-18T10:00:00Z|WH|2745614147"
        );
    }

    #[test]
    fn only_paypals_certificate_urls_are_fetched() {
        let sandbox = vec!["api.sandbox.paypal.com".to_owned()];
        assert_eq!(
            trusted_cert_url(
                "https://api.sandbox.paypal.com/v1/notifications/certs/CERT-360caa42-fca2a594-1d93a270",
                &sandbox
            )
            .as_deref(),
            Some("https://api.sandbox.paypal.com/v1/notifications/certs/CERT-360caa42-fca2a594-1d93a270")
        );
        for bad in [
            "http://api.sandbox.paypal.com/v1/notifications/certs/CERT-1",
            "https://api.paypal.com/v1/notifications/certs/CERT-1",
            "https://api.sandbox.paypal.com.evil.example/v1/notifications/certs/CERT-1",
            "https://evil.example/v1/notifications/certs/CERT-1",
            "https://api.sandbox.paypal.com:8443/v1/notifications/certs/CERT-1",
            "https://api.sandbox.paypal.com/v1/notifications/certs/CERT-1?x=1",
            "https://api.sandbox.paypal.com/v1/notifications/certs/CERT-../x",
            "https://api.sandbox.paypal.com/v1/oauth2/token",
            "https://user@api.sandbox.paypal.com/v1/notifications/certs/CERT-1",
        ] {
            assert_eq!(trusted_cert_url(bad, &sandbox), None, "{bad}");
        }
    }

    #[test]
    fn orders_map_to_statuses_and_completion() {
        let config = DriverConfig::new("paypal");
        let payment = PaymentRef::new("pay_x", Money::new(20_73, Currency::USD));
        let approved = json!({"id": "5O1", "status": "APPROVED",
            "purchase_units": [{"custom_id": "pay_x"}],
            "payer": {"address": {"country_code": "DE"}}});
        let inquiry = read_order(&config, &approved, &payment);
        assert_eq!(inquiry.status, PaymentStatus::Pending);
        assert_eq!(inquiry.completion, Some(Completion::Capture));
        assert_eq!(inquiry.payer_country.as_deref(), Some("DE"));
        let captured = json!({"id": "5O1", "status": "COMPLETED", "purchase_units": [{
            "custom_id": "pay_x", "payments": {"captures": [{"id": "CAP1", "status": "COMPLETED",
            "amount": {"currency_code": "USD", "value": "20.73"},
            "seller_receivable_breakdown": {"net_amount": {"currency_code": "USD", "value": "19.70"}}}]}}]});
        let inquiry = read_order(&config, &captured, &payment);
        assert_eq!(inquiry.status, PaymentStatus::Paid);
        assert_eq!(inquiry.completion, None);
        assert_eq!(inquiry.transaction_id.as_deref(), Some("CAP1"));
        assert_eq!(inquiry.amount, Some(Money::new(20_73, Currency::USD)));
        assert_eq!(inquiry.settled, Some(Money::new(19_70, Currency::USD)));
        let pending = json!({"id": "5O1", "status": "COMPLETED", "purchase_units": [{
            "payments": {"captures": [{"id": "CAP1", "status": "PENDING",
            "status_details": {"reason": "RECEIVING_PREFERENCE_MANDATES_MANUAL_ACTION"}}]}}]});
        let inquiry = read_order(&config, &pending, &payment);
        assert_eq!(inquiry.status, PaymentStatus::Pending);
        assert!(inquiry.raw_status.contains("RECEIVING_PREFERENCE"));
        let old = json!({"id": "5O1", "status": "PAYER_ACTION_REQUIRED",
            "create_time": "2020-01-01T00:00:00Z"});
        assert_eq!(
            read_order(&config, &old, &payment).status,
            PaymentStatus::Expired
        );
    }
}
