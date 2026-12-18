//! The rule model: a [`RuleSet`] of `route` and `constrain` rules, as JSON (the schema is
//! `spec/schemas/routing-rule-set.schema.json`) or built in code.
//!
//! ```
//! use egypay::routing::rules::{RuleSet, attr};
//!
//! let rules = RuleSet::builder()
//!     .route("egypt-local", |rule| {
//!         rule.priority(100)
//!             .when(attr("customer.country").eq("EG"))
//!             .gateway("paymob", |entry| entry.methods(["card", "wallet"]))
//!             .gateway("fawry", |entry| entry)
//!     })
//!     .route("rest-of-world", |rule| {
//!         rule.priority(10)
//!             .when(attr("customer.country").exists())
//!             .gateway("stripe", |entry| entry.currency("USD"))
//!     })
//!     .constrain("no-bnpl-for-top-ups", |rule| {
//!         rule.when(attr("purpose").eq("top_up")).deny_methods(["bnpl"])
//!     })
//!     .build()
//!     .unwrap();
//! assert_eq!(rules.rules.len(), 3);
//! ```

use std::fmt;

use serde::de::{self, Deserializer};
use serde::{Deserialize, Serialize, Serializer};
use serde_json::Value;

use crate::error::{Error, Result};

/// A rule set: rules plus what happens when no route rule matches.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
#[non_exhaustive]
pub struct RuleSet {
    /// Always `"1"`.
    pub version: String,
    /// The rules, in source order.
    pub rules: Vec<RuleEntry>,
    /// What happens when no route rule matches (default: the settings route, as in 0.2).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub default: Option<DefaultRoute>,
}

impl Default for RuleSet {
    fn default() -> Self {
        Self {
            version: "1".into(),
            rules: Vec::new(),
            default: None,
        }
    }
}

impl RuleSet {
    /// An empty rule set (0.2 behaviour).
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    /// Start building a rule set in code.
    pub fn builder() -> RuleSetBuilder {
        RuleSetBuilder::default()
    }

    /// Parse a rule set from JSON text.
    ///
    /// # Errors
    ///
    /// [`Error::Config`] when it doesn't match the schema.
    pub fn from_json(text: &str) -> Result<Self> {
        let set: Self = serde_json::from_str(text)
            .map_err(|error| Error::Config(format!("invalid routing rules: {error}")))?;
        set.check_shape()?;
        Ok(set)
    }

    /// Parse a rule set from a JSON value.
    ///
    /// # Errors
    ///
    /// [`Error::Config`] when it doesn't match the schema.
    pub fn from_value(value: Value) -> Result<Self> {
        let set: Self = serde_json::from_value(value)
            .map_err(|error| Error::Config(format!("invalid routing rules: {error}")))?;
        set.check_shape()?;
        Ok(set)
    }

    /// The full rules (patches excluded).
    pub fn full_rules(&self) -> impl Iterator<Item = &Rule> {
        self.rules.iter().filter_map(RuleEntry::rule)
    }

    /// The structural checks JSON Schema expresses and serde can't.
    pub(crate) fn check_shape(&self) -> Result<()> {
        if self.version != "1" {
            return Err(Error::Config(format!(
                "routing rules version `{}` is not supported (expected \"1\")",
                self.version
            )));
        }
        for entry in &self.rules {
            if let RuleEntry::Rule(rule) = entry {
                rule.check_shape()?;
            }
        }
        if let Some(default) = &self.default
            && default.r#use == DefaultUse::Gateways
            && default.gateways.is_empty()
        {
            return Err(Error::Config(
                "a `default` with `use: gateways` needs `gateways`".into(),
            ));
        }
        Ok(())
    }
}

/// A rule, or a tenant's patch that only switches a rule of the same id on or off.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(untagged)]
#[non_exhaustive]
#[allow(clippy::large_enum_variant)] // parsed once per rule set; boxing would leak into the API
pub enum RuleEntry {
    /// A full rule.
    Rule(Rule),
    /// `{"id": "x", "enabled": false}`.
    Patch(RulePatch),
}

