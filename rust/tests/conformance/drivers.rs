//! Driver suites: capabilities, the requests each operation sends and what it makes of the
//! provider's answer, webhooks, the single webhook URL and browser returns.
//!
//! Every case is executed by [`execute`], which both the runner (compare with `expected`) and
//! the extractor (write `expected`) call, so a recorded suite always reproduces.

use std::sync::Arc;

use egypay::gateway::IncomingRequest;
use egypay::keys::StaticKeyStore;
use egypay::{CardToken, CheckoutRequest, DriverConfig, Gateway, Money, PaymentRef, RefundRequest};
use laravel::time::Timestamp;
use serde_json::{Map, Value, json};

use crate::support::{self, Outcome, bytes, bytes_json, result_json, text};

/// The operations of this module.
pub const OPERATIONS: &[&str] = &[
    "gateway.capabilities",
    "gateway.checkout",
    "gateway.inquire",
    "gateway.refund",
    "gateway.void",
    "gateway.capture",
    "gateway.cancel",
    "gateway.complete",
    "gateway.charge_saved",
    "gateway.provider_methods",
    "gateway.parse_webhook",
    "gateway.verify_webhook",
    "gateway.claims_webhook",
    "gateway.verify_return",
];

/// Operations that call the provider over HTTP.
const HTTP: &[&str] = &[
    "gateway.checkout",
    "gateway.inquire",
    "gateway.refund",
    "gateway.void",
    "gateway.capture",
    "gateway.cancel",
    "gateway.complete",
    "gateway.charge_saved",
    "gateway.provider_methods",
];

/// The cargo feature a case needs that this build lacks.
pub fn missing_feature(operation: &str, case: &Value) -> Option<&'static str> {
    let input = &case["input"];
    if operation == "db.schema" {
        let engine = input["engine"].as_str().unwrap_or_default();
        return crate::schema::server(engine)
            .is_none()
            .then_some(match engine {
                "postgres" => "postgres (EGYPAY_TEST_POSTGRES_URL)",
                _ => "mysql (EGYPAY_TEST_MYSQL_URL)",
            });
    }
    let driver = input["config"]["driver"]
        .as_str()
        .or_else(|| input["driver"].as_str())
        .unwrap_or_default();
    if (driver == "paypal" || operation.starts_with("signature.paypal"))
        && !cfg!(feature = "paypal")
    {
        return Some("paypal");
    }
    if operation == "gateway.claims_webhook" && !cfg!(feature = "paypal") {
        return Some("paypal");
    }
    if OPERATIONS.contains(&operation) && !cfg!(feature = "sqlite") {
        return Some("sqlite");
    }
    None
}

/// Run one case.
pub async fn run(operation: &str, case: &Value) -> Outcome {
    let actual = execute(operation, &case["input"]).await;
    support::expect_eq(&actual, &case["expected"])
}

/// A built-in driver by name.
pub fn gateway(name: &str) -> Arc<dyn Gateway> {
    egypay::drivers::built_in()
        .into_iter()
        .find(|gateway| gateway.name() == name)
        .unwrap_or_else(|| panic!("no built-in driver {name}"))
}

/// A driver config from `{"name", "driver", "mode", "credentials", "options"}`.
pub fn config(value: &Value) -> DriverConfig {
    let driver = text(value, "driver");
    let mut config = DriverConfig::new(value["name"].as_str().unwrap_or(driver)).using(driver);
    if value["mode"] == "live" {
        config = config.mode(egypay::Mode::Live);
    }
    for (key, secret) in value["credentials"].as_object().into_iter().flatten() {
        config = config.credential(key, secret.as_str().expect("credential").to_owned());
    }
    for (key, option) in value["options"].as_object().into_iter().flatten() {
        config = config.option(key, option.as_str().expect("option"));
    }
    config
}

/// A config in the vector encoding (secrets exposed: they are test values).
pub fn config_json(config: &DriverConfig) -> Value {
    let credentials: Map<String, Value> = config
        .credentials
        .iter()
        .map(|(key, secret)| (key.clone(), json!(secret.expose())))
        .collect();
    json!({
        "name": config.name,
        "driver": config.driver,
        "mode": config.mode,
        "credentials": credentials,
        "options": config.options,
    })
}

