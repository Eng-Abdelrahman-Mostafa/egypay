//! Where routing rules come from, layered like settings: code ([`StaticRules`]), configuration
//! ([`ConfigRules`]: `EGYPAY_ROUTING_RULES` or `EGYPAY_ROUTING_RULES_PATH`), the `egypay`
//! settings group ([`SettingsRules`]: key `routing_rules`), and the `payment_routing_rules` table
//! ([`DatabaseRules`], one row per rule).
//!
//! Every source returns the layers it has for one owner; [`merge`](super::merge::merge) combines
//! the central and the tenant layers.

use std::sync::Arc;

use async_trait::async_trait;
use laravel::db::{Values, col};
use serde_json::Value;

use super::merge::RuleLayer;
use super::rules::{RuleEntry, RulePatch, RuleSet};
use crate::error::{Error, Result};
use crate::overrides::SettingsProviders;
use crate::scope::Owner;
use crate::store;

/// The routing rules table.
pub const TABLE: &str = "payment_routing_rules";

/// A source of routing rules.
#[async_trait]
pub trait RulesSource: Send + Sync {
    /// The layers this source holds for `owner` (central rules for [`Owner::Central`], the
    /// tenant's own for a tenant); empty when it has none.
    ///
    /// # Errors
    ///
    /// The source's errors (a failed query, a malformed stored rule set): routing fails closed
    /// rather than ignoring rules it can't read.
    async fn rules(&self, owner: &Owner) -> Result<Vec<RuleLayer>>;

    /// A short name for traces and diagnostics.
    fn name(&self) -> &'static str;

    /// Whether the source reads the owner's payment storage (it then runs in the owner's storage
    /// scope).
    fn uses_storage(&self) -> bool {
        false
    }
}

fn layer(owner: &Owner, source: &str, rules: RuleSet) -> RuleLayer {
    if owner.is_central() {
        RuleLayer::central(source, rules)
    } else {
        RuleLayer::tenant(source, rules)
    }
}

/// Rules set in code, per owner.
#[derive(Debug, Clone, Default)]
pub struct StaticRules {
    central: Option<(RuleSet, bool)>,
    tenants: Vec<(String, RuleSet)>,
}

impl StaticRules {
    /// No rules.
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    /// The central rules.
    #[must_use]
    pub fn central(mut self, rules: RuleSet) -> Self {
        self.central = Some((rules, false));
        self
    }

    /// The central rules, every one locked.
    #[must_use]
    pub fn central_locked(mut self, rules: RuleSet) -> Self {
        self.central = Some((rules, true));
        self
    }

    /// A tenant's rules.
    #[must_use]
    pub fn tenant(mut self, tenant: impl Into<String>, rules: RuleSet) -> Self {
        self.tenants.push((tenant.into(), rules));
        self
    }
}

#[async_trait]
impl RulesSource for StaticRules {
    async fn rules(&self, owner: &Owner) -> Result<Vec<RuleLayer>> {
        Ok(match owner {
            Owner::Central => self
                .central
                .iter()
                .map(|(rules, locked)| {
                    let layer = RuleLayer::central("code", rules.clone());
                    if *locked { layer.locked() } else { layer }
                })
                .collect(),
            Owner::Tenant(id) => self
                .tenants
                .iter()
                .filter(|(tenant, _)| tenant == id)
                .map(|(_, rules)| RuleLayer::tenant("code", rules.clone()))
                .collect(),
        })
    }

    fn name(&self) -> &'static str {
        "code"
    }
}

/// Central rules from the configuration (`EGYPAY_ROUTING_RULES` or `EGYPAY_ROUTING_RULES_PATH`).
#[derive(Debug, Clone, Default)]
pub struct ConfigRules {
    rules: Option<RuleSet>,
    error: Option<String>,
}

impl ConfigRules {
    /// These rules.
    #[must_use]
    pub fn new(rules: Option<RuleSet>) -> Self {
        Self { rules, error: None }
    }

    /// The configured rules, or the error reading them (routing then fails closed).
    #[must_use]
    pub fn from_config(config: &crate::config::RoutingConfig) -> Self {
        Self {
            rules: config.rules.clone(),
            error: config.rules_error.clone(),
        }
    }
}

