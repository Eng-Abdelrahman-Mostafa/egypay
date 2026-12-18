//! Configuration: the default driver, sandbox/live mode, each driver's credentials and options,
//! and the webhook/return settings.
//!
//! [`EgypayConfig::from_env`] reads:
//!
//! | Variable | Meaning | Default |
//! | --- | --- | --- |
//! | `EGYPAY_DEFAULT` | default driver | `paymob` |
//! | `EGYPAY_MODE` | `sandbox` or `live` for every driver | `sandbox` |
//! | `EGYPAY_<DRIVER>_MODE` | per-driver mode | `EGYPAY_MODE` |
//! | `EGYPAY_<DRIVER>_<KEY>` | a credential or option the driver declares (see `egypay:drivers`) | — |
//! | `EGYPAY_PREFIX` | URL prefix of the webhook/return/status routes | `egypay` |
//! | `EGYPAY_ROUTES` | register the routes from the service provider | `true` |
//! | `EGYPAY_STATUS_ROUTE` | expose `GET /{prefix}/transactions/{reference}/{tenant?}` for polling | `false` |
//! | `EGYPAY_WEBHOOK_QUEUE` | process webhooks in a queued job | `false` |
//! | `EGYPAY_WEBHOOK_QUEUE_NAME` | the queue | `default` |
//! | `EGYPAY_WEBHOOK_TOLERANCE` | max age in seconds of a signed callback timestamp, `0` = off | `0` |
//! | `EGYPAY_RETURN_SUCCESS_URL`, `_FAILURE_URL`, `_PENDING_URL` | where the return route sends the browser | `/` |
//! | `EGYPAY_HTTP_TIMEOUT` | seconds per provider call | `30` |
//! | `EGYPAY_RECONCILE_AFTER` | minutes before `egypay:reconcile` inquires a pending payment | `15` |
//! | `EGYPAY_RECONCILE_MAX_AGE_DAYS` | days after which `egypay:reconcile` stops inquiring an open payment | `14` |
//! | `EGYPAY_STORAGE` | `central` (every owner's rows in the central database) or `scoped` (each owner's rows on its own connection) | `central` |
//! | `EGYPAY_ROUTE` | gateways tried in order for routed checkouts (primary first) | the default driver |
//! | `EGYPAY_CIRCUIT_THRESHOLD` | consecutive outages that open a gateway's circuit, `0` = off | `5` |
//! | `EGYPAY_CIRCUIT_COOLDOWN` | seconds a circuit stays open | `60` |
//! | `EGYPAY_ROUTING_RULES` | routing rules (a rule-set JSON document), central | none (0.2 routing) |
//! | `EGYPAY_ROUTING_RULES_PATH` | a file holding the rule set (instead of the variable) | — |
//! | `EGYPAY_ROUTING_RULES_TABLE` | read rules from the `payment_routing_rules` table too | `false` |
//! | `EGYPAY_ROUTING_ADMIN_ROUTES` | expose the routing admin routes (simulate, validate, rules) | `false` |
//! | `EGYPAY_FX_RATES` | static exchange rates, `USD:EGP=48.25,SAR:EGP=13.10` | none |
//! | `EGYPAY_FX_ROUNDING` | `half_up`, `half_even`, `floor`, … | `half_up` |
//! | `EGYPAY_FX_MARKUP_BPS` | spread added before rounding, in basis points | `0` |
//! | `EGYPAY_FX_QUOTE_TTL` | seconds an intent's exchange rate stays locked | `1800` |
//! | `EGYPAY_CALLBACK_GATEWAYS` | gateways the single callback URL tries | every configured one |
//! | `EGYPAY_<DRIVER>_ENABLED`, `_METHODS`, `_CURRENCIES`, `_MIN_MINOR`, `_MAX_MINOR`, `_AMOUNT_POLICY`, `_LABEL`, `_LOGO` | per-gateway availability and display (see [`DriverConfig::is_enabled`]) | enabled, everything |
//! | `APP_URL` | base of the webhook URLs sent to providers | `http://localhost` |
//!
//! Where the tables are is the [`Storage`] choice: with `central` (the default) the payment tables
//! exist only in the central database and every tenant's rows carry its `tenant_id`; with `scoped`
//! a tenant's rows live on the tenant's connection (its own database with database-per-tenant
//! isolation). See [`migrations`](crate::migrations).

