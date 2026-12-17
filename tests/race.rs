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

use common::isolated::with_database;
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
}
