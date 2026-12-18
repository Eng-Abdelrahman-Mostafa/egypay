//! The driver manager: `Egypay::driver("paymob")`, the default driver, custom drivers.

use std::collections::BTreeMap;
use std::sync::{Arc, PoisonError, RwLock};

use crate::checkout::{Checkout, CheckoutRequest};
use crate::config::{DriverConfig, EgypayConfig};
use crate::credentials::{ConfigCredentials, CredentialsResolver};
use crate::drivers::fake::FakeGateway;
use crate::error::{Error, Result};
use crate::fees::FeeSchedule;
use crate::gateway::{
    Capabilities, CardToken, Gateway, IncomingRequest, Inquiry, OperationResult, PaymentRef,
    RefundRequest, ReturnOutcome, WebhookAck, WebhookEvent,
};
use crate::money::Money;
use crate::routing::CircuitBreaker;
use crate::scope::Owner;

struct Inner {
    config: EgypayConfig,
    gateways: RwLock<BTreeMap<String, Arc<dyn Gateway>>>,
    resolver: RwLock<Arc<dyn CredentialsResolver>>,
    fees: RwLock<FeeSchedule>,
    circuits: Arc<CircuitBreaker>,
    payouts: RwLock<BTreeMap<String, Arc<dyn crate::payouts::PayoutGateway>>>,
    fakes: RwLock<BTreeMap<String, Arc<dyn Gateway>>>,
    keys: RwLock<Arc<dyn crate::keys::KeyStore>>,
    rules: RwLock<crate::routing::RulesSources>,
    rates: RwLock<crate::fx::Rates>,
    admin_gate: RwLock<Option<crate::routing_admin::AdminGate>>,
}

fn default_rules(config: &EgypayConfig) -> crate::routing::RulesSources {
    let mut sources = crate::routing::RulesSources::new();
    if config.routing.rules.is_some() || config.routing.rules_error.is_some() {
        sources = sources.with(crate::routing::ConfigRules::from_config(&config.routing));
    }
    sources = sources.with(crate::routing::SettingsRules::new());
    if config.routing.rules_table {
        sources = sources.with(crate::routing::DatabaseRules::new());
    }
    sources
}

fn default_rates(config: &EgypayConfig) -> crate::fx::Rates {
    match config
        .routing
        .rates
        .as_deref()
        .map(crate::fx::StaticRates::parse)
    {
        Some(Ok(rates)) => crate::fx::Rates::new(rates),
        Some(Err(error)) => {
            tracing::error!(error = %error, "egypay ignored EGYPAY_FX_RATES");
            crate::fx::Rates::default()
        }
        None => crate::fx::Rates::default(),
    }
}

/// The payment manager, like Laravel's `Manager`: drivers by name, a default driver from config,
/// custom drivers with [`extend`](Self::extend), credentials from a [`CredentialsResolver`].
///
/// The service provider registers one as a singleton; get it with
/// `laravel::resolve::<Egypay>()` or the [`egypay::driver`](crate::driver) helper.
///
/// ```
/// use egypay::{Egypay, EgypayConfig};
///
/// let egypay = Egypay::new(EgypayConfig::default().with_default("fake"));
/// assert!(egypay.has("paymob"));
/// assert_eq!(egypay.config().default, "fake");
/// ```
#[derive(Clone)]
pub struct Egypay {
    inner: Arc<Inner>,
}

impl std::fmt::Debug for Egypay {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Egypay")
            .field("default", &self.inner.config.default)
            .field("drivers", &self.names())
            .finish_non_exhaustive()
    }
}

impl Egypay {
    /// A manager with every built-in driver and the config resolver.
    #[must_use]
    pub fn new(config: EgypayConfig) -> Self {
        let gateways = crate::drivers::built_in()
            .into_iter()
            .map(|gateway| (gateway.name().to_owned(), gateway))
            .collect();
        let circuits = Arc::new(CircuitBreaker::new(
            config.routing.circuit_threshold,
            std::time::Duration::from_secs(config.routing.circuit_cooldown_seconds),
        ));
        let payouts = crate::payouts::built_in()
            .into_iter()
            .map(|gateway| (gateway.name().to_owned(), gateway))
            .collect();
        Self {
            inner: Arc::new(Inner {
                gateways: RwLock::new(gateways),
                resolver: RwLock::new(Arc::new(ConfigCredentials)),
                fees: RwLock::new(FeeSchedule::default()),
                circuits,
                payouts: RwLock::new(payouts),
                fakes: RwLock::new(BTreeMap::new()),
                keys: RwLock::new(Arc::new(crate::keys::HttpKeyStore::new())),
                rules: RwLock::new(default_rules(&config)),
                rates: RwLock::new(default_rates(&config)),
                admin_gate: RwLock::new(None),
                config,
            }),
        }
    }