use std::collections::BTreeMap;
use std::fmt;
use std::str::FromStr;

use laravel::config::Env;
use serde::{Deserialize, Serialize};

use crate::error::{Error, Result};
use crate::secret::Secret;

/// Sandbox (test keys, staging hosts) or live.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
#[non_exhaustive]
pub enum Mode {
    /// Test credentials and staging hosts.
    #[default]
    Sandbox,
    /// Real money.
    Live,
}

impl Mode {
    /// `sandbox` or `live`.
    #[must_use]
    pub const fn as_str(self) -> &'static str {
        match self {
            Self::Sandbox => "sandbox",
            Self::Live => "live",
        }
    }

    /// Whether this is live mode.
    #[must_use]
    pub const fn is_live(self) -> bool {
        matches!(self, Self::Live)
    }
}

impl fmt::Display for Mode {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(self.as_str())
    }
}

impl FromStr for Mode {
    type Err = Error;

    fn from_str(value: &str) -> Result<Self> {
        match value.trim().to_ascii_lowercase().as_str() {
            "sandbox" | "test" | "staging" => Ok(Self::Sandbox),
            "live" | "production" | "prod" => Ok(Self::Live),
            other => Err(Error::Config(format!(
                "`{other}` is not a mode (sandbox or live)"
            ))),
        }
    }
}

/// Where the payment tables live.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
#[non_exhaustive]
pub enum Storage {
    /// Every row in the central database, told apart by `tenant_id`, whatever the tenancy layout.
    /// The tables exist only centrally. Default (and 0.1's behaviour).
    #[default]
    Central,
    /// Each owner's rows on its own connection: a tenant's in its database (with
    /// database-per-tenant isolation), the central application's centrally. The tables exist in
    /// both places (`tenants:migrate` with [`migrations::tenant`](crate::migrations::tenant)).
    Scoped,
}

impl Storage {
    /// Parse `central` or `scoped`.
    #[must_use]
    pub fn parse(value: &str) -> Option<Self> {
        match value.trim().to_ascii_lowercase().as_str() {
            "central" => Some(Self::Central),
            "scoped" | "tenant" => Some(Self::Scoped),
            _ => None,
        }
    }
}

/// How the settlement treats the amount a provider reports.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
#[non_exhaustive]
pub enum AmountPolicy {
    /// The exact stored amount and currency (default).
    #[default]
    Exact,
    /// At least the stored amount, in the same currency: for gateways that add their own fee on
    /// the hosted page. The amount actually paid is recorded.
    AtLeast,
}

impl AmountPolicy {
    /// Parse `exact` or `at_least`.
    #[must_use]
    pub fn parse(value: &str) -> Option<Self> {
        match value.trim().to_ascii_lowercase().as_str() {
            "exact" => Some(Self::Exact),
            "at_least" | "at-least" | "covers" => Some(Self::AtLeast),
            _ => None,
        }
    }
}

/// The option keys every driver accepts on top of its own: availability and display.
pub const COMMON_OPTIONS: &[&str] = &[
    "enabled",
    "methods",
    "currencies",
    "min_minor",
    "max_minor",
    "amount_policy",
    "label",
    "logo",
];

fn csv(value: Option<&str>) -> Vec<String> {
    value
        .map(|value| {
            value
                .split(',')
                .map(|part| part.trim().to_ascii_lowercase())
                .filter(|part| !part.is_empty())
                .collect()
        })
        .unwrap_or_default()
}

/// One driver's settings: which built-in driver it uses, the mode, its credentials (secrets) and
/// its options (non-secret: base URLs, integration ids, merchant ids).
///
/// A config name may differ from the driver: `paymob_ksa` can use the `paymob` driver with KSA
/// credentials and `base_url`.
#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[non_exhaustive]
pub struct DriverConfig {
    /// The config name (the name applications pass to `driver(..)`).
    pub name: String,
    /// The built-in or extended driver that handles it (defaults to `name`).
    pub driver: String,
    /// Sandbox or live.
    pub mode: Mode,
    /// Secret values, by key (`secret_key`, `hmac_secret`, ...).
    #[serde(default)]
    pub credentials: BTreeMap<String, Secret>,
    /// Non-secret values, by key (`public_key`, `integration_ids`, `base_url`, ...).
    #[serde(default)]
    pub options: BTreeMap<String, String>,
}

