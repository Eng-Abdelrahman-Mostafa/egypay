//! Gateway routing: which gateways may take a checkout, in which order, and when a failure may
//! move on to the next one.
//!
//! # Availability
//!
//! A gateway is a candidate for a checkout only when all of these hold (see [`availability`]):
//!
//! - it is enabled (option `enabled`, default `true`; a disabled gateway still verifies and
//!   settles the payments it already created);
//! - the owner's credentials are configured (every required key);
//! - its circuit is closed (see [`CircuitBreaker`]);
//! - it offers every requested method (the driver's [`Capabilities::methods`] and the option
//!   `methods`), the currency (option `currencies`) and the amount (`min_minor`, `max_minor`).
//!
//! # Failover
//!
//! A routed checkout tries the candidates in order. After a failure it moves on **only** when the
//! failure proves the provider holds no payment ([`Error::allows_failover`]): the gateway was
//! unavailable, the request never left (connection refused, DNS), or the provider explicitly
//! refused it (4xx other than 408/409). A timeout, a server error, an unreadable answer or a
//! connection that broke after sending stops routing: the attempt stays `pending` and
//! reconciliation asks the provider later, because paying twice is worse than not paying.
//!
//! [`Capabilities::methods`]: crate::gateway::Capabilities::methods
//! [`Error::allows_failover`]: crate::Error::allows_failover

pub mod context;
pub mod evaluate;
pub mod merge;
pub mod rules;
pub mod sources;
pub mod validate;

pub use context::{CountryResolution, CountrySignals, CountrySource, RoutingContext, TrustedEdge};
pub use evaluate::{
    Candidate, Decision, EvaluateOptions, GatewayFact, GatewayFacts, Limit, Plan, Role, evaluate,
    plan, refilter,
};
pub use merge::{Diagnostic, LayerOwner, MergedRules, RuleLayer, merge};
pub use rules::{Rule, RuleKind, RuleSet, attr};
pub use sources::{
    ConfigRules, DatabaseRules, RulesSource, RulesSources, SettingsRules, StaticRules,
};
pub use validate::{Report, validate, validate_json};

use std::collections::HashMap;
use std::sync::{Mutex, PoisonError};
use std::time::{Duration, Instant};

use serde::{Deserialize, Serialize};

use crate::error::{Error, Result};
use crate::fees::FeeBreakdown;
use crate::manager::Driver;
use crate::method::PaymentMethod;
use crate::money::Money;

/// The gateways a routed checkout tries, primary first.
///
/// ```
/// use egypay::routing::Route;
///
/// let route = Route::primary("paymob").then("kashier").then("fawry");
/// assert_eq!(route.gateways(), ["paymob", "kashier", "fawry"]);
/// ```
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
pub struct Route {
    gateways: Vec<String>,
}

impl Route {
    /// A route through `gateways`, in order.
    #[must_use]
    pub fn new<I: IntoIterator<Item = S>, S: Into<String>>(gateways: I) -> Self {
        let mut route = Self::default();
        for gateway in gateways {
            route = route.then(gateway);
        }
        route
    }

    /// A route starting with `gateway`.
    #[must_use]
    pub fn primary(gateway: impl Into<String>) -> Self {
        Self::default().then(gateway)
    }

    /// Add a fallback (ignored when already on the route).
    #[must_use]
    pub fn then(mut self, gateway: impl Into<String>) -> Self {
        let gateway = gateway.into();
        if !gateway.is_empty() && !self.gateways.contains(&gateway) {
            self.gateways.push(gateway);
        }
        self
    }

    /// The gateways, primary first.
    #[must_use]
    pub fn gateways(&self) -> &[String] {
        &self.gateways
    }

    /// Whether the route names no gateway.
    #[must_use]
    pub fn is_empty(&self) -> bool {
        self.gateways.is_empty()
    }
}