    /// The fee schedule (gateway costs, commissions, customer surcharges) used by the picker and
    /// routed checkouts.
    #[must_use]
    pub fn fees(&self) -> FeeSchedule {
        self.inner
            .fees
            .read()
            .unwrap_or_else(PoisonError::into_inner)
            .clone()
    }

    /// Replace the store drivers fetch webhook verification keys from (PayPal certificates).
    /// The default fetches them over HTTPS; a [`StaticKeyStore`](crate::keys::StaticKeyStore)
    /// serves pinned certificates. The driver still checks every URL before asking the store.
    pub fn set_key_store(&self, keys: impl crate::keys::KeyStore + 'static) -> &Self {
        *self
            .inner
            .keys
            .write()
            .unwrap_or_else(PoisonError::into_inner) = Arc::new(keys);
        self
    }

    /// Decide who may use the routing admin routes (`EGYPAY_ROUTING_ADMIN_ROUTES=true`): `gate`
    /// returns the actor's name (stored as the rule's `updated_by`) to allow a request, `None`
    /// to refuse it. Without a gate every request is refused.
    ///
    /// ```no_run
    /// # fn setup(egypay: &egypay::Egypay) {
    /// egypay.set_routing_admin_gate(|request: egypay::routing_admin::AdminRequest| async move {
    ///     // Check the application's own session or token here.
    ///     (request.header("x-admin-token") == Some("…")).then(|| "admin".to_owned())
    /// });
    /// # }
    /// ```
    pub fn set_routing_admin_gate<F, Fut>(&self, gate: F) -> &Self
    where
        F: Fn(crate::routing_admin::AdminRequest) -> Fut + Send + Sync + 'static,
        Fut: Future<Output = Option<String>> + Send + 'static,
    {
        let gate: crate::routing_admin::AdminGate =
            Arc::new(move |request| Box::pin(gate(request)));
        *self
            .inner
            .admin_gate
            .write()
            .unwrap_or_else(PoisonError::into_inner) = Some(gate);
        self
    }

    pub(crate) fn routing_admin_gate(&self) -> Option<crate::routing_admin::AdminGate> {
        self.inner
            .admin_gate
            .read()
            .unwrap_or_else(PoisonError::into_inner)
            .clone()
    }

    fn key_store(&self) -> Arc<dyn crate::keys::KeyStore> {
        Arc::clone(
            &self
                .inner
                .keys
                .read()
                .unwrap_or_else(PoisonError::into_inner),
        )
    }

    /// The routing rule sources, in order. By default: the configured rules
    /// (`EGYPAY_ROUTING_RULES`), the `routing_rules` setting of the `egypay` group, and with
    /// `EGYPAY_ROUTING_RULES_TABLE` the `payment_routing_rules` table. With no rules anywhere,
    /// routing is exactly 0.2's.
    #[must_use]
    pub fn rules_sources(&self) -> crate::routing::RulesSources {
        self.inner
            .rules
            .read()
            .unwrap_or_else(PoisonError::into_inner)
            .clone()
    }

    /// Replace the routing rule sources.
    pub fn set_rules_sources(&self, sources: crate::routing::RulesSources) -> &Self {
        *self
            .inner
            .rules
            .write()
            .unwrap_or_else(PoisonError::into_inner) = sources;
        self
    }

    /// The exchange-rate source (none by default; `EGYPAY_FX_RATES` sets static rates).
    #[must_use]
    pub fn rates(&self) -> crate::fx::Rates {
        self.inner
            .rates
            .read()
            .unwrap_or_else(PoisonError::into_inner)
            .clone()
    }

    /// Replace the exchange-rate source (for example a
    /// [`MoneyRates`](crate::fx::MoneyRates) over a `laravel-money` provider).
    pub fn set_rates(&self, rates: crate::fx::Rates) -> &Self {
        *self
            .inner
            .rates
            .write()
            .unwrap_or_else(PoisonError::into_inner) = rates;
        self
    }

