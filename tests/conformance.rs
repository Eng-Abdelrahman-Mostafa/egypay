//! Runs the language-neutral conformance vectors in `spec/vectors/egypay` (the PHP and Go ports
//! run the same files).

use std::path::PathBuf;

use egypay::fx::{self, Rate, Rounding};
use egypay::money::{Currency, Money};
use egypay::routing::{
    Decision, EvaluateOptions, GatewayFacts, RoutingContext, RuleLayer, merge, plan, refilter,
    validate, validate_json,
};
use laravel::time::Timestamp;
use serde_json::{Value, json};

fn suite(path: &str) -> Vec<Value> {
    let file = PathBuf::from(env!("CARGO_MANIFEST_DIR"))
        .join("spec/vectors/egypay")
        .join(path);
    let text = std::fs::read_to_string(&file).unwrap_or_else(|e| panic!("{}: {e}", file.display()));
    let suite: Value = serde_json::from_str(&text).expect("vector file is JSON");
    suite["cases"].as_array().expect("cases").clone()
}

fn layers(input: &Value) -> Vec<RuleLayer> {
    if let Some(layers) = input.get("layers") {
        serde_json::from_value(layers.clone()).expect("layers")
    } else {
        vec![
            serde_json::from_value(
                json!({"owner": "central", "source": "config", "rules": input["rules"]}),
            )
            .expect("rules"),
        ]
    }
}

fn money(value: &Value) -> Money {
    Money::new(
        value["minor"].as_str().unwrap().parse().unwrap(),
        Currency::new(value["currency"].as_str().unwrap()).unwrap(),
    )
}

fn summary(decision: &Decision, expected: &Value) -> Value {
    let wants_methods: Vec<&str> = expected["candidates"]
        .as_array()
        .unwrap()
        .iter()
        .filter(|c| c.get("methods").is_some())
        .map(|c| c["gateway"].as_str().unwrap())
        .collect();
    let candidates: Vec<Value> = decision
        .candidates
        .iter()
        .map(|c| {
            let mut out = json!({
                "gateway": c.gateway,
                "role": c.role,
                "currency": c.currency,
                "amount": c.amount.as_ref().map(|a| a.minor.to_string()),
            });
            if wants_methods.contains(&c.gateway.as_str()) {
                out["methods"] = json!(c.methods);
            }
            out
        })
        .collect();
    let dropped: Vec<Value> = decision
        .dropped
        .iter()
        .map(|c| json!({"gateway": c.gateway, "reason": c.reason}))
        .collect();
    json!({
        "route_rule": decision.route_rule,
        "error": decision.error,
        "candidates": candidates,
        "dropped": dropped,
        "constraints": decision.constraints,
        "fallback_used": decision.fallback_used,
        "legacy": decision.legacy,
    })
}

fn check_decision(
    id: &str,
    decision: &Decision,
    expected: &Value,
    diagnostics: &[String],
) -> Vec<String> {
    let actual = summary(decision, expected);
    let mut failures = Vec::new();
    for key in ["route_rule", "error", "candidates"] {
        if actual[key] != expected[key] {
            failures.push(format!(
                "{id}: {key}: expected {} got {}",
                expected[key], actual[key]
            ));
        }
    }
    let mut want_dropped: Vec<String> = expected["dropped"]
        .as_array()
        .unwrap()
        .iter()
        .map(Value::to_string)
        .collect();
    let mut got_dropped: Vec<String> = actual["dropped"]
        .as_array()
        .unwrap()
        .iter()
        .map(Value::to_string)
        .collect();
    want_dropped.sort();
    got_dropped.sort();
    if want_dropped != got_dropped {
        failures.push(format!(
            "{id}: dropped: expected {want_dropped:?} got {got_dropped:?}"
        ));
    }
    for key in ["constraints", "fallback_used", "legacy"] {
        if let Some(want) = expected.get(key)
            && actual[key] != *want
        {
            failures.push(format!("{id}: {key}: expected {want} got {}", actual[key]));
        }
    }
    if let Some(want) = expected.get("diagnostics") {
        let want: Vec<String> = serde_json::from_value(want.clone()).unwrap();
        if want != diagnostics {
            failures.push(format!(
                "{id}: diagnostics: expected {want:?} got {diagnostics:?}"
            ));
        }
    }
    failures
}

