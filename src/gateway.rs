//! The interface every payment provider implements.

use std::collections::BTreeMap;

use async_trait::async_trait;
use serde::{Deserialize, Serialize};
use serde_json::Value;

use crate::checkout::{Checkout, CheckoutRequest};
use crate::config::DriverConfig;
use crate::error::{Error, Operation, Result};
use crate::method::PaymentMethod;
use crate::money::Money;
use crate::status::PaymentStatus;

/// The credential and option keys a driver reads (`EGYPAY_<DRIVER>_<KEY>`).
#[derive(Debug, Clone, Copy, Default)]
#[non_exhaustive]
pub struct ConfigKeys {
    /// Secret keys.
    pub secrets: &'static [&'static str],
    /// Non-secret keys.
    pub options: &'static [&'static str],
    /// Keys without which the driver can't work.
    pub required: &'static [&'static str],
}

impl ConfigKeys {
    /// Declare the keys.
    #[must_use]
    pub const fn new(
        secrets: &'static [&'static str],
        options: &'static [&'static str],
        required: &'static [&'static str],
    ) -> Self {
        Self {
            secrets,
            options,
            required,
        }
    }

    /// The required keys missing from `config`.
    #[must_use]
    pub fn missing(&self, config: &DriverConfig) -> Vec<&'static str> {
        self.required
            .iter()
            .copied()
            .filter(|key| {
                if self.secrets.contains(key) {
                    config.secret(key).is_err()
                } else {
                    config.get(key).is_none()
                }
            })
            .collect()
    }
}

/// What a driver can do.
#[derive(Debug, Clone, Serialize)]
#[non_exhaustive]
pub struct Capabilities {
    /// Operations with a provider API.
    pub operations: Vec<Operation>,
    /// Methods the provider offers (kinds, see [`PaymentMethod::kind`]).
    pub methods: Vec<&'static str>,
    /// Whether the webhook signature covers both the payment's status and its amount. When it
    /// doesn't, a verified webhook is only a hint: the payments layer confirms with
    /// [`Gateway::inquire`] before settling.
    pub signature_covers_outcome: bool,
    /// Whether webhooks carry a signed timestamp (checked against the tolerance).
    pub signed_timestamp: bool,
    /// Whether refunds may be partial.
    pub partial_refunds: bool,
    /// The currencies, minimums and amount steps the provider documents (empty: no limits
    /// known, any currency the account takes).
    pub currencies: CurrencyFacts,
}

/// What a provider documents about currencies.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct CurrencyFacts {
    /// The presentment currencies it takes (`None`: not stated; any the account takes).
    pub currencies: Option<Vec<String>>,
    /// Documented minimum charge per currency, in minor units.
    pub minimums: BTreeMap<String, i64>,
    /// Amounts in these currencies must be a multiple of the step (minor units).
    pub granularity: BTreeMap<String, i64>,
    /// Methods only available in some currencies.
    pub method_currencies: BTreeMap<String, Vec<String>>,
}

impl CurrencyFacts {
    /// Facts with a currency list.
    #[must_use]
    pub fn currencies(list: &[&str]) -> Self {
        Self {
            currencies: Some(list.iter().map(|c| (*c).to_owned()).collect()),
            ..Self::default()
        }
    }

    /// Add a documented minimum.
    #[must_use]
    pub fn minimum(mut self, currency: &str, minor: i64) -> Self {
        self.minimums.insert(currency.to_owned(), minor);
        self
    }

    /// Add an amount step.
    #[must_use]
    pub fn step(mut self, currency: &str, minor: i64) -> Self {
        self.granularity.insert(currency.to_owned(), minor);
        self
    }

    /// Restrict a method to some currencies.
    #[must_use]
    pub fn method_in(mut self, method: &str, currencies: &[&str]) -> Self {
        self.method_currencies.insert(
            method.to_owned(),
            currencies.iter().map(|c| (*c).to_owned()).collect(),
        );
        self
    }
}

impl Capabilities {
    /// Whether `operation` is supported.
    #[must_use]
    pub fn supports(&self, operation: Operation) -> bool {
        self.operations.contains(&operation)
    }
}

