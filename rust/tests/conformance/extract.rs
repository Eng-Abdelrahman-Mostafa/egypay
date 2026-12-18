//! Writes the suites recorded from this implementation: every driver operation against the
//! documented fixtures, every webhook (signed, tampered, unsigned, wrongly keyed, stale), the
//! single webhook URL, browser returns, and the recorded pure suites of `pure.rs`.
//!
//! Recorded values have proof level `recorded`: they pin what the Rust implementation does with
//! the providers' documented payloads (the driver tests in `tests/providers.rs` assert the same
//! facts by hand). The provider-sourced digests live in the `signature` suites instead.

use std::path::Path;

use egypay::testing::{self, FIXTURES, signed_webhook, test_config};
use egypay::{
    CardToken, CheckoutRequest, Customer, DriverConfig, Money, PaymentMethod, PaymentRef,
    RefundRequest,
};
use laravel::time::Timestamp;
use serde_json::{Value, json};

use crate::drivers::{self, config_json, execute, incoming_json, verdict};
use crate::support::{self, encode};

/// The clock every recorded case runs at.
pub const NOW: &str = "2026-12-18T10:00:00Z";
/// The reference every recorded payment uses.
pub const REFERENCE: &str = "pay_fixture";

/// Rewrite every recorded suite.
pub async fn all() {
    capabilities();
    for driver in drivers() {
        driver_suite(driver).await;
        webhook_suite(driver).await;
    }
    paypal_webhooks().await;
    claims().await;
    returns().await;
    crate::pure::extract().await;
    schema().await;
}

async fn schema() {
    for engine in crate::schema::ENGINES {
        if crate::schema::server(engine).is_none() {
            eprintln!("skipped the {engine} schema: not reachable");
            continue;
        }
        let expected = crate::schema::snapshot(engine).await;
        let case = json!({"id": format!("egypay.db.schema.{engine}.tables"), "input": {"engine": engine}, "expected": expected});
        write(
            &format!("schema/{engine}.json"),
            &suite(
                &format!("egypay.db.schema.{engine}"),
                Some("db.schema"),
                &format!(
                    "The tables, columns and indexes egypay's migrations (with the spatie `settings` table) create on {engine}, read from the engine's catalogue: the golden snapshot every port's migrations must reproduce so that apps in different languages can share one database. `spec/schema.yaml` describes the same tables engine-neutrally. Column types are as the engine reports them; index names are part of the contract (`(primary)` and `(u)`/`(pk)` mark unnamed ones)."
                ),
                "rust: database/migrations and database/settings, migrated on a fresh database",
                vec![case],
            ),
        );
    }
}

/// The built-in drivers with their recorded suites (the fake driver has no HTTP API).
fn drivers() -> Vec<&'static str> {
    egypay::drivers::BUILT_IN
        .iter()
        .copied()
        .filter(|d| *d != "fake")
        .collect()
}

/// Write a suite file.
pub fn write(path: &str, suite: &Value) {
    let file = support::vectors_dir().join("egypay").join(path);
    std::fs::create_dir_all(file.parent().unwrap()).unwrap();
    let mut text = serde_json::to_string_pretty(suite).unwrap();
    text.push('\n');
    std::fs::write(&file, text).unwrap();
    eprintln!(
        "wrote {} ({} cases)",
        file.strip_prefix(support::repo())
            .unwrap_or(Path::new(&path))
            .display(),
        suite["cases"].as_array().map_or(0, Vec::len)
    );
}

/// A recorded suite.
pub fn suite(
    name: &str,
    operation: Option<&str>,
    notes: &str,
    source: &str,
    cases: Vec<Value>,
) -> Value {
    let mut suite = json!({
        "format": "1",
        "suite": name,
        "profile": profile_of(name),
        "notes": notes,
        "provenance": {"proof": "recorded", "source": source},
        "cases": cases,
    });
    if let Some(operation) = operation {
        suite["operation"] = json!(operation);
    }
    suite
}

/// The drivers a port needs for the core profile (`spec/requirements.yaml`).
pub const CORE_DRIVERS: &[&str] = &["paymob", "paymob_legacy", "fawry", "kashier", "fake"];

