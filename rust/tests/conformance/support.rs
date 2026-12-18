//! Shared helpers: the vector encoding (amounts as decimal strings, bytes as base64 or UTF-8),
//! error codes and the test application.

#![allow(dead_code)]

use std::path::PathBuf;

use base64::Engine as _;
use egypay::{Currency, Error, Money};
use laravel::Application;
use serde_json::{Map, Value, json};

/// The case outcome: `Err` carries the failure message.
pub type Outcome = Result<(), String>;

/// The repository root (the crate lives in `rust/`).
pub fn repo() -> PathBuf {
    PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("..")
}

/// `spec/vectors`.
pub fn vectors_dir() -> PathBuf {
    repo().join("spec/vectors")
}

/// Where reports go: `$CARGO_TARGET_DIR/conformance` or `rust/target/conformance`.
pub fn report_dir() -> PathBuf {
    std::env::var_os("CARGO_TARGET_DIR")
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("target"))
        .join("conformance")
}

/// A test application on SQLite in memory with a memory cache and the sync queue.
pub fn app() -> Application {
    Application::configure()
        .for_testing(env!("CARGO_MANIFEST_DIR"))
        .with_envs([
            ("DB_CONNECTION", "sqlite"),
            ("DATABASE_URL", "sqlite::memory:"),
            ("CACHE_STORE", "memory"),
            ("QUEUE_CONNECTION", "sync"),
            ("SESSION_DRIVER", "memory"),
            (
                "APP_KEY",
                "base64:KioqKioqKioqKioqKioqKhcXFxcXFxcXFxcXFxcXFxc=",
            ),
        ])
        .create()
}

/// `{"minor": "15025", "currency": "EGP"}`.
pub fn money_json(money: &Money) -> Value {
    json!({"minor": money.minor.to_string(), "currency": money.currency.code()})
}

/// A money value from the vector encoding (minor as a string or a number).
pub fn money(value: &Value) -> Money {
    let minor = match &value["minor"] {
        Value::String(text) => text.parse().expect("minor"),
        Value::Number(number) => number.as_i64().expect("minor"),
        other => panic!("minor: {other}"),
    };
    Money::new(
        minor,
        Currency::new(value["currency"].as_str().expect("currency")).expect("currency"),
    )
}

fn is_money(map: &Map<String, Value>) -> bool {
    map.len() == 2 && map.contains_key("minor") && map.get("currency").is_some_and(Value::is_string)
}

/// Rust serde JSON → the vector encoding: every money object's `minor` becomes a string, and the
/// redacted provider payloads (`raw`, `raw_request`, `raw_response`) are dropped (the requests a
/// driver sends are pinned separately, and redaction has its own suite).
pub fn to_vector(value: Value) -> Value {
    match value {
        Value::Object(mut map) => {
            for key in ["raw", "raw_request", "raw_response"] {
                map.remove(key);
            }
            if is_money(&map) {
                if let Some(Value::Number(number)) = map.get("minor") {
                    let text = number.to_string();
                    map.insert("minor".into(), Value::String(text));
                }
                return Value::Object(map);
            }
            Value::Object(map.into_iter().map(|(k, v)| (k, to_vector(v))).collect())
        }
        Value::Array(items) => Value::Array(items.into_iter().map(to_vector).collect()),
        other => other,
    }
}

/// The vector encoding → Rust serde JSON (money `minor` back to a number).
pub fn from_vector(value: &Value) -> Value {
    match value {
        Value::Object(map) => {
            if is_money(map)
                && let Some(Value::String(text)) = map.get("minor")
            {
                let mut out = map.clone();
                out.insert(
                    "minor".into(),
                    json!(text.parse::<i64>().expect("minor is an integer")),
                );
                return Value::Object(out);
            }
            Value::Object(
                map.iter()
                    .map(|(k, v)| (k.clone(), from_vector(v)))
                    .collect(),
            )
        }
        Value::Array(items) => Value::Array(items.iter().map(from_vector).collect()),
        other => other.clone(),
    }
}

/// Deserialize a vector value into a Rust type.
pub fn parse<T: serde::de::DeserializeOwned>(value: &Value) -> T {
    serde_json::from_value(from_vector(value)).unwrap_or_else(|e| panic!("{e}: {value}"))
}

/// Serialize a Rust value into the vector encoding.
pub fn encode<T: serde::Serialize>(value: &T) -> Value {
    to_vector(serde_json::to_value(value).expect("serializable"))
}