/// The identifiers of an existing payment, for inquiries, refunds and voids.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct PaymentRef {
    /// Your reference.
    pub reference: String,
    /// The provider's payment/order/session id.
    pub provider_reference: Option<String>,
    /// The provider's transaction id (needed for refunds by some providers).
    pub transaction_id: Option<String>,
    /// The original amount.
    pub amount: Money,
    /// The customer the card should be saved for, when the payment asked to save it (a driver
    /// that can only learn the saved token by asking the provider reads it from here).
    #[serde(default)]
    pub save_card_for: Option<String>,
}

impl PaymentRef {
    /// A reference to a payment.
    #[must_use]
    pub fn new(reference: impl Into<String>, amount: Money) -> Self {
        Self {
            reference: reference.into(),
            provider_reference: None,
            transaction_id: None,
            amount,
            save_card_for: None,
        }
    }

    /// Mark the payment as one that asked to save the card for `customer`.
    #[must_use]
    pub fn save_card_for(mut self, customer: impl Into<String>) -> Self {
        self.save_card_for = Some(customer.into());
        self
    }

    /// Set the provider's payment id.
    #[must_use]
    pub fn provider_reference(mut self, id: impl Into<String>) -> Self {
        self.provider_reference = Some(id.into());
        self
    }

    /// Set the provider's transaction id.
    #[must_use]
    pub fn transaction_id(mut self, id: impl Into<String>) -> Self {
        self.transaction_id = Some(id.into());
        self
    }

    /// The provider reference.
    ///
    /// # Errors
    ///
    /// [`Error::InvalidRequest`] when unknown.
    pub fn require_provider_reference(&self, driver: &str) -> Result<&str> {
        self.provider_reference.as_deref().ok_or_else(|| {
            Error::InvalidRequest(format!(
                "`{driver}` needs the provider's payment id for `{}`",
                self.reference
            ))
        })
    }

    /// The provider transaction id.
    ///
    /// # Errors
    ///
    /// [`Error::InvalidRequest`] when unknown (no webhook or inquiry reported it yet).
    pub fn require_transaction_id(&self, driver: &str) -> Result<&str> {
        self.transaction_id.as_deref().ok_or_else(|| {
            Error::InvalidRequest(format!(
                "`{driver}` needs the provider's transaction id for `{}`; inquire the payment first",
                self.reference
            ))
        })
    }
}

/// The provider's view of a payment.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct Inquiry {
    /// Normalised status.
    pub status: PaymentStatus,
    /// The provider's own status text.
    pub raw_status: String,
    /// Your reference, when the provider returns it.
    pub reference: Option<String>,
    /// The provider's payment id.
    pub provider_reference: Option<String>,
    /// The provider's transaction id.
    pub transaction_id: Option<String>,
    /// The amount the provider reports, when it does.
    pub amount: Option<Money>,
    /// The amount refunded so far, when reported.
    pub refunded: Option<Money>,
    /// How it was paid, when reported.
    pub method: Option<PaymentMethod>,
    /// The card the provider saved for later charges, when the checkout asked for it.
    pub card: Option<CardToken>,
    /// The payer approved the payment and the merchant must complete it (PayPal: capture the
    /// approved order) before it is paid.
    #[serde(default)]
    pub completion: Option<Completion>,
    /// The country of the card or account that paid, when the provider reports it.
    #[serde(default)]
    pub payer_country: Option<String>,
    /// What the merchant receives, in the settlement currency, when reported.
    #[serde(default)]
    pub settled: Option<Money>,
    /// What the customer paid in their own currency, when the provider converted for them
    /// (informational: never used to settle).
    pub customer_paid: Option<Money>,
    /// The provider's response, redacted.
    pub raw: Value,
}

/// A step the merchant must take before a payer-approved payment is paid.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
#[non_exhaustive]
pub enum Completion {
    /// Capture the approved order.
    Capture,
}

