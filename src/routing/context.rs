//! What rules are evaluated against: the [`RoutingContext`] an application builds for a checkout,
//! and the customer's country resolved from [`CountrySignals`].
//!
//! egypay never reads request headers on its own: the application passes what it knows. An IP
//! country header is only worth something behind the edge that sets it, and only when the origin
//! accepts traffic from that edge alone ([`CountrySignals::from_headers`]).

use std::collections::{BTreeMap, BTreeSet};

use serde::{Deserialize, Serialize};
use serde_json::{Map, Value};

use crate::checkout::CheckoutRequest;
use crate::money::Money;

/// The signals a customer's country is resolved from.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct CountrySignals {
    /// What the application knows (a profile setting, verified KYC).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub explicit: Option<String>,
    /// The billing address's country.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub billing: Option<String>,
    /// A trusted edge's IP country header (`XX` = unknown and `T1` = Tor count as absent).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub ip: Option<String>,
    /// An E.164 phone number (`+20…` → `EG`) or a country code.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub phone: Option<String>,
}

/// An edge (CDN) that sets a country header, for [`CountrySignals::from_headers`].
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[non_exhaustive]
pub enum TrustedEdge {
    /// Cloudflare's `CF-IPCountry`.
    Cloudflare,
    /// Vercel's `X-Vercel-IP-Country`.
    Vercel,
    /// CloudFront's `CloudFront-Viewer-Country`.
    CloudFront,
}

impl TrustedEdge {
    /// The header the edge sets (lower case).
    #[must_use]
    pub const fn header(self) -> &'static str {
        match self {
            Self::Cloudflare => "cf-ipcountry",
            Self::Vercel => "x-vercel-ip-country",
            Self::CloudFront => "cloudfront-viewer-country",
        }
    }
}

impl CountrySignals {
    /// The application knows the country.
    #[must_use]
    pub fn explicit(mut self, country: impl Into<String>) -> Self {
        self.explicit = Some(country.into());
        self
    }

    /// The billing address's country.
    #[must_use]
    pub fn billing(mut self, country: impl Into<String>) -> Self {
        self.billing = Some(country.into());
        self
    }

    /// The IP country from a trusted edge.
    #[must_use]
    pub fn ip(mut self, country: impl Into<String>) -> Self {
        self.ip = Some(country.into());
        self
    }

    /// An E.164 phone number.
    #[must_use]
    pub fn phone(mut self, phone: impl Into<String>) -> Self {
        self.phone = Some(phone.into());
        self
    }

    /// Read the IP country from the one header `edge` sets. Call it **only** when the application
    /// runs behind that edge and its origin accepts traffic from the edge alone: anyone reaching
    /// the origin directly can send the header.
    #[must_use]
    pub fn from_headers<'a>(
        headers: impl IntoIterator<Item = (&'a str, &'a str)>,
        edge: TrustedEdge,
    ) -> Self {
        let wanted = edge.header();
        let ip = headers
            .into_iter()
            .find(|(name, _)| name.eq_ignore_ascii_case(wanted))
            .map(|(_, value)| value.to_owned());
        Self {
            ip,
            ..Self::default()
        }
    }
}

/// Which signal decided `customer.country`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
#[non_exhaustive]
pub enum CountrySource {
    /// [`CountrySignals::explicit`].
    Explicit,
    /// [`CountrySignals::billing`].
    Billing,
    /// [`CountrySignals::phone`].
    Phone,
    /// [`CountrySignals::ip`].
    Ip,
}

impl CountrySource {
    /// The wire name.
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Explicit => "explicit",
            Self::Billing => "billing",
            Self::Phone => "phone",
            Self::Ip => "ip",
        }
    }

    /// Parse a wire name.
    #[must_use]
    pub fn parse(text: &str) -> Option<Self> {
        Some(match text {
            "explicit" => Self::Explicit,
            "billing" => Self::Billing,
            "phone" => Self::Phone,
            "ip" => Self::Ip,
            _ => return None,
        })
    }
}

