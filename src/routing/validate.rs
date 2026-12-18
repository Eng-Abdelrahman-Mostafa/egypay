//! Rule validation: the error and warning codes shared with the PHP and Go ports.
//!
//! | Code | Level |
//! |---|---|
//! | `schema`, `duplicate_id`, `unknown_attribute`, `unknown_operator`, `bad_operand`, `post_hoc_attribute`, `invalid_country`, `invalid_currency`, `invalid_timezone`, `range_empty`, `unknown_gateway`, `currency_unsupported`, `method_unsupported`, `fx_unavailable`, `fixed_fee_without_currency`, `empty_route` | error |
//! | `gateway_not_configured`, `unreachable_rule`, `conflicting_currency`, `locked_override_ignored`, `not_operator_on_missing`, `no_catch_all` | warning |

use std::collections::BTreeSet;

use serde::{Deserialize, Serialize};
use serde_json::Value;

use super::context::{POST_HOC_ATTRIBUTES, is_attribute, is_country_attribute, normalize_country};
use super::evaluate::{GatewayFacts, is_time_zone};
use super::merge::{Diagnostic, MergedRules, single};
use super::rules::{Condition, CurrencyChoice, DefaultUse, Leaf, Op, Rule, RuleKind, RuleSet};

/// Validation results.
#[derive(Debug, Clone, Default, PartialEq, Eq, Serialize, Deserialize)]
#[non_exhaustive]
pub struct Report {
    /// Problems that make the rules unusable.
    pub errors: Vec<Diagnostic>,
    /// Things that are probably not what was meant.
    pub warnings: Vec<Diagnostic>,
}

impl Report {
    /// No errors.
    #[must_use]
    pub fn is_ok(&self) -> bool {
        self.errors.is_empty()
    }

    /// The error codes, sorted and unique.
    #[must_use]
    pub fn error_codes(&self) -> Vec<String> {
        codes(&self.errors)
    }

    /// The warning codes, sorted and unique.
    #[must_use]
    pub fn warning_codes(&self) -> Vec<String> {
        codes(&self.warnings)
    }

    fn error(&mut self, code: &str, rule: Option<&str>, message: impl Into<String>) {
        self.errors.push(Diagnostic::new(code, rule, message));
    }

    fn warning(&mut self, code: &str, rule: Option<&str>, message: impl Into<String>) {
        self.warnings.push(Diagnostic::new(code, rule, message));
    }
}

fn codes(list: &[Diagnostic]) -> Vec<String> {
    list.iter()
        .map(|d| d.code.clone())
        .collect::<BTreeSet<_>>()
        .into_iter()
        .collect()
}

const OPERATORS: &[&str] = &[
    "eq",
    "ne",
    "in",
    "not_in",
    "intersects",
    "disjoint",
    "contains_all",
    "between",
    "exists",
    "missing",
    "any",
    "time",
];

/// Validate a rule-set document as JSON (what an admin form or a config file holds): the shape
/// first, then everything [`validate`] checks.
#[must_use]
pub fn validate_json(value: &Value, facts: &GatewayFacts, fx_available: bool) -> Report {
    let mut report = Report::default();
    // Codes a typed parse would fold into `schema`.
    if let Some(rules) = value.get("rules").and_then(Value::as_array) {
        let mut ids = BTreeSet::new();
        for rule in rules {
            let id = rule.get("id").and_then(Value::as_str).unwrap_or_default();
            if !id.is_empty() && !ids.insert(id.to_owned()) {
                report.error(
                    "duplicate_id",
                    Some(id),
                    format!("rule id `{id}` appears twice"),
                );
            }
            if let Some(when) = rule.get("when") {
                scan_operators(when, id, &mut report);
            }
        }
    }
    if !report.errors.is_empty() {
        return report;
    }
    match serde_json::from_value::<RuleSet>(value.clone()) {
        Ok(set) if set.version != "1" => report.error(
            "schema",
            None,
            format!(
                "version `{}` is not supported (expected \"1\")",
                set.version
            ),
        ),
        Ok(set) => {
            let merged = single(&set);
            let mut rest = validate(&merged, facts, fx_available);
            report.errors.append(&mut rest.errors);
            report.warnings.append(&mut rest.warnings);
        }
        Err(error) => report.error("schema", None, format!("invalid routing rules: {error}")),
    }
    report
}