    /// Replace the fee schedule.
    pub fn set_fees(&self, fees: FeeSchedule) -> &Self {
        *self
            .inner
            .fees
            .write()
            .unwrap_or_else(PoisonError::into_inner) = fees;
        self
    }

    /// The circuit breaker shared by every driver of this manager.
    #[must_use]
    pub fn circuits(&self) -> &CircuitBreaker {
        &self.inner.circuits
    }

    /// Register a payout driver under its [`PayoutGateway::name`](crate::payouts::PayoutGateway::name).
    pub fn extend_payouts(&self, gateway: impl crate::payouts::PayoutGateway) -> &Self {
        self.inner
            .payouts
            .write()
            .unwrap_or_else(PoisonError::into_inner)
            .insert(gateway.name().to_owned(), Arc::new(gateway));
        self
    }

    /// The payout driver registered under `name`.
    ///
    /// # Errors
    ///
    /// [`Error::UnknownDriver`].
    pub fn payout_gateway(&self, name: &str) -> Result<Arc<dyn crate::payouts::PayoutGateway>> {
        self.inner
            .payouts
            .read()
            .unwrap_or_else(PoisonError::into_inner)
            .get(name)
            .cloned()
            .ok_or_else(|| Error::UnknownDriver(name.to_owned()))
    }

    /// The config section.
    #[must_use]
    pub fn config(&self) -> &EgypayConfig {
        &self.inner.config
    }

    /// Register a custom driver under its [`Gateway::name`], replacing a driver of that name.
    pub fn extend(&self, gateway: impl Gateway) -> &Self {
        self.extend_as(gateway.name(), Arc::new(gateway))
    }

    /// Register a driver under `name`.
    pub fn extend_as(&self, name: &str, gateway: Arc<dyn Gateway>) -> &Self {
        self.inner
            .gateways
            .write()
            .unwrap_or_else(PoisonError::into_inner)
            .insert(name.to_owned(), gateway);
        self
    }

    /// Replace the driver used by config `name` with a [`FakeGateway`], and return it for
    /// scripting and assertions. Application tests use this to run checkout code without a
    /// network. Each config faked gets its own fake, so a primary and a fallback can be scripted
    /// apart.
    pub fn fake(&self, name: &str) -> FakeGateway {
        let fake = FakeGateway::new();
        self.inner
            .fakes
            .write()
            .unwrap_or_else(PoisonError::into_inner)
            .insert(name.to_owned(), Arc::new(fake.clone()));
        fake
    }

    /// Use `resolver` for credentials from now on.
    pub fn resolve_credentials_with(&self, resolver: impl CredentialsResolver) -> &Self {
        *self
            .inner
            .resolver
            .write()
            .unwrap_or_else(PoisonError::into_inner) = Arc::new(resolver);
        self
    }

    /// Whether a driver is registered under `name`.
    #[must_use]
    pub fn has(&self, name: &str) -> bool {
        self.inner
            .gateways
            .read()
            .unwrap_or_else(PoisonError::into_inner)
            .contains_key(name)
    }

    /// The registered driver names.
    #[must_use]
    pub fn names(&self) -> Vec<String> {
        self.inner
            .gateways
            .read()
            .unwrap_or_else(PoisonError::into_inner)
            .keys()
            .cloned()
            .collect()
    }

    /// The driver registered under `name` (a driver, not a config name).
    ///
    /// # Errors
    ///
    /// [`Error::UnknownDriver`].
    pub fn gateway(&self, name: &str) -> Result<Arc<dyn Gateway>> {
        self.inner
            .gateways
            .read()
            .unwrap_or_else(PoisonError::into_inner)
            .get(name)
            .cloned()
            .ok_or_else(|| Error::UnknownDriver(name.to_owned()))
    }

    /// The driver for config `name`, with the current owner's credentials (the current tenant,
    /// else the central application).
    ///
    /// # Errors
    ///
    /// [`Error::UnknownDriver`], or the resolver's error.
    pub async fn driver(&self, name: &str) -> Result<Driver> {
        self.driver_for(&Owner::current(), name).await
    }