/// An incoming request from `{"method", "headers", "query", "body"}`.
pub fn incoming(value: &Value) -> IncomingRequest {
    let body = value.get("body").map(bytes).unwrap_or_default();
    let mut request = IncomingRequest::post(body);
    request.method = value["method"].as_str().unwrap_or("POST").to_owned();
    for (name, header) in value["headers"].as_object().into_iter().flatten() {
        request = request.header(name, header.as_str().expect("header"));
    }
    for pair in value["query"].as_array().into_iter().flatten() {
        request = request.query_param(
            pair[0].as_str().expect("query name"),
            pair[1].as_str().expect("query value"),
        );
    }
    request
}

/// An incoming request in the vector encoding.
pub fn incoming_json(request: &IncomingRequest) -> Value {
    let query: Vec<Value> = request
        .query
        .iter()
        .map(|(name, value)| json!([name, value]))
        .collect();
    json!({
        "method": request.method,
        "headers": request.headers,
        "query": query,
        "body": bytes_json(&request.body),
    })
}

/// Headers the HTTP client adds on its own (not part of a driver's contract).
const CLIENT_HEADERS: &[&str] = &["user-agent", "content-length", "accept-encoding", "host"];

/// A request a driver sent, in the vector encoding. JSON bodies are compared as JSON (key order
/// and whitespace are not part of the contract), form bodies as ordered pairs.
pub fn sent_json(request: &laravel::http::client::Request) -> Value {
    let mut headers = Map::new();
    for (name, value) in request.headers() {
        let name = name.as_str().to_ascii_lowercase();
        if CLIENT_HEADERS.contains(&name.as_str()) {
            continue;
        }
        headers.insert(name, json!(value.to_str().unwrap_or_default()));
    }
    let body = request.body();
    let content_type = request.header("content-type").unwrap_or_default();
    let body = if body.is_empty() {
        Value::Null
    } else if content_type.contains("json")
        && let Ok(value) = serde_json::from_slice::<Value>(body)
    {
        json!({"json": value})
    } else if content_type.contains("x-www-form-urlencoded") {
        let pairs: Vec<Value> = form_urlencoded::parse(body)
            .map(|(name, value)| json!([name, value]))
            .collect();
        json!({"form": pairs})
    } else {
        bytes_json(body)
    };
    let mut out = json!({
        "method": request.method().as_str(),
        "url": request.url(),
        "headers": headers,
    });
    if !body.is_null() {
        out["body"] = body;
    }
    out
}

/// What a driver declares about itself.
pub fn capabilities(driver: &str) -> Value {
    let gateway = gateway(driver);
    let keys = gateway.config_keys();
    let mut capabilities = serde_json::to_value(gateway.capabilities()).expect("capabilities");
    for key in ["minimums", "granularity"] {
        if let Some(Value::Object(map)) = capabilities["currencies"].get_mut(key) {
            for value in map.values_mut() {
                *value = json!(value.to_string());
            }
        }
    }
    let ack = gateway.webhook_ack();
    json!({
        "name": gateway.name(),
        "config_keys": {
            "secrets": keys.secrets,
            "options": keys.options,
            "required": keys.required,
        },
        "capabilities": capabilities,
        "webhook_tolerance": gateway.webhook_tolerance().to_string(),
        "webhook_ack": {"status": ack.status.to_string(), "content_type": ack.content_type, "body": ack.body},
    })
}

/// The answers a provider gives: `[{"pattern", "fixture" | "json", "status"?}]`, first match wins.
fn fake(responses: &Value) -> laravel::http::client::HttpFake {
    let mut fake = laravel::http::client::fake().prevent_stray_requests();
    for response in responses.as_array().into_iter().flatten() {
        let body = if let Some(path) = response["fixture"].as_str() {
            let file = support::repo().join("spec/fixtures").join(path);
            serde_json::from_str::<Value>(
                &std::fs::read_to_string(&file).unwrap_or_else(|e| panic!("{path}: {e}")),
            )
            .expect("fixture JSON")
        } else {
            response["json"].clone()
        };
        let mut answer = laravel::http::client::response().json(body);
        if let Some(status) = response["status"].as_str() {
            answer = answer.status(status.parse::<u16>().expect("status"));
        }
        fake = fake.with(text(response, "pattern"), answer);
    }
    fake
}