#[async_trait]
impl RulesSource for ConfigRules {
    async fn rules(&self, owner: &Owner) -> Result<Vec<RuleLayer>> {
        if let Some(error) = &self.error {
            return Err(Error::Config(format!("routing rules: {error}")));
        }
        Ok(match (&self.rules, owner) {
            (Some(rules), Owner::Central) => vec![RuleLayer::central("config", rules.clone())],
            _ => Vec::new(),
        })
    }

    fn name(&self) -> &'static str {
        "config"
    }
}

/// Rules stored as one setting, `routing_rules` in the `egypay` group (a rule-set document, as
/// JSON or a JSON string), read through the application's [`SettingsProviders`]. A locked central
/// value locks every central rule in it; a rule's own `locked` locks it alone.
#[derive(Debug, Clone, Default)]
pub struct SettingsRules {
    providers: Option<SettingsProviders>,
}

impl SettingsRules {
    /// Read through the application's registered providers.
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    /// Read through these providers.
    #[must_use]
    pub fn with_providers(providers: SettingsProviders) -> Self {
        Self {
            providers: Some(providers),
        }
    }

    async fn providers(&self) -> SettingsProviders {
        if let Some(providers) = &self.providers {
            return providers.clone();
        }
        match laravel::resolve::<SettingsProviders>().await {
            Ok(providers) => SettingsProviders::clone(&providers),
            Err(_) => SettingsProviders::defaults(),
        }
    }
}

/// Parse a stored rule-set document (an object, or a JSON string holding one).
pub(crate) fn parse_document(value: &Value) -> Result<Option<RuleSet>> {
    match value {
        Value::Null => Ok(None),
        Value::String(text) if text.trim().is_empty() => Ok(None),
        Value::String(text) => RuleSet::from_json(text).map(Some),
        other => RuleSet::from_value(other.clone()).map(Some),
    }
}

#[async_trait]
impl RulesSource for SettingsRules {
    async fn rules(&self, owner: &Owner) -> Result<Vec<RuleLayer>> {
        let providers = self.providers().await;
        let mut layers = Vec::new();
        for value in providers
            .values(owner, crate::settings::GROUP, "routing_rules")
            .await?
        {
            if let Some(rules) = parse_document(&value.value)? {
                let mut layer = layer(owner, "settings", rules);
                layer.locked = value.locked && owner.is_central();
                layers.push(layer);
            }
        }
        Ok(layers)
    }

    fn name(&self) -> &'static str {
        "settings"
    }
}

/// Rules in the `payment_routing_rules` table, one row per rule: `tenant_id` (`''` central),
/// `rule_id`, `position`, `priority`, `enabled`, `locked`, `body` (the rule JSON). The columns
/// win over the body for `priority`, `enabled` and `locked`.
#[derive(Debug, Clone, Copy, Default)]
pub struct DatabaseRules;

#[derive(Debug, Clone, laravel::db::FromRow)]
struct RuleRow {
    rule_id: String,
    priority: i64,
    enabled: bool,
    locked: bool,
    body: String,
}

impl DatabaseRules {
    /// The table source.
    #[must_use]
    pub fn new() -> Self {
        Self
    }

