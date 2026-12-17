//! Multi-tenancy through `laravel-rust-tenants` (the `tenancy` feature).
//!
//! - [`TenantCredentials`] reads each tenant's own merchant accounts from the tenant's data under
//!   the `egypay` key, so every tenant is paid into its own account.
//! - Every transaction, refund and webhook receipt carries the tenant id (`tenant_key`), and every
//!   lookup is scoped to it.
//! - Webhook and return URLs carry the tenant (`/egypay/webhooks/paymob/{tenant}`), and the
//!   handler runs inside that tenant's scope: its credentials verify the signature, its
//!   transactions are the only ones a webhook can reach.
//!
//! The tenant's data looks like this (secrets are the keys the driver declares as secrets, see
//! `egypay:drivers`; everything else is an option; `mode` and `driver` are recognised):
//!
//! ```json
//! { "egypay": {
//!     "default": "paymob",
//!     "drivers": {
//!       "paymob": { "mode": "live", "secret_key": "egy_sk_live_…", "public_key": "egy_pk_live_…",
//!                   "hmac_secret": "…", "integration_ids": "card=123,wallet=456" },
//!       "fawry":  { "merchant_code": "…", "security_key": "…" } } } }
//! ```

use std::future::Future;
use std::sync::Arc;

use async_trait::async_trait;
use serde_json::{Map, Value};

use crate::config::{DriverConfig, EgypayConfig, Mode};
use crate::credentials::CredentialsResolver;
use crate::error::{Error, Result};

/// The tenant data key egypay reads.
pub const DATA_KEY: &str = "egypay";

/// Credentials from the current tenant's data (central config outside a tenant).
///
/// Inside a tenant without its own settings for a driver, the driver is not configured: a
/// tenant never silently uses the central merchant account, so a webhook signed with the central
/// secret can't settle a tenant's payment. Opt in with
/// [`fallback_to_central`](Self::fallback_to_central) when tenants share the central account.
#[derive(Debug, Clone, Copy, Default)]
pub struct TenantCredentials {
    fallback: bool,
}

impl TenantCredentials {
    /// Tenant credentials without fallback.
    #[must_use]
    pub const fn new() -> Self {
        Self { fallback: false }
    }

    /// Use the central config for drivers a tenant hasn't configured.
    #[must_use]
    pub const fn fallback_to_central(mut self, fallback: bool) -> Self {
        self.fallback = fallback;
        self
    }
}

/// Merge a tenant's settings for `name` onto `base`.
///
/// # Errors
///
/// [`Error::Config`] when a value isn't a string, number or boolean, or the mode is invalid.
pub fn merge(mut base: DriverConfig, settings: &Map<String, Value>) -> Result<DriverConfig> {
    if let Some(driver) = settings.get("driver").and_then(Value::as_str) {
        base.driver = driver.to_owned();
    }
    let keys = crate::drivers::config_keys(&base.driver);
    for (key, value) in settings {
        let text = match value {
            Value::String(text) => text.clone(),
            Value::Number(number) => number.to_string(),
            Value::Bool(flag) => flag.to_string(),
            Value::Null => continue,
            _ => {
                return Err(Error::Config(format!(
                    "tenant setting `{key}` must be a scalar"
                )));
            }
        };
        match key.as_str() {
            "driver" => {}
            "mode" => {
                base.mode = text.parse::<Mode>()?;
            }
            key if keys.secrets.contains(&key) => {
                base.credentials.insert(key.to_owned(), text.into());
            }
            key => {
                base.options.insert(key.to_owned(), text);
            }
        }
    }
    Ok(base)
}

#[async_trait]
impl CredentialsResolver for TenantCredentials {
    async fn resolve(&self, name: &str, base: &EgypayConfig) -> Result<DriverConfig> {
        let Some(tenant) = ::tenancy::current() else {
            return Ok(base.driver(name));
        };
        let settings = tenant
            .get::<Map<String, Value>>(DATA_KEY)
            .and_then(|data| data.get("drivers").and_then(Value::as_object).cloned())
            .and_then(|drivers| drivers.get(name).and_then(Value::as_object).cloned());
        match settings {
            Some(settings) => {
                let mut config = DriverConfig::new(base.driver(name).driver)
                    .named(name)
                    .mode(base.mode);
                if self.fallback {
                    config = base.driver(name);
                }
                merge(config, &settings)
            }
            None if self.fallback => Ok(base.driver(name)),
            None => Ok(DriverConfig::new(base.driver(name).driver)
                .named(name)
                .mode(base.mode)),
        }
    }
}

/// The current tenant's default driver (`egypay.default` in its data), else the app's.
#[must_use]
pub fn default_driver_name(base: &EgypayConfig) -> String {
    ::tenancy::current()
        .and_then(|tenant| tenant.get::<Map<String, Value>>(DATA_KEY))
        .and_then(|data| {
            data.get("default")
                .and_then(Value::as_str)
                .map(str::to_owned)
        })
        .unwrap_or_else(|| base.default.clone())
}

/// Run `future` inside the tenant with id `tenant_key`.
///
/// # Errors
///
/// [`Error::NotFound`] when the id is invalid or unknown; tenancy errors.
pub async fn run_in<F: Future>(tenant_key: &str, future: F) -> Result<F::Output> {
    let tenancy = ::tenancy::Tenancy::current_instance()
        .await
        .map_err(|error| Error::Framework(error.to_string()))?;
    let id = ::tenancy::TenantId::parse(tenancy.config().id_kind, tenant_key)
        .map_err(|_| Error::NotFound(format!("tenant `{tenant_key}`")))?;
    let tenant = tenancy
        .store()
        .find(&id)
        .await
        .map_err(|error| Error::Framework(error.to_string()))?
        .ok_or_else(|| Error::NotFound(format!("tenant `{tenant_key}`")))?;
    tenancy
        .run(Arc::new(tenant), future)
        .await
        .map_err(|error| Error::Framework(error.to_string()))
}

/// Every tenant's id, for commands that run per tenant.
///
/// # Errors
///
/// Tenancy errors.
pub async fn tenant_keys() -> Result<Vec<String>> {
    let tenancy = ::tenancy::Tenancy::current_instance()
        .await
        .map_err(|error| Error::Framework(error.to_string()))?;
    let tenants = tenancy
        .store()
        .all(None)
        .await
        .map_err(|error| Error::Framework(error.to_string()))?;
    Ok(tenants
        .into_iter()
        .map(|tenant| tenant.id.to_string())
        .collect())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn tenant_settings_split_into_secrets_and_options() {
        let settings: Map<String, Value> = serde_json::from_value(serde_json::json!({
            "mode": "live",
            "secret_key": "sk_live_tenant",
            "public_key": "pk_live_tenant",
            "integration_ids": "card=1",
            "unused": null
        }))
        .unwrap();
        let config = merge(DriverConfig::new("paymob"), &settings).unwrap();
        assert!(config.mode.is_live());
        assert_eq!(
            config.secret("secret_key").unwrap().expose(),
            "sk_live_tenant"
        );
        assert_eq!(config.get("public_key"), Some("pk_live_tenant"));
        assert!(!config.credentials.contains_key("public_key"));

        let nested: Map<String, Value> =
            serde_json::from_value(serde_json::json!({ "secret_key": { "nested": true } }))
                .unwrap();
        assert!(matches!(
            merge(DriverConfig::new("paymob"), &nested),
            Err(Error::Config(_))
        ));
    }
}
