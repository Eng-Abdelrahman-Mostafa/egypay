//! Checkout requests and what the frontend gets back.

use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};

use crate::method::PaymentMethod;
use crate::money::Money;
use crate::status::PaymentStatus;

/// Checkout page language.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
#[non_exhaustive]
pub enum Language {
    /// Arabic.
    #[default]
    Ar,
    /// English.
    En,
}

impl Language {
    /// `ar` or `en`.
    #[must_use]
    pub const fn code(self) -> &'static str {
        match self {
            Self::Ar => "ar",
            Self::En => "en",
        }
    }
}

/// The payer.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct Customer {
    /// Your id for the customer (Fawry `customerProfileId`, Kashier `customer.reference`).
    pub id: Option<String>,
    /// First name.
    pub first_name: String,
    /// Last name.
    pub last_name: String,
    /// Email.
    pub email: String,
    /// Mobile number, local (`01xxxxxxxxx`) or international.
    pub phone: String,
    /// City.
    pub city: Option<String>,
    /// Street address.
    pub street: Option<String>,
    /// ISO country code (`EG`).
    pub country: Option<String>,
}

impl Customer {
    /// A customer with a name, email and phone.
    #[must_use]
    pub fn new(
        first_name: impl Into<String>,
        last_name: impl Into<String>,
        email: impl Into<String>,
        phone: impl Into<String>,
    ) -> Self {
        Self {
            first_name: first_name.into(),
            last_name: last_name.into(),
            email: email.into(),
            phone: phone.into(),
            ..Self::default()
        }
    }

    /// Set your id for the customer.
    #[must_use]
    pub fn id(mut self, id: impl Into<String>) -> Self {
        self.id = Some(id.into());
        self
    }

    /// The full name.
    #[must_use]
    pub fn full_name(&self) -> String {
        format!("{} {}", self.first_name, self.last_name)
            .trim()
            .to_owned()
    }

    /// The first name, or `"NA"` (some providers reject empty names).
    #[must_use]
    pub fn first_name_or_na(&self) -> &str {
        non_empty_or_na(&self.first_name)
    }

    /// The last name, or `"NA"`.
    #[must_use]
    pub fn last_name_or_na(&self) -> &str {
        non_empty_or_na(&self.last_name)
    }
}

fn non_empty_or_na(value: &str) -> &str {
    if value.trim().is_empty() { "NA" } else { value }
}

/// A line item.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct Item {
    /// Your id for the item.
    pub id: String,
    /// Name.
    pub name: String,
    /// Description.
    pub description: Option<String>,
    /// Unit price.
    pub unit_price: Money,
    /// Quantity.
    pub quantity: u32,
}

impl Item {
    /// An item.
    #[must_use]
    pub fn new(
        id: impl Into<String>,
        name: impl Into<String>,
        unit_price: Money,
        quantity: u32,
    ) -> Self {
        Self {
            id: id.into(),
            name: name.into(),
            description: None,
            unit_price,
            quantity,
        }
    }

    /// Unit price × quantity, in minor units.
    #[must_use]
    pub fn total_minor(&self) -> i64 {
        self.unit_price
            .minor
            .saturating_mul(i64::from(self.quantity))
    }
}

/// Everything a driver needs to start a payment.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[non_exhaustive]
pub struct CheckoutRequest {
    /// Your unique reference for this payment (sent as the merchant order reference). Generated
    /// by [`CheckoutRequest::new`] as `pay_` + 24 random characters.
    pub reference: String,
    /// The amount to collect.
    pub amount: Money,
    /// A short description.
    pub description: Option<String>,
    /// The payer.
    pub customer: Customer,
    /// Line items. When empty, drivers that need items send one item for the whole amount.
    pub items: Vec<Item>,
    /// Methods to offer. Empty means the provider's default (all enabled methods).
    pub methods: Vec<PaymentMethod>,
    /// Where the browser returns after paying.
    pub return_url: Option<String>,
    /// Where the provider posts webhooks (filled by [`Payments`](crate::Payments) from the
    /// route when unset).
    pub webhook_url: Option<String>,
    /// Checkout page language.
    pub language: Language,
    /// Seconds until the payment (or reference code) expires.
    pub expires_in: Option<u64>,
    /// Your metadata, stored with the transaction (and sent where the provider echoes extras).
    pub metadata: Map<String, Value>,
    /// Driver-specific fields, such as `wallet_phone` or `valu_customer_code`.
    pub options: Map<String, Value>,
    /// Makes [`Payments::checkout`](crate::Payments::checkout) safe to retry: the same key
    /// returns the first checkout instead of starting another payment.
    pub idempotency_key: Option<String>,
    /// For a central checkout: the tenant the central application collects for. The payment is
    /// made with the central account and mirrored into the tenant's payments (see
    /// [`Payments`](crate::Payments)).
    #[serde(default)]
    pub on_behalf_of: Option<String>,
}