/// One row of a payment-method picker: a gateway and a method it can take for an intent.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[non_exhaustive]
pub struct GatewayOption {
    /// The gateway (driver config name) to pass back to
    /// [`Payments::execute`](crate::Payments::execute).
    pub gateway: String,
    /// The driver behind it.
    pub driver: String,
    /// Display name (option `label`).
    pub label: String,
    /// Logo key a frontend maps to an image (option `logo`, else the driver name).
    pub logo: String,
    /// The method kind ([`PaymentMethod::kind`]).
    pub method: String,
    /// What the customer pays through this option: the intent's amount plus any surcharge.
    pub total: Money,
    /// The surcharge added for this gateway and method (zero when none).
    pub surcharge: Money,
    /// The gateway cost and commission on the total, from the fee schedule.
    pub fees: FeeBreakdown,
    /// The smallest amount the gateway takes (option `min_minor`).
    pub min: Option<Money>,
    /// The largest amount the gateway takes (option `max_minor`).
    pub max: Option<Money>,
    /// Whether it can be chosen now.
    pub available: bool,
    /// Why not, when it can't.
    pub reason: Option<String>,
    /// The method as the provider lists it, when the provider lists its own methods
    /// ([`Gateway::provider_methods`](crate::Gateway::provider_methods)): pass
    /// `selection.method` = this method back to choose it.
    pub provider_method: Option<PaymentMethod>,
    /// What the provider itself charges the customer on top of `total` for this method (its
    /// service charge), when it lists one. The provider adds it to what it collects: egypay
    /// does not add it to the payment's amount.
    pub provider_charge: Option<Money>,
    /// The provider's name for the method, when it lists its own methods.
    pub provider_label: Option<String>,
    /// For an option in another currency than the intent: the intent amount it collects.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub base_amount: Option<Money>,
    /// The locked exchange rate behind `total`, when converted.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub rate: Option<crate::fx::Rate>,
    /// `route` (the rules' route) or `picker_only`, when routing rules decided.
    #[serde(skip_serializing_if = "Option::is_none")]
    pub role: Option<Role>,
}

/// A customer's choice from the picker, for [`Payments::execute`](crate::Payments::execute).
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub struct Selection {
    /// The gateway (driver config name).
    pub gateway: String,
    /// The method, `None` for the gateway's default page.
    pub method: Option<PaymentMethod>,
    /// Driver options for this attempt (`wallet_phone`, …), added to the intent's.
    pub options: serde_json::Map<String, serde_json::Value>,
}

impl Selection {
    /// Pay through `gateway` with its default method set.
    #[must_use]
    pub fn new(gateway: impl Into<String>) -> Self {
        Self {
            gateway: gateway.into(),
            method: None,
            options: serde_json::Map::new(),
        }
    }

    /// Pay with `method`.
    #[must_use]
    pub fn method(mut self, method: PaymentMethod) -> Self {
        self.method = Some(method);
        self
    }

    /// Add a driver option (`wallet_phone`, `valu_customer_code`, …).
    #[must_use]
    pub fn option(mut self, key: &str, value: impl Into<serde_json::Value>) -> Self {
        self.options.insert(key.to_owned(), value.into());
        self
    }
}

/// An attempt that failed without reaching the provider, so routing moved on.
#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[non_exhaustive]
pub struct SkippedGateway {
    /// The gateway.
    pub gateway: String,
    /// Why it was skipped (unavailable, refused, unreachable).
    pub reason: String,
    /// The attempt's reference, when an attempt was stored.
    pub reference: Option<String>,
}

/// Whether `driver` can take a payment of `amount` with the method kinds `methods` (empty: the
/// gateway's default set).
///
/// # Errors
///
/// [`Error::Unavailable`] (disabled, method, currency or amount out of range) or
/// [`Error::NotConfigured`] (required credentials missing).
pub fn availability(driver: &Driver, amount: &Money, methods: &[&str]) -> Result<()> {
    availability_with(driver, amount, methods, true)
}

/// [`availability`], optionally without the `min_minor`/`max_minor` options (a rules decision
/// applied per-currency limits already).
///
/// # Errors
///
/// As [`availability`].
pub fn availability_with(
    driver: &Driver,
    amount: &Money,
    methods: &[&str],
    check_limits: bool,
) -> Result<()> {
    let config = driver.config();
    let unavailable = |reason: String| Error::Unavailable {
        driver: config.name.clone(),
        reason,
    };
    if !config.is_enabled() {
        return Err(unavailable("disabled".into()));
    }
    let missing = driver.gateway().config_keys().missing(config);
    if !missing.is_empty() {
        return Err(Error::NotConfigured {
            driver: config.name.clone(),
            missing: missing.join(", "),
        });
    }
    let offered = driver.capabilities().methods;
    let allowed = config.methods();
    for method in methods {
        if *method == "other" {
            continue;
        }
        if !offered.is_empty() && !offered.contains(method) {
            return Err(unavailable(format!("does not offer {method}")));
        }
        if !allowed.is_empty() && !allowed.iter().any(|kind| kind == method) {
            return Err(unavailable(format!("{method} is not enabled")));
        }
    }
    let currencies = config.currencies();
    let code = amount.currency.code();
    if !currencies.is_empty() && !currencies.iter().any(|currency| currency == code) {
        return Err(unavailable(format!("does not take {code}")));
    }
    let facts = driver.capabilities().currencies;
    if let Some(taken) = &facts.currencies
        && !taken.iter().any(|currency| currency == code)
    {
        return Err(unavailable(format!("does not take {code}")));
    }
    if let Some(min) = facts.minimums.get(code)
        && amount.minor < *min
    {
        return Err(unavailable(format!(
            "below the provider's minimum of {}",
            Money::new(*min, amount.currency.clone()).to_decimal_string()
        )));
    }
    if !check_limits {
        return Ok(());
    }
    if let Some(min) = config.min_minor()
        && amount.minor < min
    {
        return Err(unavailable(format!(
            "below the minimum of {}",
            Money::new(min, amount.currency.clone()).to_decimal_string()
        )));
    }
    if let Some(max) = config.max_minor()
        && amount.minor > max
    {
        return Err(unavailable(format!(
            "above the maximum of {}",
            Money::new(max, amount.currency.clone()).to_decimal_string()
        )));
    }
    Ok(())
}