    /// The driver for config `name` with `owner`'s credentials.
    ///
    /// # Errors
    ///
    /// [`Error::UnknownDriver`], or the resolver's error.
    pub async fn driver_for(&self, owner: &Owner, name: &str) -> Result<Driver> {
        let resolver = Arc::clone(
            &self
                .inner
                .resolver
                .read()
                .unwrap_or_else(PoisonError::into_inner),
        );
        let mut config = resolver.resolve(owner, name, &self.inner.config).await?;
        if config.name.is_empty() {
            config.name = name.to_owned();
        }
        if config.driver.is_empty() {
            config.driver.clone_from(&config.name);
        }
        // A fake standing in for this config wins over the driver the config names.
        let faked = self
            .inner
            .fakes
            .read()
            .unwrap_or_else(PoisonError::into_inner)
            .get(name)
            .cloned();
        let gateway = match faked {
            Some(gateway) => gateway,
            None => self
                .gateway(&config.driver)
                .or_else(|_| self.gateway(name))?,
        };
        Ok(Driver {
            gateway,
            config,
            owner: owner.key().to_owned(),
            circuits: Some(Arc::clone(&self.inner.circuits)),
            keys: self.key_store(),
        })
    }

    /// The default driver (`EGYPAY_DEFAULT`; with the `tenancy` feature, the current tenant's
    /// `egypay.default` first).
    ///
    /// # Errors
    ///
    /// As [`driver`](Self::driver).
    pub async fn default_driver(&self) -> Result<Driver> {
        #[cfg(feature = "tenancy")]
        let name = crate::tenancy::default_driver_name(&self.inner.config);
        #[cfg(not(feature = "tenancy"))]
        let name = self.inner.config.default.clone();
        self.driver(&name).await
    }

    /// A driver with an explicit config, bypassing the resolver.
    ///
    /// # Errors
    ///
    /// [`Error::UnknownDriver`].
    pub fn driver_with(&self, config: DriverConfig) -> Result<Driver> {
        let gateway = self.gateway(&config.driver)?;
        Ok(Driver {
            gateway,
            config,
            owner: String::new(),
            circuits: None,
            keys: self.key_store(),
        })
    }
}

/// A driver bound to the credentials resolved for it.
///
/// Its provider calls refuse to run inside an egypay database transaction (a slow provider would
/// hold row locks), and checkouts and inquiries feed the manager's circuit breaker.
#[derive(Clone)]
pub struct Driver {
    gateway: Arc<dyn Gateway>,
    config: DriverConfig,
    owner: String,
    circuits: Option<Arc<CircuitBreaker>>,
    keys: Arc<dyn crate::keys::KeyStore>,
}

pub(crate) fn outside_transaction(driver: &str) -> Result<()> {
    if crate::store::in_transaction() {
        return Err(Error::Framework(format!(
            "egypay refused to call provider `{driver}` inside a database transaction"
        )));
    }
    Ok(())
}

impl std::fmt::Debug for Driver {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("Driver")
            .field("name", &self.config.name)
            .field("driver", &self.config.driver)
            .field("mode", &self.config.mode)
            .finish_non_exhaustive()
    }
}

impl Driver {
    /// The config name.
    #[must_use]
    pub fn name(&self) -> &str {
        &self.config.name
    }

    /// The resolved config.
    #[must_use]
    pub const fn config(&self) -> &DriverConfig {
        &self.config
    }

    pub(crate) fn config_mut(&mut self) -> &mut DriverConfig {
        &mut self.config
    }

    /// The gateway.
    #[must_use]
    pub fn gateway(&self) -> &Arc<dyn Gateway> {
        &self.gateway
    }

    /// What it can do.
    #[must_use]
    pub fn capabilities(&self) -> Capabilities {
        self.gateway.capabilities()
    }

    /// Whether the circuit breaker lets this gateway be called now.
    #[must_use]
    pub fn circuit_closed(&self) -> bool {
        self.circuits
            .as_ref()
            .is_none_or(|circuits| circuits.is_closed(&self.owner, &self.config.name))
    }

    fn record<T>(&self, result: &Result<T>) {
        if let Some(circuits) = &self.circuits {
            circuits.record(&self.owner, &self.config.name, result.as_ref().map(|_| ()));
        }
    }

