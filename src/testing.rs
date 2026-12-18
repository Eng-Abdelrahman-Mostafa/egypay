//! Testing utilities: signed webhooks for every driver, recorded provider responses replayed
//! through the framework's HTTP fake, and the [`FakeGateway`](crate::drivers::fake::FakeGateway).
//!
//! The fixtures in `fixtures/` are built from each provider's published API documentation and
//! samples, not recorded from live traffic: they pin the shapes the drivers parse. Fixtures with
//! no URL pattern (webhook bodies, PayTabs' follow-up answer, which shares the hosted-page URL)
//! are read with [`fixture`] and answered by hand.
//!
//! ```no_run
//! # async fn test() -> egypay::Result<()> {
//! use egypay::testing;
//! use egypay::DriverConfig;
//! use serde_json::json;
//!
//! // Every request to Paymob answers with the recorded responses in `fixtures/paymob`.
//! let _http = testing::fake_provider("paymob");
//!
//! // A Paymob webhook signed the way Paymob signs it.
//! let config = DriverConfig::new("paymob").credential("hmac_secret", "test-hmac");
//! let request = testing::signed_webhook(&config, &testing::fixture("paymob/webhook_paid.json").unwrap())?;
//! # let _ = request; Ok(()) }
//! ```

use serde_json::Value;

use crate::config::DriverConfig;
use crate::drivers;
use crate::error::{Error, Result};
use crate::gateway::IncomingRequest;
use crate::signature::{
    hmac_sha3_512_hex, hmac_sha256_base64, hmac_sha256_hex, hmac_sha512_hex, sha256_hex,
};

macro_rules! fixtures {
    ($($path:literal => $pattern:literal),* $(,)?) => {
        /// Every fixture: (path, URL pattern it answers in [`fake_provider`], body). More specific
        /// patterns come first: the first matching pattern answers.
        pub const FIXTURES: &[(&str, &str, &str)] = &[
            $(($path, $pattern, include_str!(concat!("../fixtures/", $path)))),*
        ];
    };
}

