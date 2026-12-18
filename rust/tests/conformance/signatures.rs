//! Known-answer signature suites (`signature.<provider>`) and status maps
//! (`status_map.<provider>`): each case names a public function in `input.function`; the runner
//! calls it and compares every output against `expected`, key for key. Stripe and PayPal live in
//! `routing.rs`.

use std::collections::BTreeMap;

use egypay::drivers::{
    fawaterak, fawry, geidea, kashier, myfatoorah, opay, paymob, paysky, paytabs, xpay,
};
use egypay::signature as sig;
use egypay::{Item, PaymentRef, PaymentStatus};
use serde_json::{Map, Value, json};

use crate::support::{Outcome, bytes, error_code, money};

/// The operations this module runs.
pub const OPERATIONS: &[&str] = &[
    "signature.primitives",
    "signature.paymob",
    "signature.kashier",
    "signature.fawry",
    "signature.geidea",
    "signature.paysky",
    "signature.opay",
    "signature.fawaterak",
    "signature.paytabs",
    "signature.xpay",
    "signature.myfatoorah",
    "status_map.paymob",
    "status_map.kashier",
    "status_map.fawry",
    "status_map.geidea",
    "status_map.opay",
    "status_map.paytabs",
    "status_map.xpay",
    "status_map.myfatoorah",
];

/// What a function produced: output name → value, or a crate error.
type Produced = Result<Map<String, Value>, egypay::Error>;

/// Run one case.
pub fn run(operation: &str, case: &Value) -> Outcome {
    let input = &case["input"];
    let function = input["function"]
        .as_str()
        .ok_or("`input.function` is missing")?;
    let actual = match call(operation, function, input)? {
        Ok(outputs) => outputs,
        Err(error) => Map::from_iter([("error".to_owned(), json!(error_code(&error)))]),
    };
    compare(&case["expected"], &actual)
}

/// Every expected key must be produced with the same value, and nothing else may be produced.
fn compare(expected: &Value, actual: &Map<String, Value>) -> Outcome {
    let expected = expected
        .as_object()
        .filter(|map| !map.is_empty())
        .ok_or("`expected` must be a non-empty object")?;
    let mut problems = Vec::new();
    for (key, want) in expected {
        match actual.get(key) {
            Some(got) if got == want => {}
            Some(got) => problems.push(format!("{key}: expected {want}\n     got {got}")),
            None => problems.push(format!("{key}: expected {want}, not produced")),
        }
    }
    for (key, got) in actual {
        if !expected.contains_key(key) {
            problems.push(format!("{key}: produced {got}, not in `expected`"));
        }
    }
    if problems.is_empty() {
        Ok(())
    } else {
        Err(problems.join("\n"))
    }
}

fn arg<'a>(input: &'a Value, key: &str) -> Result<&'a str, String> {
    input[key]
        .as_str()
        .ok_or_else(|| format!("`input.{key}` must be a string"))
}

fn object(input: &Value, key: &str) -> Result<BTreeMap<String, String>, String> {
    input[key]
        .as_object()
        .ok_or_else(|| format!("`input.{key}` must be an object"))?
        .iter()
        .map(|(name, value)| {
            value
                .as_str()
                .map(|text| (name.clone(), text.to_owned()))
                .ok_or_else(|| format!("`input.{key}.{name}` must be a string"))
        })
        .collect()
}

fn key(input: &Value) -> Option<&str> {
    input.get("key").and_then(Value::as_str)
}

fn status(status: PaymentStatus) -> Value {
    serde_json::to_value(status).expect("statuses serialize")
}

/// `{"message": …}`, plus `{"signature": sign(key, message)}` when the case gives a key.
fn signed(message: String, input: &Value, sign: fn(&[u8], &[u8]) -> String) -> Produced {
    let mut out = Map::new();
    if let Some(key) = key(input) {
        out.insert(
            "signature".into(),
            json!(sign(key.as_bytes(), message.as_bytes())),
        );
    }
    out.insert("message".into(), json!(message));
    Ok(out)
}

fn one(name: &str, value: Value) -> Produced {
    Ok(Map::from_iter([(name.to_owned(), value)]))
}

fn call(operation: &str, function: &str, input: &Value) -> Result<Produced, String> {
    match operation.split_once('.') {
        Some(("signature", provider)) => signature(provider, function, input),
        Some(("status_map", provider)) => status_map(provider, function, input),
        _ => Err(format!(
            "`{operation}` is not a signature or status_map operation"
        )),
    }
    .map_err(|error| format!("{operation}: {error}"))
}

