//! Races on a real connection pool.
//!
//! The rest of the suite runs inside the test harness's transaction, on one connection, so it
//! can't race. These tests build their own database (a SQLite file, or a new MySQL/PostgreSQL
//! database on the server `EGYPAY_TEST_BACKEND` names), migrate it, and fire parallel tasks that
//! each take their own pooled connection: row locks, conditional updates and unique keys are what
//! keeps the outcome exactly-once. The database is dropped afterwards.

// Amounts are written as pounds_piasters (`150_25` is 150.25 EGP).
#![allow(clippy::inconsistent_digit_grouping)]
#![cfg(feature = "sqlite")]

mod common;

use common::isolated::{with_database, with_database_env};
use egypay::drivers::fake::{FakeGateway, TEST_SECRET};
use egypay::{CheckoutRequest, Money, PaymentStatus, Payments, RefundRequest, Selection};
use laravel::db::col;
use serde_json::json;

const PARALLEL: usize = 16;

async fn spawn_all<T: Send + 'static>(
    tasks: Vec<impl Future<Output = T> + Send + 'static>,
) -> Vec<T> {
    let handles: Vec<_> = tasks.into_iter().map(laravel::task::spawn).collect();
    let mut results = Vec::new();
    for handle in handles {
        results.push(handle.await.unwrap());
    }
    results
}

async fn count(table: &str, filter: laravel::db::Condition) -> u64 {
    laravel::db::table(table)
        .filter(filter)
        .count()
        .await
        .unwrap()
}

