//! Layering: central and tenant rules merged into one ordered list, and its canonical hash.
//!
//! | Step | Rules | Effect |
//! |---|---|---|
//! | 1 | Central rules, every source | later sources replace earlier ones by id |
//! | 2 | The tenant's rules | replace **unlocked** central rules of the same id, or switch them off with `{"id": "x", "enabled": false}`; a tenant rule naming a **locked** central rule is ignored (`locked_override_ignored`) |
//! | 3 | Order | `(layer, -priority, source order, position)`, layer 0 = central locked, 1 = tenant, 2 = central unlocked |
//!
//! A central layer marked `locked` as a whole (a spatie settings row's own lock) locks every rule
//! in it and keeps tenants from adding rules at all.

use std::collections::BTreeMap;

use serde::{Deserialize, Serialize};
use serde_json::Value;
use sha2::{Digest, Sha256};

use super::rules::{DefaultRoute, DefaultUse, Rule, RuleEntry, RuleSet};

/// Whose rules a layer holds.
#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash, Serialize, Deserialize)]
#[serde(rename_all = "snake_case")]
pub enum LayerOwner {
    /// The platform's.
    Central,
    /// The tenant's (only inside a tenant scope).
    Tenant,
}

/// The rules one source holds for one owner.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct RuleLayer {
    /// Central or tenant.
    pub owner: LayerOwner,
    /// The source's name (`code`, `config`, `settings`, `database`).
    pub source: String,
    /// The rules.
    pub rules: RuleSet,
    /// Every rule in it is locked, and tenants can't add rules (central layers only).
    #[serde(default)]
    pub locked: bool,
}

impl RuleLayer {
    /// A central layer.
    #[must_use]
    pub fn central(source: impl Into<String>, rules: RuleSet) -> Self {
        Self {
            owner: LayerOwner::Central,
            source: source.into(),
            rules,
            locked: false,
        }
    }

    /// A tenant layer.
    #[must_use]
    pub fn tenant(source: impl Into<String>, rules: RuleSet) -> Self {
        Self {
            owner: LayerOwner::Tenant,
            source: source.into(),
            rules,
            locked: false,
        }
    }

    /// Lock the whole layer.
    #[must_use]
    pub fn locked(mut self) -> Self {
        self.locked = true;
        self
    }
}

/// A rule in the merged order.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct MergedRule {
    /// The rule.
    pub rule: Rule,
    /// 0 = central locked, 1 = tenant, 2 = central unlocked.
    pub layer_rank: u8,
    /// The source's index in the layer list.
    pub source_order: usize,
    /// The rule's index in its source.
    pub position: usize,
    /// The source's name.
    pub source: String,
}

/// The merged, ordered rules and the default route.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct MergedRules {
    /// In evaluation order.
    pub rules: Vec<MergedRule>,
    /// The default route.
    pub default: DefaultRoute,
}

/// A note from merging or validation.
#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct Diagnostic {
    /// The code (`locked_override_ignored`, `duplicate_id`, …).
    pub code: String,
    /// The rule it concerns.
    #[serde(default, skip_serializing_if = "Option::is_none")]
    pub rule: Option<String>,
    /// A message for people.
    pub message: String,
}

impl Diagnostic {
    pub(crate) fn new(code: &str, rule: Option<&str>, message: impl Into<String>) -> Self {
        Self {
            code: code.to_owned(),
            rule: rule.map(str::to_owned),
            message: message.into(),
        }
    }
}

impl MergedRules {
    /// No rules at all and the 0.2 default route.
    #[must_use]
    pub fn is_legacy(&self) -> bool {
        self.rules.is_empty()
            && self.default.r#use == DefaultUse::SettingsRoute
            && self.default.picker.is_none()
    }

    /// The merged rules as one rule set (for export and display).
    #[must_use]
    pub fn to_rule_set(&self) -> RuleSet {
        let mut set = RuleSet::new();
        set.rules = self
            .rules
            .iter()
            .map(|merged| RuleEntry::Rule(merged.rule.clone()))
            .collect();
        set.default = Some(self.default.clone());
        set
    }

    /// The canonical JSON: the rule set document with keys sorted, no whitespace, every integer
    /// as a string, defaults written out.
    #[must_use]
    pub fn canonical_json(&self) -> String {
        let value = serde_json::to_value(self.to_rule_set()).unwrap_or(Value::Null);
        canonical(&value)
    }

    /// SHA-256 of [`canonical_json`](Self::canonical_json), hex.
    #[must_use]
    pub fn hash(&self) -> String {
        hex::encode(Sha256::digest(self.canonical_json().as_bytes()))
    }
}

/// Canonical JSON text of a value: object keys sorted by their UTF-8 bytes, no whitespace,
/// numbers written as strings.
#[must_use]
pub fn canonical(value: &Value) -> String {
    let mut out = String::new();
    write_canonical(value, &mut out);
    out
}

fn write_canonical(value: &Value, out: &mut String) {
    match value {
        Value::Null => out.push_str("null"),
        Value::Bool(flag) => out.push_str(if *flag { "true" } else { "false" }),
        Value::Number(number) => {
            out.push_str(&Value::String(number.to_string()).to_string());
        }
        Value::String(text) => out.push_str(&Value::String(text.clone()).to_string()),
        Value::Array(items) => {
            out.push('[');
            for (index, item) in items.iter().enumerate() {
                if index > 0 {
                    out.push(',');
                }
                write_canonical(item, out);
            }
            out.push(']');
        }
        Value::Object(object) => {
            let mut keys: Vec<&String> = object.keys().collect();
            keys.sort_by(|a, b| a.as_bytes().cmp(b.as_bytes()));
            out.push('{');
            for (index, key) in keys.into_iter().enumerate() {
                if index > 0 {
                    out.push(',');
                }
                out.push_str(&Value::String(key.clone()).to_string());
                out.push(':');
                write_canonical(&object[key], out);
            }
            out.push('}');
        }
    }
}