/// Execute a case's input and return what `expected` must equal.
pub async fn execute(operation: &str, input: &Value) -> Value {
    match operation {
        "gateway.capabilities" => return capabilities(text(input, "driver")),
        "gateway.claims_webhook" => {
            let request = incoming(&input["request"]);
            let claimed: Vec<&str> = input["drivers"]
                .as_array()
                .expect("drivers")
                .iter()
                .map(|d| d.as_str().unwrap())
                .filter(|d| gateway(d).claims_webhook(&request))
                .collect();
            return json!({"claimed_by": claimed});
        }
        _ => {}
    }
    let app = support::app();
    if let Some(now) = input["now"].as_str() {
        app.travel_to(now.parse::<Timestamp>().expect("now"));
    }
    let operation = operation.to_owned();
    let input = input.clone();
    app.scope(async move || in_app(&operation, &input).await)
        .await
}

async fn in_app(operation: &str, input: &Value) -> Value {
    let config = config(&input["config"]);
    let gateway = gateway(&config.driver);
    match operation {
        "gateway.parse_webhook" => {
            return result_json(&gateway.parse_webhook(&config, &incoming(&input["request"])));
        }
        "gateway.verify_webhook" => {
            let mut keys = StaticKeyStore::new();
            for (url, path) in input["certificates"].as_object().into_iter().flatten() {
                let file = support::repo()
                    .join("spec/fixtures")
                    .join(path.as_str().unwrap());
                keys = keys.with(url, std::fs::read(file).expect("certificate"));
            }
            return result_json(
                &gateway
                    .verify_webhook(&config, &incoming(&input["request"]), &keys)
                    .await,
            );
        }
        "gateway.verify_return" => {
            return result_json(&gateway.verify_return(&config, &incoming(&input["request"])));
        }
        _ => {}
    }
    assert!(HTTP.contains(&operation), "unknown operation {operation}");
    let http = fake(&input["responses"]);
    let payment = || support::parse::<PaymentRef>(&input["payment"]);
    let result = match operation {
        "gateway.checkout" => result_json(
            &gateway
                .checkout(
                    &config,
                    &support::parse::<CheckoutRequest>(&input["request"]),
                )
                .await,
        ),
        "gateway.inquire" => result_json(&gateway.inquire(&config, &payment()).await),
        "gateway.refund" => result_json(
            &gateway
                .refund(
                    &config,
                    &payment(),
                    &support::parse::<RefundRequest>(&input["refund"]),
                )
                .await,
        ),
        "gateway.void" => result_json(&gateway.void(&config, &payment()).await),
        "gateway.capture" => result_json(
            &gateway
                .capture(
                    &config,
                    &payment(),
                    &support::parse::<Money>(&input["amount"]),
                )
                .await,
        ),
        "gateway.cancel" => result_json(&gateway.cancel(&config, &payment()).await),
        "gateway.complete" => result_json(&gateway.complete(&config, &payment()).await),
        "gateway.charge_saved" => result_json(
            &gateway
                .charge_saved(
                    &config,
                    &support::parse::<CheckoutRequest>(&input["request"]),
                    &support::parse::<CardToken>(&input["card"]),
                )
                .await,
        ),
        "gateway.provider_methods" => result_json(
            &gateway
                .provider_methods(&config, &support::parse::<Money>(&input["amount"]))
                .await,
        ),
        other => unreachable!("{other}"),
    };
    // PayPal's OAuth client-credentials call is left out: a port may cache the token for as long
    // as PayPal says it lives, so whether it is sent depends on what ran before.
    let requests: Vec<Value> = http
        .sent()
        .iter()
        .map(sent_json)
        .filter(|request| {
            !request["url"]
                .as_str()
                .is_some_and(|url| url.ends_with("/v1/oauth2/token"))
        })
        .collect();
    let mut out = result;
    out["requests"] = json!(requests);
    out
}

/// A webhook verdict without the parsed event (for the extractor's mutation checks).
pub fn verdict(value: &Value) -> &str {
    if value.get("result").is_some() {
        "verified"
    } else {
        value["error"].as_str().unwrap_or("?")
    }
}