/// A card a provider saved for later charges.
#[derive(Clone, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct CardToken {
    /// The provider's token. Treat it as a secret: it is stored encrypted.
    pub token: String,
    /// The last four digits.
    pub last_four: Option<String>,
    /// The brand (`visa`, `mastercard`, `meeza`, …).
    pub brand: Option<String>,
    /// Expiry month (1–12).
    pub expiry_month: Option<u8>,
    /// Expiry year (four digits).
    pub expiry_year: Option<u16>,
    /// The provider's customer the instrument belongs to (Stripe `cus_…`, a PayPal vault
    /// customer), needed to charge it later.
    #[serde(default)]
    pub provider_customer: Option<String>,
    /// `card`, or another saved instrument kind (`paypal`).
    #[serde(default = "card_kind")]
    pub kind: String,
}

fn card_kind() -> String {
    "card".into()
}

impl CardToken {
    /// A token with nothing else known.
    #[must_use]
    pub fn new(token: impl Into<String>) -> Self {
        Self {
            token: token.into(),
            last_four: None,
            brand: None,
            expiry_month: None,
            expiry_year: None,
            provider_customer: None,
            kind: card_kind(),
        }
    }

    /// Set the provider's customer.
    #[must_use]
    pub fn provider_customer(mut self, customer: impl Into<String>) -> Self {
        self.provider_customer = Some(customer.into());
        self
    }

    /// Set the instrument kind.
    #[must_use]
    pub fn kind(mut self, kind: impl Into<String>) -> Self {
        self.kind = kind.into();
        self
    }

    /// Set the last four digits.
    #[must_use]
    pub fn last_four(mut self, digits: impl Into<String>) -> Self {
        self.last_four = Some(digits.into());
        self
    }

    /// Set the brand.
    #[must_use]
    pub fn brand(mut self, brand: impl Into<String>) -> Self {
        self.brand = Some(brand.into());
        self
    }
}

impl std::fmt::Debug for CardToken {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("CardToken")
            .field("token", &"[redacted]")
            .field("last_four", &self.last_four)
            .field("brand", &self.brand)
            .field("kind", &self.kind)
            .finish_non_exhaustive()
    }
}

impl Inquiry {
    /// An inquiry result with a status and nothing else.
    #[must_use]
    pub fn new(status: PaymentStatus, raw_status: impl Into<String>) -> Self {
        Self {
            status,
            raw_status: raw_status.into(),
            reference: None,
            provider_reference: None,
            transaction_id: None,
            amount: None,
            refunded: None,
            method: None,
            card: None,
            completion: None,
            payer_country: None,
            settled: None,
            customer_paid: None,
            raw: Value::Null,
        }
    }
}

/// A refund (or void, or capture) request.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct RefundRequest {
    /// How much. The payments layer always fills this (the remaining amount for a full refund).
    pub amount: Money,
    /// Why (some providers require a reason).
    pub reason: Option<String>,
    /// Your id for this refund, unique per payment (makes retries safe).
    pub refund_reference: String,
}

impl RefundRequest {
    /// Refund `amount`.
    #[must_use]
    pub fn new(amount: Money) -> Self {
        Self {
            amount,
            reason: None,
            refund_reference: crate::checkout::new_reference().replacen("pay_", "ref_", 1),
        }
    }

    /// Set the reason.
    #[must_use]
    pub fn reason(mut self, reason: impl Into<String>) -> Self {
        self.reason = Some(reason.into());
        self
    }

    /// Use your own refund reference. It is the refund's idempotency key: refunding again with
    /// the same reference returns the first refund (or a conflict when the amount differs).
    #[must_use]
    pub fn refund_reference(mut self, reference: impl Into<String>) -> Self {
        self.refund_reference = reference.into();
        self
    }
}

/// The outcome of a refund, void or capture call.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
#[non_exhaustive]
pub enum OperationStatus {
    /// Done.
    Succeeded,
    /// Accepted, the result comes later (webhook or inquiry).
    Pending,
    /// Refused.
    Failed,
}

impl OperationStatus {
    /// The snake-case name.
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Succeeded => "succeeded",
            Self::Pending => "pending",
            Self::Failed => "failed",
        }
    }
}

/// What the provider said about a refund, void or capture.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct OperationResult {
    /// The outcome.
    pub status: OperationStatus,
    /// The provider's id for the operation.
    pub provider_id: Option<String>,
    /// The amount.
    pub amount: Money,
    /// The provider's response, redacted.
    pub raw: Value,
}