struct Slot {
    rule: Rule,
    locked: bool,
    source_order: usize,
    position: usize,
    source: String,
    tenant: bool,
}

/// Merge layers (in source order) into one ordered list, with diagnostics.
#[must_use]
pub fn merge(layers: &[RuleLayer]) -> (MergedRules, Vec<Diagnostic>) {
    let mut diagnostics = Vec::new();
    let mut slots: BTreeMap<String, Slot> = BTreeMap::new();
    let mut order: Vec<String> = Vec::new();
    let mut central_default: Option<DefaultRoute> = None;
    let mut tenant_default: Option<DefaultRoute> = None;
    let mut central_locked = false;
    for (source_order, layer) in layers.iter().enumerate() {
        if layer.owner != LayerOwner::Central {
            continue;
        }
        central_locked |= layer.locked;
        if layer.rules.default.is_some() {
            central_default.clone_from(&layer.rules.default);
        }
        for (position, entry) in layer.rules.rules.iter().enumerate() {
            match entry {
                RuleEntry::Rule(rule) => {
                    if !slots.contains_key(&rule.id) {
                        order.push(rule.id.clone());
                    }
                    slots.insert(
                        rule.id.clone(),
                        Slot {
                            rule: rule.clone(),
                            locked: rule.locked || layer.locked,
                            source_order,
                            position,
                            source: layer.source.clone(),
                            tenant: false,
                        },
                    );
                }
                RuleEntry::Patch(patch) => {
                    if let Some(slot) = slots.get_mut(&patch.id) {
                        slot.rule.enabled = patch.enabled;
                    }
                }
            }
        }
    }
    for (source_order, layer) in layers.iter().enumerate() {
        if layer.owner != LayerOwner::Tenant {
            continue;
        }
        if layer.rules.default.is_some() && !central_locked {
            tenant_default.clone_from(&layer.rules.default);
        }
        for (position, entry) in layer.rules.rules.iter().enumerate() {
            let id = entry.id();
            if let Some(slot) = slots.get(id)
                && slot.locked
                && !slot.tenant
            {
                diagnostics.push(Diagnostic::new(
                    "locked_override_ignored",
                    Some(id),
                    format!("rule `{id}` is locked centrally; the tenant's version is ignored"),
                ));
                continue;
            }
            if central_locked {
                diagnostics.push(Diagnostic::new(
                    "locked_override_ignored",
                    Some(id),
                    "the central rules are locked; tenants can't add rules",
                ));
                continue;
            }
            match entry {
                RuleEntry::Patch(patch) => {
                    if let Some(slot) = slots.get_mut(id) {
                        slot.rule.enabled = patch.enabled;
                    }
                }
                RuleEntry::Rule(rule) => {
                    if !slots.contains_key(id) {
                        order.push(id.to_owned());
                    }
                    let mut rule = rule.clone();
                    // `locked` means something on central rules only.
                    rule.locked = false;
                    slots.insert(
                        id.to_owned(),
                        Slot {
                            rule,
                            locked: false,
                            source_order,
                            position,
                            source: layer.source.clone(),
                            tenant: true,
                        },
                    );
                }
            }
        }
    }
    let mut rules: Vec<MergedRule> = order
        .into_iter()
        .filter_map(|id| slots.remove(&id))
        .map(|slot| {
            let layer_rank = match (slot.tenant, slot.locked) {
                (false, true) => 0,
                (true, _) => 1,
                (false, false) => 2,
            };
            let mut rule = slot.rule;
            if !slot.tenant {
                rule.locked = slot.locked;
            }
            MergedRule {
                rule,
                layer_rank,
                source_order: slot.source_order,
                position: slot.position,
                source: slot.source,
            }
        })
        .collect();
    rules.sort_by(|a, b| {
        (
            a.layer_rank,
            -i128::from(a.rule.priority),
            a.source_order,
            a.position,
        )
            .cmp(&(
                b.layer_rank,
                -i128::from(b.rule.priority),
                b.source_order,
                b.position,
            ))
    });
    let default = tenant_default.or(central_default).unwrap_or_default();
    (MergedRules { rules, default }, diagnostics)
}

/// Merge a single rule set as the only (central) layer.
#[must_use]
pub fn single(rules: &RuleSet) -> MergedRules {
    merge(&[RuleLayer::central("code", rules.clone())]).0
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::routing::rules::{RuleKind, attr};

    #[test]
    fn locked_central_rules_come_first_and_resist_tenants() {
        let central = RuleSet::builder()
            .route("a", |r| r.gateway("paymob", |e| e))
            .route("b", |r| r.locked().gateway("paymob", |e| e))
            .build()
            .unwrap();
        let tenant = RuleSet::builder()
            .route("b", |r| r.gateway("fawry", |e| e))
            .route("c", |r| r.priority(5).gateway("fawry", |e| e))
            .constrain("d", |r| r.when(attr("purpose").eq("x")).deny(["fawry"]))
            .build()
            .unwrap();
        let (merged, diagnostics) = merge(&[
            RuleLayer::central("code", central),
            RuleLayer::tenant("database", tenant),
        ]);
        let ids: Vec<&str> = merged.rules.iter().map(|r| r.rule.id.as_str()).collect();
        assert_eq!(ids, ["b", "c", "d", "a"]);
        assert_eq!(merged.rules[0].rule.then.gateways[0].gateway, "paymob");
        assert_eq!(diagnostics[0].code, "locked_override_ignored");
        assert_eq!(merged.rules[2].rule.kind, RuleKind::Constrain);
    }
}