impl CheckoutRequest {
    /// A request for `amount` with a fresh random reference.
    #[must_use]
    pub fn new(amount: Money) -> Self {
        Self {
            reference: new_reference(),
            amount,
            description: None,
            customer: Customer::default(),
            items: Vec::new(),
            methods: Vec::new(),
            return_url: None,
            webhook_url: None,
            language: Language::default(),
            expires_in: None,
            metadata: Map::new(),
            options: Map::new(),
            idempotency_key: None,
            on_behalf_of: None,
        }
    }

    /// Use your own reference (it must be unique per provider).
    #[must_use]
    pub fn reference(mut self, reference: impl Into<String>) -> Self {
        self.reference = reference.into();
        self
    }

    /// Set the description.
    #[must_use]
    pub fn description(mut self, description: impl Into<String>) -> Self {
        self.description = Some(description.into());
        self
    }

    /// Set the payer.
    #[must_use]
    pub fn customer(mut self, customer: Customer) -> Self {
        self.customer = customer;
        self
    }

    /// Add a line item.
    #[must_use]
    pub fn item(mut self, item: Item) -> Self {
        self.items.push(item);
        self
    }

    /// Offer a payment method (call again for more).
    #[must_use]
    pub fn method(mut self, method: PaymentMethod) -> Self {
        self.methods.push(method);
        self
    }

    /// Set the return URL.
    #[must_use]
    pub fn return_url(mut self, url: impl Into<String>) -> Self {
        self.return_url = Some(url.into());
        self
    }

    /// Set the webhook URL.
    #[must_use]
    pub fn webhook_url(mut self, url: impl Into<String>) -> Self {
        self.webhook_url = Some(url.into());
        self
    }

    /// Set the language.
    #[must_use]
    pub const fn language(mut self, language: Language) -> Self {
        self.language = language;
        self
    }

    /// Expire after `seconds`.
    #[must_use]
    pub const fn expires_in(mut self, seconds: u64) -> Self {
        self.expires_in = Some(seconds);
        self
    }

    /// Add metadata.
    #[must_use]
    pub fn metadata(mut self, key: &str, value: impl Into<Value>) -> Self {
        self.metadata.insert(key.to_owned(), value.into());
        self
    }

    /// Add a driver-specific option.
    #[must_use]
    pub fn option(mut self, key: &str, value: impl Into<Value>) -> Self {
        self.options.insert(key.to_owned(), value.into());
        self
    }

    /// Collect on behalf of tenant `tenant` (a central checkout only).
    #[must_use]
    pub fn on_behalf_of(mut self, tenant: impl std::fmt::Display) -> Self {
        self.on_behalf_of = Some(tenant.to_string());
        self
    }

    /// Ask the gateway to save the card for later charges (option `save_card`; needs a
    /// [`Customer::id`]).
    #[must_use]
    pub fn save_card(self) -> Self {
        self.option("save_card", true)
    }

    /// Set the idempotency key.
    #[must_use]
    pub fn idempotency_key(mut self, key: impl Into<String>) -> Self {
        self.idempotency_key = Some(key.into());
        self
    }

    /// A string option.
    #[must_use]
    pub fn option_str(&self, key: &str) -> Option<&str> {
        self.options
            .get(key)
            .and_then(Value::as_str)
            .filter(|value| !value.trim().is_empty())
    }

    /// The first requested method, if any.
    #[must_use]
    pub fn primary_method(&self) -> Option<&PaymentMethod> {
        self.methods.first()
    }