fn signature(provider: &str, function: &str, input: &Value) -> Result<Produced, String> {
    Ok(match (provider, function) {
        ("primitives", _) => primitive(function, input)?,

        ("paymob", "transaction_hmac_string") => signed(
            paymob::transaction_hmac_string(&input["obj"]),
            input,
            sig::hmac_sha512_hex,
        ),
        ("paymob", "return_hmac_string") => signed(
            paymob::return_hmac_string(&object(input, "query")?),
            input,
            sig::hmac_sha512_hex,
        ),

        ("kashier", "order_hash") => one(
            "signature",
            json!(kashier::order_hash(
                arg(input, "api_key")?,
                arg(input, "merchant_id")?,
                arg(input, "order")?,
                arg(input, "amount")?,
                arg(input, "currency")?,
                input.get("customer_reference").and_then(Value::as_str),
            )),
        ),
        ("kashier", "tokenization_hash") => one(
            "signature",
            json!(kashier::tokenization_hash(
                arg(input, "api_key")?,
                arg(input, "merchant_id")?,
                arg(input, "customer_reference")?,
            )),
        ),
        ("kashier", "webhook_signature_string") => signed(
            kashier::webhook_signature_string(&input["data"]),
            input,
            sig::hmac_sha256_hex,
        ),

        ("fawry", "notification_string") => one(
            "message",
            json!(fawry::notification_string(&input["payload"])),
        ),
        ("fawry", "checkout_string") => {
            let items = input["items"]
                .as_array()
                .ok_or("`input.items` must be an array")?
                .iter()
                .map(|item| {
                    Ok(Item::new(
                        arg(item, "id")?,
                        arg(item, "name")?,
                        money(&item["unit_price"]),
                        item["quantity"]
                            .as_u64()
                            .and_then(|q| u32::try_from(q).ok())
                            .ok_or("`quantity` must be a small integer")?,
                    ))
                })
                .collect::<Result<Vec<_>, String>>()?;
            one(
                "message",
                json!(fawry::checkout_string(
                    arg(input, "merchant_code")?,
                    arg(input, "reference")?,
                    arg(input, "profile")?,
                    arg(input, "return_url")?,
                    &items,
                )),
            )
        }

        ("geidea", "session_signature") => one(
            "signature",
            json!(geidea::session_signature(
                arg(input, "api_password")?,
                arg(input, "public_key")?,
                arg(input, "amount")?,
                arg(input, "currency")?,
                arg(input, "reference")?,
                arg(input, "timestamp")?,
            )),
        ),
        ("geidea", "callback_string") => signed(
            geidea::callback_string(
                arg(input, "public_key")?,
                &input["order"],
                arg(input, "timestamp")?,
            ),
            input,
            sig::hmac_sha256_base64,
        ),

        ("paysky", "secure_hash") => {
            paysky::secure_hash(arg(input, "secret_hex")?, &object(input, "fields")?)
                .map(|hash| Map::from_iter([("signature".to_owned(), json!(hash))]))
        }

        ("opay", "callback_string") => signed(
            opay::callback_string(&input["payload"]),
            input,
            sig::hmac_sha3_512_hex,
        ),
        ("opay", "sorted") => one(
            "json",
            json!(serde_json::to_string(&opay::sorted(&input["value"])).expect("serializable")),
        ),

        ("fawaterak", "paid_hash_string") => signed(
            fawaterak::paid_hash_string(
                arg(input, "invoice_id")?,
                arg(input, "invoice_key")?,
                arg(input, "payment_method")?,
            ),
            input,
            sig::hmac_sha256_hex,
        ),
        ("fawaterak", "expiry_hash_string") => signed(
            fawaterak::expiry_hash_string(
                arg(input, "reference_id")?,
                arg(input, "payment_method")?,
            ),
            input,
            sig::hmac_sha256_hex,
        ),

        ("paytabs", "return_string") => signed(
            paytabs::return_string(&object(input, "fields")?),
            input,
            sig::hmac_sha256_hex,
        ),
        ("paytabs", "ipn") => one(
            "signature",
            json!(sig::hmac_sha256_hex(
                arg(input, "key")?.as_bytes(),
                &bytes(&input["body"])
            )),
        ),

        ("xpay", "signature_header") => one(
            "header",
            json!(xpay::signature_header(
                arg(input, "secret")?,
                arg(input, "timestamp")?
                    .parse()
                    .map_err(|_| "`timestamp` must be an integer")?,
                &bytes(&input["body"]),
            )),
        ),
        ("xpay", "signed_payload") => one(
            "payload",
            json!(
                String::from_utf8(xpay::signed_payload(
                    arg(input, "timestamp")?,
                    &bytes(&input["body"])
                ))
                .map_err(|_| "the signed payload is not UTF-8")?
            ),
        ),
        ("xpay", "parse_signature_header") => one(
            "parsed",
            xpay::parse_signature_header(arg(input, "header")?)
                .map_or(Value::Null, |(t, v1)| json!({"timestamp": t, "v1": v1})),
        ),

        ("myfatoorah", "webhook_signature") => {
            let code = input["code"]
                .as_i64()
                .ok_or("`input.code` must be an integer")?;
            let data = &input["data"];
            let mut out = Map::new();
            out.insert(
                "message".into(),
                json!(myfatoorah::webhook_signature_string(code, data)),
            );
            if let Some(key) = key(input) {
                out.insert(
                    "signature".into(),
                    json!(myfatoorah::webhook_signature(key, code, data)),
                );
            }
            Ok(out)
        }

        _ => return Err(format!("no function `{function}`")),
    })
}

