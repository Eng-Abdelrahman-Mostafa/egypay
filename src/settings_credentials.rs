//! Driver credentials from a settings table (spatie/laravel-settings), central and per tenant.
//!
//! A Laravel application often keeps each merchant account in a settings group: one row per
//! property (`group`, `name`, `locked`, `payload`), some payloads encrypted with `Crypt`.
//! [`SettingsCredentials`] reads them through any [`SettingsProvider`] (normally
//! [`DatabaseSettings`](crate::overrides::DatabaseSettings)) and maps each property to a driver
//! key with a [`CredentialMap`], so no group or property name is hard-coded:
//!
//! ```
//! use egypay::settings_credentials::{CredentialMap, SettingsCredentials};
//! use egypay::overrides::StaticSettings;
//!
//! let map = CredentialMap::new("payment_gateway_kashier")
//!     .field("merchant_id", "merchant_id")
//!     .secret("api_key", "payment_api_key")
//!     .encrypted("secret_key", "secret_key")
//!     .mode_field("environment")
//!     .enabled_field("is_active");
//! let credentials = SettingsCredentials::new(StaticSettings::new())
//!     .map("kashier", map);
//! # let _ = credentials;
//! ```
//!
//! Every owner is read on its own: a tenant gets only the rows stored for it, never the central
//! account's secrets, unless [`inherit_central`](SettingsCredentials::inherit_central) says so
//! (a platform whose tenants all sell through its account).

use std::collections::BTreeMap;
use std::sync::Arc;

use async_trait::async_trait;
use serde_json::Value;

use crate::config::{DriverConfig, EgypayConfig, Mode};
use crate::credentials::CredentialsResolver;
use crate::crypt::LaravelCrypt;
use crate::error::{Error, Result};
use crate::overrides::{SettingsMap, SettingsProvider};
use crate::scope::Owner;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
enum Kind {
    Option,
    Secret,
    Encrypted,
    MaybeEncrypted,
}

#[derive(Debug, Clone)]
struct Field {
    property: String,
    key: String,
    kind: Kind,
}

/// How one settings group maps to a driver's config.
#[derive(Debug, Clone)]
pub struct CredentialMap {
    group: String,
    fields: Vec<Field>,
    mode: Option<String>,
    enabled: Option<String>,
    driver: Option<String>,
}

impl CredentialMap {
    /// A map reading settings group `group`.
    #[must_use]
    pub fn new(group: impl Into<String>) -> Self {
        Self {
            group: group.into(),
            fields: Vec::new(),
            mode: None,
            enabled: None,
            driver: None,
        }
    }

    fn push(mut self, key: &str, property: &str, kind: Kind) -> Self {
        self.fields.push(Field {
            property: property.to_owned(),
            key: key.to_owned(),
            kind,
        });
        self
    }

    /// Driver option `key` from property `property` (plain text).
    #[must_use]
    pub fn field(self, key: &str, property: &str) -> Self {
        self.push(key, property, Kind::Option)
    }

    /// Driver secret `key` from property `property`, stored in plain text.
    #[must_use]
    pub fn secret(self, key: &str, property: &str) -> Self {
        self.push(key, property, Kind::Secret)
    }

    /// Driver secret `key` from property `property`, stored encrypted with `Crypt::encrypt` or
    /// `Crypt::encryptString`. A value that doesn't decrypt is an error, never used as is.
    #[must_use]
    pub fn encrypted(self, key: &str, property: &str) -> Self {
        self.push(key, property, Kind::Encrypted)
    }

    /// Driver secret `key` from property `property`, decrypted when it is a `Crypt` envelope and
    /// used as is otherwise (while an application migrates its values to encryption).
    #[must_use]
    pub fn maybe_encrypted(self, key: &str, property: &str) -> Self {
        self.push(key, property, Kind::MaybeEncrypted)
    }

    /// Read the mode from property `property`: `live`/`production`/`prod` is live,
    /// `test`/`sandbox`/`staging` is sandbox; anything else is an error (never live by accident).
    #[must_use]
    pub fn mode_field(mut self, property: &str) -> Self {
        self.mode = Some(property.to_owned());
        self
    }

    /// Read whether the gateway is enabled from property `property` (a falsy value disables new
    /// checkouts; webhooks of earlier payments are still verified).
    #[must_use]
    pub fn enabled_field(mut self, property: &str) -> Self {
        self.enabled = Some(property.to_owned());
        self
    }

