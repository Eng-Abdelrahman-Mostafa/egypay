//! Pure suites: money, statuses, errors, scopes, Laravel `Crypt` and PHP serialization, settings
//! rows → credentials, redaction, configuration parsing, fees and circuits.
//!
//! Every case is executed by [`execute`]; [`extract`] writes the recorded suites from the input
//! grids below (the `crypt` suite is the PHP-made fixture, not a recording).

use std::collections::BTreeMap;
use std::time::Duration;

use async_trait::async_trait;
use egypay::config::{AmountPolicy, EgypayConfig, Storage};
use egypay::crypt::{LaravelCrypt, php_serialize, php_unserialize};
use egypay::fees::{FeeRule, FeeSchedule};
use egypay::overrides::{SettingValue, SettingsMap, SettingsProvider};
use egypay::routing::CircuitBreaker;
use egypay::settings_credentials::{CredentialMap, SettingsCredentials, looks_encrypted};
use egypay::{Currency, Error, Mode, Money, Operation, Owner, PaymentStatus, Scope};
use serde_json::{Value, json};

use crate::extract::{suite, write};
use crate::support::{self, Outcome, encode, error_json, money, money_json, text};

/// The operations of this module.
pub const OPERATIONS: &[&str] = &[
    "money.currency",
    "money.from_decimal",
    "money.to_decimal",
    "status.transition",
    "status.flags",
    "error.classify",
    "scope.parse",
    "crypt.decrypt",
    "php.serialize",
    "php.unserialize",
    "settings.looks_encrypted",
    "settings.credentials",
    "secret.redact",
    "secret.is_sensitive_key",
    "config.env_name",
    "config.parse",
    "fees.fee",
    "fees.quote",
    "circuit.sequence",
];

/// Run one case.
pub async fn run(operation: &str, case: &Value) -> Outcome {
    let actual = execute(operation, &case["input"]).await;
    support::expect_eq(&actual, &case["expected"])
}

fn status(value: &str) -> PaymentStatus {
    serde_json::from_value(json!(value)).expect("status")
}

/// An error from `{"code", …details}` (the closed vocabulary of `errors.md`).
pub fn error(value: &Value) -> Error {
    let driver = || value["driver"].as_str().unwrap_or("x").to_owned();
    let flag = |key: &str| value[key].as_bool().unwrap_or(false);
    match text(value, "code") {
        "unknown_driver" => Error::UnknownDriver(driver()),
        "not_configured" => Error::NotConfigured {
            driver: driver(),
            missing: "key".into(),
        },
        "invalid_request" => Error::InvalidRequest("bad".into()),
        "unsupported" => Error::Unsupported {
            driver: driver(),
            operation: Operation::Refund,
        },
        "provider" => Error::Provider {
            driver: driver(),
            status: value["status"].as_str().map(|s| s.parse().expect("status")),
            code: None,
            message: "refused".into(),
        },
        "http" => Error::Http {
            driver: driver(),
            message: "unreachable".into(),
            timeout: flag("timeout"),
            connected: flag("connected"),
        },
        "circuit_open" => Error::CircuitOpen { driver: driver() },
        "unavailable" => Error::Unavailable {
            driver: driver(),
            reason: "off".into(),
        },
        "decode" => Error::Decode {
            driver: driver(),
            message: "not JSON".into(),
        },
        "missing_signature" => Error::MissingSignature { driver: driver() },
        "invalid_signature" => Error::InvalidSignature { driver: driver() },
        "stale_callback" => Error::StaleCallback { driver: driver() },
        "not_found" => Error::NotFound("pay_x".into()),
        "idempotency_conflict" => Error::IdempotencyConflict("key".into()),
        "refund_exceeds_paid" => Error::RefundExceedsPaid {
            requested: "2".into(),
            refundable: "1".into(),
        },
        "invalid_state" => Error::InvalidState {
            reference: "pay_x".into(),
            status: "paid".into(),
            operation: "voided".into(),
        },
        "config" => Error::Config("bad".into()),
        "fx" => Error::Fx {
            code: "no_rate".into(),
        },
        "not_allowed" => Error::NotAllowed {
            gateway: driver(),
            reason: None,
        },
        "no_gateway" => Error::NoGateway,
        "framework" => Error::Framework("boom".into()),
        "database" => Error::Database {
            message: "boom".into(),
            retryable: flag("retryable"),
        },
        other => panic!("unknown error code {other}"),
    }
}

fn scope_text(scope: &Scope) -> String {
    match scope {
        Scope::Central => "central".into(),
        Scope::Current => "current".into(),
        Scope::Tenant(id) => format!("tenant:{id}"),
        _ => "other".into(),
    }
}

/// Settings rows held in memory, as the spatie `settings` table stores them: the JSON text of
/// each property's value, per owner (`""` is central) and group.
struct Rows(BTreeMap<(String, String), SettingsMap>);

#[async_trait]
impl SettingsProvider for Rows {
    async fn load(&self, owner: &Owner, group: &str) -> egypay::Result<SettingsMap> {
        Ok(self
            .0
            .get(&(owner.key().to_owned(), group.to_owned()))
            .cloned()
            .unwrap_or_default())
    }
}

