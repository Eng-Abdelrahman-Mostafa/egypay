//! The driver manager: `Egypay::driver("paymob")`, the default driver, custom drivers.

use std::collections::BTreeMap;
use std::sync::{Arc, PoisonError, RwLock};

use crate::checkout::{Checkout, CheckoutRequest};
use crate::config::{DriverConfig, EgypayConfig};
use crate::credentials::{ConfigCredentials, CredentialsResolver};
use crate::drivers::fake::FakeGateway;
use crate::error::{Error, Result};
use crate::gateway::{
    Capabilities, Gateway, IncomingRequest, Inquiry, OperationResult, PaymentRef, RefundRequest,
    ReturnOutcome, WebhookAck, WebhookEvent,
};
use crate::money::Money;

struct Inner {
    config: EgypayConfig,
    gateways: RwLock<BTreeMap<String, Arc<dyn Gateway>>>,
    resolver: RwLock<Arc<dyn CredentialsResolver>>,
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
        Self {
            inner: Arc::new(Inner {
                config,
                gateways: RwLock::new(gateways),
                resolver: RwLock::new(Arc::new(ConfigCredentials)),
            }),
        }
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

    /// Replace the driver used by config `name` (or a driver of that name) with a
    /// [`FakeGateway`], and return it for scripting and assertions. Application tests use this to
    /// run checkout code without a network.
    pub fn fake(&self, name: &str) -> FakeGateway {
        let fake = FakeGateway::new();
        let driver = self.inner.config.driver(name).driver;
        self.extend_as(&driver, Arc::new(fake.clone()));
        if driver != name {
            self.extend_as(name, Arc::new(fake.clone()));
        }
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

    /// The driver for config `name`, with credentials resolved for the current scope.
    ///
    /// # Errors
    ///
    /// [`Error::UnknownDriver`], or the resolver's error.
    pub async fn driver(&self, name: &str) -> Result<Driver> {
        let resolver = Arc::clone(
            &self
                .inner
                .resolver
                .read()
                .unwrap_or_else(PoisonError::into_inner),
        );
        let mut config = resolver.resolve(name, &self.inner.config).await?;
        if config.name.is_empty() {
            config.name = name.to_owned();
        }
        if config.driver.is_empty() {
            config.driver.clone_from(&config.name);
        }
        let gateway = self
            .gateway(&config.driver)
            .or_else(|_| self.gateway(name))?;
        Ok(Driver { gateway, config })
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
        Ok(Driver { gateway, config })
    }
}

/// A driver bound to the credentials resolved for it.
#[derive(Clone)]
pub struct Driver {
    gateway: Arc<dyn Gateway>,
    config: DriverConfig,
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

    /// Start a payment (validates the request first).
    ///
    /// # Errors
    ///
    /// The request's validation error or the provider's error.
    pub async fn checkout(&self, request: &CheckoutRequest) -> Result<Checkout> {
        request.validate()?;
        let checkout = self.gateway.checkout(&self.config, request).await?;
        tracing::info!(
            provider = %self.config.name,
            reference = %checkout.reference,
            status = %checkout.status,
            "egypay checkout started"
        );
        Ok(checkout)
    }

    /// Ask the provider for a payment's state.
    ///
    /// # Errors
    ///
    /// The provider's error.
    pub async fn inquire(&self, payment: &PaymentRef) -> Result<Inquiry> {
        self.gateway.inquire(&self.config, payment).await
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
        self.gateway.refund(&self.config, payment, request).await
    }

    /// Void.
    ///
    /// # Errors
    ///
    /// The provider's error, or [`Error::Unsupported`].
    pub async fn void(&self, payment: &PaymentRef) -> Result<OperationResult> {
        self.gateway.void(&self.config, payment).await
    }

    /// Capture.
    ///
    /// # Errors
    ///
    /// The provider's error, or [`Error::Unsupported`].
    pub async fn capture(&self, payment: &PaymentRef, amount: &Money) -> Result<OperationResult> {
        self.gateway.capture(&self.config, payment, amount).await
    }

    /// Cancel an unpaid reference/order.
    ///
    /// # Errors
    ///
    /// The provider's error, or [`Error::Unsupported`].
    pub async fn cancel(&self, payment: &PaymentRef) -> Result<OperationResult> {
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
            |name, base: EgypayConfig| async move {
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