    /// The driver behind this config, when the config name isn't the driver's.
    #[must_use]
    pub fn driver(mut self, driver: impl Into<String>) -> Self {
        self.driver = Some(driver.into());
        self
    }

    /// The settings group.
    #[must_use]
    pub fn group(&self) -> &str {
        &self.group
    }
}

fn text(value: &Value) -> Option<String> {
    match value {
        Value::Null => None,
        Value::String(text) => Some(text.clone()),
        Value::Number(number) => Some(number.to_string()),
        Value::Bool(flag) => Some(flag.to_string()),
        other => Some(other.to_string()),
    }
}

/// Whether `value` looks like a Laravel `Crypt` envelope (base64 JSON with `iv`, `value`, `mac`).
#[must_use]
pub fn looks_encrypted(value: &str) -> bool {
    use base64::Engine as _;
    base64::engine::general_purpose::STANDARD
        .decode(value.trim())
        .ok()
        .and_then(|json| serde_json::from_slice::<Value>(&json).ok())
        .is_some_and(|envelope| {
            envelope.get("iv").is_some()
                && envelope.get("value").is_some()
                && envelope.get("mac").is_some()
        })
}

fn parse_mode(value: &str, group: &str) -> Result<Mode> {
    match value.trim().to_ascii_lowercase().as_str() {
        "live" | "production" | "prod" => Ok(Mode::Live),
        "test" | "sandbox" | "staging" | "testing" => Ok(Mode::Sandbox),
        other => Err(Error::Config(format!(
            "settings group `{group}`: unknown mode `{other}`"
        ))),
    }
}

fn truthy(value: &Value) -> bool {
    match value {
        Value::Bool(flag) => *flag,
        Value::Number(number) => number.as_i64().is_some_and(|n| n != 0),
        Value::String(text) => !matches!(
            text.trim().to_ascii_lowercase().as_str(),
            "" | "0" | "false" | "no" | "off"
        ),
        _ => false,
    }
}

/// Credentials from settings groups (see the [module docs](self)).
#[derive(Clone)]
pub struct SettingsCredentials {
    provider: Arc<dyn SettingsProvider>,
    maps: BTreeMap<String, CredentialMap>,
    crypt: Option<LaravelCrypt>,
    inherit_central: bool,
    unmapped_from_config: bool,
}

impl std::fmt::Debug for SettingsCredentials {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("SettingsCredentials")
            .field("provider", &self.provider.name())
            .field("maps", &self.maps.keys().collect::<Vec<_>>())
            .field("inherit_central", &self.inherit_central)
            .finish_non_exhaustive()
    }
}

impl SettingsCredentials {
    /// Credentials read through `provider`.
    #[must_use]
    pub fn new(provider: impl SettingsProvider) -> Self {
        Self {
            provider: Arc::new(provider),
            maps: BTreeMap::new(),
            crypt: None,
            inherit_central: false,
            unmapped_from_config: true,
        }
    }

    /// Read driver config `name` with `map`.
    #[must_use]
    pub fn map(mut self, name: impl Into<String>, map: CredentialMap) -> Self {
        self.maps.insert(name.into(), map);
        self
    }

    /// Decrypt with this key instead of the application key (values written by another
    /// application).
    #[must_use]
    pub fn crypt(mut self, crypt: LaravelCrypt) -> Self {
        self.crypt = Some(crypt);
        self
    }

    /// Use the central rows for a tenant that has none for a driver (tenants selling through the
    /// platform's account). Off by default.
    #[must_use]
    pub const fn inherit_central(mut self, inherit: bool) -> Self {
        self.inherit_central = inherit;
        self
    }

    /// Whether drivers without a map fall back to the config section (default `true`).
    #[must_use]
    pub const fn unmapped_from_config(mut self, fallback: bool) -> Self {
        self.unmapped_from_config = fallback;
        self
    }

    fn decrypt(&self, group: &str, property: &str, payload: &str) -> Result<String> {
        let crypt = match &self.crypt {
            Some(crypt) => crypt.clone(),
            None => LaravelCrypt::from_app()?,
        };
        let plain = crypt
            .decrypt_string(payload)
            .map_err(|error| Error::Config(format!("settings `{group}.{property}`: {error}")))?;
        // `Crypt::encrypt` serializes the value first; `Crypt::encryptString` doesn't.
        match crate::crypt::php_unserialize(&plain) {
            Ok(value) => text(&value).ok_or_else(|| {
                Error::Config(format!("settings `{group}.{property}` decrypted to null"))
            }),
            Err(_) => Ok(plain),
        }
    }

