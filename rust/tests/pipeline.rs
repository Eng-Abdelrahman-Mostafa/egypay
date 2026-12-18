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
    common::scenario("S-PIPE-001");
}

#[tokio::test]
async fn paymob_legacy_settles_by_the_signed_order_id() {
    settles(
        "paymob_legacy",
        &[("integration_ids", "card=4097558"), ("iframe_id", "830123")],
    )
    .await;
    common::scenario("S-PIPE-002");
}

#[tokio::test]
async fn fawry_settles() {
    settles("fawry", &[]).await;
    common::scenario("S-PIPE-003");
}

#[tokio::test]
async fn kashier_settles() {
    settles("kashier", &[]).await;
    common::scenario("S-PIPE-004");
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
    common::scenario("S-PIPE-005");
}

#[tokio::test]
async fn paysky_settles_by_inquiry() {
    settles(
        "paysky",
        &[("merchant_id", "45374"), ("terminal_id", "84949616")],
    )
    .await;
    common::scenario("S-PIPE-006");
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
    common::scenario("S-PIPE-007");
}

#[tokio::test]
async fn opay_settles() {
    settles("opay", &[]).await;
    common::scenario("S-PIPE-008");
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
    common::scenario("S-PIPE-009");
}

#[tokio::test]
async fn paytabs_settles() {
    settles("paytabs", &[("profile_id", "12345")]).await;
    common::scenario("S-PIPE-010");
}

#[tokio::test]
async fn xpay_settles() {
    settles("xpay", &[]).await;
    common::scenario("S-PIPE-011");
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
    common::scenario("S-PIPE-012");
}

#[tokio::test]
async fn myfatoorah_settles_by_inquiry() {
    settles("myfatoorah", &[]).await;
    waits_for_the_inquiry(
        "myfatoorah",
        "myfatoorah/invoice.json",
        "\"Status\": \"SUCCESS\"",
        "\"Status\": \"INPROGRESS\"",
    )
    .await;
    common::scenario("S-PIPE-013");
}

#[tokio::test]
async fn myfatoorah_returns_settle_by_reference_and_refund_webhooks_are_accepted() {
    let app = app("myfatoorah", &[]);
    app.scope(async || {
        let _http = fake_provider("myfatoorah");
        let reference = start("myfatoorah").await;
        // MyFatoorah appends its unsigned `paymentId`; the reference the return URL carries
        // only triggers the inquiry.
        let response = app
            .get("/egypay/return/myfatoorah?reference=pay_fixture&paymentId=07077323798392274173")
            .await;
        response.assert_status(303);
        assert_eq!(status_of(&reference).await, PaymentStatus::Paid);

        // A refund event: located by the signed referenced invoice, confirmed by inquiry (the
        // refund status fixture shows no refund yet, so nothing changes).
        let refund = fixture("myfatoorah/webhook_refund.json").unwrap();
        let request = signed_webhook(&test_config("myfatoorah"), &refund).unwrap();
        post(&app, "myfatoorah", &request).await.assert_successful();
        assert_eq!(status_of(&reference).await, PaymentStatus::Paid);
    })
    .await;
    common::scenario("S-PIPE-014");
}

/// Kashier's fixtures, with the transaction record moved to `reference`.
fn kashier_http(reference: &str) -> laravel::http::client::HttpFake {
    kashier_http_with(
        reference,
        laravel::http::client::fake().prevent_stray_requests(),
    )
}

/// [`kashier_http`] after the answers already registered on `http` (they win).
fn kashier_http_with(
    reference: &str,
    mut http: laravel::http::client::HttpFake,
) -> laravel::http::client::HttpFake {
    for (path, pattern, body) in FIXTURES {
        if pattern.is_empty() || !path.starts_with("kashier/") {
            continue;
        }
        let body = if *path == "kashier/transactions.json" {
            body.replace("\"0000000000\"", &format!("\"{reference}\""))
        } else {
            (*body).to_owned()
        };
        let value: serde_json::Value = serde_json::from_str(&body).unwrap();
        http = http.with(pattern, laravel::http::client::response().json(value));
    }
    http
}