/// The closed error vocabulary (`spec/behaviour/errors.md`).
pub fn error_code(error: &Error) -> String {
    match error {
        Error::UnknownDriver(_) => "unknown_driver".into(),
        Error::NotConfigured { .. } => "not_configured".into(),
        Error::InvalidRequest(_) => "invalid_request".into(),
        Error::Unsupported { .. } => "unsupported".into(),
        Error::Provider { .. } => "provider".into(),
        Error::Http { .. } => "http".into(),
        Error::CircuitOpen { .. } => "circuit_open".into(),
        Error::Unavailable { .. } => "unavailable".into(),
        Error::Decode { .. } => "decode".into(),
        Error::MissingSignature { .. } => "missing_signature".into(),
        Error::InvalidSignature { .. } => "invalid_signature".into(),
        Error::StaleCallback { .. } => "stale_callback".into(),
        Error::NotFound(_) => "not_found".into(),
        Error::IdempotencyConflict(_) => "idempotency_conflict".into(),
        Error::RefundExceedsPaid { .. } => "refund_exceeds_paid".into(),
        Error::InvalidState { .. } => "invalid_state".into(),
        Error::Config(_) => "config".into(),
        Error::Fx { code } => format!("fx:{code}"),
        Error::NotAllowed { .. } => "not_allowed".into(),
        Error::NoGateway => "no_gateway".into(),
        Error::Framework(_) => "framework".into(),
        Error::Database { .. } => "database".into(),
        _ => "other".into(),
    }
}

/// `{"error": code}` with the details a port needs to match (the driver's missing key, the
/// unsupported operation, the provider's HTTP status).
pub fn error_json(error: &Error) -> Value {
    let mut out = json!({"error": error_code(error)});
    match error {
        Error::NotConfigured { missing, .. } => out["missing"] = json!(missing),
        Error::Unsupported { operation, .. } => out["operation"] = json!(operation.to_string()),
        Error::Provider { status, .. } => out["status"] = json!(status),
        _ => {}
    }
    out
}

/// A result as `{"result": …}` or `{"error": …}`.
pub fn result_json<T: serde::Serialize>(result: &egypay::Result<T>) -> Value {
    match result {
        Ok(value) => json!({"result": encode(value)}),
        Err(error) => error_json(error),
    }
}

/// Bytes from `{"base64": …}` or `{"utf8": …}` (or a bare base64 string, the 0.3.0 encoding).
pub fn bytes(value: &Value) -> Vec<u8> {
    match value {
        Value::String(text) => base64::engine::general_purpose::STANDARD
            .decode(text)
            .expect("base64"),
        Value::Object(map) => {
            if let Some(Value::String(text)) = map.get("utf8") {
                text.as_bytes().to_vec()
            } else if let Some(Value::String(text)) = map.get("base64") {
                base64::engine::general_purpose::STANDARD
                    .decode(text)
                    .expect("base64")
            } else {
                panic!("bytes need `utf8` or `base64`: {value}")
            }
        }
        other => panic!("bytes: {other}"),
    }
}

/// Bytes in the vector encoding: `utf8` when they are valid UTF-8, `base64` otherwise.
pub fn bytes_json(bytes: &[u8]) -> Value {
    match std::str::from_utf8(bytes) {
        Ok(text) => json!({"utf8": text}),
        Err(_) => json!({"base64": base64::engine::general_purpose::STANDARD.encode(bytes)}),
    }
}

/// Compare `actual` with the case's `expected` exactly.
pub fn expect_eq(actual: &Value, expected: &Value) -> Outcome {
    if actual == expected {
        Ok(())
    } else {
        Err(format!("expected {expected}\n     got {actual}"))
    }
}

/// A string field of a JSON object.
pub fn text<'a>(value: &'a Value, key: &str) -> &'a str {
    value[key]
        .as_str()
        .unwrap_or_else(|| panic!("`{key}` is not a string in {value}"))
}

/// A decimal-string integer field.
pub fn int(value: &Value, key: &str) -> i64 {
    match &value[key] {
        Value::String(text) => text.parse().unwrap_or_else(|_| panic!("{key}: {text}")),
        Value::Number(number) => number.as_i64().expect("integer"),
        other => panic!("`{key}` is not an integer: {other}"),
    }
}
