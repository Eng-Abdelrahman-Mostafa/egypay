//! The pure evaluation: rules + context + clock → a [`Plan`] (what is snapshotted on an intent),
//! and plan + gateway facts → a [`Decision`] (re-run whenever the snapshot is used).
//!
//! Nothing here does I/O or reads a clock or a global: the same inputs give the same decision in
//! every language port (the conformance vectors under `spec/vectors/egypay/routing` pin it).

use std::collections::{BTreeMap, BTreeSet};

use laravel::time::{Timestamp, Weekday, tz::TimeZone};
use serde::{Deserialize, Serialize};
use serde_json::Value;

use super::context::{
    AttrValue, CountryResolution, RoutingContext, is_country_attribute, is_lowercase_attribute,
    is_redacted_attribute,
};
use super::merge::MergedRules;
use super::rules::{
    Condition, CurrencyChoice, DefaultUse, Fallback, Leaf, Op, Picker, RouteEntry, RuleKind,
    SurchargeSpec,
};
use crate::fx::{self, FxError, FxSettings, Rate, RateTable};
use crate::money::{Currency, Money};

/// What evaluation knows about one gateway of the owner.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct GatewayFact {
    /// The driver behind the config name.
    #[serde(default)]
    pub driver: String,
    /// The owner has every required credential.
    #[serde(default)]
    pub configured: bool,
    /// Option `enabled`.
    #[serde(default = "yes")]
    pub enabled: bool,
    /// The circuit breaker is open.
    #[serde(default)]
    pub circuit_open: bool,
    /// The method kinds it offers (the driver's, narrowed by option `methods`); empty = unknown.
    #[serde(default)]
    pub methods: Vec<String>,
    /// The presentment currencies it takes (the fact sheet narrowed by option `currencies`);
    /// `None` = any.
    #[serde(default)]
    pub currencies: Option<Vec<String>>,
    /// Methods available only in some currencies.
    #[serde(default)]
    pub method_currencies: BTreeMap<String, Vec<String>>,
    /// Per-currency limits (`{"USD": {"min_minor": "50"}}`).
    #[serde(default)]
    pub limits: BTreeMap<String, Limit>,
    /// Per-currency step (`{"KWD": "10"}`).
    #[serde(default)]
    pub granularity: BTreeMap<String, String>,
    /// The currency it settles in by default, when it has one.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub default_currency: Option<String>,
    /// Display name.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub label: Option<String>,
}

fn yes() -> bool {
    true
}

impl GatewayFact {
    /// Whether it takes `currency`.
    #[must_use]
    pub fn takes(&self, currency: &str) -> bool {
        self.currencies
            .as_ref()
            .is_none_or(|list| list.iter().any(|c| c.eq_ignore_ascii_case(currency)))
    }

    /// The step amounts in `currency` must be a multiple of.
    #[must_use]
    pub fn step(&self, currency: &str) -> i64 {
        self.granularity
            .get(currency)
            .and_then(|step| step.parse().ok())
            .filter(|step| *step > 0)
            .unwrap_or(1)
    }
}

/// A minimum and/or maximum in one currency (minor units as decimal strings).
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct Limit {
    /// The smallest amount.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub min_minor: Option<String>,
    /// The largest amount.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub max_minor: Option<String>,
}

impl Limit {
    /// A limit.
    #[must_use]
    pub fn new(min: Option<i64>, max: Option<i64>) -> Self {
        Self {
            min_minor: min.map(|v| v.to_string()),
            max_minor: max.map(|v| v.to_string()),
        }
    }

    fn min(&self) -> Option<i64> {
        self.min_minor.as_deref().and_then(|v| v.parse().ok())
    }

    fn max(&self) -> Option<i64> {
        self.max_minor.as_deref().and_then(|v| v.parse().ok())
    }

    /// The stricter of two limits.
    #[must_use]
    pub fn stricter(&self, other: &Self) -> Self {
        let min = match (self.min(), other.min()) {
            (Some(a), Some(b)) => Some(a.max(b)),
            (a, b) => a.or(b),
        };
        let max = match (self.max(), other.max()) {
            (Some(a), Some(b)) => Some(a.min(b)),
            (a, b) => a.or(b),
        };
        Self::new(min, max)
    }
}