/// A suite's profile: the driver suites of non-core drivers, and the routing, FX, fee, circuit,
/// settings-table and PHP-interop areas, are `extended`.
pub fn profile_of(suite: &str) -> &'static str {
    let parts: Vec<&str> = suite.split('.').collect();
    let area = parts.get(1).copied().unwrap_or_default();
    let driver = parts.get(2).copied().unwrap_or_default();
    match area {
        "driver" | "webhook" | "signature" | "status_map"
            if driver != "capabilities" && driver != "claims" =>
        {
            if CORE_DRIVERS.contains(&driver) {
                "core"
            } else {
                "extended"
            }
        }
        "webhook" => "extended",
        "routing" | "fx" | "fees" | "circuit" | "settings" | "crypt" | "php" => "extended",
        _ => "core",
    }
}

fn capabilities() {
    let mut names: Vec<&str> = egypay::drivers::BUILT_IN.to_vec();
    names.sort_unstable();
    let cases = names
        .iter()
        .map(|driver| {
            json!({
                "id": format!("egypay.driver.capabilities.{driver}"),
                "profile": profile_of(&format!("egypay.driver.{driver}")),
                "input": {"driver": driver},
                "expected": drivers::capabilities(driver),
            })
        })
        .collect();
    write(
        "driver/capabilities.json",
        &suite(
            "egypay.driver.capabilities",
            Some("gateway.capabilities"),
            "What each built-in driver declares: its config keys, operations, methods, whether its webhook signature covers the outcome (R22), signed timestamps, partial refunds, documented currencies and minimums (R77), the webhook tolerance and the acknowledgement body (R29). A port's driver with the same name must declare the same.",
            "rust: Gateway::config_keys/capabilities/webhook_tolerance/webhook_ack of every built-in driver",
            cases,
        ),
    );
}

/// The config a driver's recorded cases use: `testing::test_config` plus the options its tests
/// set.
fn driver_config(driver: &str) -> DriverConfig {
    let config = test_config(driver);
    match driver {
        "paymob_legacy" => config
            .option("integration_ids", "card=4097558,wallet=4097559,kiosk=4097560")
            .option("iframe_id", "830123"),
        "paymob" => config.option(
            "integration_ids",
            "card=4097558,wallet=4097559,kiosk=4097560,valu=4097561,installments=4097562,apple_pay=4097563,meeza=4097564",
        ),
        "paysky" => config
            .option("merchant_id", "45374")
            .option("terminal_id", "84949616"),
        "paytabs" => config.option("profile_id", "12345"),
        _ => config,
    }
}

/// The currency a driver's recorded cases use: EGP unless the provider doesn't take it.
fn currency(driver: &str) -> egypay::Currency {
    let facts = drivers::gateway(driver).capabilities().currencies;
    let code = match facts.currencies {
        Some(list) if !list.iter().any(|c| c == "EGP") => list[0].clone(),
        _ => "EGP".to_owned(),
    };
    egypay::Currency::new(&code).unwrap()
}

fn request(driver: &str) -> CheckoutRequest {
    CheckoutRequest::new(Money::new(10_000, currency(driver)))
        .reference(REFERENCE)
        .description("Order 1001")
        .customer(
            Customer::new("Test", "Customer", "customer@example.com", "01234567891").id("cust_1"),
        )
        .return_url("https://shop.test/egypay/return/x")
        .webhook_url("https://shop.test/egypay/webhooks/x")
}

/// One method of each kind a driver offers.
fn method(kind: &str) -> Option<PaymentMethod> {
    let value = match kind {
        "wallet" => json!({"type": "wallet", "provider": "any"}),
        "kiosk" => json!({"type": "kiosk", "network": "any"}),
        "bnpl" => json!({"type": "bnpl", "provider": "valu"}),
        "other" => return None,
        other => json!({"type": other}),
    };
    serde_json::from_value(value).ok()
}

