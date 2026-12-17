//! Every real driver through the stored pipeline: `Payments::checkout` against the provider's
//! fixtures, then the provider's signed webhook posted to the route. Drivers whose signature
//! doesn't cover the outcome must not settle when their inquiry says the payment isn't paid.

// The test application runs on SQLite in memory (`tests/common`).
#![cfg(feature = "sqlite")]
// Amounts are written as pounds_piasters (`150_25` is 150.25 EGP).
#![allow(clippy::inconsistent_digit_grouping)]

mod common;

use egypay::testing::{FIXTURES, fake_provider, fixture, signed_webhook, test_config};
use egypay::{CheckoutRequest, Customer, IncomingRequest, Money, PaymentStatus, Payments};
use laravel::Application;
use laravel::testing::TestResponse;
use laravel::testing::prelude::*;

const REFERENCE: &str = "pay_fixture";

/// The test application with `driver` configured from `test_config` plus `options`.
fn app(driver: &str, options: &[(&str, &str)]) -> Application {
    let mut config = test_config(driver);
    for (key, value) in options {
        config = config.option(key, *value);
    }
    let keys = egypay::drivers::config_keys(driver);
    let prefix = format!("EGYPAY_{}_", driver.to_uppercase());
    let mut envs: Vec<(String, String)> = Vec::new();
    for key in keys.secrets.iter().chain(keys.options.iter()) {
        let value = config
            .secret(key)
            .map(|secret| secret.expose().to_owned())
            .ok()
            .or_else(|| config.get(key).map(str::to_owned));
        if let Some(value) = value {
            envs.push((format!("{prefix}{}", key.to_uppercase()), value));
        }
    }
    for (key, value) in options {
        envs.push((
            format!("{prefix}{}", key.to_uppercase()),
            (*value).to_owned(),
        ));
    }
    let borrowed: Vec<(&str, &str)> = envs
        .iter()
        .map(|(key, value)| (key.as_str(), value.as_str()))
        .collect();
    common::configure(&borrowed).create()
}

async fn post(app: &Application, driver: &str, request: &IncomingRequest) -> TestResponse {
    let mut uri = format!("/egypay/webhooks/{driver}");
    if !request.query.is_empty() {
        let mut query = form_urlencoded::Serializer::new(String::new());
        for (key, value) in &request.query {
            query.append_pair(key, value);
        }
        uri = format!("{uri}?{}", query.finish());
    }
    let mut call = app.post(&uri);
    for (name, value) in &request.headers {
        call = call.header(name, value);
    }
    call.body(request.body.clone()).await
}

async fn start(driver: &str) -> String {
    Payments::current()
        .await
        .unwrap()
        .checkout(
            driver,
            CheckoutRequest::new(Money::egp(100_00))
                .reference(REFERENCE)
                .customer(Customer::new(
                    "Test",
                    "Customer",
                    "customer@example.com",
                    "01234567891",
                )),
        )
        .await
        .unwrap()
        .payment
        .reference
}

async fn status_of(reference: &str) -> PaymentStatus {
    Payments::current()
        .await
        .unwrap()
        .find_or_fail(reference)
        .await
        .unwrap()
        .status
}

/// Checkout, then the signed paid webhook through the route: the payment ends up paid.
async fn settles(driver: &str, options: &[(&str, &str)]) {
    let app = app(driver, options);
    app.scope(async || {
        let _http = fake_provider(driver);
        let reference = start(driver).await;
        assert_eq!(
            status_of(&reference).await,
            PaymentStatus::Pending,
            "{driver}"
        );

        let folder = if driver == "paymob_legacy" {
            "paymob"
        } else {
            driver
        };
        let payload = fixture(&format!("{folder}/webhook_paid.json")).unwrap();
        let mut config = test_config(driver);
        for (key, value) in options {
            config = config.option(key, *value);
        }
        let request = signed_webhook(&config, &payload).unwrap();
        let response = post(&app, driver, &request).await;
        if !response.status().is_success() {
            let errors: Vec<Option<String>> = laravel::db::table("payment_webhook_receipts")
                .pluck::<Option<String>>("last_error")
                .await
                .unwrap();
            panic!("{driver}: webhook failed: {errors:?}");
        }
        assert_eq!(status_of(&reference).await, PaymentStatus::Paid, "{driver}");

        // The provider retries: still paid, acknowledged.
        post(&app, driver, &request).await.assert_successful();
        assert_eq!(status_of(&reference).await, PaymentStatus::Paid, "{driver}");
    })
    .await;
}