/// Everything evaluation needs to know at the moment it runs: the owner's gateways, the rates
/// (for a stored intent: its locked quotes), FX settings, the settings route and the
/// country → currency table.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct GatewayFacts {
    /// By config name.
    #[serde(default)]
    pub gateways: BTreeMap<String, GatewayFact>,
    /// Rates.
    #[serde(default)]
    pub rates: Vec<Rate>,
    /// Rounding and markup.
    #[serde(default)]
    pub fx: FxFacts,
    /// The 0.2 route (`egypay.route` setting, `EGYPAY_ROUTE`, else the default gateway).
    #[serde(default)]
    pub settings_route: Vec<String>,
    /// Country → currency (empty: the built-in table).
    #[serde(default)]
    pub country_currency: BTreeMap<String, String>,
}

/// FX inputs of an evaluation.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct FxFacts {
    /// The rounding.
    #[serde(default)]
    pub rounding: fx::Rounding,
    /// The configured markup in basis points (a rule's wins).
    #[serde(default, with = "u32_string")]
    pub markup_bps: u32,
}

impl From<&FxSettings> for FxFacts {
    fn from(settings: &FxSettings) -> Self {
        Self {
            rounding: settings.rounding,
            markup_bps: settings.markup_bps,
        }
    }
}

mod u32_string {
    use serde::{Deserialize, Deserializer, Serializer, de};
    use serde_json::Value;

    pub(super) fn serialize<S: Serializer>(value: &u32, s: S) -> Result<S::Ok, S::Error> {
        s.serialize_str(&value.to_string())
    }

    pub(super) fn deserialize<'de, D: Deserializer<'de>>(d: D) -> Result<u32, D::Error> {
        match Value::deserialize(d)? {
            Value::String(text) => text.parse().map_err(de::Error::custom),
            Value::Number(number) => number
                .as_u64()
                .and_then(|n| u32::try_from(n).ok())
                .ok_or_else(|| de::Error::custom("not a u32")),
            _ => Err(de::Error::custom("expected an integer string")),
        }
    }
}

/// Built-in ISO 3166 → ISO 4217 table (`spec/data/country-currency.json`).
fn builtin_country_currency() -> &'static BTreeMap<String, String> {
    static TABLE: std::sync::OnceLock<BTreeMap<String, String>> = std::sync::OnceLock::new();
    TABLE.get_or_init(|| {
        serde_json::from_str(include_str!("../../spec/data/country-currency.json"))
            .unwrap_or_default()
    })
}

impl GatewayFacts {
    /// The currency of `country`.
    #[must_use]
    pub fn local_currency(&self, country: &str) -> Option<String> {
        self.country_currency
            .get(country)
            .or_else(|| builtin_country_currency().get(country))
            .cloned()
    }

    fn rate_table(&self) -> RateTable {
        self.rates.iter().cloned().collect()
    }
}

/// `route` or `picker_only`.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum Role {
    /// Tried by a routed checkout, in order.
    Route,
    /// Offered by the picker only (`picker: listed_then_configured`).
    PickerOnly,
}

/// Where the route of a plan comes from.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(tag = "type", rename_all = "snake_case")]
#[non_exhaustive]
pub enum RouteSource {
    /// A route rule matched.
    Rule {
        /// Its id.
        id: String,
        /// Its entries.
        gateways: Vec<RouteEntry>,
        /// Its default currency.
        #[serde(default, skip_serializing_if = "Option::is_none")]
        currency: Option<CurrencyChoice>,
        /// When every entry is unavailable.
        fallback: Fallback,
        /// The picker.
        picker: Picker,
    },
    /// No route rule matched: the rule set's default.
    Default,
}

/// One condition's outcome, for the trace (the actual value is omitted for `customer.id` and
/// `metadata.*`).
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct TraceCondition {
    /// The attribute.
    pub attr: String,
    /// The operator.
    pub op: String,
    /// The value it had (normalised), when not redacted.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub actual: Option<Value>,
    /// The outcome.
    pub result: bool,
}

/// One rule's outcome, for the trace.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct TraceStep {
    /// The rule id.
    pub rule: String,
    /// `route` / `constrain`.
    pub kind: String,
    /// Whether it matched.
    pub matched: bool,
    /// Why it wasn't evaluated (`disabled`, `earlier_route_matched`), in verbose traces.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub skipped: Option<String>,
    /// The leaf conditions.
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub conditions: Vec<TraceCondition>,
}