/// An HTTP request a provider sent us, as received: method, lower-cased headers, query pairs
/// and the raw body bytes (signatures are computed over those exact bytes).
#[derive(Debug, Clone, Default)]
#[non_exhaustive]
pub struct IncomingRequest {
    /// `GET` or `POST`.
    pub method: String,
    /// Headers, names lower-cased.
    pub headers: BTreeMap<String, String>,
    /// Query parameters in order (decoded).
    pub query: Vec<(String, String)>,
    /// The raw body.
    pub body: Vec<u8>,
}

impl IncomingRequest {
    /// A `POST` with a body.
    #[must_use]
    pub fn post(body: impl Into<Vec<u8>>) -> Self {
        Self {
            method: "POST".into(),
            body: body.into(),
            ..Self::default()
        }
    }

    /// A `GET` with a query string (`a=1&b=2`).
    #[must_use]
    pub fn get(query: &str) -> Self {
        Self {
            method: "GET".into(),
            query: form_urlencoded::parse(query.trim_start_matches('?').as_bytes())
                .into_owned()
                .collect(),
            ..Self::default()
        }
    }

    /// Add a header.
    #[must_use]
    pub fn header(mut self, name: &str, value: impl Into<String>) -> Self {
        self.headers.insert(name.to_ascii_lowercase(), value.into());
        self
    }

    /// Add a query parameter.
    #[must_use]
    pub fn query_param(mut self, name: &str, value: impl Into<String>) -> Self {
        self.query.push((name.to_owned(), value.into()));
        self
    }

    /// A header value.
    #[must_use]
    pub fn header_value(&self, name: &str) -> Option<&str> {
        self.headers
            .get(&name.to_ascii_lowercase())
            .map(String::as_str)
    }

    /// The first query parameter with this name.
    #[must_use]
    pub fn query_value(&self, name: &str) -> Option<&str> {
        self.query
            .iter()
            .find(|(key, _)| key == name)
            .map(|(_, value)| value.as_str())
    }

    /// The body parsed as JSON.
    ///
    /// # Errors
    ///
    /// [`Error::Decode`] when it isn't JSON.
    pub fn json(&self, driver: &str) -> Result<Value> {
        serde_json::from_slice(&self.body).map_err(|error| {
            Error::decode(driver, format!("the callback body is not JSON: {error}"))
        })
    }

    /// The body parsed as a URL-encoded form, in order.
    #[must_use]
    pub fn form(&self) -> Vec<(String, String)> {
        form_urlencoded::parse(&self.body).into_owned().collect()
    }

    /// The fields of a callback that may come as JSON, a form or a query string: JSON object
    /// fields (strings kept, other values as JSON text), else form fields, else the query.
    #[must_use]
    pub fn fields(&self) -> BTreeMap<String, String> {
        if let Ok(Value::Object(map)) = serde_json::from_slice::<Value>(&self.body) {
            return map
                .into_iter()
                .map(|(key, value)| (key, value_text(&value)))
                .collect();
        }
        let form = self.form();
        if !form.is_empty() && self.method.eq_ignore_ascii_case("POST") {
            return form.into_iter().collect();
        }
        self.query.iter().cloned().collect()
    }
}

/// A JSON value as the text providers sign: strings bare, `null` empty, others as JSON.
#[must_use]
pub fn value_text(value: &Value) -> String {
    match value {
        Value::String(text) => text.clone(),
        Value::Null => String::new(),
        other => other.to_string(),
    }
}

/// What a webhook is about.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
#[non_exhaustive]
pub enum WebhookKind {
    /// A payment's status.
    Payment,
    /// A refund.
    Refund,
    /// A void.
    Void,
    /// A dispute, chargeback or reversal was opened or changed (Stripe `charge.dispute.*`,
    /// PayPal `PAYMENT.CAPTURE.REVERSED`/`CUSTOMER.DISPUTE.*`).
    Dispute,
}