fn scan_operators(condition: &Value, rule: &str, report: &mut Report) {
    let Some(object) = condition.as_object() else {
        return;
    };
    for key in ["all", "any"] {
        if let Some(children) = object.get(key).and_then(Value::as_array) {
            for child in children {
                scan_operators(child, rule, report);
            }
        }
    }
    if let Some(child) = object.get("not") {
        scan_operators(child, rule, report);
    }
    if let Some(op) = object.get("op").and_then(Value::as_str)
        && !OPERATORS.contains(&op)
    {
        report.error(
            "unknown_operator",
            Some(rule),
            format!("unknown operator `{op}`"),
        );
    }
}

/// Validate merged rules against the owner's gateways. `fx_available`: a rate source is
/// registered (conversions are possible).
#[must_use]
pub fn validate(rules: &MergedRules, facts: &GatewayFacts, fx_available: bool) -> Report {
    let mut report = Report::default();
    let mut route_catch_all: Option<String> = None;
    let mut forced_currencies: Vec<(String, String)> = Vec::new();
    let mut has_catch_all = false;
    for merged in &rules.rules {
        let rule = &merged.rule;
        if let Err(error) = rule.check_shape() {
            let code = if rule.kind == RuleKind::Route && rule.then.gateways.is_empty() {
                "empty_route"
            } else {
                "bad_operand"
            };
            report.error(code, Some(&rule.id), error.to_string());
        }
        if let Some(when) = &rule.when {
            check_condition(when, rule, &mut report);
        }
        check_action(rule, facts, fx_available, &mut report);
        if !rule.enabled {
            continue;
        }
        match rule.kind {
            RuleKind::Route => {
                if let Some(earlier) = &route_catch_all {
                    report.warning(
                        "unreachable_rule",
                        Some(&rule.id),
                        format!(
                            "route rule `{}` never runs: `{earlier}` matches everything before it",
                            rule.id
                        ),
                    );
                }
                if is_catch_all(rule.when.as_ref()) {
                    has_catch_all = true;
                    route_catch_all.get_or_insert_with(|| rule.id.clone());
                }
            }
            RuleKind::Constrain => {
                if let Some(currency) = &rule.then.currency {
                    forced_currencies.push((currency.as_str().to_owned(), rule.id.clone()));
                }
            }
        }
    }
    let distinct: BTreeSet<&String> = forced_currencies.iter().map(|(c, _)| c).collect();
    if distinct.len() > 1 {
        for (_, id) in &forced_currencies {
            report.warning(
                "conflicting_currency",
                Some(id),
                "constraints force different currencies; the first matching one wins",
            );
        }
    }
    if rules.default.r#use == DefaultUse::None && !has_catch_all {
        report.warning(
            "no_catch_all",
            None,
            "the default is `none` and no route rule matches everything: some checkouts get no gateway",
        );
    }
    for entry in &rules.default.gateways {
        check_entry("default", entry, None, facts, fx_available, &mut report);
    }
    report
}

fn is_catch_all(when: Option<&Condition>) -> bool {
    match when {
        None => true,
        Some(Condition::Leaf(leaf)) => leaf.op == Op::Any,
        Some(Condition::All { all }) => all.iter().all(|c| is_catch_all(Some(c))),
        _ => false,
    }
}

/// Attributes that always have a value.
fn always_present(attribute: &str) -> bool {
    matches!(attribute, "currency" | "amount" | "now" | "ip.anonymous")
}

fn check_condition(condition: &Condition, rule: &Rule, report: &mut Report) {
    match condition {
        Condition::All { all: children } | Condition::Any { any: children } => {
            for child in children {
                check_condition(child, rule, report);
            }
        }
        Condition::Not { not } => {
            if let Condition::Leaf(leaf) = not.as_ref()
                && !always_present(&leaf.attr)
                && !matches!(leaf.op, Op::Exists | Op::Missing | Op::Any)
            {
                report.warning(
                    "not_operator_on_missing",
                    Some(&rule.id),
                    format!(
                        "`not` around `{}` is also true when `{}` is missing; `not_in`/`ne` are false then",
                        leaf.op.as_str(),
                        leaf.attr
                    ),
                );
            }
            check_condition(not, rule, report);
        }
        Condition::Leaf(leaf) => check_leaf(leaf, rule, report),
    }
}