/// Steps 1–3 of the evaluation: what is stored on an intent.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct Plan {
    /// SHA-256 of the canonical merged rule set.
    pub rules_hash: String,
    /// No rules and the settings route: routing behaves exactly as in 0.2.
    pub legacy: bool,
    /// The matched route rule, or the default.
    pub route: RouteSource,
    /// The default route (for `fallback: default` and when no rule matched).
    pub default: super::rules::DefaultRoute,
    /// Matched constraint ids, in evaluation order.
    pub constraints: Vec<String>,
    /// Gateways denied, with the first constraint that denied them.
    pub deny: BTreeMap<String, String>,
    /// The intersection of `allow_only` lists (`None`: no constraint has one).
    pub allow_only: Option<BTreeSet<String>>,
    /// The intersection of method allow-lists.
    pub allow_methods: Option<BTreeSet<String>>,
    /// The union of `deny_methods`.
    pub deny_methods: BTreeSet<String>,
    /// A currency forced by a constraint, with its id.
    pub forced_currency: Option<(CurrencyChoice, String)>,
    /// A surcharge override from the first matching constraint that has one.
    pub surcharge: Option<Vec<SurchargeSpec>>,
    /// An FX markup from the matching rules (constraint first, then the route rule).
    pub markup_bps: Option<u32>,
    /// The route rule says the country decides the price.
    pub country_sensitive: bool,
    /// Tags of every matched rule.
    pub tags: Vec<String>,
    /// The resolved country.
    pub country: CountryResolution,
    /// The redacted context.
    pub context: Value,
    /// The rules' outcomes.
    pub steps: Vec<TraceStep>,
}

impl Plan {
    /// Every presentment currency the plan names explicitly (not `base`, not `local`).
    #[must_use]
    pub fn fixed_currencies(&self) -> BTreeSet<String> {
        let mut out = BTreeSet::new();
        if let Some((CurrencyChoice::Code(code), _)) = &self.forced_currency {
            out.insert(code.clone());
        }
        if let RouteSource::Rule {
            gateways, currency, ..
        } = &self.route
        {
            if let Some(CurrencyChoice::Code(code)) = currency {
                out.insert(code.clone());
            }
            for entry in gateways {
                if let Some(CurrencyChoice::Code(code)) = &entry.currency {
                    out.insert(code.clone());
                }
                if let Some(code) = &entry.currency_fallback {
                    out.insert(code.to_ascii_uppercase());
                }
            }
        }
        for entry in &self.default.gateways {
            if let Some(CurrencyChoice::Code(code)) = &entry.currency {
                out.insert(code.clone());
            }
        }
        out
    }
}

/// A gateway of a decision.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct Candidate {
    /// The gateway.
    pub gateway: String,
    /// `route` or `picker_only`.
    pub role: Role,
    /// Method kinds offered through it (empty: the gateway's own, unknown here).
    pub methods: Vec<String>,
    /// The presentment currency.
    pub currency: String,
    /// The presentment amount (before any surcharge), when computed.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub amount: Option<Money>,
    /// The rate used, when converted.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub rate: Option<Rate>,
    /// The locked quote's reference, for a stored intent.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub quote: Option<String>,
    /// The route entry's label.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub label: Option<String>,
    /// Whether it can be used.
    pub available: bool,
    /// Why not (closed vocabulary: `denied_by:<rule>`, `not_in_allow_only`, `not_configured`,
    /// `disabled`, `circuit_open`, `currency_unsupported:<CUR>`, `method_unavailable`,
    /// `below_minimum`, `above_maximum`, `rate_not_found`, `amount_too_small`).
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub reason: Option<String>,
}