    async fn rows(&self, owner: &Owner, map: &CredentialMap) -> Result<SettingsMap> {
        let rows = self.provider.load(owner, &map.group).await?;
        if rows.is_empty() && self.inherit_central && !owner.is_central() {
            return self.provider.load(&Owner::Central, &map.group).await;
        }
        Ok(rows)
    }

    /// The config for `name` of `owner`, read from its settings group.
    ///
    /// # Errors
    ///
    /// Provider errors, a value that doesn't decrypt, an unknown mode.
    pub async fn read(
        &self,
        owner: &Owner,
        name: &str,
        base: &EgypayConfig,
    ) -> Result<DriverConfig> {
        let Some(map) = self.maps.get(name) else {
            if self.unmapped_from_config {
                return Ok(base.driver(name));
            }
            return Err(Error::NotConfigured {
                driver: name.to_owned(),
                missing: "a settings map".into(),
            });
        };
        let rows = self.rows(owner, map).await?;
        let defaults = base.driver(name);
        let mut config = DriverConfig::new(map.driver.clone().unwrap_or(defaults.driver.clone()))
            .named(name)
            .mode(defaults.mode);
        // Availability and display options from the config section stay; credentials don't
        // leak from the environment into a settings-backed owner.
        for (key, value) in &defaults.options {
            if crate::config::COMMON_OPTIONS.contains(&key.as_str()) {
                config.options.insert(key.clone(), value.clone());
            }
        }
        for field in &map.fields {
            let Some(value) = rows.get(&field.property).and_then(|row| text(&row.value)) else {
                continue;
            };
            if value.is_empty() {
                continue;
            }
            let value = match field.kind {
                Kind::Option | Kind::Secret => value,
                Kind::Encrypted => self.decrypt(&map.group, &field.property, &value)?,
                Kind::MaybeEncrypted if looks_encrypted(&value) => {
                    self.decrypt(&map.group, &field.property, &value)?
                }
                Kind::MaybeEncrypted => value,
            };
            if field.kind == Kind::Option {
                config.options.insert(field.key.clone(), value);
            } else {
                config.credentials.insert(field.key.clone(), value.into());
            }
        }
        if let Some(property) = &map.mode
            && let Some(mode) = rows.get(property).and_then(|row| text(&row.value))
        {
            config.mode = parse_mode(&mode, &map.group)?;
        }
        if let Some(property) = &map.enabled
            && let Some(row) = rows.get(property)
        {
            config
                .options
                .insert("enabled".into(), truthy(&row.value).to_string());
        }
        Ok(config)
    }
}