    /// Start a payment (validates the request first).
    ///
    /// # Errors
    ///
    /// The request's validation error, [`Error::CircuitOpen`], or the provider's error.
    pub async fn checkout(&self, request: &CheckoutRequest) -> Result<Checkout> {
        request.validate()?;
        outside_transaction(&self.config.name)?;
        if !self.circuit_closed() {
            return Err(Error::CircuitOpen {
                driver: self.config.name.clone(),
            });
        }
        let result = self.gateway.checkout(&self.config, request).await;
        self.record(&result);
        let checkout = result?;
        tracing::info!(
            provider = %self.config.name,
            reference = %checkout.reference,
            status = %checkout.status,
            "egypay checkout started"
        );
        Ok(checkout)
    }

    /// Charge a saved card.
    ///
    /// # Errors
    ///
    /// The request's validation error, [`Error::CircuitOpen`], [`Error::Unsupported`], or the
    /// provider's error.
    pub async fn charge_saved_card(
        &self,
        request: &CheckoutRequest,
        token: &str,
    ) -> Result<Checkout> {
        request.validate()?;
        outside_transaction(&self.config.name)?;
        if !self.circuit_closed() {
            return Err(Error::CircuitOpen {
                driver: self.config.name.clone(),
            });
        }
        let result = self
            .gateway
            .charge_saved_card(&self.config, request, token)
            .await;
        self.record(&result);
        result
    }

    /// Charge a saved instrument with everything stored about it.
    ///
    /// # Errors
    ///
    /// As [`charge_saved_card`](Self::charge_saved_card).
    pub async fn charge_saved(
        &self,
        request: &CheckoutRequest,
        card: &CardToken,
    ) -> Result<Checkout> {
        request.validate()?;
        outside_transaction(&self.config.name)?;
        if !self.circuit_closed() {
            return Err(Error::CircuitOpen {
                driver: self.config.name.clone(),
            });
        }
        let result = self.gateway.charge_saved(&self.config, request, card).await;
        self.record(&result);
        result
    }

    /// Complete a payer-approved payment (see [`Gateway::complete`]). Use
    /// [`Payments`](crate::Payments), which claims the attempt first so it runs once.
    ///
    /// # Errors
    ///
    /// The provider's error, or [`Error::Unsupported`].
    pub async fn complete(&self, payment: &PaymentRef) -> Result<Inquiry> {
        outside_transaction(&self.config.name)?;
        self.gateway.complete(&self.config, payment).await
    }

    /// Ask the provider for a payment's state.
    ///
    /// # Errors
    ///
    /// The provider's error.
    pub async fn inquire(&self, payment: &PaymentRef) -> Result<Inquiry> {
        outside_transaction(&self.config.name)?;
        let result = self.gateway.inquire(&self.config, payment).await;
        self.record(&result);
        result
    }

    /// Refund.
    ///
    /// # Errors
    ///
    /// The provider's error, or [`Error::Unsupported`].
    pub async fn refund(
        &self,
        payment: &PaymentRef,
        request: &RefundRequest,
    ) -> Result<OperationResult> {
        if request.amount.minor <= 0 || request.amount.currency != payment.amount.currency {
            return Err(Error::InvalidRequest(format!(
                "cannot refund {} of a {} payment",
                request.amount, payment.amount
            )));
        }
        outside_transaction(&self.config.name)?;
        self.gateway.refund(&self.config, payment, request).await
    }

    /// Void.
    ///
    /// # Errors
    ///
    /// The provider's error, or [`Error::Unsupported`].
    pub async fn void(&self, payment: &PaymentRef) -> Result<OperationResult> {
        outside_transaction(&self.config.name)?;
        self.gateway.void(&self.config, payment).await
    }

    /// Capture.
    ///
    /// # Errors
    ///
    /// The provider's error, or [`Error::Unsupported`].
    pub async fn capture(&self, payment: &PaymentRef, amount: &Money) -> Result<OperationResult> {
        outside_transaction(&self.config.name)?;
        self.gateway.capture(&self.config, payment, amount).await
    }

    /// Cancel an unpaid reference/order.
    ///
    /// # Errors
    ///
    /// The provider's error, or [`Error::Unsupported`].
    pub async fn cancel(&self, payment: &PaymentRef) -> Result<OperationResult> {
        outside_transaction(&self.config.name)?;
        self.gateway.cancel(&self.config, payment).await
    }

    /// Verify and parse a webhook.
    ///
    /// # Errors
    ///
    /// Signature and decoding errors.
    pub fn parse_webhook(&self, request: &IncomingRequest) -> Result<WebhookEvent> {
        self.gateway.parse_webhook(&self.config, request)
    }