impl DriverConfig {
    /// A config named after its driver.
    #[must_use]
    pub fn new(driver: impl Into<String>) -> Self {
        let driver = driver.into();
        Self {
            name: driver.clone(),
            driver,
            ..Self::default()
        }
    }

    /// Use another driver for this config name.
    #[must_use]
    pub fn using(mut self, driver: impl Into<String>) -> Self {
        self.driver = driver.into();
        self
    }

    /// Rename the config.
    #[must_use]
    pub fn named(mut self, name: impl Into<String>) -> Self {
        self.name = name.into();
        self
    }

    /// Set the mode.
    #[must_use]
    pub const fn mode(mut self, mode: Mode) -> Self {
        self.mode = mode;
        self
    }

    /// Set a credential.
    #[must_use]
    pub fn credential(mut self, key: &str, value: impl Into<Secret>) -> Self {
        self.credentials.insert(key.to_owned(), value.into());
        self
    }

    /// Set an option.
    #[must_use]
    pub fn option(mut self, key: &str, value: impl Into<String>) -> Self {
        self.options.insert(key.to_owned(), value.into());
        self
    }

    /// A required credential.
    ///
    /// # Errors
    ///
    /// [`Error::NotConfigured`] when missing or empty.
    pub fn secret(&self, key: &str) -> Result<&Secret> {
        self.credentials
            .get(key)
            .filter(|secret| !secret.is_empty())
            .ok_or_else(|| Error::NotConfigured {
                driver: self.name.clone(),
                missing: key.to_owned(),
            })
    }

    /// A required option.
    ///
    /// # Errors
    ///
    /// [`Error::NotConfigured`] when missing or empty.
    pub fn require(&self, key: &str) -> Result<&str> {
        self.get(key).ok_or_else(|| Error::NotConfigured {
            driver: self.name.clone(),
            missing: key.to_owned(),
        })
    }

    /// An option, `None` when missing or empty.
    #[must_use]
    pub fn get(&self, key: &str) -> Option<&str> {
        self.options
            .get(key)
            .map(|value| value.trim())
            .filter(|value| !value.is_empty())
    }

    /// The `base_url` option, or the default for the mode, without a trailing slash.
    #[must_use]
    pub fn base_url(&self, sandbox: &str, live: &str) -> String {
        self.get("base_url")
            .unwrap_or(match self.mode {
                Mode::Sandbox => sandbox,
                Mode::Live => live,
            })
            .trim_end_matches('/')
            .to_owned()
    }

    /// Whether new checkouts may use this gateway (option `enabled`, default `true`). A disabled
    /// gateway still verifies and settles the payments it created.
    #[must_use]
    pub fn is_enabled(&self) -> bool {
        self.get("enabled").is_none_or(|value| {
            !matches!(
                value.to_ascii_lowercase().as_str(),
                "false" | "0" | "no" | "off"
            )
        })
    }

    /// The method kinds this gateway is offered for (option `methods`, comma separated
    /// [`PaymentMethod::kind`](crate::PaymentMethod::kind)s); empty: everything it supports.
    #[must_use]
    pub fn methods(&self) -> Vec<String> {
        csv(self.get("methods"))
    }

    /// The currencies this gateway is offered for (option `currencies`); empty: any.
    #[must_use]
    pub fn currencies(&self) -> Vec<String> {
        csv(self.get("currencies"))
            .into_iter()
            .map(|code| code.to_ascii_uppercase())
            .collect()
    }

    /// The smallest amount, in minor units, offered through this gateway (option `min_minor`).
    #[must_use]
    pub fn min_minor(&self) -> Option<i64> {
        self.get("min_minor").and_then(|value| value.parse().ok())
    }

    /// The largest amount, in minor units, offered through this gateway (option `max_minor`).
    #[must_use]
    pub fn max_minor(&self) -> Option<i64> {
        self.get("max_minor").and_then(|value| value.parse().ok())
    }

    /// The amount policy (option `amount_policy`: `exact` or `at_least`).
    #[must_use]
    pub fn amount_policy(&self) -> AmountPolicy {
        self.get("amount_policy")
            .and_then(AmountPolicy::parse)
            .unwrap_or_default()
    }