impl RuleEntry {
    /// The rule's (or patch's) id.
    #[must_use]
    pub fn id(&self) -> &str {
        match self {
            Self::Rule(rule) => &rule.id,
            Self::Patch(patch) => &patch.id,
        }
    }

    /// The full rule, when this isn't a patch.
    #[must_use]
    pub fn rule(&self) -> Option<&Rule> {
        match self {
            Self::Rule(rule) => Some(rule),
            Self::Patch(_) => None,
        }
    }
}

impl<'de> Deserialize<'de> for RuleEntry {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> std::result::Result<Self, D::Error> {
        let value = Value::deserialize(deserializer)?;
        let is_patch = value
            .as_object()
            .is_some_and(|object| object.keys().all(|key| key == "id" || key == "enabled"));
        if is_patch {
            RulePatch::deserialize(value)
                .map(Self::Patch)
                .map_err(de::Error::custom)
        } else {
            Rule::deserialize(value)
                .map(Self::Rule)
                .map_err(de::Error::custom)
        }
    }
}

impl From<Rule> for RuleEntry {
    fn from(rule: Rule) -> Self {
        Self::Rule(rule)
    }
}

/// A tenant's switch for an inherited rule.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
#[non_exhaustive]
pub struct RulePatch {
    /// The rule's id.
    pub id: String,
    /// Whether the rule applies.
    pub enabled: bool,
}

/// One rule.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
#[non_exhaustive]
pub struct Rule {
    /// `[a-z0-9][a-z0-9._-]{0,63}`.
    pub id: String,
    /// What it's for.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub description: Option<String>,
    /// `route` (first match decides the gateways) or `constrain` (every match applies).
    pub kind: RuleKind,
    /// Higher runs first (an integer, written as a string in JSON).
    #[serde(default, with = "int_string")]
    pub priority: i64,
    /// Whether it applies.
    #[serde(default = "yes")]
    pub enabled: bool,
    /// On a central rule: tenants can't override or disable it, and it sorts before theirs.
    #[serde(default)]
    pub locked: bool,
    /// When it matches (absent: always).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub when: Option<Condition>,
    /// What it does.
    pub then: Action,
}

fn yes() -> bool {
    true
}

impl Rule {
    /// A rule of `kind` with no condition and no action.
    #[must_use]
    pub fn new(id: impl Into<String>, kind: RuleKind) -> Self {
        Self {
            id: id.into(),
            description: None,
            kind,
            priority: 0,
            enabled: true,
            locked: false,
            when: None,
            then: Action::default(),
        }
    }

    pub(crate) fn check_shape(&self) -> Result<()> {
        if !is_rule_id(&self.id) {
            return Err(Error::Config(format!(
                "routing rule id `{}` must match [a-z0-9][a-z0-9._-]{{0,63}}",
                self.id
            )));
        }
        let then = &self.then;
        let names = then
            .gateways
            .iter()
            .map(|entry| &entry.gateway)
            .chain(&then.deny)
            .chain(&then.allow_only);
        for name in names {
            if !is_gateway_name(name) {
                return Err(Error::Config(format!(
                    "rule `{}`: `{name}` is not a gateway name",
                    self.id
                )));
            }
        }
        match self.kind {
            RuleKind::Route => {
                if then.gateways.is_empty() {
                    return Err(Error::Config(format!(
                        "route rule `{}` needs `then.gateways`",
                        self.id
                    )));
                }
                if !then.deny.is_empty()
                    || !then.allow_only.is_empty()
                    || !then.deny_methods.is_empty()
                    || then.surcharge.is_some()
                {
                    return Err(Error::Config(format!(
                        "route rule `{}` can't use deny, allow_only, deny_methods or surcharge (use a constrain rule)",
                        self.id
                    )));
                }
            }
            RuleKind::Constrain => {
                if !then.gateways.is_empty() || then.fallback.is_some() || then.picker.is_some() {
                    return Err(Error::Config(format!(
                        "constrain rule `{}` can't use gateways, fallback or picker (use a route rule)",
                        self.id
                    )));
                }
            }
        }
        if let Some(when) = &self.when {
            when.check_shape()?;
        }
        Ok(())
    }
}

