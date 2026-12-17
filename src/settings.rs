//! egypay's own settings per owner (the `egypay` settings group): which gateway is the default,
//! the routing order, and per-gateway availability and display, layered over the config section
//! by the application's [`SettingsProviders`].
//!
//! | Name | Value | Overrides |
//! |---|---|---|
//! | `default` | `"paymob"` | `EGYPAY_DEFAULT` |
//! | `route` | `["paymob", "kashier"]` or `"paymob,kashier"` | `EGYPAY_ROUTE` |
//! | `mode` | `"sandbox"` / `"live"` | `EGYPAY_MODE` (for gateways without their own) |
//! | `gateways` | `{"paymob": {"enabled": false, "methods": "card,wallet", "min_minor": 1000, "label": "…", "logo": "…", "amount_policy": "at_least"}}` | `EGYPAY_<DRIVER>_*` options |
//!
//! Credentials are not settings of this group: they come from the
//! [`CredentialsResolver`](crate::credentials::CredentialsResolver) (for a settings table,
//! [`SettingsCredentials`](crate::settings_credentials::SettingsCredentials)).

use serde_json::{Map, Value};

use crate::config::{EgypayConfig, Mode};
use crate::error::{Error, Result};
use crate::overrides::SettingsProviders;
use crate::scope::{Owner, Scope};

/// The settings group of this crate.
pub const GROUP: &str = "egypay";

/// egypay's settings for one owner.
#[derive(Debug, Clone, PartialEq, Eq)]
#[non_exhaustive]
pub struct EgypaySettings {
    /// The owner they were resolved for.
    pub owner: Owner,
    /// The default gateway.
    pub default: String,
    /// The routing order (primary first).
    pub route: Vec<String>,
    /// The default mode.
    pub mode: Mode,
    /// Per-gateway options (`enabled`, `methods`, …), as strings, merged over the config's.
    pub gateways: std::collections::BTreeMap<String, std::collections::BTreeMap<String, String>>,
}

fn scalar(value: &Value) -> Option<String> {
    match value {
        Value::String(text) => Some(text.clone()),
        Value::Number(number) => Some(number.to_string()),
        Value::Bool(flag) => Some(flag.to_string()),
        Value::Array(items) => Some(
            items
                .iter()
                .filter_map(scalar)
                .collect::<Vec<_>>()
                .join(","),
        ),
        _ => None,
    }
}

impl EgypaySettings {
    /// The settings of `scope`'s owner: the config section, then every provider's central values,
    /// then the tenant's (except centrally locked ones).
    ///
    /// # Errors
    ///
    /// A provider error, or [`Error::Config`] for a value of the wrong shape.
    pub async fn resolve_with(
        scope: &Scope,
        base: &EgypayConfig,
        providers: &SettingsProviders,
    ) -> Result<Self> {
        let owner = scope.owner();
        let merged = providers.resolve(&owner, GROUP).await?;
        Self::from_map(owner, base, &merged)
    }

    /// As [`resolve_with`](Self::resolve_with), with the application's config and providers
    /// (registered by the service provider; the defaults when none were).
    ///
    /// # Errors
    ///
    /// As [`resolve_with`](Self::resolve_with).
    pub async fn resolve(scope: &Scope) -> Result<Self> {
        let base = laravel::config()
            .get::<EgypayConfig>()
            .cloned()
            .unwrap_or_default();
        let providers = match laravel::resolve::<SettingsProviders>().await {
            Ok(providers) => SettingsProviders::clone(&providers),
            Err(_) => SettingsProviders::defaults(),
        };
        Self::resolve_with(scope, &base, &providers).await
    }

