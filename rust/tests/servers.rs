//! The storage and webhook pipeline on the database servers (row locks, `insert_or_ignore`,
//! timestamps, index names and key lengths): PostgreSQL with `EGYPAY_TEST_POSTGRES_URL` and MySQL
//! with `EGYPAY_TEST_MYSQL_URL`, each naming a database the test may copy (CI sets both). A
//! backend without its URL is skipped, unless `EGYPAY_TEST_STRICT=1`.

// Amounts are written as pounds_piasters (`150_25` is 150.25 EGP).
#![allow(clippy::inconsistent_digit_grouping)]
#![cfg(any(feature = "postgres", feature = "mysql"))]

mod common;

use common::Backend;
use egypay::drivers::fake::FakeGateway;
use egypay::{CheckoutRequest, Error, Money, PaymentStatus, Payments, RefundRequest};
use laravel::testing::prelude::*;

#[cfg(feature = "postgres")]
#[tokio::test]
async fn payments_refunds_and_webhooks_on_postgres() {
    if flow(Backend::Postgres).await {
        common::scenario("S-DB-001");
    }
}

#[cfg(feature = "mysql")]
#[tokio::test]
async fn payments_refunds_and_webhooks_on_mysql() {
    if flow(Backend::Mysql).await {
        common::scenario("S-DB-002");
    }
}

/// Whether the backend was reachable (and the flow ran).
async fn flow(backend: Backend) -> bool {
    let Some((connection, url)) = backend.database() else {
        return false;
    };
    let app = common::configure(&[("DB_CONNECTION", connection), ("DATABASE_URL", &url)]).create();
    app.scope(async || {
        let fake = common::fake().await;
        let payments = Payments::current().await.unwrap();
        let started = payments
            .checkout(
                "fake",
                CheckoutRequest::new(Money::egp(120_00)).idempotency_key("pg-1"),
            )
            .await
            .unwrap();
        let reference = started.payment.reference.clone();
        let replay = payments
            .checkout(
                "fake",
                CheckoutRequest::new(Money::egp(120_00)).idempotency_key("pg-1"),
            )
            .await
            .unwrap();
        assert!(replay.replayed);

        let webhook = FakeGateway::paid_webhook(&reference, &Money::egp(120_00));
        for _ in 0..2 {
            let mut call = app.post("/egypay/webhooks/fake");
            for (name, value) in &webhook.headers {
                call = call.header(name, value);
            }
            call.body(webhook.body.clone()).await.assert_status(200);
        }
        assert_eq!(
            payments.find_or_fail(&reference).await.unwrap().status,
            PaymentStatus::Paid
        );

        fake.set_status(&reference, PaymentStatus::Paid);
        payments
            .refund(&reference, RefundRequest::new(Money::egp(100_00)))
            .await
            .unwrap();
        let too_much = payments
            .refund(&reference, RefundRequest::new(Money::egp(20_01)))
            .await;
        assert!(matches!(too_much, Err(Error::RefundExceedsPaid { .. })));
        let payment = payments.find_or_fail(&reference).await.unwrap();
        assert_eq!(payment.status, PaymentStatus::PartiallyRefunded);
        assert_eq!(payment.refunded, Money::egp(100_00));
        assert_eq!(payments.history(&reference).await.unwrap().len(), 3);

        app.travel(laravel::time::SignedDuration::from_mins(30));
        let open = payments
            .checkout("fake", CheckoutRequest::new(Money::egp(5_00)))
            .await
            .unwrap();
        fake.set_status(&open.payment.reference, PaymentStatus::Expired);
        app.travel(laravel::time::SignedDuration::from_mins(30));
        let report = payments
            .reconcile(laravel::time::SignedDuration::from_mins(15), 10)
            .await
            .unwrap();
        assert_eq!((report.checked, report.changed), (1, 1));
    })
    .await;
    true
}