#[tokio::test]
async fn kashier_saves_the_card_from_its_records_then_charges_it() {
    let app = app("kashier", &[]);
    app.scope(async || {
        let http = kashier_http(REFERENCE);
        let payments = Payments::current().await.unwrap();
        let customer = Customer::new("Test", "Customer", "customer@example.com", "01234567891")
            .id("01000000000");
        let reference = payments
            .checkout(
                "kashier",
                CheckoutRequest::new(Money::egp(100_00))
                    .reference(REFERENCE)
                    .customer(customer.clone())
                    .save_card(),
            )
            .await
            .unwrap()
            .payment
            .reference;

        // The signed webhook carries no card: the payment settles from the inquiry, which
        // finds the card on Kashier's records and in the customer's saved list.
        let payload = fixture("kashier/webhook_paid.json").unwrap();
        let request = signed_webhook(&test_config("kashier"), &payload).unwrap();
        post(&app, "kashier", &request).await.assert_successful();
        assert_eq!(status_of(&reference).await, PaymentStatus::Paid);
        http.assert_sent(|r| r.url().contains("/v3/cards/customer"));
        let cards = payments.saved_cards("01000000000").await.unwrap();
        assert_eq!(cards.len(), 1);
        assert_eq!(cards[0].provider, "kashier");
        assert_eq!(cards[0].last_four.as_deref(), Some("2346"));
        // The provider retries: one card.
        post(&app, "kashier", &request).await.assert_successful();
        assert_eq!(payments.saved_cards("01000000000").await.unwrap().len(), 1);

        // Charging it settles on creation, from what Kashier says it charged.
        let charged = payments
            .charge_saved_card(
                cards[0].id,
                CheckoutRequest::new(Money::egp(100_00))
                    .reference("pay_charge")
                    .customer(customer),
            )
            .await
            .unwrap();
        assert_eq!(charged.payment.status, PaymentStatus::Paid);
        assert_eq!(
            charged.payment.provider_reference.as_deref(),
            Some("00000000-0000-4000-8000-000000000008")
        );
        http.assert_sent(|r| {
            r.url() == "https://test-fep.kashier.io/v3/orders"
                && r.json::<serde_json::Value>().is_ok_and(|body| {
                    body["paymentMethod"]["card"]["cardToken"]
                        == "00000000-0000-4000-8000-000000000001"
                })
        });
    })
    .await;
    common::scenario("S-PIPE-015");
}

#[tokio::test]
async fn kashier_does_not_keep_a_card_missing_from_the_customers_list() {
    let app = app("kashier", &[]);
    app.scope(async || {
        let _http = kashier_http(REFERENCE);
        let payments = Payments::current().await.unwrap();
        payments
            .checkout(
                "kashier",
                CheckoutRequest::new(Money::egp(100_00))
                    .reference(REFERENCE)
                    .customer(
                        Customer::new("Test", "Customer", "customer@example.com", "0123")
                            .id("another-customer"),
                    )
                    .save_card(),
            )
            .await
            .unwrap();
        let payload = fixture("kashier/webhook_paid.json").unwrap();
        let request = signed_webhook(&test_config("kashier"), &payload).unwrap();
        post(&app, "kashier", &request).await.assert_successful();
        assert_eq!(status_of(REFERENCE).await, PaymentStatus::Paid);
        assert!(
            payments
                .saved_cards("another-customer")
                .await
                .unwrap()
                .is_empty()
        );
    })
    .await;
    common::scenario("S-PIPE-016");
}

fn save_card_checkout() -> CheckoutRequest {
    CheckoutRequest::new(Money::egp(100_00))
        .reference(REFERENCE)
        .customer(
            Customer::new("Test", "Customer", "customer@example.com", "01234567891")
                .id("01000000000"),
        )
        .save_card()
}

