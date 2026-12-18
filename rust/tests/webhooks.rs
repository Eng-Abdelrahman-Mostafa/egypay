//! The webhook, return and status routes end to end, through HTTP, and the commands.

// The test application runs on SQLite in memory (`tests/common`).
#![cfg(feature = "sqlite")]
// Amounts are written as pounds_piasters (`150_25` is 150.25 EGP).
#![allow(clippy::inconsistent_digit_grouping)]

mod common;

use egypay::drivers::fake::{FakeGateway, SIGNATURE_HEADER, TEST_SECRET};
use egypay::events::{
    AmountMismatch, PaymentRefunded, PaymentSucceeded, WebhookReceived, WebhookRejected,
};
use egypay::{CheckoutRequest, IncomingRequest, Money, PaymentStatus, Payments, RefundRequest};
use laravel::Application;
use laravel::testing::TestResponse;
use laravel::testing::prelude::*;
use serde_json::{Value, json};

/// POST a fake-driver webhook through the route.
async fn post(app: &Application, uri: &str, request: &IncomingRequest) -> TestResponse {
    let mut call = app.post(uri);
    for (name, value) in &request.headers {
        call = call.header(name, value);
    }
    call.body(request.body.clone()).await
}

fn paid(reference: &str, minor: i64) -> IncomingRequest {
    FakeGateway::paid_webhook(reference, &Money::egp(minor))
}