fn credential_map(value: &Value) -> CredentialMap {
    let mut map = CredentialMap::new(text(value, "group"));
    for field in value["fields"].as_array().into_iter().flatten() {
        let (key, property) = (text(field, "key"), text(field, "property"));
        map = match text(field, "kind") {
            "option" => map.field(key, property),
            "secret" => map.secret(key, property),
            "encrypted" => map.encrypted(key, property),
            "maybe_encrypted" => map.maybe_encrypted(key, property),
            other => panic!("unknown field kind {other}"),
        };
    }
    if let Some(property) = value["mode"].as_str() {
        map = map.mode_field(property);
    }
    if let Some(property) = value["enabled"].as_str() {
        map = map.enabled_field(property);
    }
    if let Some(driver) = value["driver"].as_str() {
        map = map.driver(driver);
    }
    map
}

async fn settings_credentials(input: &Value) -> Value {
    let mut rows: BTreeMap<(String, String), SettingsMap> = BTreeMap::new();
    for row in input["rows"].as_array().into_iter().flatten() {
        let value: Value = serde_json::from_str(text(row, "payload")).expect("payload is JSON");
        rows.entry((
            row["owner"].as_str().unwrap_or("").to_owned(),
            text(row, "group").to_owned(),
        ))
        .or_default()
        .insert(
            text(row, "name").to_owned(),
            if row["locked"] == true {
                SettingValue::locked(value)
            } else {
                SettingValue::new(value)
            },
        );
    }
    let name = text(input, "name");
    let credentials = SettingsCredentials::new(Rows(rows))
        .map(name, credential_map(&input["map"]))
        .crypt(LaravelCrypt::new(text(input, "app_key")).expect("key"))
        .inherit_central(input["inherit_central"].as_bool().unwrap_or(false));
    let owner = Owner::from_key(input["owner"].as_str().unwrap_or(""));
    match credentials
        .read(&owner, name, &EgypayConfig::default())
        .await
    {
        Ok(config) => json!({"result": crate::drivers::config_json(&config)}),
        Err(error) => error_json(&error),
    }
}

fn fee_rule(value: &Value) -> FeeRule {
    serde_json::from_value(json!({
        "bps": value["bps"].as_str().map_or(0, |v| v.parse::<u32>().unwrap()),
        "fixed_minor": value["fixed_minor"].as_str().map_or(0, |v| v.parse::<i64>().unwrap()),
        "min_minor": value["min_minor"].as_str().map(|v| v.parse::<i64>().unwrap()),
        "max_minor": value["max_minor"].as_str().map(|v| v.parse::<i64>().unwrap()),
        "provider": value["provider"],
        "currency": value["currency"],
        "method": value["method"],
        "name": value["name"],
    }))
    .expect("fee rule")
}

fn rules(value: &Value) -> Vec<FeeRule> {
    value
        .as_array()
        .into_iter()
        .flatten()
        .map(fee_rule)
        .collect()
}