    /// Verify a webhook, fetching keys when the driver needs them.
    ///
    /// # Errors
    ///
    /// Signature and decoding errors; [`Error::Http`] when a key can't be fetched.
    pub async fn verify_webhook(&self, request: &IncomingRequest) -> Result<WebhookEvent> {
        self.gateway
            .verify_webhook(&self.config, request, self.keys.as_ref())
            .await
    }

    /// Whether the request carries this driver's signature headers (a pre-filter only).
    #[must_use]
    pub fn claims_webhook(&self, request: &IncomingRequest) -> bool {
        self.gateway.claims_webhook(request)
    }

    /// The maximum age of a signed webhook timestamp: the gateway's `webhook_tolerance` option,
    /// else `global` when non-zero, else the driver's default. `0` means unchecked.
    #[must_use]
    pub fn webhook_tolerance(&self, global: u64) -> u64 {
        self.config
            .get("webhook_tolerance")
            .and_then(|value| value.parse().ok())
            .unwrap_or(if global > 0 {
                global
            } else {
                self.gateway.webhook_tolerance()
            })
    }

    /// Read a browser return.
    ///
    /// # Errors
    ///
    /// A signature error for a signed return that doesn't verify.
    pub fn verify_return(&self, request: &IncomingRequest) -> Result<ReturnOutcome> {
        self.gateway.verify_return(&self.config, request)
    }

    /// The webhook acknowledgement.
    #[must_use]
    pub fn webhook_ack(&self) -> WebhookAck {
        self.gateway.webhook_ack()
    }
}

/// The application's [`Egypay`] manager's driver for `name`.
///
/// # Errors
///
/// When the manager isn't registered (add `EgypayServiceProvider`) or the driver is unknown.
pub async fn driver(name: &str) -> Result<Driver> {
    let egypay = laravel::resolve::<Egypay>().await?;
    egypay.driver(name).await
}

/// The application's default driver.
///
/// # Errors
///
/// As [`driver`].
pub async fn default_driver() -> Result<Driver> {
    let egypay = laravel::resolve::<Egypay>().await?;
    egypay.default_driver().await
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::{CheckoutRequest, PaymentStatus};

    #[tokio::test]
    async fn drivers_resolve_by_name_and_default() {
        let egypay = Egypay::new(
            EgypayConfig::default()
                .with_default("fake")
                .with_driver(FakeGateway::config())
                .with_driver(FakeGateway::config().named("fake_two").using("fake")),
        );
        let driver = egypay.default_driver().await.unwrap();
        assert_eq!(driver.name(), "fake");
        let two = egypay.driver("fake_two").await.unwrap();
        assert_eq!(two.name(), "fake_two");
        assert_eq!(two.config().driver, "fake");
        assert!(matches!(
            egypay.driver("nope").await,
            Err(Error::UnknownDriver(_))
        ));
        let checkout = driver
            .checkout(&CheckoutRequest::new(Money::egp(100)))
            .await
            .unwrap();
        assert_eq!(checkout.status, PaymentStatus::Pending);
        assert!(
            driver
                .checkout(&CheckoutRequest::new(Money::egp(0)))
                .await
                .is_err()
        );
        assert!(format!("{driver:?}").contains("fake"));
    }

    #[tokio::test]
    async fn fakes_replace_a_driver_and_resolvers_swap_credentials() {
        let egypay = Egypay::new(
            EgypayConfig::default()
                .with_driver(DriverConfig::new("paymob").credential("secret_key", "real")),
        );
        let fake = egypay.fake("paymob");
        let driver = egypay.driver("paymob").await.unwrap();
        driver
            .checkout(&CheckoutRequest::new(Money::egp(100)))
            .await
            .unwrap();
        fake.assert_checkout_count(1);

        egypay.resolve_credentials_with(crate::credentials::from_fn(
            |_owner, name, base: EgypayConfig| async move {
                Ok(base.driver(&name).credential("secret_key", "tenant"))
            },
        ));
        let driver = egypay.driver("paymob").await.unwrap();
        assert_eq!(
            driver.config().secret("secret_key").unwrap().expose(),
            "tenant"
        );
        let payment = PaymentRef::new("pay_1", Money::egp(100));
        assert!(
            driver
                .refund(&payment, &RefundRequest::new(Money::egp(0)))
                .await
                .is_err()
        );
    }
}