/// The default precedence: explicit, billing, phone, IP.
pub const DEFAULT_PRECEDENCE: [CountrySource; 4] = [
    CountrySource::Explicit,
    CountrySource::Billing,
    CountrySource::Phone,
    CountrySource::Ip,
];

/// The resolved country and where it came from; signals are kept as country codes only.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct CountryResolution {
    /// `customer.country`, when any signal was well-formed.
    pub value: Option<String>,
    /// The signal it came from.
    pub source: Option<CountrySource>,
    /// Each signal, normalised (absent when missing or malformed).
    pub signals: BTreeMap<String, Option<String>>,
    /// The IP signal was `T1` (Tor).
    pub ip_anonymous: bool,
}

/// An ISO 3166-1 alpha-2 code, upper-cased, or `None` when malformed or `XX`.
#[must_use]
pub fn normalize_country(text: &str) -> Option<String> {
    let code = text.trim().to_ascii_uppercase();
    (code.len() == 2 && code.bytes().all(|b| b.is_ascii_uppercase()) && code != "XX")
        .then_some(code)
}

/// The country of an E.164 number for calling codes that name one country (`+1` is shared, so it
/// is never derived). A two-letter code is taken as it is.
#[must_use]
pub fn phone_country(phone: &str) -> Option<String> {
    let trimmed = phone.trim();
    if trimmed.len() == 2 {
        return normalize_country(trimmed);
    }
    let digits: String = trimmed
        .strip_prefix('+')
        .or_else(|| trimmed.strip_prefix("00"))?
        .chars()
        .filter(char::is_ascii_digit)
        .collect();
    if digits.len() < 7 {
        return None;
    }
    // Longest prefix first: three-digit codes, then two, then one.
    for length in [3, 2, 1] {
        if let Some(prefix) = digits.get(..length)
            && let Some((_, country)) = CALLING_CODES.iter().find(|(code, _)| *code == prefix)
        {
            return Some((*country).to_owned());
        }
    }
    None
}

/// Calling codes that belong to one country (ITU-T E.164 assignments).
const CALLING_CODES: &[(&str, &str)] = &[
    ("20", "EG"),
    ("212", "MA"),
    ("213", "DZ"),
    ("216", "TN"),
    ("218", "LY"),
    ("249", "SD"),
    ("27", "ZA"),
    ("30", "GR"),
    ("31", "NL"),
    ("32", "BE"),
    ("33", "FR"),
    ("34", "ES"),
    ("36", "HU"),
    ("39", "IT"),
    ("40", "RO"),
    ("41", "CH"),
    ("43", "AT"),
    ("44", "GB"),
    ("45", "DK"),
    ("46", "SE"),
    ("47", "NO"),
    ("48", "PL"),
    ("49", "DE"),
    ("52", "MX"),
    ("55", "BR"),
    ("60", "MY"),
    ("61", "AU"),
    ("62", "ID"),
    ("63", "PH"),
    ("64", "NZ"),
    ("65", "SG"),
    ("66", "TH"),
    ("81", "JP"),
    ("82", "KR"),
    ("84", "VN"),
    ("86", "CN"),
    ("90", "TR"),
    ("91", "IN"),
    ("92", "PK"),
    ("234", "NG"),
    ("254", "KE"),
    ("351", "PT"),
    ("353", "IE"),
    ("358", "FI"),
    ("961", "LB"),
    ("962", "JO"),
    ("963", "SY"),
    ("964", "IQ"),
    ("965", "KW"),
    ("966", "SA"),
    ("967", "YE"),
    ("968", "OM"),
    ("970", "PS"),
    ("971", "AE"),
    ("973", "BH"),
    ("974", "QA"),
];