/// The routing decision: candidates in order, what was dropped and why, and the trace.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct Decision {
    /// SHA-256 of the canonical merged rule set.
    pub rules_hash: String,
    /// The matched route rule (`None`: the default route).
    pub route_rule: Option<String>,
    /// Matched constraints.
    pub constraints: Vec<String>,
    /// Usable gateways, route role first.
    pub candidates: Vec<Candidate>,
    /// Gateways that were considered and dropped.
    pub dropped: Vec<Candidate>,
    /// The route's `fallback: default` was used.
    pub fallback_used: bool,
    /// `no_gateway` when no route candidate is usable.
    pub error: Option<String>,
    /// The route rule says the country decides the price.
    pub country_sensitive: bool,
    /// Tags of the matched rules.
    pub tags: Vec<String>,
    /// The resolved country.
    pub country: CountryResolution,
    /// The redacted context.
    pub context: Value,
    /// The rules' outcomes.
    pub steps: Vec<TraceStep>,
    /// No rules: routing behaves exactly as in 0.2.
    pub legacy: bool,
}

impl Decision {
    /// The candidates a routed checkout tries, in order.
    pub fn route(&self) -> impl Iterator<Item = &Candidate> {
        self.candidates.iter().filter(|c| c.role == Role::Route)
    }

    /// The candidate for `gateway`.
    #[must_use]
    pub fn candidate(&self, gateway: &str) -> Option<&Candidate> {
        self.candidates.iter().find(|c| c.gateway == gateway)
    }

    /// The trace as JSON (the §5.7 shape).
    #[must_use]
    pub fn trace(&self) -> Value {
        serde_json::json!({
            "rules_hash": self.rules_hash,
            "context": self.context,
            "country_resolution": self.country,
            "steps": self.steps,
            "route": { "rule": self.route_rule, "fallback_used": self.fallback_used },
            "candidates": self.candidates,
            "dropped": self.dropped,
            "error": self.error,
        })
    }
}

/// Options of an evaluation.
#[derive(Debug, Clone, Copy, Default, PartialEq, Eq)]
#[non_exhaustive]
pub struct EvaluateOptions {
    /// Record rules that weren't evaluated (disabled, after the first route match).
    pub verbose: bool,
}

/// Steps 1–3: match the rules against the context.
#[must_use]
pub fn plan(
    rules: &MergedRules,
    context: &RoutingContext,
    now: Timestamp,
    options: EvaluateOptions,
) -> Plan {
    let country = context.resolve_country();
    let mut plan = Plan {
        rules_hash: rules.hash(),
        legacy: rules.is_legacy(),
        route: RouteSource::Default,
        default: rules.default.clone(),
        constraints: Vec::new(),
        deny: BTreeMap::new(),
        allow_only: None,
        allow_methods: None,
        deny_methods: BTreeSet::new(),
        forced_currency: None,
        surcharge: None,
        markup_bps: None,
        country_sensitive: false,
        tags: Vec::new(),
        country: country.clone(),
        context: context.redacted(),
        steps: Vec::new(),
    };
    let mut constraint_markup = None;
    let mut route_markup = None;
    let mut routed = false;
    for merged in &rules.rules {
        let rule = &merged.rule;
        if !rule.enabled {
            if options.verbose {
                plan.steps.push(TraceStep {
                    rule: rule.id.clone(),
                    kind: rule.kind.as_str().into(),
                    matched: false,
                    skipped: Some("disabled".into()),
                    conditions: Vec::new(),
                });
            }
            continue;
        }
        if rule.kind == RuleKind::Route && routed {
            if options.verbose {
                plan.steps.push(TraceStep {
                    rule: rule.id.clone(),
                    kind: "route".into(),
                    matched: false,
                    skipped: Some("earlier_route_matched".into()),
                    conditions: Vec::new(),
                });
            }
            continue;
        }
        let mut conditions = Vec::new();
        let matched = rule
            .when
            .as_ref()
            .is_none_or(|when| matches(when, context, &country, now, &mut conditions));
        plan.steps.push(TraceStep {
            rule: rule.id.clone(),
            kind: rule.kind.as_str().into(),
            matched,
            skipped: None,
            conditions,
        });
        if !matched {
            continue;
        }
        let then = &rule.then;
        plan.tags.extend(then.tags.iter().cloned());
        match rule.kind {
            RuleKind::Constrain => {
                plan.constraints.push(rule.id.clone());
                for gateway in &then.deny {
                    plan.deny
                        .entry(gateway.clone())
                        .or_insert_with(|| rule.id.clone());
                }
                if !then.allow_only.is_empty() {
                    let set: BTreeSet<String> = then.allow_only.iter().cloned().collect();
                    plan.allow_only = Some(match plan.allow_only.take() {
                        Some(existing) => existing.intersection(&set).cloned().collect(),
                        None => set,
                    });
                }
                if let Some(methods) = &then.methods {
                    let set: BTreeSet<String> =
                        methods.iter().map(|m| m.to_ascii_lowercase()).collect();
                    plan.allow_methods = Some(match plan.allow_methods.take() {
                        Some(existing) => existing.intersection(&set).cloned().collect(),
                        None => set,
                    });
                }
                plan.deny_methods
                    .extend(then.deny_methods.iter().map(|m| m.to_ascii_lowercase()));
                if plan.forced_currency.is_none()
                    && let Some(currency) = &then.currency
                {
                    plan.forced_currency = Some((currency.clone(), rule.id.clone()));
                }
                if plan.surcharge.is_none() {
                    plan.surcharge.clone_from(&then.surcharge);
                }
                if constraint_markup.is_none() {
                    constraint_markup = then.markup();
                }
            }
            RuleKind::Route => {
                routed = true;
                plan.route = RouteSource::Rule {
                    id: rule.id.clone(),
                    gateways: then.gateways.clone(),
                    currency: then.currency.clone(),
                    fallback: then.fallback.unwrap_or_default(),
                    picker: then.picker.unwrap_or(Picker::Listed),
                };
                plan.country_sensitive = then.country_sensitive;
                route_markup = then.markup();
            }
        }
    }
    plan.markup_bps = constraint_markup.or(route_markup);
    plan
}