/// A verified webhook, normalised.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct WebhookEvent {
    /// The driver config name.
    pub provider: String,
    /// What it is about.
    pub kind: WebhookKind,
    /// Your reference, when the payload carries it.
    pub reference: Option<String>,
    /// The provider's payment id.
    pub provider_reference: Option<String>,
    /// The provider's transaction id.
    pub transaction_id: Option<String>,
    /// The status the payload reports.
    pub status: PaymentStatus,
    /// The provider's status text.
    pub raw_status: String,
    /// The amount the payload reports (for a refund: the refunded amount).
    pub amount: Option<Money>,
    /// How it was paid.
    pub method: Option<PaymentMethod>,
    /// A key unique to this event at this provider (the provider's event/transaction id plus
    /// status, or a hash of the body). Replays of the same event share it.
    pub event_key: String,
    /// The signed timestamp, as Unix seconds, when the provider signs one.
    pub signed_at: Option<i64>,
    /// The card the provider saved, when the payment asked for it and the signature covers it.
    pub card: Option<CardToken>,
    /// The payer approved and the merchant must complete the payment.
    #[serde(default)]
    pub completion: Option<Completion>,
    /// The country of the card or account that paid, when the payload reports it.
    #[serde(default)]
    pub payer_country: Option<String>,
    /// For a dispute: the provider's dispute id and state.
    #[serde(default)]
    pub dispute: Option<Dispute>,
    /// The payload, redacted.
    pub raw: Value,
}

/// A dispute, chargeback or reversal.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct Dispute {
    /// The provider's id.
    pub id: String,
    /// The provider's state (`needs_response`, `won`, `lost`, `reversed`, …).
    pub state: String,
    /// The reason the payer gave, when reported.
    pub reason: Option<String>,
}

impl Dispute {
    /// A dispute.
    #[must_use]
    pub fn new(id: impl Into<String>, state: impl Into<String>) -> Self {
        Self {
            id: id.into(),
            state: state.into(),
            reason: None,
        }
    }
}

impl WebhookEvent {
    /// An event with the required fields; fill the rest by assignment.
    #[must_use]
    pub fn new(
        provider: &str,
        status: PaymentStatus,
        raw_status: impl Into<String>,
        event_key: impl Into<String>,
    ) -> Self {
        Self {
            provider: provider.to_owned(),
            kind: WebhookKind::Payment,
            reference: None,
            provider_reference: None,
            transaction_id: None,
            status,
            raw_status: raw_status.into(),
            amount: None,
            method: None,
            event_key: event_key.into(),
            signed_at: None,
            card: None,
            completion: None,
            payer_country: None,
            dispute: None,
            raw: Value::Null,
        }
    }
}

/// A payment method the provider itself lists for an amount (MyFatoorah's `InitiatePayment`),
/// with the charge the provider adds for the customer.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct ProviderMethod {
    /// The method to select it with (as [`Selection::method`](crate::Selection::method)).
    pub method: PaymentMethod,
    /// The provider's code for it (`vm`, `ap`, `kn`, …).
    pub code: String,
    /// The provider's name for it.
    pub label: String,
    /// The provider's service charge for it (the customer pays it only when `total` is more
    /// than the amount; otherwise the merchant does).
    pub service_charge: Money,
    /// What the customer pays through it, as the provider computes it.
    pub total: Money,
    /// The provider's logo for it.
    pub image_url: Option<String>,
}

impl ProviderMethod {
    /// A listed method.
    #[must_use]
    pub fn new(
        method: PaymentMethod,
        code: impl Into<String>,
        label: impl Into<String>,
        service_charge: Money,
        total: Money,
    ) -> Self {
        Self {
            method,
            code: code.into(),
            label: label.into(),
            service_charge,
            total,
            image_url: None,
        }
    }
}

/// The browser return (redirect) after a payment, after verification where the provider signs it.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct ReturnOutcome {
    /// Your reference, when the return carries it.
    pub reference: Option<String>,
    /// The provider's payment id, when the return carries it.
    pub provider_reference: Option<String>,
    /// Whether the provider signed the return and the signature was valid. Even then the
    /// payments layer settles only from an inquiry, never from the return itself.
    pub verified: bool,
}