/// A `*` glob over a whole URL (the HTTP fake's pattern syntax).
fn glob(pattern: &str, text: &str) -> bool {
    let parts: Vec<&str> = pattern.split('*').collect();
    if parts.len() == 1 {
        return pattern == text;
    }
    let mut rest = text;
    for (i, part) in parts.iter().enumerate() {
        if i == 0 {
            let Some(stripped) = rest.strip_prefix(part) else {
                return false;
            };
            rest = stripped;
        } else if i == parts.len() - 1 {
            return rest.ends_with(part);
        } else {
            match rest.find(part) {
                Some(at) => rest = &rest[at + part.len()..],
                None => return false,
            }
        }
    }
    true
}

/// Every fixture response of a provider, in the order the fake tries them.
fn responses(driver: &str) -> Vec<Value> {
    let folder = if driver == "paymob_legacy" {
        "paymob"
    } else {
        driver
    };
    FIXTURES
        .iter()
        .filter(|(path, pattern, _)| !pattern.is_empty() && path.starts_with(&format!("{folder}/")))
        .map(|(path, pattern, _)| json!({"pattern": pattern, "fixture": path}))
        .collect()
}

/// Only the responses the recorded requests used.
fn used(all: &[Value], requests: &Value) -> Vec<Value> {
    let urls: Vec<&str> = requests
        .as_array()
        .into_iter()
        .flatten()
        .map(|r| r["url"].as_str().unwrap())
        .collect();
    // The token answer stays: whether the token call is made depends on the token cache.
    let mut keep: Vec<bool> = all
        .iter()
        .map(|r| r["pattern"].as_str().unwrap().contains("oauth2/token"))
        .collect();
    for url in urls {
        if let Some(i) = all
            .iter()
            .position(|r| glob(r["pattern"].as_str().unwrap(), url))
        {
            keep[i] = true;
        }
    }
    all.iter()
        .zip(keep)
        .filter(|(_, k)| *k)
        .map(|(r, _)| r.clone())
        .collect()
}

/// Record one HTTP case. `None` when the fixtures can't answer it (a stray request).
async fn record(id: String, operation: &str, mut input: Value, driver: &str) -> Option<Value> {
    input["now"] = json!(NOW);
    input["responses"] = json!(responses(driver));
    let expected = execute(operation, &input).await;
    if expected["error"] == "http" {
        eprintln!("skipped {id}: the fixtures don't answer it");
        return None;
    }
    input["responses"] = json!(used(
        input["responses"].as_array().unwrap(),
        &expected["requests"]
    ));
    // Run it again with only the responses it used: it must reproduce.
    let again = execute(operation, &input).await;
    assert_eq!(again, expected, "{id} does not reproduce");
    Some(json!({"id": id, "operation": operation, "input": input, "expected": expected}))
}