/// Steps 4–6: filter the plan's candidates with the facts of the moment.
#[must_use]
pub fn refilter(plan: &Plan, context: &RoutingContext, facts: &GatewayFacts) -> Decision {
    let rates = facts.rate_table();
    let mut decision = Decision {
        rules_hash: plan.rules_hash.clone(),
        route_rule: None,
        constraints: plan.constraints.clone(),
        candidates: Vec::new(),
        dropped: Vec::new(),
        fallback_used: false,
        error: None,
        country_sensitive: plan.country_sensitive,
        tags: plan.tags.clone(),
        country: plan.country.clone(),
        context: plan.context.clone(),
        steps: plan.steps.clone(),
        legacy: plan.legacy,
    };
    let (entries, route_currency, fallback, picker) = match &plan.route {
        RouteSource::Rule {
            id,
            gateways,
            currency,
            fallback,
            picker,
        } => {
            decision.route_rule = Some(id.clone());
            (gateways.clone(), currency.clone(), *fallback, *picker)
        }
        RouteSource::Default => {
            let (entries, picker) = default_entries(plan, facts);
            (entries, None, Fallback::None, picker)
        }
    };
    let filter = Filter {
        plan,
        context,
        facts,
        rates: &rates,
    };
    filter.run(&entries, route_currency.as_ref(), picker, &mut decision);
    let routable = decision.candidates.iter().any(|c| c.role == Role::Route);
    if !routable && fallback == Fallback::Default {
        decision.fallback_used = true;
        let mut fallback_decision = decision.clone();
        fallback_decision.candidates.clear();
        let (entries, picker) = default_entries(plan, facts);
        filter.run(&entries, None, picker, &mut fallback_decision);
        decision.candidates = fallback_decision.candidates;
        decision.dropped = fallback_decision.dropped;
    }
    if !decision.candidates.iter().any(|c| c.role == Role::Route) {
        decision.error = Some("no_gateway".into());
    }
    decision
}

/// Steps 1–6 in one go.
#[must_use]
pub fn evaluate(
    rules: &MergedRules,
    context: &RoutingContext,
    facts: &GatewayFacts,
    now: Timestamp,
    options: EvaluateOptions,
) -> Decision {
    refilter(&plan(rules, context, now, options), context, facts)
}

fn default_entries(plan: &Plan, facts: &GatewayFacts) -> (Vec<RouteEntry>, Picker) {
    let default = &plan.default;
    let picker = default.picker.unwrap_or(Picker::ListedThenConfigured);
    let entries = match default.r#use {
        DefaultUse::SettingsRoute => facts
            .settings_route
            .iter()
            .map(|name| RouteEntry::new(name.clone()))
            .collect(),
        DefaultUse::Gateways => default.gateways.clone(),
        DefaultUse::None => Vec::new(),
    };
    (entries, picker)
}

struct Filter<'a> {
    plan: &'a Plan,
    context: &'a RoutingContext,
    facts: &'a GatewayFacts,
    rates: &'a RateTable,
}