    /// The display name (option `label`), else the config name.
    #[must_use]
    pub fn label(&self) -> &str {
        self.get("label").unwrap_or(&self.name)
    }

    /// The logo key a frontend maps to an image (option `logo`), else the driver name.
    #[must_use]
    pub fn logo(&self) -> &str {
        self.get("logo").unwrap_or(&self.driver)
    }

    /// Every credential value, for redaction.
    #[must_use]
    pub fn secret_values(&self) -> Vec<&str> {
        self.credentials
            .values()
            .map(Secret::expose)
            .filter(|value| !value.is_empty())
            .collect()
    }

    /// Fill this config from `EGYPAY_<NAME>_<KEY>` variables for the given keys.
    pub fn read_env(&mut self, env: &Env, secrets: &[&str], options: &[&str]) {
        let prefix = format!("EGYPAY_{}_", env_name(&self.name));
        for key in secrets {
            if let Some(value) = env.get::<String>(&format!("{prefix}{}", key.to_ascii_uppercase()))
            {
                self.credentials
                    .insert((*key).to_owned(), Secret::new(value));
            }
        }
        for key in options {
            if let Some(value) = env.get::<String>(&format!("{prefix}{}", key.to_ascii_uppercase()))
            {
                self.options.insert((*key).to_owned(), value);
            }
        }
        if let Some(mode) = env
            .get::<String>(&format!("{prefix}MODE"))
            .and_then(|mode| mode.parse().ok())
        {
            self.mode = mode;
        }
        if let Some(driver) = env.get::<String>(&format!("{prefix}DRIVER")) {
            self.driver = driver;
        }
    }
}

/// A comma-separated list, trimmed, empty entries dropped.
pub(crate) fn list(value: &str) -> Vec<String> {
    value
        .split(',')
        .map(str::trim)
        .filter(|name| !name.is_empty())
        .map(str::to_owned)
        .collect()
}

/// `paymob_ksa` → `PAYMOB_KSA`.
#[must_use]
pub fn env_name(name: &str) -> String {
    name.chars()
        .map(|c| {
            if c.is_ascii_alphanumeric() {
                c.to_ascii_uppercase()
            } else {
                '_'
            }
        })
        .collect()
}

/// Webhook settings.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[non_exhaustive]
pub struct WebhookConfig {
    /// Process verified webhooks in a queued job instead of during the request.
    pub queue: bool,
    /// The queue for [`ProcessWebhook`](crate::jobs::ProcessWebhook).
    pub queue_name: String,
    /// Maximum age, in seconds, of a callback whose timestamp is signed. `0` turns the check off
    /// (providers retry for up to 72 hours, so a short window drops legitimate retries; replay
    /// protection does not depend on it).
    pub tolerance_seconds: u64,
}

impl Default for WebhookConfig {
    fn default() -> Self {
        Self {
            queue: false,
            queue_name: "default".into(),
            tolerance_seconds: 0,
        }
    }
}

/// Where the return route sends the browser after a payment, with `?reference=…&status=…`.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[non_exhaustive]
pub struct ReturnConfig {
    /// After a successful payment.
    pub success_url: String,
    /// After a failed, cancelled or expired payment.
    pub failure_url: String,
    /// While the outcome is still unknown.
    pub pending_url: String,
}

impl Default for ReturnConfig {
    fn default() -> Self {
        Self {
            success_url: "/".into(),
            failure_url: "/".into(),
            pending_url: "/".into(),
        }
    }
}

/// The `egypay` config section.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[non_exhaustive]
pub struct EgypayConfig {
    /// The default driver name.
    pub default: String,
    /// The mode for drivers that don't set their own.
    pub mode: Mode,
    /// Driver configs by name.
    pub drivers: BTreeMap<String, DriverConfig>,
    /// URL prefix of every egypay route.
    pub prefix: String,
    /// Register the routes from the service provider.
    pub routes: bool,
    /// Expose the polling status route.
    pub status_route: bool,
    /// The application's public base URL, for webhook and return URLs.
    pub app_url: String,
    /// Webhook settings.
    pub webhook: WebhookConfig,
    /// Return-page settings.
    pub returns: ReturnConfig,
    /// Seconds before a provider call times out.
    pub http_timeout_seconds: u64,
    /// Minutes before `egypay:reconcile` inquires a pending payment.
    pub reconcile_after_minutes: u64,
    /// Days after which `egypay:reconcile` stops inquiring a payment that is still open (an
    /// abandoned checkout). It stays as it is; a late webhook still settles it.
    pub reconcile_max_age_days: u64,
    /// Where the payment tables live.
    pub storage: Storage,
    /// Gateway routing.
    pub routing: RoutingConfig,
    /// The gateways the single callback URL tries (empty: every configured one).
    pub callback_gateways: Vec<String>,
}

