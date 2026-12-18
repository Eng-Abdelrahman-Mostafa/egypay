//! Routing, FX and the Stripe/PayPal signature suites (written by hand from `docs/ROUTING.md`
//! and the providers' documentation in 0.3.0).

use egypay::fx::{self, Rate, Rounding};
use egypay::money::{Currency, Money};
use egypay::routing::{
    Decision, EvaluateOptions, GatewayFacts, RoutingContext, RuleLayer, merge, plan, refilter,
    validate, validate_json,
};
use laravel::time::Timestamp;
use serde_json::{Value, json};

use crate::support::Outcome;

/// The operations of this module.
pub const OPERATIONS: &[&str] = &[
    "routing.evaluate",
    "routing.refilter",
    "routing.merge",
    "routing.validate",
    "routing.resolve_country",
    "fx.convert",
    "fx.refund_share",
    "signature.stripe",
    "signature.paypal",
    "signature.paypal_crc32",
];

/// Run one case.
pub async fn run(operation: &str, case: &Value) -> Outcome {
    let failures = match operation {
        "routing.evaluate" => routing_evaluate(case),
        "routing.refilter" => routing_refilter(case),
        "routing.merge" => routing_merge(case),
        "routing.validate" => routing_validate(case),
        "routing.resolve_country" => routing_resolve_country(case),
        "fx.convert" => fx_convert(case),
        "fx.refund_share" => fx_refund_share(case),
        "signature.stripe" => stripe_signature(case),
        #[cfg(feature = "paypal")]
        "signature.paypal" => paypal::signature(case).await,
        #[cfg(feature = "paypal")]
        "signature.paypal_crc32" => paypal::crc32(case),
        other => vec![format!("{other} is not available in this build")],
    };
    if failures.is_empty() {
        Ok(())
    } else {
        Err(failures.join("\n"))
    }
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

fn evaluate_case(input: &Value, facts_key: &str) -> (Decision, Vec<String>) {
    let (merged, diagnostics) = merge(&layers(input));
    let context = RoutingContext::from_spec(&input["context"]).expect("context");
    let now: Timestamp = input["now"].as_str().unwrap().parse().expect("now");
    let facts: GatewayFacts = serde_json::from_value(input[facts_key].clone()).expect("facts");
    let plan = plan(&merged, &context, now, EvaluateOptions::default());
    let decision = refilter(&plan, &context, &facts);
    (decision, diagnostics.into_iter().map(|d| d.code).collect())
}

fn routing_evaluate(case: &Value) -> Vec<String> {
    let id = case["id"].as_str().unwrap();
    let (decision, diagnostics) = evaluate_case(&case["input"], "facts");
    check_decision(id, &decision, &case["expected"], &diagnostics)
}

fn routing_refilter(case: &Value) -> Vec<String> {
    let mut failures = Vec::new();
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
    failures
}

fn routing_merge(case: &Value) -> Vec<String> {
    let mut failures = Vec::new();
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
    failures
}

fn routing_validate(case: &Value) -> Vec<String> {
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
    if got == case["expected"] {
        Vec::new()
    } else {
        vec![format!(
            "{id}: expected {} got {got}\n  {report:?}",
            case["expected"]
        )]
    }
}

fn routing_resolve_country(case: &Value) -> Vec<String> {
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
    if got == case["expected"] {
        Vec::new()
    } else {
        vec![format!("{id}: expected {} got {got}", case["expected"])]
    }
}

fn fx_result(result: Result<Money, fx::FxError>) -> Value {
    match result {
        Ok(money) => json!({"minor": money.minor.to_string(), "currency": money.currency.code()}),
        Err(error) => json!({"error": error.code()}),
    }
}

fn fx_convert(case: &Value) -> Vec<String> {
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
    if got == case["expected"] {
        Vec::new()
    } else {
        vec![format!("{id}: expected {} got {got}", case["expected"])]
    }
}

fn fx_refund_share(case: &Value) -> Vec<String> {
    let id = case["id"].as_str().unwrap();
    let input = &case["input"];
    let got = fx_result(fx::refund_share(
        &money(&input["base_total"]),
        &money(&input["presentment_total"]),
        &money(&input["base_refund"]),
        &money(&input["base_refunded_before"]),
        &money(&input["presentment_refunded_before"]),
    ));
    if got == case["expected"] {
        Vec::new()
    } else {
        vec![format!("{id}: expected {} got {got}", case["expected"])]
    }
}

fn signature_result(result: &egypay::Result<impl Sized>) -> String {
    match result {
        Ok(_) => "verified".into(),
        Err(egypay::Error::MissingSignature { .. }) => "missing_signature".into(),
        Err(egypay::Error::InvalidSignature { .. }) => "invalid_signature".into(),
        Err(egypay::Error::StaleCallback { .. }) => "stale".into(),
        Err(other) => format!("unexpected error: {other}"),
    }
}

fn base64(value: &Value) -> Vec<u8> {
    crate::support::bytes(value)
}

fn stripe_signature(case: &Value) -> Vec<String> {
    let id = case["id"].as_str().unwrap();
    let input = &case["input"];
    let secrets: Vec<&str> = input["secrets"]
        .as_array()
        .unwrap()
        .iter()
        .map(|s| s.as_str().unwrap())
        .collect();
    let result = egypay::drivers::stripe::verify_signature(
        "stripe",
        input["header"].as_str(),
        &base64(&input["payload_base64"]),
        &secrets,
        input["now"].as_str().unwrap().parse().unwrap(),
        input["tolerance"].as_str().unwrap().parse().unwrap(),
    );
    let mut failures = Vec::new();
    let got = signature_result(&result);
    if got != case["expected"]["result"].as_str().unwrap() {
        failures.push(format!(
            "{id}: expected {} got {got}",
            case["expected"]["result"]
        ));
    }
    if let Some(at) = case["expected"].get("signed_at")
        && result.map(|t| t.to_string()).ok().as_deref() != at.as_str()
    {
        failures.push(format!("{id}: signed_at: expected {at}"));
    }
    failures
}

#[cfg(feature = "paypal")]
mod paypal {
    use std::sync::Mutex;

    use async_trait::async_trait;
    use egypay::drivers::paypal;
    use egypay::{DriverConfig, IncomingRequest, Mode};

    use super::*;

    /// Serves the test certificate and records what was fetched.
    struct Recording {
        certificate: Vec<u8>,
        fetched: Mutex<Vec<String>>,
    }

    #[async_trait]
    impl egypay::keys::KeyStore for Recording {
        async fn fetch(&self, _driver: &str, url: &str) -> egypay::Result<Vec<u8>> {
            self.fetched.lock().unwrap().push(url.to_owned());
            Ok(self.certificate.clone())
        }
    }

    pub(super) fn crc32(case: &Value) -> Vec<String> {
        let got = paypal::crc32(&base64(&case["input"]["body"])).to_string();
        if got == case["expected"]["crc32"].as_str().unwrap() {
            Vec::new()
        } else {
            vec![format!("expected {} got {got}", case["expected"]["crc32"])]
        }
    }

    /// `testing::sign_paypal_webhook` with a key made here (openssl), verified by the driver
    /// against its certificate on a host allowed by `cert_hosts`.
    #[tokio::test]
    async fn own_key_signs_like_paypal() {
        let dir = tempfile::tempdir().unwrap();
        let key = dir.path().join("key.pem");
        let cert = dir.path().join("cert.pem");
        let der = dir.path().join("key.der");
        let made = std::process::Command::new("openssl")
            .args([
                "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
            ])
            .args(["-subj", "/CN=egypay test"])
            .arg("-keyout")
            .arg(&key)
            .arg("-out")
            .arg(&cert)
            .output();
        let Ok(made) = made else {
            eprintln!("openssl not found: skipped");
            return;
        };
        assert!(made.status.success(), "{made:?}");
        let converted = std::process::Command::new("openssl")
            .args(["pkcs8", "-topk8", "-nocrypt", "-outform", "DER", "-in"])
            .arg(&key)
            .arg("-out")
            .arg(&der)
            .output()
            .unwrap();
        assert!(converted.status.success(), "{converted:?}");

        let url = "https://certs.example.test/v1/notifications/certs/CERT-own";
        let body = br#"{"id":"WH-OWN-1","event_type":"PAYMENT.CAPTURE.COMPLETED"}"#;
        let time = "2026-12-18T10:00:00Z";
        let signed = egypay::testing::sign_paypal_webhook(
            &std::fs::read(&der).unwrap(),
            url,
            "WH-OWN",
            "own-transmission-1",
            time,
            body,
        )
        .unwrap();
        let keys = Recording {
            certificate: std::fs::read(&cert).unwrap(),
            fetched: Mutex::new(Vec::new()),
        };
        let now = time
            .parse::<laravel::time::Timestamp>()
            .unwrap()
            .as_second();
        let config = DriverConfig::new("paypal")
            .option("webhook_id", "WH-OWN")
            .option("cert_hosts", "certs.example.test");
        assert!(
            paypal::verify_transmission(&config, &signed, &keys, now)
                .await
                .is_ok()
        );
        // Without the host allowed, the certificate isn't even fetched.
        let strict = Recording {
            certificate: std::fs::read(&cert).unwrap(),
            fetched: Mutex::new(Vec::new()),
        };
        let default_hosts = DriverConfig::new("paypal").option("webhook_id", "WH-OWN");
        assert!(
            paypal::verify_transmission(&default_hosts, &signed, &strict, now)
                .await
                .is_err()
        );
        assert!(strict.fetched.lock().unwrap().is_empty());
        // Another webhook id doesn't verify.
        let other = DriverConfig::new("paypal")
            .option("webhook_id", "WH-OTHER")
            .option("cert_hosts", "certs.example.test");
        assert!(
            paypal::verify_transmission(&other, &signed, &keys, now)
                .await
                .is_err()
        );
    }

    pub(super) async fn signature(case: &Value) -> Vec<String> {
        let mut failures = Vec::new();
        let input = &case["input"];
        let certificate = std::fs::read(
            std::path::PathBuf::from(env!("CARGO_MANIFEST_DIR"))
                .join("..")
                .join(input["certificate"].as_str().unwrap()),
        )
        .unwrap();
        let keys = Recording {
            certificate,
            fetched: Mutex::new(Vec::new()),
        };
        let mut config =
            DriverConfig::new("paypal").option("webhook_id", input["webhook_id"].as_str().unwrap());
        if input["mode"] == "live" {
            config.mode = Mode::Live;
        }
        if input.get("accept_simulator") == Some(&Value::Bool(true)) {
            config = config.option("accept_simulator", "true");
        }
        let mut request = IncomingRequest::post(base64(&input["body_base64"]));
        for (name, value) in input["headers"].as_object().unwrap() {
            request = request.header(name, value.as_str().unwrap());
        }
        let now: i64 = input["now"].as_str().unwrap().parse().unwrap();
        let result = paypal::verify_transmission(&config, &request, &keys, now).await;
        let id = case["id"].as_str().unwrap();
        let got = signature_result(&result);
        if got != case["expected"]["result"].as_str().unwrap() {
            failures.push(format!(
                "{id}: expected {} got {got}",
                case["expected"]["result"]
            ));
        }
        let fetched = !keys.fetched.lock().unwrap().is_empty();
        if fetched != (case["expected"]["fetched"] == true) {
            failures.push(format!("{id}: fetched: got {fetched}"));
        }
        if let Some(message) = case["expected"].get("message") {
            let headers = &input["headers"];
            let got = paypal::signed_message(
                headers["paypal-transmission-id"].as_str().unwrap(),
                headers["paypal-transmission-time"].as_str().unwrap(),
                input["webhook_id"].as_str().unwrap(),
                &base64(&input["body_base64"]),
            );
            if got != message.as_str().unwrap() {
                failures.push(format!("{id}: message: expected {message} got {got}"));
            }
        }
        failures
    }
}