fn check_leaf(leaf: &Leaf, rule: &Rule, report: &mut Report) {
    let id = Some(rule.id.as_str());
    if POST_HOC_ATTRIBUTES.contains(&leaf.attr.as_str()) {
        report.error(
            "post_hoc_attribute",
            id,
            format!(
                "`{}` is known only after the payment; it can't route",
                leaf.attr
            ),
        );
        return;
    }
    if !is_attribute(&leaf.attr) {
        report.error(
            "unknown_attribute",
            id,
            format!("unknown attribute `{}`", leaf.attr),
        );
        return;
    }
    let set_attribute = matches!(leaf.attr.as_str(), "customer.groups" | "methods");
    let bad = |report: &mut Report, what: String| report.error("bad_operand", id, what);
    match leaf.op {
        Op::Eq | Op::Ne if set_attribute => bad(
            report,
            format!("`{}` is a set: use intersects / contains_all", leaf.attr),
        ),
        Op::Intersects | Op::Disjoint | Op::ContainsAll if !set_attribute => bad(
            report,
            format!("`{}` on `{}` (not a set)", leaf.op.as_str(), leaf.attr),
        ),
        Op::Between if leaf.attr != "amount" => {
            bad(report, "`between` applies only to `amount`".into());
        }
        Op::Time => {
            if let Some(tz) = &leaf.tz
                && !is_time_zone(tz)
            {
                report.error("invalid_timezone", id, format!("unknown time zone `{tz}`"));
            }
            let days_ok = leaf.days.iter().flatten().all(|day| {
                ["mon", "tue", "wed", "thu", "fri", "sat", "sun"].contains(&day.as_str())
            });
            let hhmm = |text: &Option<String>| {
                text.as_deref().is_none_or(|t| {
                    t.len() == 5
                        && t.as_bytes()[2] == b':'
                        && t[..2].parse::<u8>().is_ok_and(|h| h <= 24)
                        && t[3..].parse::<u8>().is_ok_and(|m| m < 60)
                        && (t[..2] != *"24" || t[3..] == *"00")
                })
            };
            if !days_ok || !hhmm(&leaf.from) || !hhmm(&leaf.to) {
                bad(report, "`time` needs days mon…sun and HH:MM bounds".into());
            }
        }
        _ => {}
    }
    let operands: Vec<&str> = leaf
        .values
        .iter()
        .flatten()
        .map(String::as_str)
        .chain(leaf.value.as_ref().and_then(Value::as_str))
        .collect();
    if is_country_attribute(&leaf.attr) {
        for value in &operands {
            if normalize_country(value).is_none() {
                report.error(
                    "invalid_country",
                    id,
                    format!("`{value}` is not an ISO 3166-1 alpha-2 code"),
                );
            }
        }
    }
    if leaf.attr == "currency" {
        for value in &operands {
            if !is_currency(value) {
                report.error(
                    "invalid_currency",
                    id,
                    format!("`{value}` is not an ISO 4217 code"),
                );
            }
        }
    }
    if leaf.op == Op::Between {
        let mut currencies = BTreeSet::new();
        let mut bounds = Vec::new();
        for bound in [&leaf.min, &leaf.max].into_iter().flatten() {
            if !is_currency(&bound.currency) {
                report.error(
                    "invalid_currency",
                    id,
                    format!("`{}` is not an ISO 4217 code", bound.currency),
                );
            }
            currencies.insert(bound.currency.trim().to_ascii_uppercase());
            match bound.minor_units() {
                Some(minor) => bounds.push(minor),
                None => bad(report, format!("`{}` is not minor units", bound.minor)),
            }
        }
        let empty = currencies.len() > 1
            || (leaf.min.is_some()
                && leaf.max.is_some()
                && bounds.len() == 2
                && bounds[0] >= bounds[1]);
        if empty {
            report.error(
                "range_empty",
                id,
                "`between` with min ≥ max, or bounds in different currencies",
            );
        }
    }
}

fn is_currency(code: &str) -> bool {
    let code = code.trim();
    code.len() == 3 && code.bytes().all(|b| b.is_ascii_alphabetic())
}