/// Gateway routing settings.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[non_exhaustive]
pub struct RoutingConfig {
    /// Gateways tried in order (primary first) by routed checkouts. Empty: the default driver.
    pub route: Vec<String>,
    /// Consecutive outages (transport failures, 5xx) that open a gateway's circuit; `0` = off.
    pub circuit_threshold: u32,
    /// Seconds an open circuit stays open.
    pub circuit_cooldown_seconds: u64,
    /// Central routing rules from the configuration (`EGYPAY_ROUTING_RULES`/`_PATH`).
    #[serde(default)]
    pub rules: Option<crate::routing::RuleSet>,
    /// Why the configured rules couldn't be read: routing fails closed until it is fixed.
    #[serde(default)]
    pub rules_error: Option<String>,
    /// Read rules from the `payment_routing_rules` table too.
    #[serde(default)]
    pub rules_table: bool,
    /// Register the routing admin routes.
    #[serde(default)]
    pub admin_routes: bool,
    /// FX rounding, markup and quote lifetime.
    #[serde(default)]
    pub fx: crate::fx::FxSettings,
    /// Static rates (`EGYPAY_FX_RATES`).
    #[serde(default)]
    pub rates: Option<String>,
}

impl Default for RoutingConfig {
    fn default() -> Self {
        Self {
            route: Vec::new(),
            circuit_threshold: 5,
            circuit_cooldown_seconds: 60,
            rules: None,
            rules_error: None,
            rules_table: false,
            admin_routes: false,
            fx: crate::fx::FxSettings::default(),
            rates: None,
        }
    }
}

impl Default for EgypayConfig {
    fn default() -> Self {
        Self {
            default: "paymob".into(),
            mode: Mode::Sandbox,
            drivers: BTreeMap::new(),
            prefix: "egypay".into(),
            routes: true,
            status_route: false,
            app_url: "http://localhost".into(),
            webhook: WebhookConfig::default(),
            returns: ReturnConfig::default(),
            http_timeout_seconds: 30,
            reconcile_after_minutes: 15,
            reconcile_max_age_days: 14,
            storage: Storage::Central,
            routing: RoutingConfig::default(),
            callback_gateways: Vec::new(),
        }
    }
}