/// Resolve `customer.country`: the first well-formed signal in `precedence` wins.
#[must_use]
pub fn resolve_country(
    signals: &CountrySignals,
    precedence: &[CountrySource],
) -> CountryResolution {
    let ip_raw = signals
        .ip
        .as_deref()
        .map(|ip| ip.trim().to_ascii_uppercase());
    let ip_anonymous = ip_raw.as_deref() == Some("T1");
    let ip = ip_raw
        .as_deref()
        .filter(|code| *code != "T1")
        .and_then(normalize_country);
    let explicit = signals.explicit.as_deref().and_then(normalize_country);
    let billing = signals.billing.as_deref().and_then(normalize_country);
    let phone = signals.phone.as_deref().and_then(phone_country);
    let value_of = |source: CountrySource| match source {
        CountrySource::Explicit => explicit.clone(),
        CountrySource::Billing => billing.clone(),
        CountrySource::Phone => phone.clone(),
        CountrySource::Ip => ip.clone(),
    };
    let mut resolution = CountryResolution {
        ip_anonymous,
        ..CountryResolution::default()
    };
    for source in DEFAULT_PRECEDENCE {
        resolution
            .signals
            .insert(source.as_str().to_owned(), value_of(source));
    }
    for source in precedence {
        if let Some(country) = value_of(*source) {
            resolution.value = Some(country);
            resolution.source = Some(*source);
            break;
        }
    }
    resolution
}

/// Everything a rule can test about a checkout.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct RoutingContext {
    /// The base amount (the intent's).
    pub amount: Money,
    /// Requested method kinds (empty: any).
    #[serde(default)]
    pub methods: Vec<String>,
    /// Country signals.
    #[serde(default)]
    pub country_signals: CountrySignals,
    /// Signal precedence (default: explicit, billing, phone, IP).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub country_precedence: Option<Vec<CountrySource>>,
    /// `customer.id`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub customer_id: Option<String>,
    /// `customer.groups`.
    #[serde(default)]
    pub groups: BTreeSet<String>,
    /// `customer.returning`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub returning: Option<bool>,
    /// `scope`: the owner key (`""` = central); filled by egypay.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub scope: Option<String>,
    /// `tenant.id`, `tenant.plan`, `tenant.type`.
    #[serde(default)]
    pub tenant: BTreeMap<String, String>,
    /// `channel` (`web`, `mobile`, `pos`, `api`, `admin`, …).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub channel: Option<String>,
    /// `purpose` (`course`, `subscription`, `top_up`, …).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub purpose: Option<String>,
    /// `on_behalf_of`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub on_behalf_of: Option<bool>,
    /// `metadata.<key>` (string values only).
    #[serde(default)]
    pub metadata: BTreeMap<String, String>,
}

impl RoutingContext {
    /// A context for a base amount.
    #[must_use]
    pub fn new(amount: Money) -> Self {
        Self {
            amount,
            methods: Vec::new(),
            country_signals: CountrySignals::default(),
            country_precedence: None,
            customer_id: None,
            groups: BTreeSet::new(),
            returning: None,
            scope: None,
            tenant: BTreeMap::new(),
            channel: None,
            purpose: None,
            on_behalf_of: None,
            metadata: BTreeMap::new(),
        }
    }

    /// The context a checkout request implies: its amount, methods, customer id and country
    /// (as the `explicit` signal), on-behalf-of and string metadata.
    #[must_use]
    pub fn from_request(request: &CheckoutRequest) -> Self {
        let mut context = Self::new(request.amount.clone());
        context.methods = request
            .methods
            .iter()
            .map(|method| method.kind().to_owned())
            .collect();
        let customer = &request.customer;
        context.customer_id = customer.id.clone().filter(|id| !id.is_empty());
        if let Some(country) = customer.country.clone().filter(|c| !c.is_empty()) {
            context.country_signals.explicit = Some(country);
        }
        context.on_behalf_of = request
            .on_behalf_of
            .as_ref()
            .map(|tenant| !tenant.is_empty());
        context.metadata = string_metadata(&request.metadata);
        context
    }