/// Execute a case's input and return what `expected` must equal.
pub async fn execute(operation: &str, input: &Value) -> Value {
    match operation {
        "money.currency" => match Currency::new(text(input, "code")) {
            Ok(currency) => json!({
                "code": currency.code(),
                "exponent": currency.exponent().to_string(),
                "numeric": currency.numeric().map(|n| format!("{n:03}")),
            }),
            Err(error) => error_json(&error),
        },
        "money.from_decimal" => {
            let currency = Currency::new(text(input, "currency")).expect("currency");
            match Money::from_decimal(text(input, "amount"), currency) {
                Ok(money) => json!({"result": money_json(&money)}),
                Err(error) => error_json(&error),
            }
        }
        "money.to_decimal" => json!({"decimal": money(&input["money"]).to_decimal_string()}),
        "status.transition" => json!({
            "allowed": status(text(input, "from")).can_transition_to(status(text(input, "to")))
        }),
        "status.flags" => {
            let status = status(text(input, "status"));
            json!({
                "is_paid": status.is_paid(),
                "is_open": status.is_open(),
                "is_unsuccessful": status.is_unsuccessful(),
            })
        }
        "error.classify" => {
            let error = error(&input["error"]);
            json!({
                "allows_failover": error.allows_failover(),
                "is_ambiguous": error.is_ambiguous(),
                "is_outage": error.is_outage(),
                "is_signature_failure": error.is_signature_failure(),
                "webhook_status": error.webhook_status().to_string(),
            })
        }
        "scope.parse" => match Scope::parse(text(input, "value")) {
            Ok(scope) => {
                let owner = match &scope {
                    Scope::Tenant(id) => json!(id),
                    Scope::Central => json!(""),
                    _ => Value::Null,
                };
                json!({"scope": scope_text(&scope), "owner_key": owner})
            }
            Err(error) => error_json(&error),
        },
        "crypt.decrypt" => {
            let crypt = LaravelCrypt::new(text(input, "app_key")).expect("key");
            let payload = text(input, "payload");
            let result = if input["serialized"] == true {
                crypt.decrypt(payload)
            } else {
                crypt.decrypt_string(payload).map(Value::String)
            };
            match result {
                Ok(value) => json!({"value": value}),
                Err(error) => error_json(&error),
            }
        }
        "php.serialize" => match php_serialize(&input["value"]) {
            Ok(text) => json!({"serialized": text}),
            Err(error) => error_json(&error),
        },
        "php.unserialize" => match php_unserialize(text(input, "serialized")) {
            Ok(value) => json!({"value": value}),
            Err(error) => error_json(&error),
        },
        "settings.looks_encrypted" => json!({"encrypted": looks_encrypted(text(input, "value"))}),
        "settings.credentials" => settings_credentials(input).await,
        "secret.redact" => {
            let secrets: Vec<&str> = input["secrets"]
                .as_array()
                .into_iter()
                .flatten()
                .map(|s| s.as_str().unwrap())
                .collect();
            json!({
                "value": egypay::secret::redacted(&input["value"], &secrets),
                "text": input["text"].as_str().map(|t| egypay::secret::redact_text(t, &secrets)),
            })
        }
        "secret.is_sensitive_key" => {
            json!({"sensitive": egypay::secret::is_sensitive_key(text(input, "key"))})
        }
        "config.env_name" => json!({"env": egypay::config::env_name(text(input, "name"))}),
        "config.parse" => {
            let value = text(input, "value");
            let parsed = match text(input, "kind") {
                "mode" => value.parse::<Mode>().ok().map(|m| json!(m)),
                "amount_policy" => AmountPolicy::parse(value).map(|p| json!(p)),
                "storage" => Storage::parse(value).map(|s| json!(s)),
                other => panic!("unknown kind {other}"),
            };
            json!({"parsed": parsed})
        }
        "fees.fee" => {
            json!({"fee": money_json(&fee_rule(&input["rule"]).fee(&money(&input["amount"])))})
        }
        "fees.quote" => {
            let mut schedule = FeeSchedule::new();
            for rule in rules(&input["schedule"]["gateway"]) {
                schedule = schedule.gateway(rule);
            }
            for rule in rules(&input["schedule"]["commission"]) {
                schedule = schedule.commission(rule);
            }
            for rule in rules(&input["schedule"]["surcharge"]) {
                schedule = schedule.surcharge(rule);
            }
            let amount = money(&input["amount"]);
            let method = input["method"].as_str();
            let quote = schedule.quote(
                text(input, "provider"),
                &amount,
                method,
                input["paid_from_balance"] == true,
            );
            json!({
                "quote": encode(&quote),
                "surcharge": money_json(&schedule.surcharge_for(text(input, "provider"), &amount, method)),
            })
        }
        "circuit.sequence" => circuit(input),
        other => panic!("unknown operation {other}"),
    }
}

/// A circuit breaker driven step by step. `cooldown` is `zero` (the half-open state comes at
/// once) or `long` (it never comes during the case), so no case depends on the clock.
fn circuit(input: &Value) -> Value {
    let cooldown = match text(input, "cooldown") {
        "zero" => Duration::ZERO,
        "long" => Duration::from_secs(3600),
        other => panic!("unknown cooldown {other}"),
    };
    let breaker = CircuitBreaker::new(text(input, "threshold").parse().unwrap(), cooldown);
    let mut closed = Vec::new();
    for step in input["steps"].as_array().expect("steps") {
        let (owner, gateway) = (step["owner"].as_str().unwrap_or(""), text(step, "gateway"));
        match text(step, "do") {
            "record" => {
                if let Some(code) = step.get("error") {
                    let error = error(code);
                    breaker.record(owner, gateway, Err(&error));
                } else {
                    breaker.record(owner, gateway, Ok(()));
                }
            }
            "check" => closed.push(breaker.is_closed(owner, gateway)),
            other => panic!("unknown step {other}"),
        }
    }
    json!({"closed": closed})
}

/// Cases from named inputs; a name used twice gets `_2`, `_3`, ….
fn cases(prefix: &str, items: Vec<(String, Value)>) -> Vec<Value> {
    let mut seen: BTreeMap<String, usize> = BTreeMap::new();
    items
        .into_iter()
        .map(|(name, input)| {
            let count = seen.entry(name.clone()).or_default();
            *count += 1;
            let name = if *count == 1 {
                name
            } else {
                format!("{name}_{count}")
            };
            json!({"id": format!("{prefix}.{name}"), "input": input})
        })
        .collect()
}

async fn record(
    name: &str,
    operation: &str,
    notes: &str,
    source: &str,
    items: Vec<(String, Value)>,
) {
    let prefix = format!("egypay.{name}");
    let mut out = Vec::new();
    for mut case in cases(&prefix, items) {
        case["expected"] = execute(operation, &case["input"]).await;
        out.push(case);
    }
    let path = format!("{}.json", name.replacen('.', "/", 1));
    write(&path, &suite(&prefix, Some(operation), notes, source, out));
}

const STATUSES: [&str; 10] = [
    "pending",
    "requires_action",
    "authorized",
    "paid",
    "partially_refunded",
    "refunded",
    "voided",
    "failed",
    "expired",
    "cancelled",
];