fn check_action(rule: &Rule, facts: &GatewayFacts, fx_available: bool, report: &mut Report) {
    let then = &rule.then;
    for name in then.deny.iter().chain(&then.allow_only) {
        if !facts.gateways.contains_key(name) {
            report.error(
                "unknown_gateway",
                Some(&rule.id),
                format!("unknown gateway `{name}`"),
            );
        }
    }
    if let Some(currency) = &then.currency {
        check_choice(&rule.id, currency, None, fx_available, report);
    }
    for entry in &then.gateways {
        check_entry(
            &rule.id,
            entry,
            then.currency.as_ref(),
            facts,
            fx_available,
            report,
        );
    }
    if then.markup_bps.is_some() && then.markup().is_none() {
        report.error(
            "bad_operand",
            Some(&rule.id),
            "`markup_bps` must be a non-negative integer string",
        );
    }
    for surcharge in then.surcharge.iter().flatten() {
        if let Some(fixed) = &surcharge.fixed
            && !is_currency(&fixed.currency)
        {
            report.error(
                "fixed_fee_without_currency",
                Some(&rule.id),
                "a fixed surcharge must name its currency",
            );
        }
    }
}

fn check_choice(
    rule: &str,
    choice: &CurrencyChoice,
    fact: Option<&super::evaluate::GatewayFact>,
    fx_available: bool,
    report: &mut Report,
) {
    match choice {
        CurrencyChoice::Base => {}
        CurrencyChoice::Local => {
            if !fx_available {
                report.error(
                    "fx_unavailable",
                    Some(rule),
                    "`currency: local` converts, but no exchange-rate source is registered",
                );
            }
        }
        CurrencyChoice::Code(code) => {
            if !is_currency(code) {
                report.error(
                    "invalid_currency",
                    Some(rule),
                    format!("`{code}` is not an ISO 4217 code"),
                );
                return;
            }
            if !fx_available {
                report.error(
                    "fx_unavailable",
                    Some(rule),
                    format!(
                        "presenting in {code} converts, but no exchange-rate source is registered"
                    ),
                );
            }
            if let Some(fact) = fact
                && !fact.takes(code)
            {
                report.error(
                    "currency_unsupported",
                    Some(rule),
                    format!("the gateway doesn't take {code}"),
                );
            }
        }
    }
}

fn check_entry(
    rule: &str,
    entry: &super::rules::RouteEntry,
    route_currency: Option<&CurrencyChoice>,
    facts: &GatewayFacts,
    fx_available: bool,
    report: &mut Report,
) {
    let Some(fact) = facts.gateways.get(&entry.gateway) else {
        report.error(
            "unknown_gateway",
            Some(rule),
            format!("unknown gateway `{}`", entry.gateway),
        );
        return;
    };
    if !fact.configured {
        report.warning(
            "gateway_not_configured",
            Some(rule),
            format!("`{}` has no credentials for this owner", entry.gateway),
        );
    }
    let choice = entry.currency.as_ref().or(route_currency);
    if let Some(choice) = choice {
        if let Some(own) = &entry.currency {
            check_choice(rule, own, Some(fact), fx_available, report);
        } else if let CurrencyChoice::Code(code) = choice
            && !fact.takes(code)
        {
            report.error(
                "currency_unsupported",
                Some(rule),
                format!("`{}` doesn't take {code}", entry.gateway),
            );
        }
    }
    if let Some(fallback) = &entry.currency_fallback {
        check_choice(
            rule,
            &CurrencyChoice::Code(fallback.to_ascii_uppercase()),
            Some(fact),
            fx_available,
            report,
        );
    }
    let fixed = match choice {
        Some(CurrencyChoice::Code(code)) => Some(code.clone()),
        _ => None,
    };
    for method in entry.methods.iter().flatten() {
        let method = method.to_ascii_lowercase();
        if !fact.methods.is_empty() && !fact.methods.iter().any(|m| m.eq_ignore_ascii_case(&method))
        {
            report.error(
                "method_unsupported",
                Some(rule),
                format!("`{}` doesn't offer `{method}`", entry.gateway),
            );
        } else if let (Some(code), Some(list)) = (&fixed, fact.method_currencies.get(&method))
            && !list.iter().any(|c| c.eq_ignore_ascii_case(code))
        {
            report.error(
                "method_unsupported",
                Some(rule),
                format!(
                    "`{method}` on `{}` isn't available in {code}",
                    entry.gateway
                ),
            );
        }
    }
}