pub(crate) fn is_rule_id(id: &str) -> bool {
    let bytes = id.as_bytes();
    !bytes.is_empty()
        && bytes.len() <= 64
        && (bytes[0].is_ascii_lowercase() || bytes[0].is_ascii_digit())
        && bytes[1..].iter().all(|b| {
            b.is_ascii_lowercase() || b.is_ascii_digit() || matches!(b, b'.' | b'_' | b'-')
        })
}

pub(crate) fn is_gateway_name(name: &str) -> bool {
    let bytes = name.as_bytes();
    !bytes.is_empty()
        && bytes.len() <= 64
        && (bytes[0].is_ascii_lowercase() || bytes[0].is_ascii_digit())
        && bytes[1..]
            .iter()
            .all(|b| b.is_ascii_lowercase() || b.is_ascii_digit() || matches!(b, b'_' | b'-'))
}

/// `route` or `constrain`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum RuleKind {
    /// Decides the ordered candidates; the first matching route rule wins.
    Route,
    /// Narrows them; every matching constraint applies.
    Constrain,
}

impl RuleKind {
    /// `route` / `constrain`.
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Route => "route",
            Self::Constrain => "constrain",
        }
    }
}

/// A condition tree: `all`, `any`, `not`, or a leaf.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(untagged)]
#[non_exhaustive]
#[allow(clippy::large_enum_variant)]
pub enum Condition {
    /// Every child holds (`all: []` is true).
    All {
        /// The children.
        all: Vec<Condition>,
    },
    /// At least one child holds (`any: []` is false).
    Any {
        /// The children.
        any: Vec<Condition>,
    },
    /// The child doesn't hold (after the missing-attribute rule applied to it).
    Not {
        /// The child.
        not: Box<Condition>,
    },
    /// One comparison.
    Leaf(Leaf),
}

impl<'de> Deserialize<'de> for Condition {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> std::result::Result<Self, D::Error> {
        let value = Value::deserialize(deserializer)?;
        let object = value
            .as_object()
            .ok_or_else(|| de::Error::custom("a condition must be an object"))?;
        let only = |key: &str| object.len() == 1 && object.contains_key(key);
        if only("all") || only("any") {
            let key = if object.contains_key("all") {
                "all"
            } else {
                "any"
            };
            let children: Vec<Condition> =
                serde_json::from_value(object[key].clone()).map_err(de::Error::custom)?;
            return Ok(if key == "all" {
                Self::All { all: children }
            } else {
                Self::Any { any: children }
            });
        }
        if only("not") {
            let child: Condition =
                serde_json::from_value(object["not"].clone()).map_err(de::Error::custom)?;
            return Ok(Self::Not {
                not: Box::new(child),
            });
        }
        Leaf::deserialize(value)
            .map(Self::Leaf)
            .map_err(de::Error::custom)
    }
}

impl Condition {
    /// Every child must hold.
    #[must_use]
    pub fn all(children: impl IntoIterator<Item = Condition>) -> Self {
        Self::All {
            all: children.into_iter().collect(),
        }
    }

    /// One child must hold.
    #[must_use]
    pub fn any(children: impl IntoIterator<Item = Condition>) -> Self {
        Self::Any {
            any: children.into_iter().collect(),
        }
    }

    /// The child must not hold.
    #[must_use]
    #[allow(clippy::should_implement_trait)]
    pub fn not(child: Condition) -> Self {
        Self::Not {
            not: Box::new(child),
        }
    }

    pub(crate) fn check_shape(&self) -> Result<()> {
        match self {
            Self::All { all: children } | Self::Any { any: children } => {
                children.iter().try_for_each(Self::check_shape)
            }
            Self::Not { not } => not.check_shape(),
            Self::Leaf(leaf) => leaf.check_shape(),
        }
    }
}