    /// The items, or one item for the whole amount when none were given.
    #[must_use]
    pub fn items_or_total(&self) -> Vec<Item> {
        if self.items.is_empty() {
            vec![Item::new(
                self.reference.clone(),
                self.description
                    .clone()
                    .unwrap_or_else(|| format!("Payment {}", self.reference)),
                self.amount.clone(),
                1,
            )]
        } else {
            self.items.clone()
        }
    }

    /// Check the request before anything is sent.
    ///
    /// # Errors
    ///
    /// [`Error::InvalidRequest`](crate::Error::InvalidRequest) for a non-positive amount, an empty
    /// reference, items in another currency, or items that don't add up to the amount.
    pub fn validate(&self) -> crate::Result<()> {
        let invalid = |message: String| Err(crate::Error::InvalidRequest(message));
        if self.amount.minor <= 0 {
            return invalid(format!("the amount must be positive, got {}", self.amount));
        }
        if self.reference.trim().is_empty() || self.reference.len() > 64 {
            return invalid("the reference must be 1 to 64 characters".into());
        }
        if !self.items.is_empty() {
            if self
                .items
                .iter()
                .any(|item| item.unit_price.currency != self.amount.currency)
            {
                return invalid("every item must be in the payment's currency".into());
            }
            let total: i64 = self.items.iter().map(Item::total_minor).sum();
            if total != self.amount.minor {
                return invalid(format!(
                    "the items add up to {} minor units, the amount is {}",
                    total, self.amount.minor
                ));
            }
        }
        Ok(())
    }
}

/// A fresh, unguessable payment reference: `pay_` + 24 lower-case base32 characters (120 bits).
#[must_use]
pub fn new_reference() -> String {
    use rand::Rng as _;
    const ALPHABET: &[u8] = b"abcdefghijklmnopqrstuvwxyz234567";
    let mut rng = rand::rng();
    let mut reference = String::from("pay_");
    for _ in 0..24 {
        reference.push(ALPHABET[rng.random_range(0..ALPHABET.len())] as char);
    }
    reference
}

/// What the frontend does next. Serialized with a `type` tag, for example
/// `{"type": "redirect", "url": "https://…"}`.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
#[non_exhaustive]
pub enum CheckoutAction {
    /// Send the browser to this URL (hosted page, wallet authorisation page).
    Redirect {
        /// The URL.
        url: String,
    },
    /// Show this URL in an iframe (`allow="payment"`).
    Iframe {
        /// The URL.
        url: String,
    },
    /// A hosted checkout session, opened by URL or by the provider's JS SDK.
    HostedSession {
        /// The provider's session id (Geidea session, Kashier session, Paymob client secret).
        session_id: String,
        /// A URL that opens the session in a browser.
        url: String,
        /// The provider's JS SDK, when it has one.
        script_url: Option<String>,
        /// A public key the JS SDK needs (Paymob).
        public_key: Option<String>,
    },
    /// A JS lightbox the frontend configures with these parameters (PaySky).
    Lightbox {
        /// The script to load.
        script_url: String,
        /// The parameters to pass to the lightbox, including its signature.
        params: Map<String, Value>,
    },
    /// A code the customer pays offline (Fawry, Aman, Masary, Meeza reference).
    ReferenceCode {
        /// The code to show.
        code: String,
        /// Where to pay it: `fawry`, `aman`, `masary`, `meeza`, `kiosk`.
        network: String,
        /// When it expires (RFC 3339 or the provider's format).
        expires_at: Option<String>,
        /// A QR code (image URL or data URI), when the provider returns one.
        qr_code: Option<String>,
    },
    /// The customer approves the payment elsewhere (wallet request-to-pay, OTP on the phone).
    AwaitApproval {
        /// The channel, such as `wallet`.
        channel: String,
        /// A QR code, when the provider returns one.
        qr_code: Option<String>,
    },
}

impl CheckoutAction {
    /// The single URL a frontend opens (`data.link`, `redirect_url`, iframe `payment_link`),
    /// when the action has one.
    #[must_use]
    pub fn link(&self) -> Option<&str> {
        match self {
            Self::Redirect { url } | Self::Iframe { url } | Self::HostedSession { url, .. } => {
                Some(url)
            }
            _ => None,
        }
    }
}