async fn driver_suite(driver: &'static str) {
    let config = driver_config(driver);
    let config_value = config_json(&config);
    let gateway = drivers::gateway(driver);
    let prefix = format!("egypay.driver.{driver}");
    let mut cases = Vec::new();

    // Checkout: the default request, one per offered method, and saving a card.
    let mut variants: Vec<(String, CheckoutRequest)> =
        vec![("checkout.default".into(), request(driver))];
    for kind in gateway.capabilities().methods {
        if let Some(method) = method(kind) {
            variants.push((format!("checkout.{kind}"), request(driver).method(method)));
        }
    }
    if gateway
        .capabilities()
        .supports(egypay::Operation::ChargeSavedCard)
    {
        variants.push((
            "checkout.save_card".into(),
            request(driver).method(PaymentMethod::Card).save_card(),
        ));
    }
    let mut provider_reference = None;
    for (name, checkout) in variants {
        let input = json!({"config": config_value, "request": encode(&checkout)});
        if let Some(case) = record(
            format!("{prefix}.{name}"),
            "gateway.checkout",
            input,
            driver,
        )
        .await
        {
            if provider_reference.is_none() {
                provider_reference = case["expected"]["result"]["provider_reference"]
                    .as_str()
                    .map(str::to_owned);
            }
            cases.push(case);
        }
    }

    let amount = Money::new(10_000, currency(driver));
    let mut payment = PaymentRef::new(REFERENCE, amount.clone());
    if let Some(reference) = &provider_reference {
        payment = payment.provider_reference(reference.clone());
    }
    let inquiry = record(
        format!("{prefix}.inquire"),
        "gateway.inquire",
        json!({"config": config_value, "payment": encode(&payment)}),
        driver,
    )
    .await;
    // After a webhook both ids are known: inquire again with the webhook's transaction id.
    let from_webhook = webhook_transaction(driver).await;
    let mut transaction = inquiry.as_ref().and_then(|c| {
        c["expected"]["result"]["transaction_id"]
            .as_str()
            .map(str::to_owned)
    });
    cases.extend(inquiry);
    if let Some(id) = &from_webhook {
        let after = record(
            format!("{prefix}.inquire_after_webhook"),
            "gateway.inquire",
            json!({"config": config_value, "payment": encode(&payment.clone().transaction_id(id.clone()))}),
            driver,
        )
        .await;
        if transaction.is_none() {
            transaction = after.as_ref().and_then(|c| {
                c["expected"]["result"]["transaction_id"]
                    .as_str()
                    .map(str::to_owned)
            });
        }
        cases.extend(after);
    }
    let transaction = transaction
        .or(from_webhook)
        .or_else(|| provider_reference.clone())
        .unwrap_or_else(|| "txn_fixture".into());
    let paid = payment.clone().transaction_id(transaction);

    let refund = RefundRequest::new(Money::new(2_500, currency(driver)))
        .reason("requested_by_customer")
        .refund_reference("ref_fixture_1");
    let calls = [
        (
            "refund",
            "gateway.refund",
            json!({"config": config_value, "payment": encode(&paid), "refund": encode(&refund)}),
        ),
        (
            "void",
            "gateway.void",
            json!({"config": config_value, "payment": encode(&paid)}),
        ),
        (
            "capture",
            "gateway.capture",
            json!({"config": config_value, "payment": encode(&paid), "amount": encode(&amount)}),
        ),
        (
            "cancel",
            "gateway.cancel",
            json!({"config": config_value, "payment": encode(&paid)}),
        ),
        (
            "complete",
            "gateway.complete",
            json!({"config": config_value, "payment": encode(&payment)}),
        ),
        (
            "provider_methods",
            "gateway.provider_methods",
            json!({"config": config_value, "amount": encode(&amount)}),
        ),
        (
            "charge_saved",
            "gateway.charge_saved",
            json!({
                "config": config_value,
                "request": encode(&request(driver).reference("pay_fixture_saved")),
                "card": encode(&CardToken::new("tok_fixture").provider_customer("cus_fixture").last_four("4242").brand("visa")),
            }),
        ),
    ];
    for (name, operation, input) in calls {
        cases.extend(record(format!("{prefix}.{name}"), operation, input, driver).await);
    }

    write(
        &format!("driver/{driver}.json"),
        &suite(
            &prefix,
            None,
            &format!(
                "What the `{driver}` driver sends for each operation and what it makes of the provider's documented answers. `responses` are the provider's answers by URL pattern (first match wins, `*` matches anything; fixtures under spec/fixtures); `expected.requests` are the HTTP calls in order (JSON bodies compared as JSON, form bodies as ordered pairs; headers the HTTP client adds itself are left out); `expected.result` is the normalised outcome without the redacted raw payloads, or `expected.error` the closed error code. Operations the provider has no API for return `unsupported`."
            ),
            "rust: every Gateway operation of the driver through the HTTP fake; tests/providers.rs asserts the same facts",
            cases,
        ),
    );
}

/// The transaction id the driver reads from its paid webhook fixture.
async fn webhook_transaction(driver: &str) -> Option<String> {
    if driver == "paypal" {
        return None;
    }
    let payload = webhook_fixture(driver)?;
    let config = driver_config(driver);
    let request = sign_at(&config, &payload).await;
    let input =
        json!({"now": NOW, "config": config_json(&config), "request": incoming_json(&request)});
    let parsed = execute("gateway.parse_webhook", &input).await;
    parsed["result"]["transaction_id"]
        .as_str()
        .map(str::to_owned)
}