impl From<Leaf> for Condition {
    fn from(leaf: Leaf) -> Self {
        Self::Leaf(leaf)
    }
}

/// A comparison of one context attribute.
#[derive(Debug, Clone, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
#[non_exhaustive]
pub struct Leaf {
    /// The attribute (`customer.country`, `amount`, `metadata.<key>`, …).
    pub attr: String,
    /// The operator.
    pub op: Op,
    /// For `eq` / `ne`: a string or a boolean.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub value: Option<Value>,
    /// For `in`, `not_in`, `intersects`, `disjoint`, `contains_all`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub values: Option<Vec<String>>,
    /// For `between` (inclusive).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub min: Option<MoneySpec>,
    /// For `between` (exclusive).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub max: Option<MoneySpec>,
    /// For `time`: `mon` … `sun`.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub days: Option<Vec<String>>,
    /// For `time`: `HH:MM`, inclusive.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub from: Option<String>,
    /// For `time`: `HH:MM`, exclusive (before `from`: the window spans midnight).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub to: Option<String>,
    /// For `time`: an IANA zone.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub tz: Option<String>,
}

impl Leaf {
    pub(crate) fn check_shape(&self) -> Result<()> {
        let bad = |what: &str| {
            Err(Error::Config(format!(
                "condition on `{}` with `{}`: {what}",
                self.attr,
                self.op.as_str()
            )))
        };
        match self.op {
            Op::Eq | Op::Ne => {
                if !matches!(self.value, Some(Value::String(_) | Value::Bool(_))) {
                    return bad("needs a string or boolean `value`");
                }
            }
            Op::In | Op::NotIn | Op::Intersects | Op::Disjoint | Op::ContainsAll => {
                if self.values.as_ref().is_none_or(Vec::is_empty) {
                    return bad("needs a non-empty `values`");
                }
            }
            Op::Between => {
                if self.min.is_none() && self.max.is_none() {
                    return bad("needs `min` or `max`");
                }
            }
            Op::Time => {
                if self.tz.is_none() {
                    return bad("needs `tz`");
                }
                if self.attr != "now" {
                    return bad("applies only to `now`");
                }
            }
            Op::Exists | Op::Missing | Op::Any => {}
        }
        Ok(())
    }
}

/// The operators.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
#[non_exhaustive]
pub enum Op {
    /// Equal.
    #[default]
    Eq,
    /// Present and not equal.
    Ne,
    /// The value is in `values`.
    In,
    /// Present and not in `values`.
    NotIn,
    /// The set shares an element with `values`.
    Intersects,
    /// Present and shares none.
    Disjoint,
    /// The set holds every one of `values`.
    ContainsAll,
    /// `min ≤ amount < max`, same currency only.
    Between,
    /// The attribute has a value.
    Exists,
    /// The attribute has no value (the only operator true for a missing attribute).
    Missing,
    /// Always true.
    Any,
    /// `now` in a weekly window.
    Time,
}

impl Op {
    /// The wire name.
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Eq => "eq",
            Self::Ne => "ne",
            Self::In => "in",
            Self::NotIn => "not_in",
            Self::Intersects => "intersects",
            Self::Disjoint => "disjoint",
            Self::ContainsAll => "contains_all",
            Self::Between => "between",
            Self::Exists => "exists",
            Self::Missing => "missing",
            Self::Any => "any",
            Self::Time => "time",
        }
    }
}

/// An amount in a rule: minor units as a decimal string, and the currency.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct MoneySpec {
    /// Minor units (a decimal string).
    pub minor: String,
    /// ISO 4217.
    pub currency: String,
}

impl MoneySpec {
    /// `minor` units of `currency`.
    #[must_use]
    pub fn new(minor: i64, currency: &str) -> Self {
        Self {
            minor: minor.to_string(),
            currency: currency.to_owned(),
        }
    }