fixtures! {
    "paymob/auth_tokens.json" => "*/api/auth/tokens",
    "paymob/intention.json" => "*/v1/intention/",
    "paymob/transaction_inquiry.json" => "*/api/ecommerce/orders/transaction_inquiry",
    "paymob/orders.json" => "*/api/ecommerce/orders",
    "paymob/payment_keys.json" => "*/api/acceptance/payment_keys",
    "paymob/pay.json" => "*/api/acceptance/payments/pay",
    "paymob/refund.json" => "*/api/acceptance/void_refund/refund",
    "paymob/void.json" => "*/api/acceptance/void_refund/void",
    "paymob/webhook_paid.json" => "",
    "fawry/charge.json" => "*/ECommerceWeb/Fawry/payments/charge",
    "fawry/status.json" => "*/ECommerceWeb/Fawry/payments/status/v2*",
    "fawry/refund.json" => "*/ECommerceWeb/Fawry/payments/refund",
    "fawry/cancel.json" => "*/ECommerceWeb/api/orders/cancel-unpaid-order",
    "fawry/init.json" => "*/fawrypay-api/api/payments/init",
    "fawry/webhook_paid.json" => "",
    "kashier/session_payment.json" => "*/v3/payment/sessions/*/payment",
    "kashier/session.json" => "*/v3/payment/sessions",
    "kashier/refund.json" => "*/v3/orders/*",
    "kashier/pay_with_token.json" => "*/v3/orders",
    "kashier/transactions.json" => "*/v2/aggregator/transactions*",
    "kashier/cards_customer.json" => "*/v3/cards/customer*",
    "kashier/webhook_paid.json" => "",
    "geidea/session.json" => "*/payment-intent/api/v2/direct/session",
    "geidea/order.json" => "*/pgw/api/v1/direct/order/*",
    "geidea/refund.json" => "*/pgw/api/v2/direct/refund",
    "geidea/void.json" => "*/pgw/api/v3/direct/void",
    "geidea/cancel.json" => "*/pgw/api/v1/direct/cancel",
    "geidea/webhook_paid.json" => "",
    "paysky/filter_transactions.json" => "*/FilterTransactions*",
    "paysky/webhook_paid.json" => "",
    "opay/create.json" => "*/api/v1/international/cashier/create",
    "opay/status.json" => "*/api/v1/international/cashier/status",
    "opay/refund.json" => "*/api/v1/international/payment/refund/create",
    "opay/webhook_paid.json" => "",
    "fawaterak/invoice_init_pay.json" => "*/api/v2/invoiceInitPay",
    "fawaterak/invoice_data.json" => "*/api/v2/getInvoiceData/*",
    "fawaterak/webhook_paid.json" => "",
    "paytabs/request.json" => "*/payment/request",
    "paytabs/query.json" => "*/payment/query",
    "paytabs/follow_up.json" => "",
    "paytabs/webhook_paid.json" => "",
    "xpay/checkout_session_paid.json" => "*/checkout/sessions/*",
    "xpay/checkout_session.json" => "*/checkout/sessions",
    "xpay/refund.json" => "*/refunds",
    "xpay/cancel.json" => "*/payment-intents/*/cancel",
    "xpay/webhook_paid.json" => "",
    "myfatoorah/payment.json" => "*/v3/payments",
    "myfatoorah/invoice.json" => "*/v3/invoices/*",
    "myfatoorah/refund.json" => "*/v3/refunds",
    "myfatoorah/initiate_payment.json" => "*/v2/InitiatePayment",
    "myfatoorah/refund_status.json" => "*/v2/GetRefundStatus",
    "myfatoorah/webhook_paid.json" => "",
    "myfatoorah/webhook_refund.json" => "",
    "stripe/payment_intent_cancel.json" => "*/v1/payment_intents/*/cancel",
    "stripe/payment_intent.json" => "*/v1/payment_intents",
    "stripe/checkout_session_paid.json" => "*/v1/checkout/sessions/*",
    "stripe/checkout_session.json" => "*/v1/checkout/sessions",
    "stripe/refund.json" => "*/v1/refunds",
    "stripe/webhook_paid.json" => "",
    "stripe/webhook_dispute.json" => "",
    "paypal/oauth_token.json" => "*/v1/oauth2/token",
    "paypal/order_capture.json" => "*/v2/checkout/orders/*/capture",
    "paypal/order.json" => "*/v2/checkout/orders/*",
    "paypal/order_create.json" => "*/v2/checkout/orders",
    "paypal/refund.json" => "*/v2/payments/captures/*/refund",
}

/// The certificate URL of the PayPal conformance vector.
pub const PAYPAL_TEST_CERT_URL: &str =
    "https://api.sandbox.paypal.com/v1/notifications/certs/CERT-egypay-test";

/// The self-signed test certificate the PayPal conformance vector is signed for (not PayPal's).
pub const PAYPAL_TEST_CERT: &str = include_str!("../spec/fixtures/paypal/test-cert.pem");

/// The webhook id the PayPal conformance vector is signed for.
pub const PAYPAL_TEST_WEBHOOK_ID: &str = "1JE4291016473214C";

/// The reference the PayPal conformance vector's capture carries (`custom_id`), for order
/// `5O190127TN364715T`, USD 20.73.
pub const PAYPAL_TEST_REFERENCE: &str = "pay_ABCDEFGHJKMNPQRSTVWXYZ23";

/// A key store serving [`PAYPAL_TEST_CERT`] at [`PAYPAL_TEST_CERT_URL`]: install it with
/// [`Egypay::set_key_store`](crate::Egypay::set_key_store) to accept
/// [`paypal_delivery`].
#[must_use]
pub fn paypal_test_keys() -> crate::keys::StaticKeyStore {
    crate::keys::StaticKeyStore::new().with(PAYPAL_TEST_CERT_URL, PAYPAL_TEST_CERT.as_bytes())
}