/// The paid webhook fixture of a driver.
fn webhook_fixture(driver: &str) -> Option<Value> {
    let folder = if driver == "paymob_legacy" {
        "paymob"
    } else {
        driver
    };
    testing::fixture(&format!("{folder}/webhook_paid.json"))
}

/// A replacement in the body that keeps it valid JSON and changes what is signed.
fn tamper(driver: &str) -> (&'static str, &'static str) {
    match driver {
        "paymob" => ("\"success\":true", "\"success\":false"),
        "paymob_legacy" => ("\"amount_cents\":10000", "\"amount_cents\":1"),
        "fawry" => ("\"orderStatus\":\"PAID\"", "\"orderStatus\":\"REFUNDED\""),
        "kashier" => ("\"status\":\"SUCCESS\"", "\"status\":\"FAILURE\""),
        "geidea" => ("\"status\":\"Success\"", "\"status\":\"Failed\""),
        "paysky" => ("\"Amount\":\"10000\"", "\"Amount\":\"10001\""),
        "opay" => ("\"amount\":\"10000\"", "\"amount\":\"10001\""),
        "fawaterak" => (
            "\"payment_method\":\"Card\"",
            "\"payment_method\":\"Fawry\"",
        ),
        "paytabs" => ("\"cart_amount\":\"100.00\"", "\"cart_amount\":\"1.00\""),
        "xpay" => ("\"amountTotal\":10000", "\"amountTotal\":100"),
        "myfatoorah" => ("\"Status\":\"SUCCESS\"", "\"Status\":\"FAILED\""),
        "stripe" => ("\"amount_total\":2073", "\"amount_total\":1"),
        _ => ("", ""),
    }
}

/// The same config with every secret replaced (a webhook signed with another account's key).
fn wrong_secrets(config: &DriverConfig) -> DriverConfig {
    let mut other = config.clone();
    for (key, secret) in &config.credentials {
        let value = if config.driver == "paysky" {
            "77726f6e67".to_owned()
        } else {
            format!("wrong-{}", secret.expose())
        };
        other = other.credential(key, value);
    }
    other
}

async fn webhook_case(
    id: String,
    operation: &str,
    config: &DriverConfig,
    request: &egypay::IncomingRequest,
    now: &str,
) -> Value {
    let input = json!({
        "now": now,
        "config": config_json(config),
        "request": incoming_json(request),
    });
    let expected = execute(operation, &input).await;
    json!({"id": id, "operation": operation, "input": input, "expected": expected})
}

/// Sign at the recorded clock (Stripe and XPay sign the current time).
async fn sign_at(config: &DriverConfig, payload: &Value) -> egypay::IncomingRequest {
    let app = support::app();
    app.travel_to(NOW.parse::<Timestamp>().unwrap());
    let config = config.clone();
    let payload = payload.clone();
    app.scope(async move || signed_webhook(&config, &payload).expect("signed"))
        .await
}