    /// The amount, when well-formed.
    #[must_use]
    pub fn minor_units(&self) -> Option<i64> {
        let text = self.minor.trim();
        if text.is_empty() || !text.bytes().all(|b| b.is_ascii_digit()) {
            return None;
        }
        text.parse().ok()
    }
}

/// What a rule does.
#[derive(Debug, Clone, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
#[non_exhaustive]
pub struct Action {
    /// Route: the ordered gateways.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub gateways: Vec<RouteEntry>,
    /// Route: when every listed gateway is unavailable, fail (`none`, default) or continue with
    /// the default route (`default`).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub fallback: Option<Fallback>,
    /// Route: what the picker shows (`listed`, default for rules; `listed_then_configured`).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub picker: Option<Picker>,
    /// Route (default for entries) or constrain (forces): `base`, `local` or an ISO code.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub currency: Option<CurrencyChoice>,
    /// Constrain: gateways removed.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub deny: Vec<String>,
    /// Constrain: only these gateways remain.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub allow_only: Vec<String>,
    /// Constrain: method allow-list (intersected with the entries').
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub methods: Option<Vec<String>>,
    /// Constrain: methods removed.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub deny_methods: Vec<String>,
    /// Constrain: replaces the fee schedule's surcharge rules (`[]`: no surcharge).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub surcharge: Option<Vec<SurchargeSpec>>,
    /// Route: the routed country decides the price, so a payer from another country is flagged
    /// for review.
    #[serde(default, skip_serializing_if = "std::ops::Not::not")]
    pub country_sensitive: bool,
    /// Route or constrain: an FX spread in basis points for conversions this rule causes
    /// (replaces the configured `fx.markup_bps`; a constraint's wins over the route's).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub markup_bps: Option<String>,
    /// Labels copied into the decision.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub tags: Vec<String>,
}

impl Action {
    /// The markup, when set and well-formed.
    #[must_use]
    pub fn markup(&self) -> Option<u32> {
        self.markup_bps
            .as_deref()
            .and_then(|text| text.parse().ok())
    }
}

/// One gateway of a route.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
#[non_exhaustive]
pub struct RouteEntry {
    /// The gateway (driver config name).
    pub gateway: String,
    /// Method kinds offered through it (absent: the gateway's own).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub methods: Option<Vec<String>>,
    /// The presentment currency.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub currency: Option<CurrencyChoice>,
    /// With `currency: local`: what to use when the gateway doesn't take the local currency.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub currency_fallback: Option<String>,
    /// Display name in the picker.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub label: Option<String>,
}

impl RouteEntry {
    /// `gateway` with its defaults.
    #[must_use]
    pub fn new(gateway: impl Into<String>) -> Self {
        Self {
            gateway: gateway.into(),
            methods: None,
            currency: None,
            currency_fallback: None,
            label: None,
        }
    }

    /// Offer only these method kinds.
    #[must_use]
    pub fn methods<I, S>(mut self, methods: I) -> Self
    where
        I: IntoIterator<Item = S>,
        S: Into<String>,
    {
        self.methods = Some(methods.into_iter().map(Into::into).collect());
        self
    }

    /// Present in `currency` (`base`, `local`, or an ISO code).
    #[must_use]
    pub fn currency(mut self, currency: &str) -> Self {
        self.currency = Some(CurrencyChoice::parse(currency));
        self
    }

    /// With `local`: the currency used when the gateway doesn't take the local one.
    #[must_use]
    pub fn currency_fallback(mut self, currency: &str) -> Self {
        self.currency_fallback = Some(currency.to_owned());
        self
    }

    /// The picker label.
    #[must_use]
    pub fn label(mut self, label: impl Into<String>) -> Self {
        self.label = Some(label.into());
        self
    }
}

/// `base`, `local` or an ISO 4217 code.
#[derive(Debug, Clone, PartialEq, Eq, Hash)]
pub enum CurrencyChoice {
    /// The intent's currency: no conversion.
    Base,
    /// The currency of the customer's country (falls back to `currency_fallback`).
    Local,
    /// This currency (upper-cased; validated against ISO 4217's shape).
    Code(String),
}