impl EgypayConfig {
    /// Read the config from the environment, for every built-in driver plus the extra config
    /// names in `EGYPAY_DRIVERS` (comma separated, each with `EGYPAY_<NAME>_DRIVER`).
    #[must_use]
    pub fn from_env(env: &Env) -> Self {
        let mut config = Self::default();
        if let Some(default) = env.get::<String>("EGYPAY_DEFAULT") {
            config.default = default;
        }
        if let Some(mode) = env
            .get::<String>("EGYPAY_MODE")
            .and_then(|m| m.parse().ok())
        {
            config.mode = mode;
        }
        if let Some(prefix) = env.get::<String>("EGYPAY_PREFIX") {
            config.prefix = prefix.trim_matches('/').to_owned();
        }
        if let Some(routes) = env.get::<bool>("EGYPAY_ROUTES") {
            config.routes = routes;
        }
        if let Some(status) = env.get::<bool>("EGYPAY_STATUS_ROUTE") {
            config.status_route = status;
        }
        if let Some(url) = env.get::<String>("APP_URL") {
            config.app_url = url.trim_end_matches('/').to_owned();
        }
        if let Some(queue) = env.get::<bool>("EGYPAY_WEBHOOK_QUEUE") {
            config.webhook.queue = queue;
        }
        if let Some(name) = env.get::<String>("EGYPAY_WEBHOOK_QUEUE_NAME") {
            config.webhook.queue_name = name;
        }
        if let Some(tolerance) = env.get::<u64>("EGYPAY_WEBHOOK_TOLERANCE") {
            config.webhook.tolerance_seconds = tolerance;
        }
        if let Some(url) = env.get::<String>("EGYPAY_RETURN_SUCCESS_URL") {
            config.returns.success_url = url;
        }
        if let Some(url) = env.get::<String>("EGYPAY_RETURN_FAILURE_URL") {
            config.returns.failure_url = url;
        }
        if let Some(url) = env.get::<String>("EGYPAY_RETURN_PENDING_URL") {
            config.returns.pending_url = url;
        }
        if let Some(timeout) = env.get::<u64>("EGYPAY_HTTP_TIMEOUT") {
            config.http_timeout_seconds = timeout.max(1);
        }
        if let Some(storage) = env
            .get::<String>("EGYPAY_STORAGE")
            .and_then(|value| Storage::parse(&value))
        {
            config.storage = storage;
        }
        if let Some(route) = env.get::<String>("EGYPAY_ROUTE") {
            config.routing.route = list(&route);
        }
        if let Some(threshold) = env.get::<u32>("EGYPAY_CIRCUIT_THRESHOLD") {
            config.routing.circuit_threshold = threshold;
        }
        if let Some(seconds) = env.get::<u64>("EGYPAY_CIRCUIT_COOLDOWN") {
            config.routing.circuit_cooldown_seconds = seconds;
        }
        let rules_text = env.get::<String>("EGYPAY_ROUTING_RULES").or_else(|| {
            env.get::<String>("EGYPAY_ROUTING_RULES_PATH").map(
                |path| match std::fs::read_to_string(&path) {
                    Ok(text) => text,
                    Err(error) => {
                        config.routing.rules_error =
                            Some(format!("EGYPAY_ROUTING_RULES_PATH `{path}`: {error}"));
                        String::new()
                    }
                },
            )
        });
        if let Some(text) = rules_text.filter(|text| !text.trim().is_empty()) {
            match crate::routing::RuleSet::from_json(&text) {
                Ok(rules) => config.routing.rules = Some(rules),
                Err(error) => config.routing.rules_error = Some(error.to_string()),
            }
        }
        if let Some(table) = env.get::<bool>("EGYPAY_ROUTING_RULES_TABLE") {
            config.routing.rules_table = table;
        }
        if let Some(admin) = env.get::<bool>("EGYPAY_ROUTING_ADMIN_ROUTES") {
            config.routing.admin_routes = admin;
        }
        if let Some(rates) = env.get::<String>("EGYPAY_FX_RATES") {
            config.routing.rates = Some(rates);
        }
        if let Some(rounding) = env
            .get::<String>("EGYPAY_FX_ROUNDING")
            .and_then(|value| value.parse().ok())
        {
            config.routing.fx.rounding = rounding;
        }
        if let Some(markup) = env.get::<u32>("EGYPAY_FX_MARKUP_BPS") {
            config.routing.fx.markup_bps = markup;
        }
        if let Some(ttl) = env.get::<i64>("EGYPAY_FX_QUOTE_TTL") {
            config.routing.fx.quote_ttl_seconds = ttl.max(60);
        }
        if let Some(gateways) = env.get::<String>("EGYPAY_CALLBACK_GATEWAYS") {
            config.callback_gateways = list(&gateways);
        }
        if let Some(minutes) = env.get::<u64>("EGYPAY_RECONCILE_AFTER") {
            config.reconcile_after_minutes = minutes;
        }
        if let Some(days) = env.get::<u64>("EGYPAY_RECONCILE_MAX_AGE_DAYS") {
            config.reconcile_max_age_days = days;
        }

        let mut names: Vec<String> = crate::drivers::BUILT_IN
            .iter()
            .map(|name| (*name).to_owned())
            .collect();
        if let Some(extra) = env.get::<String>("EGYPAY_DRIVERS") {
            names.extend(
                extra
                    .split(',')
                    .map(str::trim)
                    .filter(|name| !name.is_empty())
                    .map(str::to_owned),
            );
        }
        for name in names {
            let mut driver = DriverConfig::new(name.clone()).mode(config.mode);
            driver.read_env(env, &[], &[]);
            let keys = crate::drivers::config_keys(&driver.driver);
            driver.read_env(env, keys.secrets, keys.options);
            driver.read_env(env, &[], COMMON_OPTIONS);
            config.drivers.insert(name, driver);
        }
        config
    }