/// A started payment.
#[derive(Debug, Clone, PartialEq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct Checkout {
    /// The driver config name.
    pub provider: String,
    /// Your reference.
    pub reference: String,
    /// The provider's id for the payment (order, intention, session, invoice).
    pub provider_reference: Option<String>,
    /// The status right after creation (usually pending).
    pub status: PaymentStatus,
    /// What the frontend does next.
    pub action: CheckoutAction,
    /// The amount.
    pub amount: Money,
    /// The request sent, redacted.
    pub raw_request: Value,
    /// The provider's response, redacted.
    pub raw_response: Value,
}

impl Checkout {
    /// The URL to open, when the action has one (see [`CheckoutAction::link`]).
    #[must_use]
    pub fn link(&self) -> Option<&str> {
        self.action.link()
    }

    /// The JSON a frontend reads: `link` (and `redirect_url`, `payment_link`) for URL actions,
    /// plus `reference`, `status`, `amount`, `currency` and the full `action`.
    #[must_use]
    pub fn to_frontend(&self) -> Value {
        let link = self.link().map(str::to_owned);
        serde_json::json!({
            "reference": self.reference,
            "provider": self.provider,
            "status": self.status,
            "amount": self.amount.to_decimal_string(),
            "amount_minor": self.amount.minor,
            "currency": self.amount.currency.code(),
            "link": link,
            "redirect_url": link,
            "payment_link": link,
            "action": self.action,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn references_are_random_and_well_formed() {
        let a = new_reference();
        let b = new_reference();
        assert_ne!(a, b);
        assert_eq!(a.len(), 28);
        assert!(a.starts_with("pay_"));
        assert!(
            a[4..]
                .bytes()
                .all(|c| c.is_ascii_lowercase() || (b'2'..=b'7').contains(&c))
        );
    }

    #[test]
    fn validation_checks_amounts_and_items() {
        let ok =
            CheckoutRequest::new(Money::egp(1_000)).item(Item::new("a", "A", Money::egp(250), 4));
        assert!(ok.validate().is_ok());
        assert!(CheckoutRequest::new(Money::egp(0)).validate().is_err());
        assert!(
            CheckoutRequest::new(Money::egp(1_000))
                .item(Item::new("a", "A", Money::egp(250), 3))
                .validate()
                .is_err()
        );
        assert!(
            CheckoutRequest::new(Money::egp(1_000))
                .item(Item::new(
                    "a",
                    "A",
                    Money::new(1_000, crate::Currency::USD),
                    1
                ))
                .validate()
                .is_err()
        );
        assert!(
            CheckoutRequest::new(Money::egp(1))
                .reference("")
                .validate()
                .is_err()
        );
        let items = CheckoutRequest::new(Money::egp(500))
            .description("Course")
            .items_or_total();
        assert_eq!(items.len(), 1);
        assert_eq!(items[0].name, "Course");
        assert_eq!(items[0].total_minor(), 500);
    }

    #[test]
    fn frontend_json_carries_every_link_name() {
        let checkout = Checkout {
            provider: "fake".into(),
            reference: "pay_1".into(),
            provider_reference: None,
            status: PaymentStatus::Pending,
            action: CheckoutAction::Redirect {
                url: "https://pay.test/1".into(),
            },
            amount: Money::egp(15_050),
            raw_request: Value::Null,
            raw_response: Value::Null,
        };
        let json = checkout.to_frontend();
        assert_eq!(json["link"], "https://pay.test/1");
        assert_eq!(json["redirect_url"], "https://pay.test/1");
        assert_eq!(json["payment_link"], "https://pay.test/1");
        assert_eq!(json["amount"], "150.50");
        assert_eq!(json["action"]["type"], "redirect");
        let code = CheckoutAction::ReferenceCode {
            code: "123".into(),
            network: "fawry".into(),
            expires_at: None,
            qr_code: None,
        };
        assert_eq!(code.link(), None);
        assert_eq!(
            serde_json::to_value(&code).unwrap()["type"],
            "reference_code"
        );
    }
}