impl CurrencyChoice {
    /// Parse `base`, `local` or a code.
    #[must_use]
    pub fn parse(text: &str) -> Self {
        match text {
            "base" => Self::Base,
            "local" => Self::Local,
            code => Self::Code(code.trim().to_ascii_uppercase()),
        }
    }

    /// The wire form.
    #[must_use]
    pub fn as_str(&self) -> &str {
        match self {
            Self::Base => "base",
            Self::Local => "local",
            Self::Code(code) => code,
        }
    }
}

impl Serialize for CurrencyChoice {
    fn serialize<S: Serializer>(&self, serializer: S) -> std::result::Result<S::Ok, S::Error> {
        serializer.serialize_str(self.as_str())
    }
}

impl<'de> Deserialize<'de> for CurrencyChoice {
    fn deserialize<D: Deserializer<'de>>(deserializer: D) -> std::result::Result<Self, D::Error> {
        let text = String::deserialize(deserializer)?;
        let choice = Self::parse(&text);
        if let Self::Code(code) = &choice
            && !(code.len() == 3 && code.bytes().all(|b| b.is_ascii_alphabetic()))
        {
            return Err(de::Error::custom(format!(
                "`{text}` is not `base`, `local` or a currency code"
            )));
        }
        Ok(choice)
    }
}

impl fmt::Display for CurrencyChoice {
    fn fmt(&self, formatter: &mut fmt::Formatter<'_>) -> fmt::Result {
        formatter.write_str(self.as_str())
    }
}

/// `none` or `default`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Fallback {
    /// Fail with `no_gateway`.
    #[default]
    None,
    /// Continue with the default route.
    Default,
}

/// What the picker shows for a route.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Picker {
    /// Exactly the listed gateways.
    Listed,
    /// The listed gateways, then every other configured gateway in the base currency (0.2).
    ListedThenConfigured,
}

/// A surcharge rule inside a constraint (amounts name their currency).
#[derive(Debug, Clone, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
#[non_exhaustive]
pub struct SurchargeSpec {
    /// A name for the breakdown.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub name: Option<String>,
    /// Basis points of the amount.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub bps: Option<String>,
    /// A fixed amount.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub fixed: Option<MoneySpec>,
    /// The smallest surcharge.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub min: Option<MoneySpec>,
    /// The largest surcharge.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub max: Option<MoneySpec>,
    /// Only for this gateway.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub gateway: Option<String>,
    /// Only for this method kind.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub method: Option<String>,
    /// Only in this presentment currency.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub currency: Option<String>,
}

/// The rule set's default route.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
#[non_exhaustive]
pub struct DefaultRoute {
    /// `settings_route` (0.2), `gateways` or `none`.
    #[serde(default)]
    pub r#use: DefaultUse,
    /// With `use: gateways`.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub gateways: Vec<RouteEntry>,
    /// What the picker shows (default `listed_then_configured`).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub picker: Option<Picker>,
}

impl Default for DefaultRoute {
    fn default() -> Self {
        Self {
            r#use: DefaultUse::SettingsRoute,
            gateways: Vec::new(),
            picker: None,
        }
    }
}

/// What the default route is.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum DefaultUse {
    /// The owner's `egypay.route` setting, else `EGYPAY_ROUTE`, else the default gateway (0.2).
    #[default]
    SettingsRoute,
    /// An explicit list.
    Gateways,
    /// No gateway: `no_gateway`.
    None,
}

/// Integers as decimal strings (accepting numbers on input).
pub(crate) mod int_string {
    use serde::{Deserialize, Deserializer, Serializer, de};
    use serde_json::Value;

    pub(crate) fn serialize<S: Serializer>(
        value: &i64,
        serializer: S,
    ) -> std::result::Result<S::Ok, S::Error> {
        serializer.serialize_str(&value.to_string())
    }