fn report(failures: &[String]) {
    assert!(
        failures.is_empty(),
        "{} failing vector(s):\n{}",
        failures.len(),
        failures.join("\n")
    );
}

fn evaluate_case(input: &Value, facts_key: &str) -> (Decision, Vec<String>) {
    let (merged, diagnostics) = merge(&layers(input));
    let context = RoutingContext::from_spec(&input["context"]).expect("context");
    let now: Timestamp = input["now"].as_str().unwrap().parse().expect("now");
    let facts: GatewayFacts = serde_json::from_value(input[facts_key].clone()).expect("facts");
    let plan = plan(&merged, &context, now, EvaluateOptions::default());
    let decision = refilter(&plan, &context, &facts);
    (decision, diagnostics.into_iter().map(|d| d.code).collect())
}

#[test]
fn routing_evaluate() {
    let mut failures = Vec::new();
    let cases = suite("routing/evaluate.json");
    assert!(cases.len() >= 30);
    for case in &cases {
        let id = case["id"].as_str().unwrap();
        let (decision, diagnostics) = evaluate_case(&case["input"], "facts");
        failures.extend(check_decision(
            id,
            &decision,
            &case["expected"],
            &diagnostics,
        ));
    }
    report(&failures);
}

#[test]
fn routing_refilter() {
    let mut failures = Vec::new();
    for case in suite("routing/refilter.json") {
        let id = case["id"].as_str().unwrap();
        let input = &case["input"];
        let (merged, _) = merge(&layers(input));
        let context = RoutingContext::from_spec(&input["context"]).unwrap();
        let now: Timestamp = input["now"].as_str().unwrap().parse().unwrap();
        let snapshot = plan(&merged, &context, now, EvaluateOptions::default());
        // The snapshot is stored as JSON and read back.
        let stored = serde_json::to_string(&snapshot).unwrap();
        let snapshot = serde_json::from_str(&stored).unwrap();
        for (facts, expected) in [("facts_at_snapshot", "at_snapshot"), ("facts", "after")] {
            let facts: GatewayFacts = serde_json::from_value(input[facts].clone()).unwrap();
            let decision = refilter(&snapshot, &context, &facts);
            failures.extend(check_decision(
                id,
                &decision,
                &case["expected"][expected],
                &[],
            ));
        }
    }
    report(&failures);
}

#[test]
fn routing_merge() {
    let mut failures = Vec::new();
    for case in suite("routing/merge.json") {
        let id = case["id"].as_str().unwrap();
        let expected = &case["expected"];
        let (merged, diagnostics) = merge(&layers(&case["input"]));
        if let Some(order) = expected.get("order") {
            let actual: Vec<&str> = merged.rules.iter().map(|r| r.rule.id.as_str()).collect();
            if json!(actual) != *order {
                failures.push(format!("{id}: order: expected {order} got {actual:?}"));
            }
        }
        if let Some(Value::Object(gateways)) = expected.get("gateways") {
            for (rule, want) in gateways {
                let got: Vec<&str> = merged
                    .rules
                    .iter()
                    .find(|r| &r.rule.id == rule)
                    .map(|r| {
                        r.rule
                            .then
                            .gateways
                            .iter()
                            .map(|g| g.gateway.as_str())
                            .collect()
                    })
                    .unwrap_or_default();
                if json!(got) != *want {
                    failures.push(format!(
                        "{id}: gateways of {rule}: expected {want} got {got:?}"
                    ));
                }
            }
        }
        if let Some(want) = expected.get("diagnostics") {
            let got: Vec<&str> = diagnostics.iter().map(|d| d.code.as_str()).collect();
            if json!(got) != *want {
                failures.push(format!("{id}: diagnostics: expected {want} got {got:?}"));
            }
        }
        if let Some(want) = expected.get("canonical") {
            let canonical = merged.canonical_json();
            let hash = merged.hash();
            if want.is_null() {
                failures.push(format!(
                    "{id}: not pinned; canonical {canonical} hash {hash}"
                ));
            } else if want.as_str() != Some(canonical.as_str()) {
                failures.push(format!("{id}: canonical: expected {want} got {canonical}"));
            }
            if expected["rules_hash"].as_str().is_some_and(|h| h != hash) {
                failures.push(format!(
                    "{id}: rules_hash: expected {} got {hash}",
                    expected["rules_hash"]
                ));
            }
        }
    }
    report(&failures);
}