impl Filter<'_> {
    fn run(
        &self,
        entries: &[RouteEntry],
        route_currency: Option<&CurrencyChoice>,
        picker: Picker,
        decision: &mut Decision,
    ) {
        let mut seen = BTreeSet::new();
        let mut all: Vec<(RouteEntry, Role, Option<CurrencyChoice>)> = Vec::new();
        for entry in entries {
            if seen.insert(entry.gateway.clone()) {
                let currency = entry.currency.clone().or_else(|| route_currency.cloned());
                all.push((entry.clone(), Role::Route, currency));
            }
        }
        if picker == Picker::ListedThenConfigured {
            for name in self.facts.gateways.keys() {
                if seen.insert(name.clone()) {
                    all.push((RouteEntry::new(name.clone()), Role::PickerOnly, None));
                }
            }
        }
        for (entry, role, currency) in all {
            let candidate = self.candidate(&entry, role, currency.as_ref());
            if candidate.available {
                decision.candidates.push(candidate);
            } else {
                decision.dropped.push(candidate);
            }
        }
    }

    fn candidate(
        &self,
        entry: &RouteEntry,
        role: Role,
        entry_currency: Option<&CurrencyChoice>,
    ) -> Candidate {
        let base = &self.context.amount;
        let mut candidate = Candidate {
            gateway: entry.gateway.clone(),
            role,
            methods: Vec::new(),
            currency: base.currency.code().to_owned(),
            amount: None,
            rate: None,
            quote: None,
            label: entry.label.clone(),
            available: false,
            reason: None,
        };
        let drop = |mut candidate: Candidate, reason: String| {
            candidate.reason = Some(reason);
            candidate
        };
        if let Some(rule) = self.plan.deny.get(&entry.gateway) {
            return drop(candidate, format!("denied_by:{rule}"));
        }
        if let Some(allowed) = &self.plan.allow_only
            && !allowed.contains(&entry.gateway)
        {
            return drop(candidate, "not_in_allow_only".into());
        }
        let Some(fact) = self
            .facts
            .gateways
            .get(&entry.gateway)
            .filter(|f| f.configured)
        else {
            return drop(candidate, "not_configured".into());
        };
        if candidate.label.is_none() {
            candidate.label.clone_from(&fact.label);
        }
        if !fact.enabled {
            return drop(candidate, "disabled".into());
        }
        if fact.circuit_open {
            return drop(candidate, "circuit_open".into());
        }
        // The presentment currency: a constraint forces, else the entry, else the route, else base.
        let choice = self
            .plan
            .forced_currency
            .as_ref()
            .map(|(choice, _)| choice)
            .or(entry_currency)
            .cloned()
            .unwrap_or(CurrencyChoice::Base);
        let currency = match &choice {
            CurrencyChoice::Base => base.currency.code().to_owned(),
            CurrencyChoice::Code(code) => code.clone(),
            CurrencyChoice::Local => {
                let local = self
                    .plan
                    .country
                    .value
                    .as_deref()
                    .and_then(|country| self.facts.local_currency(country));
                match (local, &entry.currency_fallback) {
                    (Some(local), _) if fact.takes(&local) => local,
                    (_, Some(fallback)) => fallback.to_ascii_uppercase(),
                    (Some(local), None) => local,
                    (None, None) => base.currency.code().to_owned(),
                }
            }
        };
        candidate.currency.clone_from(&currency);
        if !fact.takes(&currency) {
            return drop(candidate, format!("currency_unsupported:{currency}"));
        }
        // Methods: the entry's (else the gateway's) ∩ allow-lists − denials, in this currency,
        // ∩ the requested ones. A gateway with no known methods and no listed ones offers its own.
        let offered: Vec<String> = fact
            .methods
            .iter()
            .map(|m| m.to_ascii_lowercase())
            .collect();
        let requested: Vec<String> = self
            .context
            .methods
            .iter()
            .map(|m| m.trim().to_ascii_lowercase())
            .filter(|m| !m.is_empty())
            .collect();
        let unknown = offered.is_empty() && entry.methods.is_none();
        let mut methods: Vec<String> = if unknown {
            requested.clone()
        } else {
            match &entry.methods {
                Some(listed) => listed
                    .iter()
                    .map(|m| m.to_ascii_lowercase())
                    .filter(|m| offered.is_empty() || offered.contains(m))
                    .collect(),
                None => offered.clone(),
            }
        };
        if let Some(allowed) = &self.plan.allow_methods {
            methods.retain(|m| allowed.contains(m));
        }
        methods.retain(|m| !self.plan.deny_methods.contains(m));
        methods.retain(|m| {
            fact.method_currencies
                .get(m)
                .is_none_or(|list| list.iter().any(|c| c.eq_ignore_ascii_case(&currency)))
        });
        if !requested.is_empty() {
            methods.retain(|m| requested.contains(m));
        }
        if methods.is_empty() && !(unknown && requested.is_empty()) {
            return drop(candidate, "method_unavailable".into());
        }
        candidate.methods = methods;
        // The amount, converted once with the gateway's step.
        let Ok(to) = Currency::new(&currency) else {
            return drop(candidate, format!("currency_unsupported:{currency}"));
        };
        let Some(rate) = self.rates.find(&base.currency, &to) else {
            return drop(candidate, "rate_not_found".into());
        };
        let markup = if to == base.currency {
            0
        } else {
            self.plan.markup_bps.unwrap_or(self.facts.fx.markup_bps)
        };
        let amount = match fx::convert(
            base,
            &rate,
            self.facts.fx.rounding,
            markup,
            fact.step(&currency),
        ) {
            Ok(amount) => amount,
            Err(FxError::AmountTooSmall) => return drop(candidate, "amount_too_small".into()),
            Err(error) => return drop(candidate, error.code().into()),
        };
        if to != base.currency {
            candidate.rate = Some(rate);
        }
        candidate.amount = Some(amount.clone());
        if let Some(limit) = fact.limits.get(&currency) {
            if limit.min().is_some_and(|min| amount.minor < min) {
                return drop(candidate, "below_minimum".into());
            }
            if limit.max().is_some_and(|max| amount.minor > max) {
                return drop(candidate, "above_maximum".into());
            }
        }
        candidate.available = true;
        candidate
    }
}