/// A PayPal delivery signed once for [`PAYPAL_TEST_CERT`], byte for byte:
/// `capture_completed` (the conformance vector's `PAYMENT.CAPTURE.COMPLETED`, USD 20.73),
/// `order_approved`, `capture_refunded` (USD 5.00) and `capture_reversed`, all for
/// [`PAYPAL_TEST_REFERENCE`], order `5O190127TN364715T`, capture `2GG279541U471931P`. PayPal signs
/// with its private key, which no test has, so these were signed once and their key discarded;
/// their transmission time is fixed, so set the driver's `webhook_tolerance` to `0`. To sign
/// your own deliveries, use your own test key and certificate with [`sign_paypal_webhook`].
#[must_use]
pub fn paypal_delivery(name: &str) -> Option<IncomingRequest> {
    let deliveries: Value =
        serde_json::from_str(include_str!("../spec/fixtures/paypal/deliveries.json")).ok()?;
    let delivery = deliveries.pointer(&format!("/deliveries/{name}"))?;
    let mut request = IncomingRequest::post(delivery["body"].as_str()?.as_bytes().to_vec())
        .header("content-type", "application/json");
    for (header, value) in delivery["headers"].as_object()? {
        request = request.header(header, value.as_str()?);
    }
    Some(request)
}

/// Sign `body` the way PayPal signs a webhook, with your own test key (`pkcs8_der`: an RSA
/// private key in PKCS#8 DER, e.g. from `openssl pkcs8 -topk8 -nocrypt -outform DER`), for
/// `webhook_id`, naming `cert_url` as the certificate. Serve the matching certificate at
/// `cert_url` with a [`StaticKeyStore`](crate::keys::StaticKeyStore) and allow its host with the
/// driver's `cert_hosts` option.
///
/// # Errors
///
/// [`Error::Config`] when the key can't be read.
#[cfg(feature = "paypal")]
pub fn sign_paypal_webhook(
    pkcs8_der: &[u8],
    cert_url: &str,
    webhook_id: &str,
    transmission_id: &str,
    transmission_time: &str,
    body: &[u8],
) -> Result<IncomingRequest> {
    use base64::Engine as _;
    let key = ring::signature::RsaKeyPair::from_pkcs8(pkcs8_der)
        .map_err(|error| Error::Config(format!("not an RSA PKCS#8 key: {error}")))?;
    let message =
        drivers::paypal::signed_message(transmission_id, transmission_time, webhook_id, body);
    let mut signature = vec![0; key.public().modulus_len()];
    key.sign(
        &ring::signature::RSA_PKCS1_SHA256,
        &ring::rand::SystemRandom::new(),
        message.as_bytes(),
        &mut signature,
    )
    .map_err(|_| Error::Config("signing failed".into()))?;
    Ok(IncomingRequest::post(body.to_vec())
        .header("content-type", "application/json")
        .header("paypal-transmission-id", transmission_id)
        .header("paypal-transmission-time", transmission_time)
        .header(
            "paypal-transmission-sig",
            base64::engine::general_purpose::STANDARD.encode(signature),
        )
        .header("paypal-cert-url", cert_url)
        .header("paypal-auth-algo", drivers::paypal::AUTH_ALGO))
}

/// A recorded fixture by path (`paymob/intention.json`), parsed.
#[must_use]
pub fn fixture(path: &str) -> Option<Value> {
    FIXTURES
        .iter()
        .find(|(name, _, _)| *name == path)
        .and_then(|(_, _, body)| serde_json::from_str(body).ok())
}

/// Answer the provider's API with its recorded fixtures through `laravel::http::client::fake()`.
/// Keep the returned handle alive for the test (dropping it removes the fake); use it to assert
/// what was sent. Requests that match no fixture fail (stray requests are prevented).
/// `paymob_legacy` answers from the `paymob` fixtures.
///
/// # Panics
///
/// Outside an application scope, as `laravel::http::client::fake` does.
pub fn fake_provider(provider: &str) -> laravel::http::client::HttpFake {
    let mut fake = laravel::http::client::fake().prevent_stray_requests();
    // The legacy Paymob API shares the host, the token and the inquiry with the Intention API.
    let folder = if provider == "paymob_legacy" {
        "paymob"
    } else {
        provider
    };
    let prefix = format!("{folder}/");
    for (path, pattern, body) in FIXTURES {
        if pattern.is_empty() || !path.starts_with(&prefix) {
            continue;
        }
        let value: Value = serde_json::from_str(body).unwrap_or(Value::Null);
        fake = fake.with(pattern, laravel::http::client::response().json(value));
    }
    fake
}