/// The webhook says paid but the inquiry doesn't: nothing settles.
async fn waits_for_the_inquiry(driver: &str, inquiry: &str, from: &str, to: &str) {
    let app = app(driver, &[]);
    app.scope(async || {
        let mut http = laravel::http::client::fake().prevent_stray_requests();
        for (path, pattern, body) in FIXTURES {
            if pattern.is_empty() || !path.starts_with(&format!("{driver}/")) {
                continue;
            }
            let body = if *path == inquiry {
                assert!(body.contains(from), "`{from}` is not in {path}");
                body.replace(from, to)
            } else {
                (*body).to_owned()
            };
            let value: serde_json::Value = serde_json::from_str(&body).unwrap();
            http = http.with(pattern, laravel::http::client::response().json(value));
        }
        let reference = start(driver).await;
        let payload = fixture(&format!("{driver}/webhook_paid.json")).unwrap();
        let request = signed_webhook(&test_config(driver), &payload).unwrap();
        post(&app, driver, &request).await.assert_successful();
        assert_eq!(
            status_of(&reference).await,
            PaymentStatus::Pending,
            "{driver}: a webhook alone must not settle"
        );
        drop(http);
    })
    .await;
}

#[tokio::test]
async fn paymob_settles_by_the_signed_order_id() {
    settles("paymob", &[]).await;
}

#[tokio::test]
async fn paymob_legacy_settles_by_the_signed_order_id() {
    settles(
        "paymob_legacy",
        &[("integration_ids", "card=4097558"), ("iframe_id", "830123")],
    )
    .await;
}

#[tokio::test]
async fn fawry_settles() {
    settles("fawry", &[]).await;
}

#[tokio::test]
async fn kashier_settles() {
    settles("kashier", &[]).await;
}

#[tokio::test]
async fn geidea_settles_by_inquiry() {
    settles("geidea", &[]).await;
    waits_for_the_inquiry(
        "geidea",
        "geidea/order.json",
        "\"detailedStatus\": \"Paid\"",
        "\"detailedStatus\": \"Pending\"",
    )
    .await;
}

#[tokio::test]
async fn paysky_settles_by_inquiry() {
    settles(
        "paysky",
        &[("merchant_id", "45374"), ("terminal_id", "84949616")],
    )
    .await;
}

#[tokio::test]
async fn paysky_waits_for_the_inquiry() {
    let app = app(
        "paysky",
        &[("merchant_id", "45374"), ("terminal_id", "84949616")],
    );
    app.scope(async || {
        // The inquiry finds no transaction yet.
        let _http = laravel::http::client::fake().prevent_stray_requests().with(
            "*/FilterTransactions*",
            laravel::http::client::response().json(serde_json::json!({
                "Success": true, "Message": "", "TotalCountAllTransaction": 0, "Transactions": []
            })),
        );
        let reference = start("paysky").await;
        let payload = fixture("paysky/webhook_paid.json").unwrap();
        let config = test_config("paysky")
            .option("merchant_id", "45374")
            .option("terminal_id", "84949616");
        let request = signed_webhook(&config, &payload).unwrap();
        post(&app, "paysky", &request).await.assert_successful();
        assert_eq!(status_of(&reference).await, PaymentStatus::Pending);
    })
    .await;
}

#[tokio::test]
async fn opay_settles() {
    settles("opay", &[]).await;
}

#[tokio::test]
async fn fawaterak_settles_by_inquiry() {
    settles("fawaterak", &[]).await;
    waits_for_the_inquiry(
        "fawaterak",
        "fawaterak/invoice_data.json",
        "\"paid\": 1",
        "\"paid\": 0",
    )
    .await;
}

#[tokio::test]
async fn paytabs_settles() {
    settles("paytabs", &[("profile_id", "12345")]).await;
}

#[tokio::test]
async fn xpay_settles() {
    settles("xpay", &[]).await;
}

#[tokio::test]
async fn xpay_returns_find_the_payment_by_session_and_refund_webhooks_are_accepted() {
    let app = app("xpay", &[]);
    app.scope(async || {
        let _http = fake_provider("xpay");
        let reference = start("xpay").await;

        // XPay fills in the session id; the return route inquires and settles from the answer.
        let response = app
            .get("/egypay/return/xpay?session_id=cs_test_a1b2c3d4e5f6")
            .await;
        response.assert_status(303);
        assert_eq!(status_of(&reference).await, PaymentStatus::Paid);

        // A refund event carries only the payment intent: located by it, confirmed by inquiry.
        let refund = serde_json::json!({
            "id": "evt_test_refund_1",
            "object": "event",
            "api_version": "2026-12-10",
            "created": "2026-12-17T11:00:00.000Z",
            "type": "charge.refunded",
            "livemode": false,
            "data": {"object": {
                "id": "ch_test_1a2b3c4d", "object": "charge", "amount": 10000,
                "amountRefunded": 2500, "currency": "EGP", "refunded": false,
                "paymentIntentId": "pi_test_9f8e7d6c5b4a"
            }},
            "request": null
        });
        let request = signed_webhook(&test_config("xpay"), &refund).unwrap();
        post(&app, "xpay", &request).await.assert_successful();
        // The inquiry fixture shows no refund yet, so nothing changes.
        assert_eq!(status_of(&reference).await, PaymentStatus::Paid);
    })
    .await;
}