    /// Insert or replace a rule of `owner` (run in the owner's storage scope; see
    /// [`Payments::put_routing_rule`](crate::Payments::put_routing_rule)).
    ///
    /// # Errors
    ///
    /// A malformed rule or a database error.
    pub async fn put(
        owner: &Owner,
        entry: &RuleEntry,
        position: Option<i64>,
        updated_by: Option<&str>,
    ) -> Result<()> {
        if let RuleEntry::Rule(rule) = entry {
            rule.check_shape()?;
        }
        let id = entry.id().to_owned();
        let (priority, enabled, locked) = match entry {
            RuleEntry::Rule(rule) => (
                rule.priority,
                rule.enabled,
                rule.locked && owner.is_central(),
            ),
            RuleEntry::Patch(RulePatch { enabled, .. }) => (0, *enabled, false),
        };
        let body = serde_json::to_string(entry)
            .map_err(|error| Error::Config(format!("rule `{id}`: {error}")))?;
        let now = store::now();
        let scope = col("tenant_id").eq(owner.key().to_owned()) & col("rule_id").eq(id.clone());
        let existing = store::table(TABLE)
            .filter(scope.clone())
            .value::<i64>("version")
            .await?;
        let position = match position {
            Some(position) => position,
            None => match existing {
                Some(_) => store::table(TABLE)
                    .filter(scope.clone())
                    .value::<i64>("position")
                    .await?
                    .unwrap_or(0),
                None => store::table(TABLE)
                    .filter(col("tenant_id").eq(owner.key().to_owned()))
                    .count()
                    .await
                    .map(|count| i64::try_from(count).unwrap_or(i64::MAX))?,
            },
        };
        let values = Values::new()
            .set("position", position)
            .set("priority", priority)
            .set("enabled", enabled)
            .set("locked", locked)
            .set("body", body)
            .set("updated_by", updated_by.map(str::to_owned))
            .set("updated_at", now);
        if let Some(version) = existing {
            store::table(TABLE)
                .filter(scope)
                .update(values.set("version", version + 1))
                .await?;
        } else {
            store::table(TABLE)
                .insert(
                    values
                        .set("tenant_id", owner.key().to_owned())
                        .set("rule_id", id)
                        .set("version", 1_i64)
                        .set("created_at", now),
                )
                .await?;
        }
        Ok(())
    }

    /// Delete a rule of `owner`; `false` when there was none.
    ///
    /// # Errors
    ///
    /// A database error.
    pub async fn delete(owner: &Owner, id: &str) -> Result<bool> {
        let deleted = store::table(TABLE)
            .filter(col("tenant_id").eq(owner.key().to_owned()) & col("rule_id").eq(id.to_owned()))
            .delete()
            .await?;
        Ok(deleted > 0)
    }
}

#[async_trait]
impl RulesSource for DatabaseRules {
    async fn rules(&self, owner: &Owner) -> Result<Vec<RuleLayer>> {
        let rows = store::table(TABLE)
            .filter(col("tenant_id").eq(owner.key().to_owned()))
            .order_by(col("position").asc())
            .order_by(col("id").asc())
            .get::<RuleRow>()
            .await?;
        if rows.is_empty() {
            return Ok(Vec::new());
        }
        let mut set = RuleSet::new();
        for row in rows {
            let mut entry: RuleEntry = serde_json::from_str(&row.body).map_err(|error| {
                Error::Config(format!("stored routing rule `{}`: {error}", row.rule_id))
            })?;
            match &mut entry {
                RuleEntry::Rule(rule) => {
                    rule.id.clone_from(&row.rule_id);
                    rule.priority = row.priority;
                    rule.enabled = row.enabled;
                    rule.locked = row.locked && owner.is_central();
                    rule.check_shape()?;
                }
                RuleEntry::Patch(patch) => {
                    patch.id.clone_from(&row.rule_id);
                    patch.enabled = row.enabled;
                }
            }
            set.rules.push(entry);
        }
        Ok(vec![layer(owner, "database", set)])
    }

    fn name(&self) -> &'static str {
        "database"
    }

    fn uses_storage(&self) -> bool {
        true
    }
}

/// The application's rule sources, in order (later sources replace earlier ones' rules by id).
#[derive(Clone, Default)]
pub struct RulesSources {
    sources: Vec<Arc<dyn RulesSource>>,
}

impl std::fmt::Debug for RulesSources {
    fn fmt(&self, formatter: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        formatter
            .debug_list()
            .entries(self.sources.iter().map(|source| source.name()))
            .finish()
    }
}

impl RulesSources {
    /// No sources: no rules (0.2 behaviour).
    #[must_use]
    pub fn new() -> Self {
        Self::default()
    }

    /// Add a source after the existing ones.
    #[must_use]
    pub fn with(mut self, source: impl RulesSource + 'static) -> Self {
        self.sources.push(Arc::new(source));
        self
    }

    /// The sources.
    pub fn iter(&self) -> impl Iterator<Item = &Arc<dyn RulesSource>> {
        self.sources.iter()
    }

    /// Whether there are none.
    #[must_use]
    pub fn is_empty(&self) -> bool {
        self.sources.is_empty()
    }
}