    pub(crate) fn deserialize<'de, D: Deserializer<'de>>(
        deserializer: D,
    ) -> std::result::Result<i64, D::Error> {
        match Value::deserialize(deserializer)? {
            Value::String(text) => text
                .parse()
                .map_err(|_| de::Error::custom(format!("`{text}` is not an integer"))),
            Value::Number(number) => number
                .as_i64()
                .ok_or_else(|| de::Error::custom("priority must be an integer")),
            _ => Err(de::Error::custom("priority must be an integer string")),
        }
    }
}

// ---- builder ------------------------------------------------------------------------------

/// Start a leaf condition on `attribute`.
#[must_use]
pub fn attr(attribute: &str) -> AttrBuilder {
    AttrBuilder {
        attr: attribute.to_owned(),
    }
}

/// Builds a leaf condition.
#[derive(Debug, Clone)]
pub struct AttrBuilder {
    attr: String,
}

impl AttrBuilder {
    fn leaf(self, op: Op) -> Leaf {
        Leaf {
            attr: self.attr,
            op,
            ..Leaf::default()
        }
    }

    fn with_values<I, S>(self, op: Op, values: I) -> Condition
    where
        I: IntoIterator<Item = S>,
        S: Into<String>,
    {
        let mut leaf = self.leaf(op);
        leaf.values = Some(values.into_iter().map(Into::into).collect());
        leaf.into()
    }

    /// Equal to a string.
    #[must_use]
    pub fn eq(self, value: &str) -> Condition {
        let mut leaf = self.leaf(Op::Eq);
        leaf.value = Some(Value::String(value.to_owned()));
        leaf.into()
    }

    /// Equal to a boolean.
    #[must_use]
    pub fn is(self, value: bool) -> Condition {
        let mut leaf = self.leaf(Op::Eq);
        leaf.value = Some(Value::Bool(value));
        leaf.into()
    }

    /// Present and not equal.
    #[must_use]
    pub fn ne(self, value: &str) -> Condition {
        let mut leaf = self.leaf(Op::Ne);
        leaf.value = Some(Value::String(value.to_owned()));
        leaf.into()
    }

    /// One of `values`.
    #[must_use]
    pub fn one_of<I, S>(self, values: I) -> Condition
    where
        I: IntoIterator<Item = S>,
        S: Into<String>,
    {
        self.with_values(Op::In, values)
    }

    /// Present and none of `values`.
    #[must_use]
    pub fn not_in<I, S>(self, values: I) -> Condition
    where
        I: IntoIterator<Item = S>,
        S: Into<String>,
    {
        self.with_values(Op::NotIn, values)
    }

    /// A set sharing an element with `values`.
    #[must_use]
    pub fn intersects<I, S>(self, values: I) -> Condition
    where
        I: IntoIterator<Item = S>,
        S: Into<String>,
    {
        self.with_values(Op::Intersects, values)
    }

    /// `min ≤ amount < max` (either bound optional; same currency only).
    #[must_use]
    pub fn between(self, min: Option<MoneySpec>, max: Option<MoneySpec>) -> Condition {
        let mut leaf = self.leaf(Op::Between);
        leaf.min = min;
        leaf.max = max;
        leaf.into()
    }

    /// Has a value.
    #[must_use]
    pub fn exists(self) -> Condition {
        self.leaf(Op::Exists).into()
    }

    /// Has no value.
    #[must_use]
    pub fn missing(self) -> Condition {
        self.leaf(Op::Missing).into()
    }
}

/// Builds a [`RuleSet`] in code.
#[derive(Debug, Clone, Default)]
#[must_use]
pub struct RuleSetBuilder {
    rules: Vec<RuleEntry>,
    default: Option<DefaultRoute>,
}

impl RuleSetBuilder {
    /// Add a route rule.
    pub fn route(mut self, id: &str, build: impl FnOnce(RuleBuilder) -> RuleBuilder) -> Self {
        self.rules
            .push(build(RuleBuilder(Rule::new(id, RuleKind::Route))).0.into());
        self
    }