#[async_trait]
impl CredentialsResolver for SettingsCredentials {
    async fn resolve(
        &self,
        owner: &Owner,
        name: &str,
        base: &EgypayConfig,
    ) -> Result<DriverConfig> {
        self.read(owner, name, base).await
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::overrides::StaticSettings;
    use laravel::crypt::{Cipher, Encrypter};
    use serde_json::json;

    fn map() -> CredentialMap {
        CredentialMap::new("gateway_one")
            .field("merchant_id", "merchant")
            .secret("api_key", "api_key")
            .encrypted("secret_key", "secret")
            .maybe_encrypted("hmac_secret", "hmac")
            .mode_field("environment")
            .enabled_field("active")
            .driver("kashier")
    }

    #[tokio::test]
    async fn maps_decrypts_and_keeps_owners_apart() {
        let key = Encrypter::generate_key(Cipher::Aes256Cbc);
        let crypt = LaravelCrypt::new(&key).unwrap();
        let secret = crypt.encrypt(&json!("sk_central")).unwrap();
        let tenant_secret = crypt.encrypt(&json!("sk_tenant")).unwrap();
        let provider = StaticSettings::new()
            .set(Owner::Central, "gateway_one", "merchant", json!("MID-1"))
            .set(Owner::Central, "gateway_one", "api_key", json!("pk"))
            .set(Owner::Central, "gateway_one", "secret", json!(secret))
            .set(Owner::Central, "gateway_one", "hmac", json!("plain-hmac"))
            .set(
                Owner::Central,
                "gateway_one",
                "environment",
                json!("production"),
            )
            .set(Owner::Central, "gateway_one", "active", json!(true))
            .set(
                Owner::Tenant("7".into()),
                "gateway_one",
                "merchant",
                json!("MID-7"),
            )
            .set(
                Owner::Tenant("7".into()),
                "gateway_one",
                "secret",
                json!(tenant_secret),
            )
            .set(
                Owner::Tenant("7".into()),
                "gateway_one",
                "environment",
                json!("test"),
            )
            .set(
                Owner::Tenant("7".into()),
                "gateway_one",
                "active",
                json!("0"),
            );
        let credentials = SettingsCredentials::new(provider)
            .map("kashier", map())
            .crypt(crypt.clone());
        let base = EgypayConfig::default()
            .with_driver(DriverConfig::new("kashier").credential("secret_key", "from-env"));

        let central = credentials
            .resolve(&Owner::Central, "kashier", &base)
            .await
            .unwrap();
        assert_eq!(central.secret("secret_key").unwrap().expose(), "sk_central");
        assert_eq!(
            central.secret("hmac_secret").unwrap().expose(),
            "plain-hmac"
        );
        assert_eq!(central.get("merchant_id"), Some("MID-1"));
        assert!(central.mode.is_live());
        assert!(central.is_enabled());

        let seven = credentials
            .resolve(&Owner::Tenant("7".into()), "kashier", &base)
            .await
            .unwrap();
        assert_eq!(seven.secret("secret_key").unwrap().expose(), "sk_tenant");
        assert!(
            seven.secret("api_key").is_err(),
            "no central secret leaks in"
        );
        assert!(!seven.mode.is_live());
        assert!(!seven.is_enabled());

        let nine = credentials
            .resolve(&Owner::Tenant("9".into()), "kashier", &base)
            .await
            .unwrap();
        assert!(
            nine.secret("secret_key").is_err(),
            "nothing stored, nothing inherited"
        );
        let inherited = credentials
            .clone()
            .inherit_central(true)
            .resolve(&Owner::Tenant("9".into()), "kashier", &base)
            .await
            .unwrap();
        assert_eq!(
            inherited.secret("secret_key").unwrap().expose(),
            "sk_central"
        );

        // Not mapped: the config section.
        let other = credentials
            .resolve(&Owner::Central, "paymob", &base)
            .await
            .unwrap();
        assert_eq!(other.name, "paymob");
    }

    #[tokio::test]
    async fn bad_values_fail_closed() {
        let crypt = LaravelCrypt::new(&Encrypter::generate_key(Cipher::Aes256Cbc)).unwrap();
        let wrong = LaravelCrypt::new(&Encrypter::generate_key(Cipher::Aes256Cbc)).unwrap();
        let foreign = wrong.encrypt(&json!("sk")).unwrap();
        let base = EgypayConfig::default();
        let provider = StaticSettings::new()
            .set(Owner::Central, "gateway_one", "secret", json!(foreign))
            .set(Owner::Central, "gateway_one", "environment", json!("live"));
        let credentials = SettingsCredentials::new(provider)
            .map("kashier", map())
            .crypt(crypt.clone());
        assert!(
            credentials
                .resolve(&Owner::Central, "kashier", &base)
                .await
                .is_err(),
            "a value encrypted with another key"
        );

        let provider = StaticSettings::new().set(
            Owner::Central,
            "gateway_one",
            "secret",
            json!("not-encrypted"),
        );
        let credentials = SettingsCredentials::new(provider)
            .map("kashier", map())
            .crypt(crypt.clone());
        assert!(
            credentials
                .resolve(&Owner::Central, "kashier", &base)
                .await
                .is_err(),
            "an encrypted field holding plain text"
        );

        let provider = StaticSettings::new().set(
            Owner::Central,
            "gateway_one",
            "environment",
            json!("staging-ish"),
        );
        let credentials = SettingsCredentials::new(provider)
            .map("kashier", map())
            .crypt(crypt);
        assert!(
            credentials
                .resolve(&Owner::Central, "kashier", &base)
                .await
                .is_err(),
            "an unknown mode is never treated as live"
        );
        assert!(!looks_encrypted("plain"));
    }
}