#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
async fn parallel_webhooks_settle_exactly_once() {
    with_database(async |_| {
        let events = laravel::event::fake();
        let fake = common::fake().await;
        let payments = Payments::current().await.unwrap();
        let reference = payments
            .checkout("fake", CheckoutRequest::new(Money::egp(500_00)))
            .await
            .unwrap()
            .payment
            .reference;
        fake.set_status(&reference, PaymentStatus::Paid);

        // Identical deliveries, distinct provider events and inquiries, all at once.
        let mut tasks = Vec::new();
        for n in 0..PARALLEL {
            let payments = payments.clone();
            let reference = reference.clone();
            tasks.push(async move {
                let request = match n % 3 {
                    0 => FakeGateway::paid_webhook(&reference, &Money::egp(500_00)),
                    1 => FakeGateway::webhook(
                        TEST_SECRET,
                        &json!({
                            "event_id": format!("evt_{n}"),
                            "reference": reference,
                            "status": "paid",
                            "amount_minor": 500_00,
                            "currency": "EGP",
                        }),
                    ),
                    _ => {
                        payments.sync(&reference).await.unwrap();
                        return 200;
                    }
                };
                egypay::webhook::handle(&payments, "fake", &request)
                    .await
                    .status
            });
        }
        let statuses = spawn_all(tasks).await;
        assert!(statuses.iter().all(|s| *s == 200), "{statuses:?}");

        let payment = payments.find_or_fail(&reference).await.unwrap();
        assert_eq!(payment.status, PaymentStatus::Paid);
        let paid_rows = count(
            "payment_transaction_events",
            col("payment_transaction_id").eq(payment.id)
                & col("to_status").eq("paid".to_owned())
                & col("from_status").ne("paid".to_owned()),
        )
        .await;
        assert_eq!(paid_rows, 1);
        let outbox = count(
            "payment_outbox",
            col("payment_transaction_id").eq(payment.id)
                & col("kind").eq("status_changed".to_owned()),
        )
        .await;
        assert_eq!(outbox, 1);
        events.assert_dispatched_times::<egypay::events::PaymentSucceeded>(1);
    })
    .await;
    common::scenario("S-CONC-007");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
async fn parallel_refunds_never_exceed_the_payment() {
    with_database(async |_| {
        let fake = common::fake().await;
        let payments = Payments::current().await.unwrap();
        let reference = payments
            .checkout("fake", CheckoutRequest::new(Money::egp(100_00)))
            .await
            .unwrap()
            .payment
            .reference;
        fake.set_status(&reference, PaymentStatus::Paid);
        payments.sync(&reference).await.unwrap();

        let tasks: Vec<_> = (0..PARALLEL)
            .map(|n| {
                let payments = payments.clone();
                let reference = reference.clone();
                async move {
                    payments
                        .refund(
                            &reference,
                            RefundRequest::new(Money::egp(30_00))
                                .refund_reference(format!("refund-{n}")),
                        )
                        .await
                        .is_ok()
                }
            })
            .collect();
        let succeeded = spawn_all(tasks).await.into_iter().filter(|ok| *ok).count();
        assert_eq!(succeeded, 3);
        let payment = payments.find_or_fail(&reference).await.unwrap();
        assert_eq!(payment.refunded, Money::egp(90_00));
        assert_eq!(payment.status, PaymentStatus::PartiallyRefunded);
    })
    .await;
    common::scenario("S-CONC-008");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
async fn two_paid_attempts_of_one_intent_pay_it_once() {
    with_database(async |_| {
        let egypay = common::egypay().await;
        egypay.fake("fake");
        egypay.fake("backup");
        let payments = Payments::current().await.unwrap();
        let intent = payments
            .create_intent(CheckoutRequest::new(Money::egp(70_00)))
            .await
            .unwrap();
        let first = payments
            .execute(&intent.reference, Selection::new("fake"))
            .await
            .unwrap();
        let second = payments
            .execute(&intent.reference, Selection::new("backup"))
            .await
            .unwrap();
        let tasks: Vec<_> = [("fake", first), ("backup", second)]
            .into_iter()
            .flat_map(|(gateway, started)| {
                let payments = payments.clone();
                (0..PARALLEL / 2).map(move |_| {
                    let payments = payments.clone();
                    let reference = started.payment.reference.clone();
                    async move {
                        egypay::webhook::handle(
                            &payments,
                            gateway,
                            &FakeGateway::paid_webhook(&reference, &Money::egp(70_00)),
                        )
                        .await
                        .status
                    }
                })
            })
            .collect();
        let statuses = spawn_all(tasks).await;
        assert!(statuses.iter().all(|s| *s == 200), "{statuses:?}");

        let attempts = payments.attempts(&intent.reference).await.unwrap();
        assert!(attempts.iter().all(|a| a.status == PaymentStatus::Paid));
        let intent = payments.intent(&intent.reference).await.unwrap().unwrap();
        assert_eq!(intent.status, "paid");
        let winner = intent.paid_transaction_id.unwrap();
        let flagged: Vec<_> = attempts.iter().filter(|a| a.needs_review).collect();
        assert_eq!(flagged.len(), 1);
        assert_ne!(flagged[0].id, winner);
    })
    .await;
    common::scenario("S-CONC-009");
}

/// The environment for a real driver's test credentials.
fn driver_env(driver: &str) -> Vec<(String, String)> {
    let config = egypay::testing::test_config(driver);
    let keys = egypay::drivers::config_keys(driver);
    let prefix = format!("EGYPAY_{}_", driver.to_uppercase());
    let mut envs = vec![("EGYPAY_DRIVERS".to_owned(), format!("backup,{driver}"))];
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
    envs
}

/// Deliver `request` to `driver` `PARALLEL` times at once, with inquiries mixed in.
async fn race_webhooks(
    payments: &Payments,
    driver: &'static str,
    request: egypay::IncomingRequest,
    reference: &str,
) {
    let mut tasks = Vec::new();
    for n in 0..PARALLEL {
        let payments = payments.clone();
        let request = request.clone();
        let reference = reference.to_owned();
        tasks.push(async move {
            if n % 4 == 3 {
                // An inquiry racing the webhooks may fail on a transient lock; the webhooks
                // must still settle exactly once.
                let _ = payments.sync(&reference).await;
                return 200;
            }
            egypay::webhook::handle(&payments, driver, &request)
                .await
                .status
        });
    }
    let statuses = spawn_all(tasks).await;
    assert!(statuses.iter().all(|s| *s == 200), "{driver}: {statuses:?}");
}

async fn paid_once(payments: &Payments, reference: &str) {
    let payment = payments.find_or_fail(reference).await.unwrap();
    assert_eq!(payment.status, PaymentStatus::Paid);
    let paid_rows = count(
        "payment_transaction_events",
        col("payment_transaction_id").eq(payment.id)
            & col("to_status").eq("paid".to_owned())
            & col("from_status").ne("paid".to_owned()),
    )
    .await;
    assert_eq!(paid_rows, 1);
    let outbox = count(
        "payment_outbox",
        col("payment_transaction_id").eq(payment.id) & col("kind").eq("status_changed".to_owned()),
    )
    .await;
    assert_eq!(outbox, 1);
}

#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
async fn parallel_myfatoorah_webhooks_settle_exactly_once() {
    let env = driver_env("myfatoorah");
    let env: Vec<(&str, &str)> = env.iter().map(|(k, v)| (k.as_str(), v.as_str())).collect();
    with_database_env(&env, async |_| {
        let events = laravel::event::fake();
        let _http = egypay::testing::fake_provider("myfatoorah");
        let payments = Payments::current().await.unwrap();
        let reference = payments
            .checkout(
                "myfatoorah",
                CheckoutRequest::new(Money::egp(100_00)).reference("pay_fixture"),
            )
            .await
            .unwrap()
            .payment
            .reference;
        let payload = egypay::testing::fixture("myfatoorah/webhook_paid.json").unwrap();
        let request =
            egypay::testing::signed_webhook(&egypay::testing::test_config("myfatoorah"), &payload)
                .unwrap();
        race_webhooks(&payments, "myfatoorah", request, &reference).await;
        paid_once(&payments, &reference).await;
        events.assert_dispatched_times::<egypay::events::PaymentSucceeded>(1);
    })
    .await;
    common::scenario("S-CONC-010");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
async fn parallel_kashier_webhooks_save_one_card_and_settle_once() {
    let env = driver_env("kashier");
    let env: Vec<(&str, &str)> = env.iter().map(|(k, v)| (k.as_str(), v.as_str())).collect();
    with_database_env(&env, async |_| {
        let events = laravel::event::fake();
        let mut http = laravel::http::client::fake().prevent_stray_requests();
        for (path, pattern, body) in egypay::testing::FIXTURES {
            if pattern.is_empty() || !path.starts_with("kashier/") {
                continue;
            }
            let body = body.replace("\"0000000000\"", "\"pay_fixture\"");
            let value: serde_json::Value = serde_json::from_str(&body).unwrap();
            http = http.with(pattern, laravel::http::client::response().json(value));
        }
        let payments = Payments::current().await.unwrap();
        let customer =
            egypay::Customer::new("Test", "Customer", "c@example.com", "0123").id("01000000000");
        let reference = payments
            .checkout(
                "kashier",
                CheckoutRequest::new(Money::egp(100_00))
                    .reference("pay_fixture")
                    .customer(customer.clone())
                    .save_card(),
            )
            .await
            .unwrap()
            .payment
            .reference;
        let payload = egypay::testing::fixture("kashier/webhook_paid.json").unwrap();
        let request =
            egypay::testing::signed_webhook(&egypay::testing::test_config("kashier"), &payload)
                .unwrap();
        race_webhooks(&payments, "kashier", request, &reference).await;
        paid_once(&payments, &reference).await;
        assert_eq!(
            count(
                "payment_saved_cards",
                col("customer").eq("01000000000".to_owned())
            )
            .await,
            1
        );

        // The saved card's charges, raced: one reference, one charge, settled once.
        let card = payments.saved_cards("01000000000").await.unwrap()[0].id;
        let mut tasks = Vec::new();
        for _ in 0..PARALLEL {
            let payments = payments.clone();
            let customer = customer.clone();
            tasks.push(async move {
                payments
                    .charge_saved_card(
                        card,
                        CheckoutRequest::new(Money::egp(100_00))
                            .reference("pay_charge")
                            .customer(customer),
                    )
                    .await
                    .is_ok()
            });
        }
        let results = spawn_all(tasks).await;
        assert!(results.iter().any(|ok| *ok));
        paid_once(&payments, "pay_charge").await;
        let charges = http
            .sent()
            .iter()
            .filter(|r| r.url() == "https://test-fep.kashier.io/v3/orders")
            .count();
        assert_eq!(charges, 1, "the provider is charged once");
        events.assert_dispatched_times::<egypay::events::PaymentSucceeded>(2);
    })
    .await;
    common::scenario("S-CONC-011");
}

/// MyFatoorah's fixtures, with `refund_status` as the refund status answer.
fn myfatoorah_http(refund_status: serde_json::Value) -> laravel::http::client::HttpFake {
    let mut http = laravel::http::client::fake().prevent_stray_requests().with(
        "*/v2/GetRefundStatus",
        laravel::http::client::response().json(refund_status),
    );
    for (path, pattern, body) in egypay::testing::FIXTURES {
        if pattern.is_empty() || !path.starts_with("myfatoorah/") {
            continue;
        }
        let value: serde_json::Value = serde_json::from_str(body).unwrap();
        http = http.with(pattern, laravel::http::client::response().json(value));
    }
    http
}

#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
async fn parallel_myfatoorah_refund_webhooks_count_the_refund_once() {
    let env = driver_env("myfatoorah");
    let env: Vec<(&str, &str)> = env.iter().map(|(k, v)| (k.as_str(), v.as_str())).collect();
    with_database_env(&env, async |_| {
        let config = egypay::testing::test_config("myfatoorah");
        let none = json!({"IsSuccess": true, "Data": {"RefundStatusResult": []}});
        let http = myfatoorah_http(none);
        let payments = Payments::current().await.unwrap();
        payments
            .checkout(
                "myfatoorah",
                CheckoutRequest::new(Money::egp(100_00)).reference("pay_fixture"),
            )
            .await
            .unwrap();
        let paid = egypay::testing::fixture("myfatoorah/webhook_paid.json").unwrap();
        let request = egypay::testing::signed_webhook(&config, &paid).unwrap();
        assert_eq!(
            egypay::webhook::handle(&payments, "myfatoorah", &request)
                .await
                .status,
            200
        );
        // MyFatoorah takes the refund for review.
        let refund = payments
            .refund(
                "pay_fixture",
                RefundRequest::new(Money::egp(25_00)).refund_reference("rf_mf"),
            )
            .await
            .unwrap();
        assert_eq!(refund.status, "pending");
        drop(http);

        // Approved: the signed refund webhook, delivered many times at once, and the refund
        // status now listing it.
        let _http = myfatoorah_http(json!({"IsSuccess": true, "Data": {"RefundStatusResult": [
            {"RefundId": 309963, "RefundStatus": "Refunded", "RefundAmount": 25, "BaseCurrency": "EGP"}
        ]}}));
        let body = egypay::testing::fixture("myfatoorah/webhook_refund.json").unwrap();
        let request = egypay::testing::signed_webhook(&config, &body).unwrap();
        race_webhooks(&payments, "myfatoorah", request, "pay_fixture").await;
        let payment = payments.find_or_fail("pay_fixture").await.unwrap();
        assert_eq!(payment.status, PaymentStatus::PartiallyRefunded);
        assert_eq!(payment.refunded, Money::egp(25_00));
        assert_eq!(
            count(
                "payment_transaction_events",
                col("payment_transaction_id").eq(payment.id)
                    & col("to_status").eq("partially_refunded".to_owned()),
            )
            .await,
            1
        );

        // The app records the outcome of its own refund: the total stays 25, not 50.
        payments
            .complete_refund("rf_mf", egypay::OperationStatus::Succeeded, Some("309963".into()))
            .await
            .unwrap();
        let payment = payments.find_or_fail("pay_fixture").await.unwrap();
        assert_eq!(payment.refunded, Money::egp(25_00));
        assert_eq!(payment.refundable(), Money::egp(75_00));
        // And no more than what's left can be refunded.
        assert!(matches!(
            payments
                .refund("pay_fixture", RefundRequest::new(Money::egp(75_01)))
                .await,
            Err(egypay::Error::RefundExceedsPaid { .. })
        ));
    })
    .await;
    common::scenario("S-CONC-012");
}

/// Kashier's fixtures with the transaction record for `reference` (charged 100 EGP), after the
/// answers already registered on `http`.
fn kashier_http(
    reference: &str,
    mut http: laravel::http::client::HttpFake,
) -> laravel::http::client::HttpFake {
    for (path, pattern, body) in egypay::testing::FIXTURES {
        if pattern.is_empty() || !path.starts_with("kashier/") {
            continue;
        }
        let body = body
            .replace("\"0000000000\"", &format!("\"{reference}\""))
            .replace("\"105\"", "\"100\"");
        let value: serde_json::Value = serde_json::from_str(&body).unwrap();
        http = http.with(pattern, laravel::http::client::response().json(value));
    }
    http
}

#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
async fn parallel_webhooks_settle_a_3ds_token_charge_once() {
    let env = driver_env("kashier");
    let env: Vec<(&str, &str)> = env.iter().map(|(k, v)| (k.as_str(), v.as_str())).collect();
    with_database_env(&env, async |_| {
        let events = laravel::event::fake();
        let config = egypay::testing::test_config("kashier");
        let payments = Payments::current().await.unwrap();
        let customer =
            egypay::Customer::new("Test", "Customer", "c@example.com", "0123").id("01000000000");

        // A card saved by an earlier payment.
        let http = kashier_http(
            "pay_fixture",
            laravel::http::client::fake().prevent_stray_requests(),
        );
        payments
            .checkout(
                "kashier",
                CheckoutRequest::new(Money::egp(100_00))
                    .reference("pay_fixture")
                    .customer(customer.clone())
                    .save_card(),
            )
            .await
            .unwrap();
        let paid = egypay::testing::fixture("kashier/webhook_paid.json").unwrap();
        let request = egypay::testing::signed_webhook(&config, &paid).unwrap();
        egypay::webhook::handle(&payments, "kashier", &request).await;
        let card = payments.saved_cards("01000000000").await.unwrap()[0].id;
        drop(http);

        // The charge waits for 3-D Secure.
        let mut pending = egypay::testing::fixture("kashier/pay_with_token.json").unwrap();
        pending["response"]["status"] = json!("AUTHENTICATION_INITIATED");
        pending["response"]["authentication"] =
            json!({"redirectUrl": "https://test-fep.kashier.io/3ds/abc"});
        let _http = kashier_http(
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
                    .customer(customer),
            )
            .await
            .unwrap();
        assert_eq!(started.payment.status, PaymentStatus::RequiresAction);

        let mut paid = egypay::testing::fixture("kashier/webhook_paid.json").unwrap();
        paid["data"]["merchantOrderId"] = json!("pay_3ds");
        paid["data"]["kashierOrderId"] = json!("00000000-0000-4000-8000-000000000008");
        paid["data"]["transactionId"] = json!("TX-3DS");
        let request = egypay::testing::signed_webhook(&config, &paid).unwrap();
        race_webhooks(&payments, "kashier", request, "pay_3ds").await;
        paid_once(&payments, "pay_3ds").await;
        events.assert_dispatched_times::<egypay::events::PaymentSucceeded>(2);
    })
    .await;
    common::scenario("S-CONC-013");
}