async fn webhook_suite(driver: &'static str) {
    if driver == "paypal" {
        return;
    }
    let Some(payload) = webhook_fixture(driver) else {
        return;
    };
    let config = driver_config(driver);
    let prefix = format!("egypay.webhook.{driver}");
    let op = "gateway.parse_webhook";
    let mut cases = Vec::new();

    let signed = sign_at(&config, &payload).await;
    let paid = webhook_case(format!("{prefix}.paid"), op, &config, &signed, NOW).await;
    assert_eq!(
        verdict(&paid["expected"]),
        "verified",
        "{driver}: {}",
        paid["expected"]
    );
    cases.push(paid);

    let (from, to) = tamper(driver);
    if !from.is_empty() {
        let body = String::from_utf8(signed.body.clone()).unwrap();
        assert!(body.contains(from), "{driver}: `{from}` is not in {body}");
        let mut forged = signed.clone();
        forged.body = body.replacen(from, to, 1).into_bytes();
        let case = webhook_case(format!("{prefix}.tampered"), op, &config, &forged, NOW).await;
        assert_eq!(
            verdict(&case["expected"]),
            "invalid_signature",
            "{driver} tampered"
        );
        cases.push(case);
    }

    let unsigned = egypay::IncomingRequest::post(payload.to_string().into_bytes())
        .header("content-type", "application/json");
    let case = webhook_case(format!("{prefix}.unsigned"), op, &config, &unsigned, NOW).await;
    assert_ne!(verdict(&case["expected"]), "verified", "{driver} unsigned");
    cases.push(case);

    let foreign = sign_at(&wrong_secrets(&config), &payload).await;
    let case = webhook_case(format!("{prefix}.wrong_secret"), op, &config, &foreign, NOW).await;
    assert_eq!(
        verdict(&case["expected"]),
        "invalid_signature",
        "{driver} wrong secret"
    );
    cases.push(case);

    let tolerance = drivers::gateway(driver).webhook_tolerance();
    let capabilities = drivers::gateway(driver).capabilities();
    if capabilities.signed_timestamp {
        let later = NOW.parse::<Timestamp>().unwrap().as_second()
            + i64::try_from(tolerance).unwrap()
            + 3600;
        let later = Timestamp::from_second(later).unwrap().to_string();
        let case = webhook_case(format!("{prefix}.stale"), op, &config, &signed, &later).await;
        cases.push(case);
    }

    let mut extra = Vec::new();
    match driver {
        "stripe" => extra.push(("dispute", "stripe/webhook_dispute.json")),
        "myfatoorah" => extra.push(("refund", "myfatoorah/webhook_refund.json")),
        _ => {}
    }
    for (name, path) in extra {
        let payload = testing::fixture(path).unwrap();
        let signed = sign_at(&config, &payload).await;
        cases.push(webhook_case(format!("{prefix}.{name}"), op, &config, &signed, NOW).await);
    }

    write(
        &format!("webhook/{driver}.json"),
        &suite(
            &prefix,
            None,
            &format!(
                "`{driver}` webhooks: the provider's documented payload signed the way the provider signs it with the config's test secret (`paid`), the same bytes with a signed field changed (`tampered`), with no signature (`unsigned`), signed with another account's secret (`wrong_secret`) and, for providers that sign a timestamp, delivered after the tolerance (`stale`). The body bytes are exact (`utf8`); signatures are computed over them. `expected.result` is the parsed event (without the redacted payload) or `expected.error`. Every failure is fail-closed (R21)."
            ),
            "rust: testing::signed_webhook + Gateway::parse_webhook; tests/providers.rs::assert_webhook",
            cases,
        ),
    );
}

async fn paypal_webhooks() {
    if !cfg!(feature = "paypal") {
        return;
    }
    let config = driver_config("paypal");
    let mut cases = Vec::new();
    for name in [
        "capture_completed",
        "order_approved",
        "capture_refunded",
        "capture_reversed",
    ] {
        let request = testing::paypal_delivery(name).unwrap();
        let now = request.headers["paypal-transmission-time"].clone();
        let mut certificates = serde_json::Map::new();
        certificates.insert(
            testing::PAYPAL_TEST_CERT_URL.into(),
            json!("paypal/test-cert.pem"),
        );
        let input = json!({
            "now": now,
            "config": config_json(&config),
            "certificates": certificates,
            "request": incoming_json(&request),
        });
        let expected = execute("gateway.verify_webhook", &input).await;
        assert_eq!(verdict(&expected), "verified", "{name}: {expected}");
        cases.push(json!({
            "id": format!("egypay.webhook.paypal.{name}"),
            "operation": "gateway.verify_webhook",
            "input": input,
            "expected": expected,
        }));
    }
    write(
        "webhook/paypal.json",
        &suite(
            "egypay.webhook.paypal",
            Some("gateway.verify_webhook"),
            "PayPal deliveries signed once for the self-signed test certificate (spec/fixtures/paypal/test-cert.pem, served at the given URL by the key store; the private key was discarded), verified on the asynchronous path (R72) and parsed. Signature failures are in signature/paypal.json.",
            "rust: testing::paypal_delivery + Gateway::verify_webhook",
            cases,
        ),
    );
}