    /// Parse the language-neutral context document (`spec/schemas/routing-context.schema.json`:
    /// amounts as `{"minor": "100000", "currency": "EGP"}`, customer, tenant, metadata).
    ///
    /// # Errors
    ///
    /// [`Error::InvalidRequest`](crate::Error::InvalidRequest) when it doesn't match the schema.
    pub fn from_spec(value: &Value) -> crate::Result<Self> {
        let invalid = |what: &str| crate::Error::InvalidRequest(format!("routing context: {what}"));
        let object = value.as_object().ok_or_else(|| invalid("not an object"))?;
        let amount = object
            .get("amount")
            .ok_or_else(|| invalid("`amount` is required"))?;
        let minor = match amount.get("minor") {
            Some(Value::String(text)) => text.parse().map_err(|_| invalid("bad `amount.minor`"))?,
            Some(Value::Number(number)) => number
                .as_i64()
                .ok_or_else(|| invalid("bad `amount.minor`"))?,
            _ => return Err(invalid("`amount.minor` is required")),
        };
        let currency = amount
            .get("currency")
            .and_then(Value::as_str)
            .ok_or_else(|| invalid("`amount.currency` is required"))?;
        let mut context = Self::new(Money::new(minor, crate::money::Currency::new(currency)?));
        let strings = |value: Option<&Value>| -> Vec<String> {
            value
                .and_then(Value::as_array)
                .map(|items| {
                    items
                        .iter()
                        .filter_map(Value::as_str)
                        .map(str::to_owned)
                        .collect()
                })
                .unwrap_or_default()
        };
        let text = |value: Option<&Value>| value.and_then(Value::as_str).map(str::to_owned);
        context.methods = strings(object.get("methods"));
        if let Some(signals) = object.get("country_signals") {
            context.country_signals = CountrySignals {
                explicit: text(signals.get("explicit")),
                billing: text(signals.get("billing")),
                ip: text(signals.get("ip")),
                phone: text(signals.get("phone")),
            };
        }
        if object.contains_key("country_precedence") {
            let mut precedence = Vec::new();
            for name in strings(object.get("country_precedence")) {
                precedence.push(
                    CountrySource::parse(&name)
                        .ok_or_else(|| invalid(&format!("unknown country signal `{name}`")))?,
                );
            }
            context.country_precedence = Some(precedence);
        }
        if let Some(customer) = object.get("customer") {
            context.customer_id = text(customer.get("id"));
            context.groups = strings(customer.get("groups")).into_iter().collect();
            context.returning = customer.get("returning").and_then(Value::as_bool);
        }
        context.scope = text(object.get("scope"));
        if let Some(Value::Object(tenant)) = object.get("tenant") {
            context.tenant = tenant
                .iter()
                .filter_map(|(key, value)| value.as_str().map(|v| (key.clone(), v.to_owned())))
                .collect();
        }
        context.channel = text(object.get("channel"));
        context.purpose = text(object.get("purpose"));
        context.on_behalf_of = object.get("on_behalf_of").and_then(Value::as_bool);
        if let Some(Value::Object(metadata)) = object.get("metadata") {
            context.metadata = string_metadata(metadata);
        }
        Ok(context)
    }

    /// Set the country signals.
    #[must_use]
    pub fn country_signals(mut self, signals: CountrySignals) -> Self {
        self.country_signals = signals;
        self
    }

    /// Set the explicit country.
    #[must_use]
    pub fn country(mut self, country: impl Into<String>) -> Self {
        self.country_signals.explicit = Some(country.into());
        self
    }

    /// Set the signal precedence.
    #[must_use]
    pub fn country_precedence(mut self, precedence: Vec<CountrySource>) -> Self {
        self.country_precedence = Some(precedence);
        self
    }

    /// Add a customer group.
    #[must_use]
    pub fn group(mut self, group: impl Into<String>) -> Self {
        self.groups.insert(group.into());
        self
    }

    /// Set `customer.returning`.
    #[must_use]
    pub fn returning(mut self, returning: bool) -> Self {
        self.returning = Some(returning);
        self
    }

    /// Set `channel`.
    #[must_use]
    pub fn channel(mut self, channel: impl Into<String>) -> Self {
        self.channel = Some(channel.into());
        self
    }

