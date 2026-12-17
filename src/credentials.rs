//! Where a driver's credentials come from for the current call.
//!
//! The default, [`ConfigCredentials`], reads the `egypay` config section (from the environment).
//! With the `tenancy` feature, [`TenantCredentials`](crate::tenancy::TenantCredentials) reads the
//! current tenant's own merchant account. [`from_fn`] adapts any async lookup, for credentials
//! kept in an application's settings table.

use std::future::Future;
use std::pin::Pin;
use std::sync::Arc;

use async_trait::async_trait;

use crate::config::{DriverConfig, EgypayConfig};
use crate::error::Result;

/// Resolves the [`DriverConfig`] for a driver name in the current scope (request, tenant).
#[async_trait]
pub trait CredentialsResolver: Send + Sync + 'static {
    /// The config for `name`. `base` is the application's `egypay` config section.
    async fn resolve(&self, name: &str, base: &EgypayConfig) -> Result<DriverConfig>;
}

/// The application config, as is.
#[derive(Debug, Clone, Copy, Default)]
pub struct ConfigCredentials;

#[async_trait]
impl CredentialsResolver for ConfigCredentials {
    async fn resolve(&self, name: &str, base: &EgypayConfig) -> Result<DriverConfig> {
        Ok(base.driver(name))
    }
}

type Lookup = dyn Fn(String, EgypayConfig) -> Pin<Box<dyn Future<Output = Result<DriverConfig>> + Send>>
    + Send
    + Sync;

/// A resolver from an async function.
///
/// ```
/// use egypay::credentials::from_fn;
/// use egypay::DriverConfig;
///
/// let resolver = from_fn(|name, base| async move {
///     // Look the merchant account up in your settings table here.
///     Ok(base.driver(&name).credential("secret_key", "sk_test_from_settings"))
/// });
/// # let _ = resolver;
/// ```
pub fn from_fn<F, Fut>(lookup: F) -> FnCredentials
where
    F: Fn(String, EgypayConfig) -> Fut + Send + Sync + 'static,
    Fut: Future<Output = Result<DriverConfig>> + Send + 'static,
{
    FnCredentials(Arc::new(move |name, base| Box::pin(lookup(name, base))))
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
    async fn resolve(&self, name: &str, base: &EgypayConfig) -> Result<DriverConfig> {
        (self.0)(name.to_owned(), base.clone()).await
    }
}

/// The current scope's key for scoping transactions and webhook receipts: the tenant id with the
/// `tenancy` feature inside a tenant, `None` (central) otherwise.
#[must_use]
pub fn current_scope() -> Option<String> {
    #[cfg(feature = "tenancy")]
    {
        ::tenancy::current_id().map(|id| id.to_string())
    }
    #[cfg(not(feature = "tenancy"))]
    {
        None
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn config_and_fn_resolvers() {
        let base = EgypayConfig::default()
            .with_driver(DriverConfig::new("paymob").credential("secret_key", "a"));
        let config = ConfigCredentials.resolve("paymob", &base).await.unwrap();
        assert_eq!(config.secret("secret_key").unwrap().expose(), "a");

        let resolver = from_fn(|name, base: EgypayConfig| async move {
            Ok(base.driver(&name).credential("secret_key", "b"))
        });
        let config = resolver.resolve("paymob", &base).await.unwrap();
        assert_eq!(config.secret("secret_key").unwrap().expose(), "b");
        assert!(current_scope().is_none());
    }
}