#[tokio::test]
async fn kashier_settles_from_the_signed_webhook_even_when_the_card_lookup_fails() {
    for answer in [
        laravel::http::client::response()
            .status(500)
            .json(serde_json::json!({"message": "down"})),
        // Kashier hasn't recorded the payment yet.
        laravel::http::client::response().json(serde_json::json!({"body": []})),
    ] {
        let app = app("kashier", &[]);
        app.scope(async || {
            let http = kashier_http_with(
                REFERENCE,
                laravel::http::client::fake()
                    .prevent_stray_requests()
                    .with("*/v3/payment/sessions/*/payment", answer.clone())
                    .with("*/v2/aggregator/transactions*", answer.clone()),
            );
            let payments = Payments::current().await.unwrap();
            payments
                .checkout("kashier", save_card_checkout())
                .await
                .unwrap();
            let payload = fixture("kashier/webhook_paid.json").unwrap();
            let request = signed_webhook(&test_config("kashier"), &payload).unwrap();
            post(&app, "kashier", &request).await.assert_successful();
            // The signed outcome settles it, exactly as without a saved card.
            assert_eq!(status_of(REFERENCE).await, PaymentStatus::Paid);
            assert!(
                payments
                    .saved_cards("01000000000")
                    .await
                    .unwrap()
                    .is_empty()
            );
            http.assert_not_sent(|r| r.url().contains("/v3/cards/customer"));
        })
        .await;
    }
    common::scenario("S-PIPE-017");
}

#[tokio::test]
async fn an_ambiguous_token_charge_stays_pending_and_is_never_sent_twice() {
    let app = app("kashier", &[]);
    app.scope(async || {
        // The card was saved by an earlier payment.
        let http = kashier_http(REFERENCE);
        let payments = Payments::current().await.unwrap();
        payments
            .checkout("kashier", save_card_checkout())
            .await
            .unwrap();
        let payload = fixture("kashier/webhook_paid.json").unwrap();
        let request = signed_webhook(&test_config("kashier"), &payload).unwrap();
        post(&app, "kashier", &request).await.assert_successful();
        let card = payments.saved_cards("01000000000").await.unwrap()[0].id;
        drop(http);

        // The pay-with-token call breaks after it was sent: Kashier may have charged (its
        // records show the charge, for the amount asked).
        let mut records = fixture("kashier/transactions.json").unwrap();
        records["body"][0]["merchantOrderId"] = serde_json::json!("pay_charge");
        records["body"][0]["totalAuthorizedAmount"] = serde_json::json!("100");
        records["body"][0]["totalCapturedAmount"] = serde_json::json!("100");
        let http = kashier_http_with(
            "pay_charge",
            laravel::http::client::fake()
                .prevent_stray_requests()
                .with(
                    "*/v3/orders",
                    laravel::http::client::response()
                        .status(502)
                        .body("bad gateway"),
                )
                .with(
                    "*/v2/aggregator/transactions*",
                    laravel::http::client::response().json(records),
                ),
        );
        let customer = Customer::new("Test", "Customer", "customer@example.com", "01234567891")
            .id("01000000000");
        let charge = || {
            CheckoutRequest::new(Money::egp(100_00))
                .reference("pay_charge")
                .customer(customer.clone())
        };
        let error = payments
            .charge_saved_card(card, charge())
            .await
            .unwrap_err();
        assert!(error.is_ambiguous(), "{error}");
        assert!(!error.allows_failover());
        let payment = payments.find_or_fail("pay_charge").await.unwrap();
        assert_eq!(payment.status, PaymentStatus::Pending);
        assert_eq!(payment.provider_reference, None);
        // Retrying the same reference doesn't charge again.
        let _ = payments.charge_saved_card(card, charge()).await;
        let charges = http
            .sent()
            .iter()
            .filter(|r| r.url() == "https://test-fep.kashier.io/v3/orders")
            .count();
        assert_eq!(charges, 1);

        // Kashier's records show it went through: the sync settles it by the reference.
        let synced = payments.sync("pay_charge").await.unwrap();
        assert_eq!(synced.status, PaymentStatus::Paid);
        assert_eq!(
            synced.provider_reference.as_deref(),
            Some("00000000-0000-4000-8000-000000000002")
        );
        http.assert_sent(|r| {
            r.url().contains("/v2/aggregator/transactions") && r.url().contains("search=pay_charge")
        });
        http.assert_not_sent(|r| r.url().contains("/v3/payment/sessions/"));
    })
    .await;
    common::scenario("S-PIPE-018");
}