async fn claims() {
    let mut cases = Vec::new();
    let names: Vec<&str> = drivers();
    for driver in &names {
        if *driver == "paypal" {
            continue;
        }
        let Some(payload) = webhook_fixture(driver) else {
            continue;
        };
        let request = sign_at(&driver_config(driver), &payload).await;
        let input = json!({"drivers": names, "request": incoming_json(&request)});
        let expected = execute("gateway.claims_webhook", &input).await;
        cases.push(json!({"id": format!("egypay.webhook.claims.{driver}"), "input": input, "expected": expected}));
    }
    if cfg!(feature = "paypal") {
        let request = testing::paypal_delivery("capture_completed").unwrap();
        let input = json!({"drivers": names, "request": incoming_json(&request)});
        let expected = execute("gateway.claims_webhook", &input).await;
        cases.push(
            json!({"id": "egypay.webhook.claims.paypal", "input": input, "expected": expected}),
        );
    }
    write(
        "webhook/claims.json",
        &suite(
            "egypay.webhook.claims",
            Some("gateway.claims_webhook"),
            "The single webhook URL (R55): which drivers claim a delivery by its shape (headers, query, body keys) before any signature is checked. The URL settles only when exactly one claiming driver's signature verifies.",
            "rust: Gateway::claims_webhook of every built-in driver",
            cases,
        ),
    );
}

async fn returns() {
    let mut cases = Vec::new();
    for driver in drivers() {
        let config = driver_config(driver);
        let request = egypay::IncomingRequest::get(&format!(
            "merchantOrderId={REFERENCE}&reference={REFERENCE}&success=true"
        ));
        let input =
            json!({"now": NOW, "config": config_json(&config), "request": incoming_json(&request)});
        let expected = execute("gateway.verify_return", &input).await;
        cases.push(json!({"id": format!("egypay.return.{driver}.unsigned"), "profile": profile_of(&format!("egypay.driver.{driver}")), "input": input, "expected": expected}));
    }
    // Paymob signs its return query (the transaction fields, HMAC-SHA512).
    let config = driver_config("paymob");
    let fields = [
        ("amount_cents", "10000"),
        ("created_at", "2024-06-13T11:33:44.592345"),
        ("currency", "EGP"),
        ("error_occured", "false"),
        ("has_parent_transaction", "false"),
        ("id", "192036465"),
        ("integration_id", "4097558"),
        ("is_3d_secure", "true"),
        ("is_auth", "false"),
        ("is_capture", "false"),
        ("is_refunded", "false"),
        ("is_standalone_payment", "true"),
        ("is_voided", "false"),
        ("order", "217503754"),
        ("owner", "302852"),
        ("pending", "false"),
        ("source_data.pan", "2346"),
        ("source_data.sub_type", "MasterCard"),
        ("source_data.type", "card"),
        ("success", "true"),
        ("merchant_order_id", REFERENCE),
    ];
    let map: std::collections::BTreeMap<String, String> = fields
        .iter()
        .map(|(k, v)| ((*k).to_owned(), (*v).to_owned()))
        .collect();
    let hmac = egypay::signature::hmac_sha512_hex(
        config.secret("hmac_secret").unwrap().expose().as_bytes(),
        egypay::drivers::paymob::return_hmac_string(&map).as_bytes(),
    );
    let mut query: Vec<String> = fields.iter().map(|(k, v)| format!("{k}={v}")).collect();
    query.push(format!("hmac={hmac}"));
    for (name, query) in [
        ("signed", query.join("&")),
        (
            "forged",
            query.join("&").replace("success=true", "success=false"),
        ),
    ] {
        let request = egypay::IncomingRequest::get(&query);
        let input =
            json!({"now": NOW, "config": config_json(&config), "request": incoming_json(&request)});
        let expected = execute("gateway.verify_return", &input).await;
        cases.push(json!({"id": format!("egypay.return.paymob.{name}"), "input": input, "expected": expected}));
    }
    write(
        "return/returns.json",
        &suite(
            "egypay.return",
            Some("gateway.verify_return"),
            "Browser returns (R30): what each driver reads from the return query and whether it could verify a signature. A return never settles: even a verified one only triggers an inquiry.",
            "rust: Gateway::verify_return of every built-in driver",
            cases,
        ),
    );
}