/// Evaluate a condition tree, recording leaf outcomes.
fn matches(
    condition: &Condition,
    context: &RoutingContext,
    country: &CountryResolution,
    now: Timestamp,
    trace: &mut Vec<TraceCondition>,
) -> bool {
    match condition {
        Condition::All { all } => {
            let mut result = true;
            for child in all {
                if !matches(child, context, country, now, trace) {
                    result = false;
                    break;
                }
            }
            result
        }
        Condition::Any { any } => {
            let mut result = false;
            for child in any {
                if matches(child, context, country, now, trace) {
                    result = true;
                    break;
                }
            }
            result
        }
        Condition::Not { not } => !matches(not, context, country, now, trace),
        Condition::Leaf(leaf) => {
            let actual = if leaf.attr == "now" {
                None
            } else {
                context.value(&leaf.attr, country)
            };
            let result = leaf_matches(leaf, actual.as_ref(), now);
            trace.push(TraceCondition {
                attr: leaf.attr.clone(),
                op: leaf.op.as_str().into(),
                actual: if is_redacted_attribute(&leaf.attr) {
                    None
                } else if leaf.attr == "now" {
                    Some(Value::String(now.to_string()))
                } else {
                    actual.as_ref().map(attr_json)
                },
                result,
            });
            result
        }
    }
}

fn attr_json(value: &AttrValue) -> Value {
    match value {
        AttrValue::Text(text) => Value::String(text.clone()),
        AttrValue::Bool(flag) => Value::Bool(*flag),
        AttrValue::Set(set) => serde_json::json!(set),
        AttrValue::Money(money) => {
            serde_json::json!({"minor": money.minor.to_string(), "currency": money.currency.code()})
        }
    }
}

/// Normalise a rule operand the way the attribute is normalised.
fn operand(attr: &str, value: &str) -> String {
    if is_country_attribute(attr) || attr == "currency" {
        value.trim().to_ascii_uppercase()
    } else if is_lowercase_attribute(attr) {
        value.trim().to_ascii_lowercase()
    } else {
        value.to_owned()
    }
}