    /// Build from merged values.
    ///
    /// # Errors
    ///
    /// [`Error::Config`] for a value of the wrong shape.
    pub fn from_map(
        owner: Owner,
        base: &EgypayConfig,
        merged: &Map<String, Value>,
    ) -> Result<Self> {
        let mut settings = Self {
            owner,
            default: base.default.clone(),
            route: base.routing.route.clone(),
            mode: base.mode,
            gateways: base
                .drivers
                .iter()
                .map(|(name, driver)| (name.clone(), driver.options.clone().into_iter().collect()))
                .collect(),
        };
        if let Some(default) = merged.get("default").and_then(Value::as_str) {
            settings.default = default.to_owned();
        }
        match merged.get("route") {
            None | Some(Value::Null) => {}
            Some(Value::Array(items)) => {
                settings.route = items
                    .iter()
                    .filter_map(Value::as_str)
                    .map(str::to_owned)
                    .collect();
            }
            Some(Value::String(text)) => settings.route = crate::config::list(text),
            Some(_) => {
                return Err(Error::Config(
                    "setting `egypay.route` must be a list".into(),
                ));
            }
        }
        if let Some(mode) = merged.get("mode").and_then(Value::as_str) {
            settings.mode = mode.parse()?;
        }
        match merged.get("gateways") {
            None | Some(Value::Null) => {}
            Some(Value::Object(gateways)) => {
                for (name, options) in gateways {
                    let Value::Object(options) = options else {
                        return Err(Error::Config(format!(
                            "setting `egypay.gateways.{name}` must be an object"
                        )));
                    };
                    let entry = settings.gateways.entry(name.clone()).or_default();
                    for (key, value) in options {
                        if let Some(text) = scalar(value) {
                            entry.insert(key.clone(), text);
                        }
                    }
                }
            }
            Some(_) => {
                return Err(Error::Config(
                    "setting `egypay.gateways` must be an object".into(),
                ));
            }
        }
        Ok(settings)
    }

    /// The routing order: `route`, else the default gateway alone.
    #[must_use]
    pub fn route(&self) -> crate::routing::Route {
        if self.route.is_empty() {
            crate::routing::Route::primary(self.default.clone())
        } else {
            crate::routing::Route::new(self.route.clone())
        }
    }

    /// Apply this owner's per-gateway options to a resolved driver config (availability and
    /// display only; credentials are untouched).
    pub fn apply(&self, config: &mut crate::config::DriverConfig) {
        if let Some(options) = self.gateways.get(&config.name) {
            for (key, value) in options {
                if crate::config::COMMON_OPTIONS.contains(&key.as_str()) {
                    config.options.insert(key.clone(), value.clone());
                }
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::overrides::StaticSettings;
    use serde_json::json;

    #[tokio::test]
    async fn settings_layer_over_the_config() {
        let base = EgypayConfig::default().with_default("fake");
        let providers = SettingsProviders::new().with(
            StaticSettings::new()
                .set(Owner::Central, GROUP, "route", json!(["paymob", "kashier"]))
                .lock(
                    Owner::Central,
                    GROUP,
                    "gateways",
                    json!({"paymob": {"enabled": true, "methods": ["card", "wallet"]}}),
                )
                .set(
                    Owner::Tenant("7".into()),
                    GROUP,
                    "route",
                    json!("kashier,fawry"),
                )
                .set(
                    Owner::Tenant("7".into()),
                    GROUP,
                    "gateways",
                    json!({"paymob": {"enabled": false}}),
                ),
        );
        let central = EgypaySettings::resolve_with(&Scope::Central, &base, &providers)
            .await
            .unwrap();
        assert_eq!(central.route().gateways(), ["paymob", "kashier"]);
        assert_eq!(central.gateways["paymob"]["methods"], "card,wallet");

        let seven = EgypaySettings::resolve_with(&Scope::tenant(7), &base, &providers)
            .await
            .unwrap();
        assert_eq!(seven.route().gateways(), ["kashier", "fawry"]);
        assert_eq!(
            seven.gateways["paymob"]["enabled"], "true",
            "locked centrally"
        );

        let mut config = crate::config::DriverConfig::new("paymob");
        central.apply(&mut config);
        assert_eq!(config.methods(), ["card", "wallet"]);

        let empty = EgypaySettings::resolve_with(&Scope::Central, &base, &SettingsProviders::new())
            .await
            .unwrap();
        assert_eq!(empty.route().gateways(), ["fake"]);
        let bad = SettingsProviders::new().with(StaticSettings::new().set(
            Owner::Central,
            GROUP,
            "gateways",
            json!(["x"]),
        ));
        assert!(
            EgypaySettings::resolve_with(&Scope::Central, &base, &bad)
                .await
                .is_err()
        );
    }
}
