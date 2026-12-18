//! Duplicate, concurrent, out-of-order and forged webhooks: a payment settles exactly once.
//!
//! The deliveries run as parallel tasks on a multi-threaded runtime, so on MySQL and PostgreSQL
//! they race on separate pooled connections.

// Amounts are written as pounds_piasters (`150_25` is 150.25 EGP).
#![allow(clippy::inconsistent_digit_grouping)]
#![cfg(feature = "sqlite")]

mod common;

use egypay::drivers::fake::{FakeGateway, SIGNATURE_HEADER, TEST_SECRET};
use egypay::events::{PaymentStatusChanged, PaymentSucceeded, WebhookRejected};
use egypay::{CheckoutRequest, IncomingRequest, Money, PaymentStatus, Payments};
use laravel::db::col;
use serde_json::json;

const DELIVERIES: usize = 12;

async fn start(minor: i64) -> (Payments, String) {
    let payments = Payments::current().await.unwrap();
    let reference = payments
        .checkout("fake", CheckoutRequest::new(Money::egp(minor)))
        .await
        .unwrap()
        .payment
        .reference;
    (payments, reference)
}

fn signed(payload: &serde_json::Value) -> IncomingRequest {
    FakeGateway::webhook(TEST_SECRET, payload)
}

/// Deliver every request at once, each on its own task; the HTTP statuses.
async fn deliver_all(payments: &Payments, requests: Vec<IncomingRequest>) -> Vec<u16> {
    let handles: Vec<_> = requests
        .into_iter()
        .map(|request| {
            let payments = payments.clone();
            laravel::task::spawn(async move {
                egypay::webhook::handle(&payments, "fake", &request)
                    .await
                    .status
            })
        })
        .collect();
    let mut statuses = Vec::new();
    for handle in handles {
        statuses.push(handle.await.unwrap());
    }
    statuses
}

async fn transitions_to(id: i64, status: &str) -> u64 {
    laravel::db::table("payment_transaction_events")
        .filter(col("payment_transaction_id").eq(id) & col("to_status").eq(status.to_owned()))
        .filter(col("from_status").ne(status.to_owned()))
        .count()
        .await
        .unwrap()
}

async fn outbox_rows(id: i64, kind: &str) -> u64 {
    laravel::db::table("payment_outbox")
        .filter(col("payment_transaction_id").eq(id) & col("kind").eq(kind.to_owned()))
        .count()
        .await
        .unwrap()
}