/// One leaf. A missing attribute makes every operator false except `missing` (and `any`).
pub(crate) fn leaf_matches(leaf: &Leaf, actual: Option<&AttrValue>, now: Timestamp) -> bool {
    match leaf.op {
        Op::Any => return true,
        Op::Missing => return leaf.attr != "now" && actual.is_none(),
        Op::Time => return time_matches(leaf, now),
        _ => {}
    }
    let Some(actual) = actual else {
        return false;
    };
    let values: BTreeSet<String> = leaf
        .values
        .iter()
        .flatten()
        .map(|value| operand(&leaf.attr, value))
        .collect();
    match (leaf.op, actual) {
        (Op::Exists, _) => true,
        (Op::Eq | Op::Ne, AttrValue::Text(text)) => {
            let equal = leaf
                .value
                .as_ref()
                .and_then(Value::as_str)
                .is_some_and(|value| operand(&leaf.attr, value) == *text);
            (leaf.op == Op::Eq) == equal
        }
        (Op::Eq | Op::Ne, AttrValue::Bool(flag)) => {
            let equal = leaf
                .value
                .as_ref()
                .and_then(Value::as_bool)
                .is_some_and(|value| value == *flag);
            (leaf.op == Op::Eq) == equal
        }
        (Op::In, AttrValue::Text(text)) => values.contains(text),
        (Op::NotIn, AttrValue::Text(text)) => !values.contains(text),
        (Op::In | Op::Intersects, AttrValue::Set(set)) => !set.is_disjoint(&values),
        (Op::NotIn | Op::Disjoint, AttrValue::Set(set)) => set.is_disjoint(&values),
        (Op::ContainsAll, AttrValue::Set(set)) => values.is_subset(set),
        (Op::Between, AttrValue::Money(amount)) => between(leaf, amount),
        _ => false,
    }
}

fn between(leaf: &Leaf, amount: &Money) -> bool {
    let code = amount.currency.code();
    for (bound, is_min) in [(&leaf.min, true), (&leaf.max, false)] {
        let Some(bound) = bound else {
            continue;
        };
        if !bound.currency.trim().eq_ignore_ascii_case(code) {
            return false;
        }
        let Some(minor) = bound.minor_units() else {
            return false;
        };
        let inside = if is_min {
            amount.minor >= minor
        } else {
            amount.minor < minor
        };
        if !inside {
            return false;
        }
    }
    true
}

fn parse_hhmm(text: &str) -> Option<i32> {
    let (hours, minutes) = text.split_once(':')?;
    let (hours, minutes): (i32, i32) = (hours.parse().ok()?, minutes.parse().ok()?);
    ((0..=24).contains(&hours) && (0..60).contains(&minutes) && hours * 60 + minutes <= 24 * 60)
        .then_some(hours * 60 + minutes)
}

pub(crate) fn weekday_name(day: Weekday) -> &'static str {
    match day {
        Weekday::Monday => "mon",
        Weekday::Tuesday => "tue",
        Weekday::Wednesday => "wed",
        Weekday::Thursday => "thu",
        Weekday::Friday => "fri",
        Weekday::Saturday => "sat",
        Weekday::Sunday => "sun",
    }
}

fn time_matches(leaf: &Leaf, now: Timestamp) -> bool {
    let Some(zone) = leaf.tz.as_deref().and_then(|tz| TimeZone::get(tz).ok()) else {
        return false;
    };
    let local = now.to_zoned_datetime(zone);
    let minute = i32::from(local.hour()) * 60 + i32::from(local.minute());
    let from = leaf.from.as_deref().map_or(Some(0), parse_hhmm);
    let to = leaf.to.as_deref().map_or(Some(24 * 60), parse_hhmm);
    let (Some(from), Some(to)) = (from, to) else {
        return false;
    };
    let today = weekday_name(local.weekday());
    let yesterday = weekday_name(local.weekday().previous());
    let day_listed = |day: &str| {
        leaf.days
            .as_ref()
            .is_none_or(|days| days.iter().any(|d| d == day))
    };
    if from <= to {
        day_listed(today) && minute >= from && minute < to
    } else {
        // Spans midnight: the window belongs to the day it starts.
        (day_listed(today) && minute >= from) || (day_listed(yesterday) && minute < to)
    }
}

/// Whether `tz` is a known IANA zone.
#[must_use]
pub fn is_time_zone(tz: &str) -> bool {
    TimeZone::get(tz).is_ok()
}