async fn start(amount: i64) -> String {
    Payments::current()
        .await
        .unwrap()
        .checkout("fake", CheckoutRequest::new(Money::egp(amount)))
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

async fn receipts() -> Vec<(String, i64)> {
    #[derive(laravel::db::FromRow)]
    struct Row {
        status: String,
        attempts: i64,
    }
    laravel::db::table("payment_webhook_receipts")
        .order_by(laravel::db::col("id").asc())
        .get::<Row>()
        .await
        .unwrap()
        .into_iter()
        .map(|row| (row.status, row.attempts))
        .collect()
}

#[tokio::test]
async fn a_signed_webhook_settles_once_and_replays_are_acknowledged() {
    let app = common::app();
    app.scope(async || {
        let events = laravel::event::fake();
        common::fake().await;
        let reference = start(250_00).await;

        let response = post(&app, "/egypay/webhooks/fake", &paid(&reference, 250_00)).await;
        response.assert_status(200);
        assert_eq!(status_of(&reference).await, PaymentStatus::Paid);
        events.assert_dispatched_times::<PaymentSucceeded>(1);

        // The provider retries the same event: acknowledged, not processed again.
        let replay = post(&app, "/egypay/webhooks/fake", &paid(&reference, 250_00)).await;
        replay.assert_status(200);
        events.assert_dispatched_times::<PaymentSucceeded>(1);
        events.assert_dispatched_where::<WebhookReceived>(|event| event.duplicate);
        assert_eq!(receipts().await, vec![("processed".to_owned(), 1)]);

        // GET works too (some providers call back with GET).
        let get = paid(&reference, 250_00);
        app.get("/egypay/webhooks/fake")
            .header(SIGNATURE_HEADER, &get.headers[SIGNATURE_HEADER])
            .body(get.body.clone())
            .await
            .assert_status(200);
    })
    .await;
    common::scenario("S-WH-001");
}

#[tokio::test]
async fn forged_unsigned_and_unknown_webhooks_are_refused() {
    let app = common::app();
    app.scope(async || {
        let events = laravel::event::fake();
        common::fake().await;
        let reference = start(100_00).await;

        // No signature at all.
        let body = json!({"event_id": "e1", "reference": reference, "status": "paid", "amount_minor": 100_00, "currency": "EGP"});
        app.post("/egypay/webhooks/fake")
            .json(&body)
            .await
            .assert_status(401);

        // Signed with the wrong secret.
        let forged = FakeGateway::webhook("not-the-secret", &body);
        post(&app, "/egypay/webhooks/fake", &forged)
            .await
            .assert_status(401);

        // A valid signature over a different body.
        let signed = paid(&reference, 100_00);
        let mut tampered = signed.clone();
        tampered.body = String::from_utf8(signed.body.clone())
            .unwrap()
            .replace("10000", "1")
            .into_bytes();
        post(&app, "/egypay/webhooks/fake", &tampered)
            .await
            .assert_status(401);

        // Unknown and unconfigured drivers.
        post(&app, "/egypay/webhooks/nope", &signed)
            .await
            .assert_status(404);
        post(&app, "/egypay/webhooks/paymob", &signed)
            .await
            .assert_status(401);

        assert_eq!(status_of(&reference).await, PaymentStatus::Pending);
        assert!(receipts().await.is_empty());
        events.assert_dispatched_times::<WebhookRejected>(5);
        events.assert_dispatched_where::<WebhookRejected>(|event| {
            event.reason == "invalid signature" && event.status == 401
        });
        events.assert_not_dispatched::<PaymentSucceeded>();
    })
    .await;
    common::scenario("S-WH-002");
}

#[tokio::test]
async fn amounts_must_match_and_unknown_payments_are_ignored() {
    let app = common::app();
    app.scope(async || {
        let events = laravel::event::fake();
        common::fake().await;
        let reference = start(300_00).await;

        let short = post(&app, "/egypay/webhooks/fake", &paid(&reference, 3_00)).await;
        short.assert_status(200);
        assert_eq!(status_of(&reference).await, PaymentStatus::Pending);
        events.assert_dispatched_times::<AmountMismatch>(1);

        // A payment without an amount settles nothing either.
        let no_amount = FakeGateway::webhook(
            TEST_SECRET,
            &json!({"event_id": "e-no-amount", "reference": reference, "status": "paid"}),
        );
        post(&app, "/egypay/webhooks/fake", &no_amount)
            .await
            .assert_status(200);
        assert_eq!(status_of(&reference).await, PaymentStatus::Pending);
        events.assert_dispatched_where::<AmountMismatch>(|event| event.received.is_none());

        let unknown = post(&app, "/egypay/webhooks/fake", &paid("pay_unknown", 1_00)).await;
        unknown.assert_status(200);
        let stored = receipts().await;
        assert_eq!(stored.last().unwrap().0, "ignored");
    })
    .await;
    common::scenario("S-WH-003");
}

#[tokio::test]
async fn refund_webhooks_take_totals_from_the_provider() {
    let app = common::app();
    app.scope(async || {
        let events = laravel::event::fake();
        let fake = common::fake().await;
        let payments = Payments::current().await.unwrap();
        let reference = start(100_00).await;
        post(&app, "/egypay/webhooks/fake", &paid(&reference, 100_00))
            .await
            .assert_status(200);
        fake.set_status(&reference, PaymentStatus::Paid);
        payments
            .refund(&reference, RefundRequest::new(Money::egp(30_00)))
            .await
            .unwrap();

        // The provider reports the refund with a "refunded" status and the refund's amount.
        let refund_event = FakeGateway::webhook(
            TEST_SECRET,
            &json!({"event_id": "r1", "kind": "refund", "reference": reference, "status": "refunded", "amount_minor": 30_00, "currency": "EGP"}),
        );
        post(&app, "/egypay/webhooks/fake", &refund_event)
            .await
            .assert_status(200);
        let payment = payments.find_or_fail(&reference).await.unwrap();
        assert_eq!(payment.status, PaymentStatus::PartiallyRefunded);
        assert_eq!(payment.refunded, Money::egp(30_00));
        events.assert_dispatched_times::<PaymentRefunded>(1);
    })
    .await;
    common::scenario("S-WH-004");
}

#[tokio::test]
async fn queued_processing_and_failed_receipts_are_retried() {
    let app = common::configure(&[("EGYPAY_WEBHOOK_QUEUE", "true")]).create();
    app.scope(async || {
        let fake = common::fake().await;
        let reference = start(40_00).await;
        post(&app, "/egypay/webhooks/fake", &paid(&reference, 40_00))
            .await
            .assert_status(200);
        assert_eq!(status_of(&reference).await, PaymentStatus::Paid);

        // A refund event needs an inquiry; the provider is down, so processing fails.
        fake.fail_next(egypay::Error::Http {
            connected: true,
            driver: "fake".into(),
            message: "connection reset".into(),
            timeout: false,
        });
        let refund_event = FakeGateway::webhook(
            TEST_SECRET,
            &json!({"event_id": "r-down", "kind": "refund", "reference": reference, "status": "refunded"}),
        );
        post(&app, "/egypay/webhooks/fake", &refund_event).await;
        let stored = receipts().await;
        assert_eq!(stored.last().unwrap().0, "failed");

        // The retry command picks it up once it's old enough.
        app.travel(laravel::time::SignedDuration::from_mins(5));
        app.command("egypay:webhooks:retry --older-than 1")
            .await
            .assert_successful()
            .assert_output_contains("1 retried, 1 processed");
        assert_eq!(receipts().await.last().unwrap().0, "processed");
    })
    .await;
    common::scenario("S-WH-005");
}

#[tokio::test]
async fn the_return_route_inquires_and_never_settles_from_the_query() {
    let app = common::app();
    app.scope(async || {
        let fake = common::fake().await;
        let reference = start(60_00).await;

        // The browser claims success; the provider says pending.
        let uri = format!("/egypay/return/fake?reference={reference}&status=paid");
        app.get(&uri)
            .await
            .assert_status(303)
            .assert_redirect_to(format!("/pending?reference={reference}&status=pending"));
        assert_eq!(status_of(&reference).await, PaymentStatus::Pending);
        assert_eq!(fake.inquiries(), vec![reference.clone()]);

        fake.set_status(&reference, PaymentStatus::Paid);
        app.get(&uri)
            .await
            .assert_redirect_to(format!("/paid?reference={reference}&status=paid"));
        assert_eq!(status_of(&reference).await, PaymentStatus::Paid);

        fake.set_status(&reference, PaymentStatus::Failed);
        let failed = start(10_00).await;
        fake.set_status(&failed, PaymentStatus::Failed);
        app.get(format!("/egypay/return/fake?reference={failed}"))
            .await
            .assert_redirect_to(format!("/failed?reference={failed}&status=failed"));

        app.get("/egypay/return/fake?reference=pay_nobody")
            .await
            .assert_redirect_to("/pending?status=unknown");
    })
    .await;
    common::scenario("S-WH-006");
}

#[tokio::test]
async fn the_status_route_is_opt_in() {
    let app = common::app();
    app.scope(async || {
        common::fake().await;
        let reference = start(70_00).await;
        let response = app.get(format!("/egypay/transactions/{reference}")).await;
        response.assert_status(200);
        let body: Value = response.json();
        assert_eq!(body["status"], "pending");
        assert_eq!(body["amount"], "70.00");
        assert_eq!(
            body["link"],
            format!("https://fake.egypay.test/checkout/{reference}")
        );
        response.assert_header("cache-control", "no-store");
        app.get("/egypay/transactions/pay_missing")
            .await
            .assert_status(404);
    })
    .await;

    let closed = common::configure(&[("EGYPAY_STATUS_ROUTE", "false")]).create();
    closed
        .scope(async || {
            common::fake().await;
            let reference = start(70_00).await;
            closed
                .get(format!("/egypay/transactions/{reference}"))
                .await
                .assert_status(404);
        })
        .await;
    common::scenario("S-WH-007");
}

#[cfg(not(feature = "tenancy"))]
#[tokio::test]
async fn tenant_urls_without_tenancy_are_not_found() {
    let app = common::app();
    app.scope(async || {
        common::fake().await;
        let reference = start(10_00).await;
        post(&app, "/egypay/webhooks/fake/acme", &paid(&reference, 10_00))
            .await
            .assert_status(404);
        assert_eq!(status_of(&reference).await, PaymentStatus::Pending);
    })
    .await;
    common::scenario("S-WH-008");
}

#[tokio::test]
async fn commands_list_drivers_and_reconcile() {
    let app = common::app();
    app.scope(async || {
        let fake = common::fake().await;
        app.command("egypay:drivers")
            .await
            .assert_successful()
            .assert_output_contains("fake")
            .assert_output_contains("paymob");

        let reference = start(80_00).await;
        fake.set_status(&reference, PaymentStatus::Paid);
        app.travel(laravel::time::SignedDuration::from_mins(30));
        app.command("egypay:reconcile")
            .await
            .assert_successful()
            .assert_output_contains("1 checked, 1 changed");
        assert_eq!(status_of(&reference).await, PaymentStatus::Paid);

        // Nothing left to check.
        app.command("egypay:reconcile")
            .await
            .assert_successful()
            .assert_output_contains("0 checked");
    })
    .await;
    common::scenario("S-WH-009");
}