    /// Add a constrain rule.
    pub fn constrain(mut self, id: &str, build: impl FnOnce(RuleBuilder) -> RuleBuilder) -> Self {
        self.rules.push(
            build(RuleBuilder(Rule::new(id, RuleKind::Constrain)))
                .0
                .into(),
        );
        self
    }

    /// Add a rule as it is.
    pub fn rule(mut self, rule: Rule) -> Self {
        self.rules.push(rule.into());
        self
    }

    /// Set the default route.
    pub fn default_route(mut self, default: DefaultRoute) -> Self {
        self.default = Some(default);
        self
    }

    /// The rule set.
    ///
    /// # Errors
    ///
    /// [`Error::Config`] when a rule is malformed.
    pub fn build(self) -> Result<RuleSet> {
        let set = RuleSet {
            version: "1".into(),
            rules: self.rules,
            default: self.default,
        };
        set.check_shape()?;
        Ok(set)
    }
}

/// Builds one rule.
#[derive(Debug, Clone)]
#[must_use]
pub struct RuleBuilder(Rule);

impl RuleBuilder {
    /// Higher runs first.
    pub fn priority(mut self, priority: i64) -> Self {
        self.0.priority = priority;
        self
    }

    /// The condition.
    pub fn when(mut self, condition: Condition) -> Self {
        self.0.when = Some(condition);
        self
    }

    /// A description.
    pub fn description(mut self, description: impl Into<String>) -> Self {
        self.0.description = Some(description.into());
        self
    }

    /// Lock it (central rules only).
    pub fn locked(mut self) -> Self {
        self.0.locked = true;
        self
    }

    /// Add a gateway to a route.
    pub fn gateway(mut self, gateway: &str, build: impl FnOnce(RouteEntry) -> RouteEntry) -> Self {
        self.0.then.gateways.push(build(RouteEntry::new(gateway)));
        self
    }

    /// The fallback of a route.
    pub fn fallback(mut self, fallback: Fallback) -> Self {
        self.0.then.fallback = Some(fallback);
        self
    }

    /// The picker of a route.
    pub fn picker(mut self, picker: Picker) -> Self {
        self.0.then.picker = Some(picker);
        self
    }

    /// The currency (route default, or forced by a constraint).
    pub fn currency(mut self, currency: &str) -> Self {
        self.0.then.currency = Some(CurrencyChoice::parse(currency));
        self
    }

    /// Remove gateways.
    pub fn deny<I, S>(mut self, gateways: I) -> Self
    where
        I: IntoIterator<Item = S>,
        S: Into<String>,
    {
        self.0.then.deny = gateways.into_iter().map(Into::into).collect();
        self
    }

    /// Keep only these gateways.
    pub fn allow_only<I, S>(mut self, gateways: I) -> Self
    where
        I: IntoIterator<Item = S>,
        S: Into<String>,
    {
        self.0.then.allow_only = gateways.into_iter().map(Into::into).collect();
        self
    }

    /// Remove methods.
    pub fn deny_methods<I, S>(mut self, methods: I) -> Self
    where
        I: IntoIterator<Item = S>,
        S: Into<String>,
    {
        self.0.then.deny_methods = methods.into_iter().map(Into::into).collect();
        self
    }

    /// Allow only these methods.
    pub fn methods<I, S>(mut self, methods: I) -> Self
    where
        I: IntoIterator<Item = S>,
        S: Into<String>,
    {
        self.0.then.methods = Some(methods.into_iter().map(Into::into).collect());
        self
    }

    /// An FX spread for this rule's conversions.
    pub fn markup_bps(mut self, bps: u32) -> Self {
        self.0.then.markup_bps = Some(bps.to_string());
        self
    }

    /// Flag a payer from another country for review.
    pub fn country_sensitive(mut self) -> Self {
        self.0.then.country_sensitive = true;
        self
    }

    /// Add tags.
    pub fn tags<I, S>(mut self, tags: I) -> Self
    where
        I: IntoIterator<Item = S>,
        S: Into<String>,
    {
        self.0.then.tags = tags.into_iter().map(Into::into).collect();
        self
    }
}