#[derive(Debug, Clone, Copy, Default)]
struct CircuitState {
    failures: u32,
    open_until: Option<Instant>,
}

/// Per-(owner, gateway) circuit breaker: `threshold` consecutive outages (transport failures and
/// server errors, [`Error::is_outage`]) open the circuit for `cooldown`; while open the gateway is
/// skipped without a request. After the cooldown one request is let through; a success closes the
/// circuit, a failure opens it again. State is per process.
#[derive(Debug)]
pub struct CircuitBreaker {
    threshold: u32,
    cooldown: Duration,
    states: Mutex<HashMap<(String, String), CircuitState>>,
}

impl CircuitBreaker {
    /// A breaker; `threshold = 0` disables it.
    #[must_use]
    pub fn new(threshold: u32, cooldown: Duration) -> Self {
        Self {
            threshold,
            cooldown,
            states: Mutex::new(HashMap::new()),
        }
    }

    fn key(owner: &str, gateway: &str) -> (String, String) {
        (owner.to_owned(), gateway.to_owned())
    }

    /// Whether `gateway` of `owner` (a `tenant_id` key) may be called now.
    #[must_use]
    pub fn is_closed(&self, owner: &str, gateway: &str) -> bool {
        if self.threshold == 0 {
            return true;
        }
        let mut states = self.states.lock().unwrap_or_else(PoisonError::into_inner);
        let Some(state) = states.get_mut(&Self::key(owner, gateway)) else {
            return true;
        };
        match state.open_until {
            Some(until) if Instant::now() < until => false,
            Some(_) => {
                // Half open: let one request through; its outcome decides.
                state.open_until = None;
                state.failures = self.threshold.saturating_sub(1);
                true
            }
            None => true,
        }
    }

    /// Record the outcome of a call.
    pub fn record(&self, owner: &str, gateway: &str, outcome: std::result::Result<(), &Error>) {
        if self.threshold == 0 {
            return;
        }
        let mut states = self.states.lock().unwrap_or_else(PoisonError::into_inner);
        let key = Self::key(owner, gateway);
        match outcome {
            Ok(()) => {
                states.remove(&key);
            }
            Err(error) if error.is_outage() => {
                let state = states.entry(key).or_default();
                state.failures = state.failures.saturating_add(1);
                if state.failures >= self.threshold {
                    state.open_until = Some(Instant::now() + self.cooldown);
                    tracing::warn!(gateway, owner, "egypay opened the gateway's circuit");
                }
            }
            Err(_) => {
                // A refusal (bad request, declined) says nothing about the gateway's health.
                states.remove(&key);
            }
        }
    }

    /// Close every circuit (tests, an operator override).
    pub fn reset(&self) {
        self.states
            .lock()
            .unwrap_or_else(PoisonError::into_inner)
            .clear();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn routes_keep_order_and_drop_duplicates() {
        let route = Route::new(["a", "b"]).then("a").then("c").then("");
        assert_eq!(route.gateways(), ["a", "b", "c"]);
        assert!(Route::default().is_empty());
    }

    #[test]
    fn circuits_open_after_outages_and_half_open_after_the_cooldown() {
        let breaker = CircuitBreaker::new(2, Duration::from_millis(30));
        let outage = Error::timed_out("x");
        let refusal = Error::InvalidRequest("bad".into());
        breaker.record("", "x", Err(&outage));
        assert!(breaker.is_closed("", "x"));
        breaker.record("", "x", Err(&outage));
        assert!(!breaker.is_closed("", "x"));
        assert!(breaker.is_closed("7", "x"), "per owner");
        std::thread::sleep(Duration::from_millis(40));
        assert!(breaker.is_closed("", "x"), "half open");
        breaker.record("", "x", Err(&outage));
        assert!(!breaker.is_closed("", "x"), "one more outage reopens it");
        breaker.reset();
        breaker.record("", "x", Err(&refusal));
        breaker.record("", "x", Err(&refusal));
        assert!(breaker.is_closed("", "x"), "refusals don't count");
        breaker.record("", "x", Err(&outage));
        breaker.record("", "x", Ok(()));
        breaker.record("", "x", Err(&outage));
        assert!(breaker.is_closed("", "x"), "a success resets the count");
        let off = CircuitBreaker::new(0, Duration::from_secs(1));
        off.record("", "x", Err(&outage));
        assert!(off.is_closed("", "x"));
    }
}