    /// Add or replace a driver config.
    #[must_use]
    pub fn with_driver(mut self, driver: DriverConfig) -> Self {
        self.drivers.insert(driver.name.clone(), driver);
        self
    }

    /// Set the storage.
    #[must_use]
    pub const fn with_storage(mut self, storage: Storage) -> Self {
        self.storage = storage;
        self
    }

    /// Set the routed checkout order (primary first).
    #[must_use]
    pub fn with_route<I: IntoIterator<Item = S>, S: Into<String>>(mut self, route: I) -> Self {
        self.routing.route = route.into_iter().map(Into::into).collect();
        self
    }

    /// Set the central routing rules.
    #[must_use]
    pub fn with_rules(mut self, rules: crate::routing::RuleSet) -> Self {
        self.routing.rules = Some(rules);
        self
    }

    /// Set static exchange rates (`USD:EGP=48.25,SAR:EGP=13.10`).
    #[must_use]
    pub fn with_rates(mut self, rates: impl Into<String>) -> Self {
        self.routing.rates = Some(rates.into());
        self
    }

    /// Set the FX settings.
    #[must_use]
    pub fn with_fx(mut self, fx: crate::fx::FxSettings) -> Self {
        self.routing.fx = fx;
        self
    }

    /// Set the default driver.
    #[must_use]
    pub fn with_default(mut self, name: impl Into<String>) -> Self {
        self.default = name.into();
        self
    }

    /// The config for `name`, or a bare config using the driver of the same name.
    #[must_use]
    pub fn driver(&self, name: &str) -> DriverConfig {
        self.drivers
            .get(name)
            .cloned()
            .unwrap_or_else(|| DriverConfig::new(name).mode(self.mode))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn env(vars: &[(&str, &str)]) -> Env {
        vars.iter()
            .map(|(k, v)| ((*k).to_owned(), (*v).to_owned()))
            .collect()
    }

    #[test]
    fn reads_drivers_from_the_environment() {
        let config = EgypayConfig::from_env(&env(&[
            ("EGYPAY_DEFAULT", "kashier"),
            ("EGYPAY_MODE", "live"),
            ("EGYPAY_PAYMOB_SECRET_KEY", "sk_live_1"),
            ("EGYPAY_PAYMOB_INTEGRATION_IDS", "1,2"),
            ("EGYPAY_KASHIER_MODE", "sandbox"),
            ("EGYPAY_DRIVERS", "paymob_ksa"),
            ("EGYPAY_PAYMOB_KSA_DRIVER", "paymob"),
            ("EGYPAY_PAYMOB_KSA_BASE_URL", "https://ksa.paymob.com"),
            ("EGYPAY_WEBHOOK_QUEUE", "true"),
            ("APP_URL", "https://pay.example.com/"),
        ]));
        assert_eq!(config.default, "kashier");
        let paymob = config.driver("paymob");
        assert_eq!(paymob.mode, Mode::Live);
        assert_eq!(paymob.secret("secret_key").unwrap().expose(), "sk_live_1");
        assert_eq!(paymob.get("integration_ids"), Some("1,2"));
        assert!(matches!(
            paymob.secret("hmac_secret"),
            Err(Error::NotConfigured { .. })
        ));
        assert_eq!(config.driver("kashier").mode, Mode::Sandbox);
        let ksa = config.driver("paymob_ksa");
        assert_eq!(ksa.driver, "paymob");
        assert_eq!(
            ksa.base_url("https://a", "https://b"),
            "https://ksa.paymob.com"
        );
        assert!(config.webhook.queue);
        assert_eq!(config.app_url, "https://pay.example.com");
        assert!(!format!("{config:?}").contains("sk_live_1"));
    }

    #[test]
    fn modes_parse_and_base_urls_follow_them() {
        assert_eq!("production".parse::<Mode>().unwrap(), Mode::Live);
        assert_eq!("TEST".parse::<Mode>().unwrap(), Mode::Sandbox);
        assert!("x".parse::<Mode>().is_err());
        let config = DriverConfig::new("x").mode(Mode::Live);
        assert_eq!(config.base_url("https://s/", "https://l/"), "https://l");
        assert_eq!(env_name("paymob-ksa"), "PAYMOB_KSA");
    }
}