fn error_grid() -> Vec<(String, Value)> {
    let mut items: Vec<(String, Value)> = [
        "unknown_driver",
        "not_configured",
        "invalid_request",
        "unsupported",
        "circuit_open",
        "unavailable",
        "decode",
        "missing_signature",
        "invalid_signature",
        "stale_callback",
        "not_found",
        "idempotency_conflict",
        "refund_exceeds_paid",
        "invalid_state",
        "config",
        "fx",
        "not_allowed",
        "no_gateway",
        "framework",
    ]
    .iter()
    .map(|code| ((*code).to_owned(), json!({"error": {"code": code}})))
    .collect();
    for status in [
        "400", "401", "402", "404", "408", "409", "422", "425", "429", "500", "502", "503",
    ] {
        items.push((
            format!("provider_{status}"),
            json!({"error": {"code": "provider", "status": status}}),
        ));
    }
    items.push((
        "provider_no_status".into(),
        json!({"error": {"code": "provider"}}),
    ));
    for (name, timeout, connected) in [
        ("http_refused", false, false),
        ("http_timeout", true, false),
        ("http_after_connect", false, true),
        ("http_timeout_after_connect", true, true),
    ] {
        items.push((
            name.into(),
            json!({"error": {"code": "http", "timeout": timeout, "connected": connected}}),
        ));
    }
    items.push((
        "database_retryable".into(),
        json!({"error": {"code": "database", "retryable": true}}),
    ));
    items.push((
        "database".into(),
        json!({"error": {"code": "database", "retryable": false}}),
    ));
    items
}