/// Sign `payload` the way the config's driver signs webhooks, and wrap it in the request the
/// provider would send. The payload is the provider's own webhook body (see the
/// `*/webhook_paid.json` fixtures); signature fields already in it are replaced.
///
/// # Errors
///
/// [`Error::NotConfigured`] when the config lacks the signing secret, [`Error::Config`] for a
/// driver without a signing helper.
pub fn signed_webhook(config: &DriverConfig, payload: &Value) -> Result<IncomingRequest> {
    let secret = |key: &str| config.secret(key).map(|s| s.expose().to_owned());
    let json_post = |body: &Value| {
        IncomingRequest::post(body.to_string().into_bytes())
            .header("content-type", "application/json")
    };
    match config.driver.as_str() {
        "fake" => Ok(drivers::fake::FakeGateway::webhook(
            &secret("secret")?,
            payload,
        )),
        "paymob" | "paymob_legacy" => {
            let obj = payload
                .get("obj")
                .ok_or_else(|| Error::InvalidRequest("a Paymob webhook needs `obj`".into()))?;
            let hmac = hmac_sha512_hex(
                secret("hmac_secret")?.as_bytes(),
                drivers::paymob::transaction_hmac_string(obj).as_bytes(),
            );
            Ok(json_post(payload).query_param("hmac", hmac))
        }
        "fawry" => {
            let mut body = payload.clone();
            let signature = sha256_hex(
                format!(
                    "{}{}",
                    drivers::fawry::notification_string(&body),
                    secret("secure_key")?
                )
                .as_bytes(),
            );
            body["messageSignature"] = Value::String(signature);
            Ok(json_post(&body))
        }
        "kashier" => {
            let data = payload
                .get("data")
                .ok_or_else(|| Error::InvalidRequest("a Kashier webhook needs `data`".into()))?;
            let signature = hmac_sha256_hex(
                secret("api_key")?.as_bytes(),
                drivers::kashier::webhook_signature_string(data).as_bytes(),
            );
            Ok(json_post(payload).header(drivers::kashier::SIGNATURE_HEADER, signature))
        }
        "geidea" => {
            let mut body = payload.clone();
            let order = body
                .get("order")
                .cloned()
                .ok_or_else(|| Error::InvalidRequest("a Geidea callback needs `order`".into()))?;
            let timestamp = body
                .get("timeStamp")
                .or_else(|| body.get("timestamp"))
                .and_then(Value::as_str)
                .unwrap_or_default()
                .to_owned();
            let public_key = config.require("public_key")?;
            body["signature"] = Value::String(hmac_sha256_base64(
                secret("api_password")?.as_bytes(),
                drivers::geidea::callback_string(public_key, &order, &timestamp).as_bytes(),
            ));
            Ok(json_post(&body))
        }
        "paysky" => {
            let fields: Vec<(String, String)> = payload
                .as_object()
                .map(|map| {
                    map.iter()
                        .filter(|(key, _)| key.as_str() != "SecureHash")
                        .map(|(key, value)| (key.clone(), crate::gateway::value_text(value)))
                        .collect()
                })
                .unwrap_or_default();
            let borrowed: Vec<(&str, &str)> = fields
                .iter()
                .map(|(k, v)| (k.as_str(), v.as_str()))
                .collect();
            let body = drivers::paysky::signed_notification(&secret("secret_key")?, &borrowed)?;
            Ok(json_post(&body))
        }
        "opay" => {
            let inner = payload
                .get("payload")
                .ok_or_else(|| Error::InvalidRequest("an OPay callback needs `payload`".into()))?;
            let mut body = payload.clone();
            body["sha512"] = Value::String(hmac_sha3_512_hex(
                secret("secret_key")?.as_bytes(),
                drivers::opay::callback_string(inner).as_bytes(),
            ));
            Ok(json_post(&body))
        }
        "fawaterak" => {
            let mut body = payload.clone();
            let field = |key: &str| {
                body.get(key)
                    .map(crate::gateway::value_text)
                    .unwrap_or_default()
            };
            let message = if body.get("invoice_id").is_some() {
                drivers::fawaterak::paid_hash_string(
                    &field("invoice_id"),
                    &field("invoice_key"),
                    &field("payment_method"),
                )
            } else {
                let method = if body.get("paymentMethod").is_some() {
                    field("paymentMethod")
                } else {
                    field("payment_method")
                };
                drivers::fawaterak::expiry_hash_string(&field("referenceId"), &method)
            };
            body["hashKey"] = Value::String(hmac_sha256_hex(
                secret("api_key")?.as_bytes(),
                message.as_bytes(),
            ));
            Ok(json_post(&body))
        }
        "paytabs" => {
            let body = payload.to_string();
            let signature = hmac_sha256_hex(secret("server_key")?.as_bytes(), body.as_bytes());
            Ok(IncomingRequest::post(body.into_bytes())
                .header("content-type", "application/json")
                .header(drivers::paytabs::SIGNATURE_HEADER, signature))
        }
        "xpay" => {
            // Signed now, so the driver's replay window accepts it.
            let body = payload.to_string().into_bytes();
            let header = drivers::xpay::signature_header(
                &secret("webhook_secret")?,
                crate::now().timestamp().as_second(),
                &body,
            );
            Ok(IncomingRequest::post(body)
                .header("content-type", "application/json")
                .header(drivers::xpay::SIGNATURE_HEADER, header))
        }
        "stripe" => {
            // Signed now, so the driver's replay window accepts it.
            let body = payload.to_string().into_bytes();
            let header = drivers::stripe::signature_header(
                secret("webhook_secret")?
                    .split(',')
                    .next()
                    .unwrap_or_default()
                    .trim(),
                crate::now().timestamp().as_second(),
                &body,
            );
            Ok(IncomingRequest::post(body)
                .header("content-type", "application/json")
                .header(drivers::stripe::SIGNATURE_HEADER, header))
        }
        "paypal" => Err(Error::Config(
            "PayPal signs with its own private key: use testing::paypal_delivery or testing::sign_paypal_webhook".into(),
        )),
        "myfatoorah" => {
            let code = payload
                .pointer("/Event/Code")
                .and_then(Value::as_i64)
                .ok_or_else(|| {
                    Error::InvalidRequest("a MyFatoorah webhook needs `Event.Code`".into())
                })?;
            let data = payload
                .get("Data")
                .ok_or_else(|| Error::InvalidRequest("a MyFatoorah webhook needs `Data`".into()))?;
            let signature =
                drivers::myfatoorah::webhook_signature(&secret("webhook_secret")?, code, data)
                    .ok_or_else(|| {
                        Error::InvalidRequest(format!("no MyFatoorah event code {code}"))
                    })?;
            Ok(json_post(payload)
                .header(drivers::myfatoorah::SIGNATURE_HEADER, signature)
                .header(drivers::myfatoorah::VERSION_HEADER, "v2"))
        }
        other => Err(Error::Config(format!(
            "no webhook signing helper for driver `{other}`"
        ))),
    }
}

/// A test config for a built-in driver with placeholder credentials (sandbox mode).
#[must_use]
pub fn test_config(driver: &str) -> DriverConfig {
    let mut config = DriverConfig::new(driver);
    let keys = drivers::config_keys(driver);
    for key in keys.secrets {
        let value = match (driver, *key) {
            // PaySky secrets are hex.
            ("paysky", _) => "74657374".to_owned(),
            ("fake", "secret") => drivers::fake::TEST_SECRET.to_owned(),
            ("stripe", "secret_key") => "sk_test_egypay".to_owned(),
            ("stripe", "webhook_secret") => "whsec_test_secret".to_owned(),
            _ => format!("test-{key}"),
        };
        config = config.credential(key, value);
    }
    if driver == "paypal" {
        config = config.option("webhook_id", PAYPAL_TEST_WEBHOOK_ID);
    }
    for key in keys.required {
        if config.get(key).is_none() && config.secret(key).is_err() {
            config = config.option(key, format!("test-{key}"));
        }
    }
    config
}