    /// Set `purpose`.
    #[must_use]
    pub fn purpose(mut self, purpose: impl Into<String>) -> Self {
        self.purpose = Some(purpose.into());
        self
    }

    /// Set the requested method kinds.
    #[must_use]
    pub fn methods<I, S>(mut self, methods: I) -> Self
    where
        I: IntoIterator<Item = S>,
        S: Into<String>,
    {
        self.methods = methods.into_iter().map(Into::into).collect();
        self
    }

    /// Set a free attribute: `tenant.plan`, `tenant.type`, `tenant.id`, `customer.id` or
    /// `metadata.<key>`.
    #[must_use]
    pub fn attribute(mut self, name: &str, value: impl Into<String>) -> Self {
        let value = value.into();
        if let Some(key) = name.strip_prefix("tenant.") {
            self.tenant.insert(key.to_owned(), value);
        } else if let Some(key) = name.strip_prefix("metadata.") {
            self.metadata.insert(key.to_owned(), value);
        } else if name == "customer.id" {
            self.customer_id = Some(value);
        } else if name == "channel" {
            self.channel = Some(value);
        } else if name == "purpose" {
            self.purpose = Some(value);
        }
        self
    }

    /// The resolved country.
    #[must_use]
    pub fn resolve_country(&self) -> CountryResolution {
        resolve_country(
            &self.country_signals,
            self.country_precedence
                .as_deref()
                .unwrap_or(&DEFAULT_PRECEDENCE),
        )
    }

    /// The attribute's value, normalised for comparison (country and currency codes upper-cased;
    /// methods, channel and purpose lower-cased; everything else exact). `None` = missing.
    pub(crate) fn value(&self, attribute: &str, country: &CountryResolution) -> Option<AttrValue> {
        let text = |value: Option<&String>| value.map(|v| AttrValue::Text(v.clone()));
        let lower = |value: Option<&String>| {
            value
                .filter(|v| !v.is_empty())
                .map(|v| AttrValue::Text(v.trim().to_ascii_lowercase()))
        };
        let signal = |name: &str| {
            country
                .signals
                .get(name)
                .cloned()
                .flatten()
                .map(AttrValue::Text)
        };
        match attribute {
            "customer.country" => country.value.clone().map(AttrValue::Text),
            "billing.country" => signal("billing"),
            "ip.country" => signal("ip"),
            "phone.country" => signal("phone"),
            "ip.anonymous" => Some(AttrValue::Bool(country.ip_anonymous)),
            "customer.id" => text(self.customer_id.as_ref()),
            "customer.groups" => {
                (!self.groups.is_empty()).then(|| AttrValue::Set(self.groups.clone()))
            }
            "customer.returning" => self.returning.map(AttrValue::Bool),
            "currency" => Some(AttrValue::Text(self.amount.currency.code().to_owned())),
            "amount" => Some(AttrValue::Money(self.amount.clone())),
            "methods" => {
                let set: BTreeSet<String> = self
                    .methods
                    .iter()
                    .map(|m| m.trim().to_ascii_lowercase())
                    .filter(|m| !m.is_empty())
                    .collect();
                (!set.is_empty()).then_some(AttrValue::Set(set))
            }
            "scope" => text(self.scope.as_ref()),
            "tenant.id" | "tenant.plan" | "tenant.type" => {
                text(self.tenant.get(&attribute["tenant.".len()..]))
            }
            "channel" => lower(self.channel.as_ref()),
            "purpose" => lower(self.purpose.as_ref()),
            "on_behalf_of" => self.on_behalf_of.map(AttrValue::Bool),
            other => other
                .strip_prefix("metadata.")
                .and_then(|key| text(self.metadata.get(key))),
        }
    }