fn status_map(provider: &str, function: &str, input: &Value) -> Result<Produced, String> {
    Ok(match (provider, function) {
        ("paymob", "transaction_status") => {
            let (normalised, raw) = paymob::transaction_status(&input["obj"]);
            Ok(Map::from_iter([
                ("status".to_owned(), status(normalised)),
                ("raw".to_owned(), json!(raw)),
            ]))
        }
        ("kashier", "status_of") => one("status", status(kashier::status_of(arg(input, "raw")?))),
        ("kashier", "operation_status") => one(
            "operation_status",
            serde_json::to_value(kashier::operation_status(&input["body"])).expect("serializable"),
        ),
        ("fawry", "status_of") => one("status", status(fawry::status_of(arg(input, "raw")?))),
        ("geidea", "status_of") => {
            let (normalised, raw) = geidea::status_of(&input["order"]);
            Ok(Map::from_iter([
                ("status".to_owned(), status(normalised)),
                ("raw".to_owned(), json!(raw)),
            ]))
        }
        ("opay", "status_of") => one("status", status(opay::status_of(arg(input, "raw")?))),
        ("paytabs", "status_of") => one(
            "status",
            status(paytabs::status_of(
                arg(input, "response_status")?,
                arg(input, "tran_type")?,
            )),
        ),
        ("xpay", "session_status") => one(
            "status",
            status(xpay::session_status(
                arg(input, "status")?,
                arg(input, "payment_status")?,
            )),
        ),

        ("myfatoorah", "invoice_inquiry") => {
            let mut payment = PaymentRef::new(arg(input, "reference")?, money(&input["amount"]));
            if let Some(stored) = input.get("provider_reference").and_then(Value::as_str) {
                payment = payment.provider_reference(stored);
            }
            myfatoorah::invoice_inquiry("myfatoorah", &input["invoice"], &payment).map(|inquiry| {
                Map::from_iter([
                    ("status".to_owned(), status(inquiry.status)),
                    ("raw".to_owned(), json!(inquiry.raw_status)),
                ])
            })
        }
        _ => return Err(format!("no function `{function}`")),
    })
}

fn primitive(function: &str, input: &Value) -> Result<Produced, String> {
    let hmac = |f: fn(&[u8], &[u8]) -> String| {
        one(
            "output",
            json!(f(&bytes(&input["key"]), &bytes(&input["message"]))),
        )
    };
    Ok(match function {
        "hmac_sha256_hex" => hmac(sig::hmac_sha256_hex),
        "hmac_sha256_base64" => hmac(sig::hmac_sha256_base64),
        "hmac_sha512_hex" => hmac(sig::hmac_sha512_hex),
        "hmac_sha3_512_hex" => hmac(sig::hmac_sha3_512_hex),
        "sha256_hex" => one("output", json!(sig::sha256_hex(&bytes(&input["message"])))),
        "constant_time_eq" => one(
            "equal",
            json!(sig::constant_time_eq(
                &bytes(&input["left"]),
                &bytes(&input["right"])
            )),
        ),
        "hex_eq" => one(
            "equal",
            json!(sig::hex_eq(arg(input, "left")?, arg(input, "right")?)),
        ),
        "exact_eq" => one(
            "equal",
            json!(sig::exact_eq(arg(input, "left")?, arg(input, "right")?)),
        ),
        "rfc3986" => one("output", json!(sig::rfc3986(arg(input, "text")?))),
        "php_urlencode" => one("output", json!(sig::php_urlencode(arg(input, "text")?))),
        other => return Err(format!("no function `{other}`")),
    })
}
