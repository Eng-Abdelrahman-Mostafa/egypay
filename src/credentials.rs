//! Where a driver's credentials come from, per owner.
//!
//! Every lookup names the [`Owner`] whose merchant account is wanted: the central application or
//! one tenant. The default, [`ConfigCredentials`], reads the `egypay` config section (from the
//! environment) for every owner. With the `tenancy` feature,
//! [`TenantCredentials`](crate::tenancy::TenantCredentials) reads a tenant's own account from its
//! tenant data. [`SettingsCredentials`](crate::settings_credentials::SettingsCredentials) reads a
//! spatie/laravel-settings table. [`from_fn`] adapts any async lookup.

use std::future::Future;
use std::pin::Pin;
use std::sync::Arc;

use async_trait::async_trait;

use crate::config::{DriverConfig, EgypayConfig};
use crate::error::Result;
use crate::scope::Owner;

/// Resolves the [`DriverConfig`] for a driver name and an owner.
#[async_trait]
pub trait CredentialsResolver: Send + Sync + 'static {
    /// The config for `name` of `owner`. `base` is the application's `egypay` config section.
    ///
    /// A resolver must never hand one owner another owner's secrets unless it was explicitly
    /// configured to (a tenant sharing the central account): the secret also verifies webhooks.
    async fn resolve(&self, owner: &Owner, name: &str, base: &EgypayConfig)
    -> Result<DriverConfig>;
}

/// The application config, as is.
#[derive(Debug, Clone, Copy, Default)]
pub struct ConfigCredentials;

#[async_trait]
impl CredentialsResolver for ConfigCredentials {
    async fn resolve(
        &self,
        _owner: &Owner,
        name: &str,
        base: &EgypayConfig,
    ) -> Result<DriverConfig> {
        Ok(base.driver(name))
    }
}

type Lookup = dyn Fn(Owner, String, EgypayConfig) -> Pin<Box<dyn Future<Output = Result<DriverConfig>> + Send>>
    + Send
    + Sync;

/// A resolver from an async function.
///
/// ```
/// use egypay::credentials::from_fn;
/// use egypay::DriverConfig;
///
/// let resolver = from_fn(|owner, name, base| async move {
///     // Look the merchant account of `owner` up in your settings table here.
///     let _ = owner;
///     Ok(base.driver(&name).credential("secret_key", "sk_test_from_settings"))
/// });
/// # let _ = resolver;
/// ```
pub fn from_fn<F, Fut>(lookup: F) -> FnCredentials
where
    F: Fn(Owner, String, EgypayConfig) -> Fut + Send + Sync + 'static,
    Fut: Future<Output = Result<DriverConfig>> + Send + 'static,
{
    FnCredentials(Arc::new(move |owner, name, base| {
        Box::pin(lookup(owner, name, base))
    }))
}

/// See [`from_fn`].
#[derive(Clone)]
pub struct FnCredentials(Arc<Lookup>);

impl std::fmt::Debug for FnCredentials {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str("FnCredentials")
    }
}

#[async_trait]
impl CredentialsResolver for FnCredentials {
    async fn resolve(
        &self,
        owner: &Owner,
        name: &str,
        base: &EgypayConfig,
    ) -> Result<DriverConfig> {
        (self.0)(owner.clone(), name.to_owned(), base.clone()).await
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn config_and_fn_resolvers() {
        let base = EgypayConfig::default()
            .with_driver(DriverConfig::new("paymob").credential("secret_key", "a"));
        let config = ConfigCredentials
            .resolve(&Owner::Central, "paymob", &base)
            .await
            .unwrap();
        assert_eq!(config.secret("secret_key").unwrap().expose(), "a");

        let resolver = from_fn(|owner: Owner, name, base: EgypayConfig| async move {
            Ok(base
                .driver(&name)
                .credential("secret_key", format!("b-{}", owner.key())))
        });
        let config = resolver
            .resolve(&Owner::Tenant("7".into()), "paymob", &base)
            .await
            .unwrap();
        assert_eq!(config.secret("secret_key").unwrap().expose(), "b-7");
    }
}