    /// The context as stored on an intent: the customer id, metadata and raw signals are dropped
    /// (the trace keeps only the attribute names conditions referenced and country codes).
    #[must_use]
    pub fn redacted(&self) -> Value {
        let country = self.resolve_country();
        let mut out = Map::new();
        out.insert(
            "amount".into(),
            serde_json::to_value(&self.amount).unwrap_or(Value::Null),
        );
        out.insert(
            "currency".into(),
            Value::String(self.amount.currency.code().to_owned()),
        );
        if let Some(value) = &country.value {
            out.insert("customer.country".into(), Value::String(value.clone()));
        }
        if !self.methods.is_empty() {
            out.insert("methods".into(), serde_json::json!(self.methods));
        }
        if !self.groups.is_empty() {
            out.insert("customer.groups".into(), serde_json::json!(self.groups));
        }
        for (key, value) in [("channel", &self.channel), ("purpose", &self.purpose)] {
            if let Some(value) = value {
                out.insert(key.into(), Value::String(value.clone()));
            }
        }
        for (key, value) in &self.tenant {
            out.insert(format!("tenant.{key}"), Value::String(value.clone()));
        }
        Value::Object(out)
    }
}

/// The string values of request metadata (others are absent to rules).
pub(crate) fn string_metadata(metadata: &Map<String, Value>) -> BTreeMap<String, String> {
    metadata
        .iter()
        .filter_map(|(key, value)| value.as_str().map(|text| (key.clone(), text.to_owned())))
        .collect()
}

/// A normalised attribute value.
#[derive(Debug, Clone, PartialEq, Eq)]
pub(crate) enum AttrValue {
    Text(String),
    Bool(bool),
    Set(BTreeSet<String>),
    Money(Money),
}

/// The attributes a rule may name (`metadata.<key>` aside).
pub const ATTRIBUTES: &[&str] = &[
    "customer.country",
    "customer.id",
    "customer.groups",
    "customer.returning",
    "billing.country",
    "ip.country",
    "ip.anonymous",
    "phone.country",
    "currency",
    "amount",
    "methods",
    "scope",
    "tenant.id",
    "tenant.plan",
    "tenant.type",
    "channel",
    "purpose",
    "on_behalf_of",
    "now",
];

/// Attributes known only after the provider reports them: never routing inputs.
pub const POST_HOC_ATTRIBUTES: &[&str] = &["card.bin_country", "payer.country"];

/// Whether `attribute` is in the vocabulary.
#[must_use]
pub fn is_attribute(attribute: &str) -> bool {
    ATTRIBUTES.contains(&attribute)
        || attribute.strip_prefix("metadata.").is_some_and(|key| {
            !key.is_empty()
                && key.len() <= 64
                && key
                    .bytes()
                    .all(|b| b.is_ascii_alphanumeric() || matches!(b, b'_' | b'.' | b'-'))
        })
}

/// Country attributes: their operands are upper-cased country codes.
pub(crate) fn is_country_attribute(attribute: &str) -> bool {
    matches!(
        attribute,
        "customer.country" | "billing.country" | "ip.country" | "phone.country"
    )
}

/// Attributes compared lower-cased.
pub(crate) fn is_lowercase_attribute(attribute: &str) -> bool {
    matches!(attribute, "methods" | "channel" | "purpose")
}

/// Attributes whose actual value the trace never records.
pub(crate) fn is_redacted_attribute(attribute: &str) -> bool {
    attribute == "customer.id" || attribute.starts_with("metadata.")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn countries_resolve_by_precedence() {
        let signals = CountrySignals::default().billing("sa").ip("EG");
        let resolved = resolve_country(&signals, &DEFAULT_PRECEDENCE);
        assert_eq!(resolved.value.as_deref(), Some("SA"));
        assert_eq!(resolved.source, Some(CountrySource::Billing));

        let tor = resolve_country(&CountrySignals::default().ip("T1"), &DEFAULT_PRECEDENCE);
        assert_eq!(tor.value, None);
        assert!(tor.ip_anonymous);

        let phone = resolve_country(
            &CountrySignals::default().phone("+201001234567"),
            &[CountrySource::Phone],
        );
        assert_eq!(phone.value.as_deref(), Some("EG"));
        assert_eq!(phone_country("+12025550123"), None);
    }
}