/// Rewrite the recorded pure suites.
pub async fn extract() {
    let mut items = Vec::new();
    for code in [
        "EGP", "USD", "SAR", "AED", "KWD", "BHD", "OMR", "JOD", "JPY", "KRW", "EUR", "GBP", "QAR",
        "egp", "XXX", "EG", "",
    ] {
        items.push((
            if code.is_empty() {
                "empty".into()
            } else {
                code.to_owned()
            },
            json!({"code": code}),
        ));
    }
    record("money.currency", "money.currency",
        "ISO 4217 currencies: the minor-unit exponent and the numeric code (3 digits). Codes are upper case; anything that isn't a known code is `invalid_request`.",
        "rust: Currency::new/exponent/numeric", items).await;

    let mut items = Vec::new();
    for (name, amount, currency) in [
        ("egp_whole", "100", "EGP"),
        ("egp_two_places", "100.50", "EGP"),
        ("egp_one_place", "100.5", "EGP"),
        ("egp_three_places", "100.505", "EGP"),
        ("egp_negative", "-1.25", "EGP"),
        ("egp_zero", "0", "EGP"),
        ("egp_leading_dot", ".5", "EGP"),
        ("egp_trailing_dot", "5.", "EGP"),
        ("egp_spaces", " 5.00 ", "EGP"),
        ("egp_text", "abc", "EGP"),
        ("egp_empty", "", "EGP"),
        ("egp_plus", "+5", "EGP"),
        ("kwd_three_places", "1.234", "KWD"),
        ("kwd_four_places", "1.2345", "KWD"),
        ("jpy_whole", "500", "JPY"),
        ("jpy_fraction", "500.5", "JPY"),
        ("egp_large", "92233720368547758.07", "EGP"),
        ("egp_overflow", "92233720368547758.08", "EGP"),
    ] {
        items.push((
            name.to_owned(),
            json!({"amount": amount, "currency": currency}),
        ));
    }
    record("money.from_decimal", "money.from_decimal",
        "A decimal amount in major units → minor units. More fraction digits than the currency's exponent is `invalid_request` (never rounded).",
        "rust: Money::from_decimal", items).await;

    let mut items = Vec::new();
    for (name, minor, currency) in [
        ("egp", "10050", "EGP"),
        ("egp_small", "5", "EGP"),
        ("egp_zero", "0", "EGP"),
        ("egp_negative", "-125", "EGP"),
        ("kwd", "1234", "KWD"),
        ("jpy", "500", "JPY"),
        ("usd_round", "2000", "USD"),
    ] {
        items.push((
            name.to_owned(),
            json!({"money": {"minor": minor, "currency": currency}}),
        ));
    }
    record(
        "money.to_decimal",
        "money.to_decimal",
        "Minor units → the decimal string providers take (always the currency's exponent digits).",
        "rust: Money::to_decimal_string",
        items,
    )
    .await;

    let mut items = Vec::new();
    for from in STATUSES {
        for to in STATUSES {
            items.push((format!("{from}.{to}"), json!({"from": from, "to": to})));
        }
    }
    record("status.transition", "status.transition",
        "The payment state machine (R5, R26): every pair of the 10 statuses, whether a payment may move from one to the other. A status may 'move' to itself only where the table says so; settlement writes that would break the table are refused.",
        "rust: PaymentStatus::can_transition_to", items).await;

    let items = STATUSES
        .iter()
        .map(|s| ((*s).to_owned(), json!({"status": s})))
        .collect();
    record("status.flags", "status.flags",
        "What each status counts as: paid (money collected), open (may still be paid), unsuccessful (ended without money).",
        "rust: PaymentStatus::is_paid/is_open/is_unsuccessful", items).await;

    record("error.classify", "error.classify",
        "How each error drives failover (R44: only errors that prove the provider did not take the payment move on to the next gateway), ambiguity (an in-doubt call is inquired, never retried elsewhere), the circuit breaker (R45, outages only) and the HTTP status a webhook delivery is answered with.",
        "rust: Error::allows_failover/is_ambiguous/is_outage/is_signature_failure/webhook_status", error_grid()).await;

    let items = [
        "central",
        "current",
        "",
        " central ",
        "tenant:42",
        "tenant: acme ",
        "tenant:",
        "tenant",
        "Central",
        "other",
    ]
    .iter()
    .map(|v| {
        (
            if v.trim().is_empty() {
                format!("blank_{}", v.len())
            } else {
                v.trim().replace([':', ' '], "_").to_lowercase()
                    + if v.starts_with(' ') || v.ends_with(' ') {
                        "_padded"
                    } else {
                        ""
                    }
            },
            json!({"value": v}),
        )
    })
    .collect();
    record("scope.parse", "scope.parse",
        "The scope names commands and config take (R57): `central`, `current` (or empty), `tenant:<id>`. `owner_key` is the value stored in the `tenant_id` columns: empty for central, the tenant id otherwise, null for `current` (resolved at run time).",
        "rust: Scope::parse, Owner::key", items).await;

    let mut items = Vec::new();
    for (name, value) in [
        ("plain", "secret"),
        ("empty", ""),
        (
            "laravel_payload",
            "eyJpdiI6IlFFQkFRRUJBUUVCQVFFQkFRRUJBUUE9PSIsInZhbHVlIjoiRGNlQkxqUnkvWWQ5YkVseGlUY2kxR0V3a1lPODFzdHRtWGhFK0xLMU5mcz0iLCJtYWMiOiJjM2M2ZjRjMTA5YjEwM2QwYjAyNmIyZGExYmNhYmE0NTQwN2VjMzZlOGZhNmNlZGQzMTY1NGZmMDFhZTE1ZmQwIiwidGFnIjoiIn0=",
        ),
        (
            "base64_json_without_mac",
            "eyJpdiI6IngiLCJ2YWx1ZSI6InkifQ==",
        ),
        ("base64_text", "aGVsbG8="),
    ] {
        items.push((name.to_owned(), json!({"value": value})));
    }
    record("settings.looks_encrypted", "settings.looks_encrypted",
        "Whether a settings value is a Laravel `Crypt` payload: base64 of a JSON object with `iv`, `value` and `mac`. Used by `maybe_encrypted` fields.",
        "rust: settings_credentials::looks_encrypted", items).await;

    let key = "base64:KioqKioqKioqKioqKioqKhcXFxcXFxcXFxcXFxcXFxc=";
    // Payloads PHP made with fixed IVs (spec/fixtures/laravel-crypt.json), so the suite is
    // reproducible: `sk_live_9f8e7d6c` with `Crypt::encrypt`, `plain-secret` with `encryptString`.
    let php: Value = serde_json::from_str(
        &std::fs::read_to_string(support::repo().join("spec/fixtures/laravel-crypt.json")).unwrap(),
    )
    .unwrap();
    assert_eq!(php["app_key"], key);
    let payload = |name: &str| {
        php["vectors"]
            .as_array()
            .unwrap()
            .iter()
            .find(|v| v["name"] == name)
            .unwrap()["payload"]
            .as_str()
            .unwrap()
            .to_owned()
    };
    let serialized = payload("string");
    let unserialized = payload("encrypt_string");
    let map = json!({
        "group": "payment_gateway_kashier",
        "driver": "kashier",
        "fields": [
            {"key": "api_key", "property": "api_key", "kind": "encrypted"},
            {"key": "secret_key", "property": "secret_key", "kind": "maybe_encrypted"},
            {"key": "merchant_id", "property": "merchant_id", "kind": "option"},
            {"key": "label", "property": "display_name", "kind": "option"},
        ],
        "mode": "environment",
        "enabled": "is_active",
    });
    let row = |owner: &str, name: &str, payload: &Value| json!({"owner": owner, "group": "payment_gateway_kashier", "name": name, "payload": payload.to_string()});
    let full = |owner: &str, environment: &str, active: Value| {
        vec![
            row(owner, "api_key", &json!(serialized)),
            row(owner, "secret_key", &json!("plain-secret-key")),
            row(owner, "merchant_id", &json!("MID-1")),
            row(owner, "display_name", &json!("Cards")),
            row(owner, "environment", &json!(environment)),
            row(owner, "is_active", &active),
        ]
    };
    let mut items = Vec::new();
    let base = |rows: Vec<Value>, owner: &str, inherit: bool| json!({"app_key": key, "name": "kashier", "map": map, "rows": rows, "owner": owner, "inherit_central": inherit});
    items.push((
        "central".to_owned(),
        base(full("", "sandbox", json!(true)), "", false),
    ));
    items.push((
        "tenant_live".to_owned(),
        base(full("42", "production", json!("1")), "42", false),
    ));
    items.push((
        "tenant_inactive".to_owned(),
        base(full("42", "live", json!("0")), "42", false),
    ));
    items.push((
        "tenant_inherits_central".to_owned(),
        base(full("", "sandbox", json!(true)), "42", true),
    ));
    items.push((
        "tenant_without_rows".to_owned(),
        base(full("", "sandbox", json!(true)), "42", false),
    ));
    let mut rows = full("", "test", json!(1));
    rows[1] = row("", "secret_key", &json!(unserialized));
    items.push(("maybe_encrypted_payload".to_owned(), base(rows, "", false)));
    let mut rows = full("", "sandbox", json!(false));
    rows[0] = row("", "api_key", &json!("not-encrypted"));
    items.push((
        "plaintext_where_encrypted".to_owned(),
        base(rows, "", false),
    ));
    let rows = full("", "qa", json!(true));
    items.push(("unknown_mode".to_owned(), base(rows, "", false)));
    let mut rows = full("", "sandbox", json!(true));
    rows[2] = row("", "merchant_id", &json!(""));
    rows[3] = row("", "display_name", &Value::Null);
    items.push((
        "empty_and_null_values_skipped".to_owned(),
        base(rows, "", false),
    ));
    // The application key is not the one the payloads were made with.
    let mut other = base(full("", "sandbox", json!(true)), "", false);
    other["app_key"] = php["other_key"].clone();
    items.push(("other_key".to_owned(), other));
    record("settings.credentials", "settings.credentials",
        "Credentials read from spatie/laravel-settings rows (R59): each row is a property of a settings group, its `payload` the JSON text the `settings` table stores. A map names which property fills which credential or option, which are Laravel `Crypt` payloads (`encrypted`: `Crypt::encrypt`, PHP-serialized; `maybe_encrypted`: either), the mode property (live|production|prod → live, test|sandbox|staging|testing → sandbox) and the enabled property (truthy: anything but empty, 0, false, no, off). Empty and null values are skipped. A tenant without rows falls back to central rows only when `inherit_central` is set. A value that doesn't decrypt is a `config` error, never a key. `expected.result` is the driver config (secrets shown: they are test values).",
        "rust: SettingsCredentials::read over an in-memory provider", items).await;

    let mut items = Vec::new();
    for (name, value, secrets, text) in [
        (
            "sensitive_keys",
            json!({"api_key": "k", "nested": {"Secret-Key": "s", "amount": 100}, "list": [{"token": "t"}], "hmac": "h"}),
            json!([]),
            Value::Null,
        ),
        (
            "echoed_secret",
            json!({"message": "bad key sk_test_123 used", "other": "fine"}),
            json!(["sk_test_123"]),
            json!("Authorization: Bearer sk_test_123"),
        ),
        (
            "empty_secret_ignored",
            json!({"message": "keep"}),
            json!([""]),
            json!("keep"),
        ),
        (
            "non_strings",
            json!({"count": 3, "ok": true, "none": null}),
            json!(["3"]),
            Value::Null,
        ),
    ] {
        items.push((
            name.to_owned(),
            json!({"value": value, "secrets": secrets, "text": text}),
        ));
    }
    record("secret.redact", "secret.redact",
        "Redaction of stored and logged provider payloads (R9, R41): values under sensitive keys (compared lower case without `_` and `-`) become `[redacted]`, and any string containing one of the driver's own secrets has it replaced.",
        "rust: secret::redacted, secret::redact_text", items).await;

    let items = [
        "api_key",
        "API-KEY",
        "secret_key",
        "hmac",
        "Authorization",
        "password",
        "amount",
        "merchant_id",
        "token",
        "card_number",
        "cvv",
        "signature",
        "x-kashier-signature",
        "public_key",
        "iframe_id",
        "webhook_secret",
        "client_secret",
    ]
    .iter()
    .map(|k| (k.to_lowercase().replace('-', "_"), json!({"key": k})))
    .collect();
    record(
        "secret.is_sensitive_key",
        "secret.is_sensitive_key",
        "Which key names are always redacted.",
        "rust: secret::is_sensitive_key",
        items,
    )
    .await;

    let items = [
        "paymob",
        "paymob_legacy",
        "my-gateway",
        "stripe eu",
        "Kashier2",
        "a.b",
    ]
    .iter()
    .map(|n| {
        (
            n.replace(['-', ' ', '.'], "_").to_lowercase(),
            json!({"name": n}),
        )
    })
    .collect();
    record(
        "config.env_name",
        "config.env_name",
        "The environment-variable segment of a gateway name: `EGYPAY_<SEGMENT>_<KEY>`.",
        "rust: config::env_name",
        items,
    )
    .await;

    let mut items = Vec::new();
    for (kind, values) in [
        (
            "mode",
            &[
                "sandbox",
                "live",
                "LIVE",
                " test ",
                "production",
                "prod",
                "staging",
                "qa",
                "",
            ][..],
        ),
        (
            "amount_policy",
            &[
                "exact", "at_least", "at-least", "covers", "AT_LEAST", "more", "",
            ][..],
        ),
        (
            "storage",
            &["central", "scoped", "tenant", "Scoped", "other"][..],
        ),
    ] {
        for value in values {
            let name = if value.trim().is_empty() {
                "empty".to_owned()
            } else {
                value.trim().replace('-', "_").to_lowercase()
                    + if value.chars().any(char::is_uppercase) {
                        "_upper"
                    } else if value.starts_with(' ') {
                        "_padded"
                    } else {
                        ""
                    }
            };
            items.push((
                format!("{kind}.{name}"),
                json!({"kind": kind, "value": value}),
            ));
        }
    }
    record("config.parse", "config.parse",
        "Parsing configuration words: the mode, the amount policy (R49) and the storage. `parsed` is null for a word that isn't known.",
        "rust: Mode::parse, AmountPolicy::parse, Storage::parse", items).await;

    let mut items = Vec::new();
    for (name, rule, minor) in [
        ("percent", json!({"bps": "275"}), "10000"),
        ("percent_rounds_half_up", json!({"bps": "250"}), "1"),
        ("percent_rounds_down", json!({"bps": "149"}), "100"),
        ("fixed", json!({"fixed_minor": "300"}), "10000"),
        (
            "percent_plus_fixed",
            json!({"bps": "275", "fixed_minor": "300"}),
            "10000",
        ),
        (
            "minimum",
            json!({"bps": "100", "min_minor": "500"}),
            "10000",
        ),
        (
            "maximum",
            json!({"bps": "500", "max_minor": "200"}),
            "10000",
        ),
        (
            "never_more_than_gross",
            json!({"fixed_minor": "500"}),
            "100",
        ),
        ("negative_amount", json!({"bps": "100"}), "-100"),
    ] {
        items.push((
            name.to_owned(),
            json!({"rule": rule, "amount": {"minor": minor, "currency": "EGP"}}),
        ));
    }
    record("fees.fee", "fees.fee",
        "One fee rule on an amount (R36, R64): `round_half_up(gross × bps / 10000) + fixed`, then the minimum and maximum, then clamped to 0..gross.",
        "rust: FeeRule::fee", items).await;

    let schedule = json!({
        "gateway": [
            {"bps": "275", "fixed_minor": "300", "name": "default"},
            {"bps": "200", "provider": "kashier", "name": "kashier"},
            {"bps": "150", "provider": "kashier", "method": "wallet", "name": "kashier wallet"},
            {"bps": "300", "currency": "USD", "name": "usd"},
        ],
        "commission": [{"bps": "100", "name": "platform"}],
        "surcharge": [{"fixed_minor": "500", "provider": "fawry", "method": "kiosk", "name": "kiosk fee"}],
    });
    let mut items = Vec::new();
    for (name, provider, method, minor, currency, balance) in [
        ("default_rule", "paymob", None, "10000", "EGP", false),
        ("provider_rule", "kashier", None, "10000", "EGP", false),
        (
            "most_specific_rule",
            "kashier",
            Some("wallet"),
            "10000",
            "EGP",
            false,
        ),
        ("currency_rule", "paymob", None, "10000", "USD", false),
        ("paid_from_balance", "kashier", None, "10000", "EGP", true),
        ("surcharge", "fawry", Some("kiosk"), "10000", "EGP", false),
    ] {
        items.push((name.to_owned(), json!({"schedule": schedule, "provider": provider, "method": method, "amount": {"minor": minor, "currency": currency}, "paid_from_balance": balance})));
    }
    record("fees.quote", "fees.quote",
        "A fee schedule's quote (R36, R64): the most specific matching gateway and commission rule each (provider, currency and method each add specificity; ties keep the first), the net, the names of the rules used, and the surcharge the customer would pay. Paid from a balance: no fees.",
        "rust: FeeSchedule::quote, FeeSchedule::surcharge_for", items).await;

    let outage = json!({"code": "http", "timeout": true});
    let refusal = json!({"code": "invalid_request"});
    let server = json!({"code": "provider", "status": "503"});
    let step = |action: &str, owner: &str, error: Option<&Value>| {
        let mut s = json!({"do": action, "owner": owner, "gateway": "paymob"});
        if let Some(e) = error {
            s["error"] = e.clone();
        }
        s
    };
    let mut items = Vec::new();
    items.push((
        "opens_after_threshold".to_owned(),
        json!({"threshold": "2", "cooldown": "long", "steps": [
            step("record", "", Some(&outage)), step("check", "", None),
            step("record", "", Some(&outage)), step("check", "", None), step("check", "7", None),
        ]}),
    ));
    items.push(("server_errors_count".to_owned(), json!({"threshold": "2", "cooldown": "long", "steps": [
        step("record", "", Some(&server)), step("record", "", Some(&server)), step("check", "", None),
    ]})));
    items.push(("refusals_reset".to_owned(), json!({"threshold": "2", "cooldown": "long", "steps": [
        step("record", "", Some(&outage)), step("record", "", Some(&refusal)), step("record", "", Some(&outage)), step("check", "", None),
    ]})));
    items.push(("success_resets".to_owned(), json!({"threshold": "2", "cooldown": "long", "steps": [
        step("record", "", Some(&outage)), step("record", "", None), step("record", "", Some(&outage)), step("check", "", None),
    ]})));
    items.push(("half_open_after_cooldown".to_owned(), json!({"threshold": "2", "cooldown": "zero", "steps": [
        step("record", "", Some(&outage)), step("record", "", Some(&outage)), step("check", "", None),
        step("record", "", Some(&outage)), step("check", "", None),
    ]})));
    items.push(("disabled".to_owned(), json!({"threshold": "0", "cooldown": "long", "steps": [
        step("record", "", Some(&outage)), step("record", "", Some(&outage)), step("check", "", None),
    ]})));
    record("circuit.sequence", "circuit.sequence",
        "The per-owner, per-gateway circuit breaker (R45): outages (HTTP failures, provider 5xx) count; a success or a refusal resets the count; at `threshold` the circuit opens for the cooldown; after it one request is let through (half open) and one more outage reopens it. Threshold 0 disables it. `closed` lists each `check` in order. `cooldown` is `zero` or `long` so that no case depends on the clock.",
        "rust: routing::CircuitBreaker", items).await;

    // The PHP-made crypt fixture as cases (not a recording: PHP produced the payloads).
    let fixture: Value = serde_json::from_str(
        &std::fs::read_to_string(support::repo().join("spec/fixtures/laravel-crypt.json")).unwrap(),
    )
    .unwrap();
    let app_key = text(&fixture, "app_key");
    let other_key = text(&fixture, "other_key");
    let mut cases = Vec::new();
    let mut php = Vec::new();
    for vector in fixture["vectors"].as_array().unwrap() {
        let name = text(vector, "name");
        let serialized = vector["serialized"] == true;
        cases.push(json!({
            "id": format!("egypay.crypt.decrypt.{name}"),
            "input": {"app_key": app_key, "payload": vector["payload"], "serialized": serialized},
            "expected": {"value": vector["expected"]},
        }));
        if name == "string" {
            let input =
                json!({"app_key": other_key, "payload": vector["payload"], "serialized": true});
            let expected = execute("crypt.decrypt", &input).await;
            cases.push(json!({"id": "egypay.crypt.decrypt.wrong_key", "input": input, "expected": expected}));
            let mut tampered = vector["payload"].as_str().unwrap().to_owned();
            tampered.replace_range(40..41, if &tampered[40..41] == "A" { "B" } else { "A" });
            let input = json!({"app_key": app_key, "payload": tampered, "serialized": true});
            let expected = execute("crypt.decrypt", &input).await;
            cases.push(json!({"id": "egypay.crypt.decrypt.tampered", "input": input, "expected": expected}));
        }
        if let Some(text) = vector["php_serialized"].as_str() {
            php.push((name.to_owned(), vector["expected"].clone(), text.to_owned()));
        }
    }
    write(
        "crypt/decrypt.json",
        &json!({
            "format": "1", "suite": "egypay.crypt.decrypt", "operation": "crypt.decrypt", "profile": "extended",
            "notes": "Laravel `Crypt` payloads made by PHP with `app_key` (AES-256-CBC, HMAC-SHA256 over iv+value, base64 JSON envelope). `serialized: true` is `Crypt::encrypt` (the plaintext is PHP-serialized; decrypt then unserialize), false is `Crypt::encryptString`. A wrong key or a changed byte fails the MAC: `config`. The `tag` field is empty for CBC.",
            "provenance": {"proof": "official-code-vector", "source": "spec/fixtures/laravel-crypt.json, produced by PHP 8 Illuminate\\Encryption\\Encrypter"},
            "cases": cases,
        }),
    );
    let mut ser = Vec::new();
    let mut unser = Vec::new();
    for (name, value, text) in php {
        ser.push(json!({"id": format!("egypay.php.serialize.{name}"), "input": {"value": value}, "expected": {"serialized": text}}));
        unser.push(json!({"id": format!("egypay.php.unserialize.{name}"), "input": {"serialized": text}, "expected": {"value": value}}));
    }
    for (name, text) in [
        ("float", "d:1.5;"),
        ("negative", "i:-5;"),
        ("false", "b:0;"),
        ("bad_length", "s:5:\"abc\";"),
        ("trailing", "i:1;x"),
        ("object", "O:8:\"stdClass\":0:{}"),
    ] {
        let input = json!({"serialized": text});
        let expected = execute("php.unserialize", &input).await;
        unser.push(json!({"id": format!("egypay.php.unserialize.{name}"), "input": input, "expected": expected}));
    }
    write(
        "php/serialize.json",
        &json!({
            "format": "1", "suite": "egypay.php.serialize", "operation": "php.serialize", "profile": "extended",
            "notes": "PHP `serialize()` of the JSON values settings hold. String lengths are in bytes (UTF-8). Objects with string keys become arrays.",
            "provenance": {"proof": "official-code-vector", "source": "spec/fixtures/laravel-crypt.json (php_serialized)"},
            "cases": ser,
        }),
    );
    write(
        "php/unserialize.json",
        &json!({
            "format": "1", "suite": "egypay.php.unserialize", "operation": "php.unserialize", "profile": "extended",
            "notes": "PHP `unserialize()` into JSON: arrays with keys 0..n-1 in order become lists, others objects. Objects (`O:`), a wrong length or trailing bytes are refused (`config`).",
            "provenance": {"proof": "official-code-vector", "source": "spec/fixtures/laravel-crypt.json (php_serialized) + recorded refusals"},
            "cases": unser,
        }),
    );
}