#[tokio::test]
async fn a_token_charge_awaiting_3ds_settles_from_its_webhook() {
    let app = app("kashier", &[]);
    app.scope(async || {
        let http = kashier_http(REFERENCE);
        let payments = Payments::current().await.unwrap();
        payments
            .checkout("kashier", save_card_checkout())
            .await
            .unwrap();
        let payload = fixture("kashier/webhook_paid.json").unwrap();
        let request = signed_webhook(&test_config("kashier"), &payload).unwrap();
        post(&app, "kashier", &request).await.assert_successful();
        let card = payments.saved_cards("01000000000").await.unwrap()[0].id;
        drop(http);

        let mut pending = fixture("kashier/pay_with_token.json").unwrap();
        pending["response"]["status"] = serde_json::json!("AUTHENTICATION_INITIATED");
        pending["response"]["authentication"] =
            serde_json::json!({"redirectUrl": "https://test-fep.kashier.io/3ds/abc"});
        let _http = kashier_http_with(
            "pay_3ds",
            laravel::http::client::fake().prevent_stray_requests().with(
                "*/v3/orders",
                laravel::http::client::response().json(pending),
            ),
        );
        let started = payments
            .charge_saved_card(
                card,
                CheckoutRequest::new(Money::egp(100_00))
                    .reference("pay_3ds")
                    .customer(
                        Customer::new("Test", "Customer", "customer@example.com", "0123")
                            .id("01000000000"),
                    ),
            )
            .await
            .unwrap();
        assert_eq!(started.payment.status, PaymentStatus::RequiresAction);

        // The customer passes 3-D Secure; Kashier's signed webhook arrives, twice.
        let mut paid = fixture("kashier/webhook_paid.json").unwrap();
        paid["data"]["merchantOrderId"] = serde_json::json!("pay_3ds");
        paid["data"]["kashierOrderId"] = serde_json::json!("00000000-0000-4000-8000-000000000008");
        paid["data"]["transactionId"] = serde_json::json!("TX-3DS");
        let request = signed_webhook(&test_config("kashier"), &paid).unwrap();
        post(&app, "kashier", &request).await.assert_successful();
        post(&app, "kashier", &request).await.assert_successful();
        assert_eq!(status_of("pay_3ds").await, PaymentStatus::Paid);
        let paid_rows = laravel::db::table("payment_transaction_events")
            .filter(
                laravel::db::col("payment_transaction_id").eq(started.payment.id)
                    & laravel::db::col("to_status").eq("paid".to_owned()),
            )
            .count()
            .await
            .unwrap();
        assert_eq!(paid_rows, 1);
    })
    .await;
    common::scenario("S-PIPE-019");
}

#[tokio::test]
async fn the_single_callback_url_tells_myfatoorah_from_kashier() {
    let mut envs: Vec<(String, String)> = vec![(
        "EGYPAY_CALLBACK_GATEWAYS".to_owned(),
        "kashier,myfatoorah".to_owned(),
    )];
    for driver in ["kashier", "myfatoorah"] {
        let config = test_config(driver);
        let keys = egypay::drivers::config_keys(driver);
        for key in keys.secrets.iter().chain(keys.options.iter()) {
            if let Ok(secret) = config.secret(key) {
                envs.push((
                    format!("EGYPAY_{}_{}", driver.to_uppercase(), key.to_uppercase()),
                    secret.expose().to_owned(),
                ));
            } else if let Some(value) = config.get(key) {
                envs.push((
                    format!("EGYPAY_{}_{}", driver.to_uppercase(), key.to_uppercase()),
                    value.to_owned(),
                ));
            }
        }
    }
    let borrowed: Vec<(&str, &str)> = envs.iter().map(|(k, v)| (k.as_str(), v.as_str())).collect();
    let app = common::configure(&borrowed).create();
    app.scope(async || {
        let _http = fake_provider("myfatoorah");
        let reference = start("myfatoorah").await;
        let payments = Payments::current().await.unwrap();
        let payload = fixture("myfatoorah/webhook_paid.json").unwrap();
        let request = signed_webhook(&test_config("myfatoorah"), &payload).unwrap();
        let response = egypay::webhook::handle_any(&payments, &request).await;
        assert_eq!(response.status, 200);
        assert_eq!(status_of(&reference).await, PaymentStatus::Paid);

        // Signed with another secret: nobody verifies it.
        let forged = signed_webhook(
            &test_config("myfatoorah").credential("webhook_secret", "not-the-secret"),
            &payload,
        )
        .unwrap();
        assert_eq!(
            egypay::webhook::handle_any(&payments, &forged).await.status,
            401
        );
    })
    .await;
    common::scenario("S-PIPE-020");
}