#[test]
fn routing_validate() {
    let mut failures = Vec::new();
    for case in suite("routing/validate.json") {
        let id = case["id"].as_str().unwrap();
        let input = &case["input"];
        let facts: GatewayFacts = serde_json::from_value(input["facts"].clone()).unwrap();
        let fx_available = input["fx_available"].as_bool().unwrap();
        let report = if let Some(document) = input.get("document") {
            validate_json(document, &facts, fx_available)
        } else {
            let (merged, diagnostics) = merge(&layers(input));
            let mut report = validate(&merged, &facts, fx_available);
            report.warnings.extend(diagnostics);
            report
        };
        let got = json!({"errors": report.error_codes(), "warnings": report.warning_codes()});
        if got != case["expected"] {
            failures.push(format!(
                "{id}: expected {} got {got}\n  {report:?}",
                case["expected"]
            ));
        }
    }
    report(&failures);
}

#[test]
fn routing_resolve_country() {
    let mut failures = Vec::new();
    for case in suite("routing/resolve_country.json") {
        let id = case["id"].as_str().unwrap();
        let input = &case["input"];
        let mut context = json!({
            "amount": {"minor": "100", "currency": "EGP"},
            "country_signals": input["signals"],
        });
        if let Some(precedence) = input.get("precedence") {
            context["country_precedence"] = precedence.clone();
        }
        let resolution = RoutingContext::from_spec(&context)
            .unwrap()
            .resolve_country();
        let got = json!({
            "value": resolution.value,
            "source": resolution.source,
            "ip_anonymous": resolution.ip_anonymous,
        });
        if got != case["expected"] {
            failures.push(format!("{id}: expected {} got {got}", case["expected"]));
        }
    }
    report(&failures);
}

fn fx_result(result: Result<Money, fx::FxError>) -> Value {
    match result {
        Ok(money) => json!({"minor": money.minor.to_string(), "currency": money.currency.code()}),
        Err(error) => json!({"error": error.code()}),
    }
}

#[test]
fn fx_convert() {
    let mut failures = Vec::new();
    for case in suite("fx/convert.json") {
        let id = case["id"].as_str().unwrap();
        let input = &case["input"];
        let rate: Rate = serde_json::from_value(input["rate"].clone()).unwrap();
        let rounding: Rounding = input["rounding"].as_str().unwrap().parse().unwrap();
        let got = fx_result(fx::convert(
            &money(&input["base"]),
            &rate,
            rounding,
            input["markup_bps"].as_str().unwrap().parse().unwrap(),
            input["step"].as_str().unwrap().parse().unwrap(),
        ));
        if got != case["expected"] {
            failures.push(format!("{id}: expected {} got {got}", case["expected"]));
        }
    }
    report(&failures);
}

#[test]
fn fx_refund_share() {
    let mut failures = Vec::new();
    for case in suite("fx/refund_share.json") {
        let id = case["id"].as_str().unwrap();
        let input = &case["input"];
        let got = fx_result(fx::refund_share(
            &money(&input["base_total"]),
            &money(&input["presentment_total"]),
            &money(&input["base_refund"]),
            &money(&input["base_refunded_before"]),
            &money(&input["presentment_refunded_before"]),
        ));
        if got != case["expected"] {
            failures.push(format!("{id}: expected {} got {got}", case["expected"]));
        }
    }
    report(&failures);
}