/// The HTTP response a provider expects after a webhook.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub struct WebhookAck {
    /// Status code.
    pub status: u16,
    /// Content type.
    pub content_type: &'static str,
    /// Body.
    pub body: String,
}

impl Default for WebhookAck {
    fn default() -> Self {
        Self {
            status: 200,
            content_type: "application/json",
            body: r#"{"received":true}"#.into(),
        }
    }
}

/// A payment provider.
///
/// Every operation exists on every driver; one the provider has no API for returns
/// [`Error::Unsupported`]. Drivers are stateless: the resolved [`DriverConfig`] (credentials,
/// mode, options) is passed to every call, so one driver instance serves every tenant.
#[async_trait]
pub trait Gateway: Send + Sync + 'static {
    /// The driver name (`paymob`, `fawry`, ...).
    fn name(&self) -> &'static str;

    /// The credentials and options it reads.
    fn config_keys(&self) -> ConfigKeys;

    /// What it can do.
    fn capabilities(&self) -> Capabilities;

    /// Start a payment.
    async fn checkout(&self, config: &DriverConfig, request: &CheckoutRequest) -> Result<Checkout>;

    /// Ask the provider for a payment's current state.
    async fn inquire(&self, config: &DriverConfig, payment: &PaymentRef) -> Result<Inquiry>;

    /// Refund part or all of a paid payment.
    async fn refund(
        &self,
        _config: &DriverConfig,
        _payment: &PaymentRef,
        _request: &RefundRequest,
    ) -> Result<OperationResult> {
        Err(Error::unsupported(self.name(), Operation::Refund))
    }

    /// Void an authorised or same-day payment.
    async fn void(&self, _config: &DriverConfig, _payment: &PaymentRef) -> Result<OperationResult> {
        Err(Error::unsupported(self.name(), Operation::Void))
    }

    /// Capture an authorised payment.
    async fn capture(
        &self,
        _config: &DriverConfig,
        _payment: &PaymentRef,
        _amount: &Money,
    ) -> Result<OperationResult> {
        Err(Error::unsupported(self.name(), Operation::Capture))
    }

    /// Cancel an unpaid reference code or order.
    async fn cancel(
        &self,
        _config: &DriverConfig,
        _payment: &PaymentRef,
    ) -> Result<OperationResult> {
        Err(Error::unsupported(self.name(), Operation::Cancel))
    }

    /// Charge a card saved by an earlier payment (`token` from [`CardToken::token`]). The
    /// checkout may still need the customer (3-D Secure), like any other.
    async fn charge_saved_card(
        &self,
        _config: &DriverConfig,
        _request: &CheckoutRequest,
        _token: &str,
    ) -> Result<Checkout> {
        Err(Error::unsupported(self.name(), Operation::ChargeSavedCard))
    }

    /// Charge a saved instrument with everything stored about it (the provider customer it
    /// belongs to, its kind). The default passes the token to
    /// [`charge_saved_card`](Self::charge_saved_card).
    async fn charge_saved(
        &self,
        config: &DriverConfig,
        request: &CheckoutRequest,
        card: &CardToken,
    ) -> Result<Checkout> {
        self.charge_saved_card(config, request, &card.token).await
    }

    /// Complete a payment the payer approved ([`Completion`] on an inquiry or webhook): PayPal
    /// captures the approved order. Called at most once per attempt by the payments layer (a
    /// conditional claim), outside transactions, never for an intent already paid. Must use a
    /// deterministic idempotency key so a retry after a timeout can't complete twice. Returns
    /// the provider's view afterwards.
    async fn complete(&self, _config: &DriverConfig, _payment: &PaymentRef) -> Result<Inquiry> {
        Err(Error::unsupported(self.name(), Operation::Complete))
    }

    /// The methods the provider itself lists for `amount`, with its own customer charges, for
    /// the payment picker. Empty (the default) when the provider has no such call: the picker
    /// then lists [`Capabilities::methods`].
    async fn provider_methods(
        &self,
        _config: &DriverConfig,
        _amount: &Money,
    ) -> Result<Vec<ProviderMethod>> {
        Ok(Vec::new())
    }

    /// Verify a webhook's signature over the raw request and normalise it.
    ///
    /// Implementations must fail closed: [`Error::MissingSignature`] when there is no signature,
    /// [`Error::InvalidSignature`] when it doesn't match, [`Error::NotConfigured`] when the
    /// secret is missing. Never return an event that wasn't verified.
    fn parse_webhook(
        &self,
        config: &DriverConfig,
        request: &IncomingRequest,
    ) -> Result<WebhookEvent>;

    /// Verify a webhook, possibly with I/O (PayPal fetches its signing certificate through
    /// `keys`). The default is [`parse_webhook`](Self::parse_webhook). The same fail-closed rules
    /// apply; a key that can't be fetched is [`Error::Http`] (the provider retries), never an
    /// accepted event.
    async fn verify_webhook(
        &self,
        config: &DriverConfig,
        request: &IncomingRequest,
        keys: &dyn crate::keys::KeyStore,
    ) -> Result<WebhookEvent> {
        let _ = keys;
        self.parse_webhook(config, request)
    }

    /// A cheap pre-filter for the single callback URL: whether the request carries this
    /// provider's signature headers at all. It only avoids pointless verification work (a PayPal
    /// certificate fetch for every other gateway's callback); it is never a reason to accept.
    fn claims_webhook(&self, request: &IncomingRequest) -> bool {
        let _ = request;
        true
    }

    /// The default maximum age, in seconds, of a signed webhook timestamp (`0`: not checked
    /// unless configured). `EGYPAY_WEBHOOK_TOLERANCE` and the gateway's `webhook_tolerance`
    /// option override it.
    fn webhook_tolerance(&self) -> u64 {
        0
    }

    /// Read a browser return. Verifies the signature where the provider signs returns (a
    /// signed return with a bad signature is an error); otherwise only extracts the reference.
    fn verify_return(
        &self,
        config: &DriverConfig,
        request: &IncomingRequest,
    ) -> Result<ReturnOutcome> {
        let _ = config;
        let fields = request.fields();
        Ok(ReturnOutcome {
            reference: [
                "reference",
                "merchantOrderId",
                "merchantRefNumber",
                "merchant_order_id",
            ]
            .iter()
            .find_map(|key| fields.get(*key).cloned())
            .filter(|value| !value.is_empty()),
            provider_reference: None,
            verified: false,
        })
    }

    /// The response the provider expects after a webhook.
    fn webhook_ack(&self) -> WebhookAck {
        WebhookAck::default()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn incoming_requests_expose_fields_from_any_shape() {
        let json = IncomingRequest::post(br#"{"a":"1","b":2,"c":null,"d":true}"#.to_vec());
        let fields = json.fields();
        assert_eq!(fields["a"], "1");
        assert_eq!(fields["b"], "2");
        assert_eq!(fields["c"], "");
        assert_eq!(fields["d"], "true");

        let form = IncomingRequest::post(b"x=1&y=a+b".to_vec());
        assert_eq!(form.fields()["y"], "a b");

        let get = IncomingRequest::get("?hmac=abc&order=5").header("X-Sig", "s");
        assert_eq!(get.fields()["order"], "5");
        assert_eq!(get.query_value("hmac"), Some("abc"));
        assert_eq!(get.header_value("x-sig"), Some("s"));
        assert!(get.json("t").is_err());
    }

    #[test]
    fn config_keys_report_missing_required_values() {
        let keys = ConfigKeys::new(
            &["secret_key"],
            &["public_key"],
            &["secret_key", "public_key"],
        );
        let config = DriverConfig::new("x").credential("secret_key", "s");
        assert_eq!(keys.missing(&config), vec!["public_key"]);
    }

    #[test]
    fn payment_refs_require_ids_when_asked() {
        let payment = PaymentRef::new("pay_1", Money::egp(100));
        assert!(payment.require_transaction_id("x").is_err());
        let payment = payment.transaction_id("9").provider_reference("8");
        assert_eq!(payment.require_transaction_id("x").unwrap(), "9");
        assert_eq!(payment.require_provider_reference("x").unwrap(), "8");
    }
}