#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
async fn identical_webhooks_in_parallel_settle_once() {
    let app = common::app();
    app.scope(async || {
        let events = laravel::event::fake();
        common::fake().await;
        let (payments, reference) = start(120_00).await;
        let request = FakeGateway::paid_webhook(&reference, &Money::egp(120_00));
        let statuses = deliver_all(&payments, vec![request; DELIVERIES]).await;
        assert!(statuses.iter().all(|status| *status == 200), "{statuses:?}");

        let payment = payments.find_or_fail(&reference).await.unwrap();
        assert_eq!(payment.status, PaymentStatus::Paid);
        assert_eq!(transitions_to(payment.id, "paid").await, 1);
        assert_eq!(outbox_rows(payment.id, "status_changed").await, 1);
        events.assert_dispatched_times::<PaymentSucceeded>(1);
        // One receipt for the one provider event.
        let receipts = laravel::db::table("payment_webhook_receipts")
            .count()
            .await
            .unwrap();
        assert_eq!(receipts, 1);
    })
    .await;
    common::scenario("S-CONC-001");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
async fn distinct_events_racing_to_paid_settle_once() {
    let app = common::app();
    app.scope(async || {
        let events = laravel::event::fake();
        let fake = common::fake().await;
        let (payments, reference) = start(130_00).await;
        fake.set_status(&reference, PaymentStatus::Paid);
        // Different provider events (retries with new ids, a capture notice…) all saying "paid".
        let requests: Vec<_> = (0..DELIVERIES)
            .map(|n| {
                signed(&json!({
                    "event_id": format!("evt_{n}"),
                    "reference": reference,
                    "status": "paid",
                    "amount_minor": 130_00,
                    "currency": "EGP",
                }))
            })
            .collect();
        // An inquiry races them too.
        let sync = {
            let payments = payments.clone();
            let reference = reference.clone();
            laravel::task::spawn(async move { payments.sync(&reference).await })
        };
        let statuses = deliver_all(&payments, requests).await;
        sync.await.unwrap().unwrap();
        assert!(statuses.iter().all(|status| *status == 200), "{statuses:?}");

        let payment = payments.find_or_fail(&reference).await.unwrap();
        assert_eq!(payment.status, PaymentStatus::Paid);
        assert_eq!(transitions_to(payment.id, "paid").await, 1);
        assert_eq!(outbox_rows(payment.id, "status_changed").await, 1);
        events.assert_dispatched_times::<PaymentSucceeded>(1);
    })
    .await;
    common::scenario("S-CONC-002");
}

#[tokio::test]
async fn out_of_order_webhooks_never_move_a_payment_backwards() {
    let app = common::app();
    app.scope(async || {
        let events = laravel::event::fake();
        common::fake().await;
        let (payments, reference) = start(140_00).await;
        let status = |status: &str, n: u32| {
            signed(&json!({
                "event_id": format!("evt_{status}_{n}"),
                "reference": reference,
                "status": status,
                "amount_minor": 140_00,
                "currency": "EGP",
            }))
        };
        // "paid" arrives before the "pending" and "failed" notices sent earlier.
        for request in [status("paid", 1), status("pending", 2), status("failed", 3)] {
            let response = egypay::webhook::handle(&payments, "fake", &request).await;
            assert_eq!(response.status, 200);
        }
        let payment = payments.find_or_fail(&reference).await.unwrap();
        assert_eq!(payment.status, PaymentStatus::Paid);
        events.assert_dispatched_times::<PaymentStatusChanged>(1);
    })
    .await;
    common::scenario("S-CONC-003");
}

#[tokio::test]
async fn forged_webhooks_are_rejected_and_never_stored() {
    let app = common::app();
    app.scope(async || {
        let events = laravel::event::fake();
        common::fake().await;
        let (payments, reference) = start(150_00).await;
        let body = json!({
            "reference": reference,
            "status": "paid",
            "amount_minor": 150_00,
            "currency": "EGP",
        });

        // Signed with another secret.
        let forged = FakeGateway::webhook("not-the-secret", &body);
        // Signed, then tampered with.
        let mut tampered = FakeGateway::paid_webhook(&reference, &Money::egp(1_00));
        tampered.body = body.to_string().into_bytes();
        // No signature at all.
        let unsigned = IncomingRequest::post(body.to_string().into_bytes())
            .header("content-type", "application/json");
        // A signature header with garbage.
        let garbage =
            IncomingRequest::post(body.to_string().into_bytes()).header(SIGNATURE_HEADER, "zz");

        for request in [forged, tampered, unsigned, garbage] {
            let response = egypay::webhook::handle(&payments, "fake", &request).await;
            assert_eq!(response.status, 401);
        }
        let receipts = laravel::db::table("payment_webhook_receipts")
            .count()
            .await
            .unwrap();
        assert_eq!(receipts, 0);
        assert_eq!(
            payments.find_or_fail(&reference).await.unwrap().status,
            PaymentStatus::Pending
        );
        events.assert_dispatched_times::<WebhookRejected>(4);
        events.assert_not_dispatched::<PaymentSucceeded>();
    })
    .await;
    common::scenario("S-CONC-004");
}

#[tokio::test]
async fn a_webhook_for_another_gateway_s_payment_is_ignored() {
    let app = common::configure(&[
        ("EGYPAY_DRIVERS", "backup"),
        ("EGYPAY_BACKUP_DRIVER", "fake"),
        ("EGYPAY_BACKUP_SECRET", TEST_SECRET),
    ])
    .create();
    app.scope(async || {
        let egypay = common::egypay().await;
        egypay.fake("fake");
        egypay.fake("backup");
        let (payments, reference) = start(160_00).await;
        // A genuine "backup" webhook naming a payment "fake" created: not backup's to settle.
        let response = egypay::webhook::handle(
            &payments,
            "backup",
            &FakeGateway::paid_webhook(&reference, &Money::egp(160_00)),
        )
        .await;
        assert_eq!(response.status, 200);
        assert_eq!(
            payments.find_or_fail(&reference).await.unwrap().status,
            PaymentStatus::Pending
        );
    })
    .await;
    common::scenario("S-CONC-005");
}

#[tokio::test]
async fn the_single_callback_url_identifies_the_gateway_by_signature() {
    let app = common::configure(&[
        ("EGYPAY_DRIVERS", "backup"),
        ("EGYPAY_BACKUP_DRIVER", "fake"),
        ("EGYPAY_BACKUP_SECRET", "backup-secret"),
        ("EGYPAY_CALLBACK_GATEWAYS", "fake,backup"),
    ])
    .create();
    app.scope(async || {
        let egypay = common::egypay().await;
        egypay.fake("fake");
        egypay.fake("backup");
        let payments = Payments::current().await.unwrap();
        let started = payments
            .checkout("backup", CheckoutRequest::new(Money::egp(170_00)))
            .await
            .unwrap();
        let reference = started.payment.reference;
        let body = json!({
            "reference": reference,
            "status": "paid",
            "amount_minor": 170_00,
            "currency": "EGP",
        });

        // Signed with the primary's secret: it verifies as "fake", which doesn't own the payment.
        let wrong = egypay::webhook::handle_any(&payments, &signed(&body)).await;
        assert_eq!(wrong.status, 200);
        assert_eq!(
            payments.find_or_fail(&reference).await.unwrap().status,
            PaymentStatus::Pending
        );

        // Signed by nobody: rejected.
        let nobody =
            egypay::webhook::handle_any(&payments, &FakeGateway::webhook("nobody", &body)).await;
        assert_eq!(nobody.status, 401);

        // Signed with backup's secret: settles.
        let right =
            egypay::webhook::handle_any(&payments, &FakeGateway::webhook("backup-secret", &body))
                .await;
        assert_eq!(right.status, 200);
        assert_eq!(
            payments.find_or_fail(&reference).await.unwrap().status,
            PaymentStatus::Paid
        );
    })
    .await;
    common::scenario("S-CONC-006");
}
