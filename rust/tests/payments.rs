//! Stored payments: checkout idempotency, settlement, refunds, voids, captures, cancellations.

// The test application runs on SQLite in memory (`tests/common`).
#![cfg(feature = "sqlite")]
// Amounts are written as pounds_piasters (`150_25` is 150.25 EGP).
#![allow(clippy::inconsistent_digit_grouping)]

mod common;

use egypay::events::{AmountMismatch, PaymentRefunded, PaymentStatusChanged, PaymentSucceeded};
use egypay::{CheckoutRequest, Error, Money, PaymentStatus, Payments, RefundRequest};

async fn paid(
    payments: &Payments,
    fake: &egypay::drivers::fake::FakeGateway,
    amount: i64,
) -> String {
    let started = payments
        .checkout("fake", CheckoutRequest::new(Money::egp(amount)))
        .await
        .unwrap();
    let reference = started.payment.reference.clone();
    fake.set_status(&reference, PaymentStatus::Paid);
    assert_eq!(
        payments.sync(&reference).await.unwrap().status,
        PaymentStatus::Paid
    );
    reference
}

#[tokio::test]
async fn checkout_stores_a_pending_payment_with_its_action() {
    let app = common::app();
    app.scope(async || {
        let fake = common::fake().await;
        let payments = Payments::current().await.unwrap();
        let started = payments
            .checkout(
                "fake",
                CheckoutRequest::new(Money::egp(150_00))
                    .description("Course")
                    .metadata("order_id", 42),
            )
            .await
            .unwrap();
        assert!(!started.replayed);
        assert_eq!(started.payment.status, PaymentStatus::Pending);
        assert!(started.payment.reference.starts_with("pay_"));
        assert_eq!(
            started.payment.provider_reference.as_deref(),
            Some(&*format!("fake_{}", started.payment.reference))
        );
        assert_eq!(started.payment.metadata["order_id"], 42);
        assert_eq!(
            started.to_frontend()["link"],
            format!(
                "https://fake.egypay.test/checkout/{}",
                started.payment.reference
            )
        );

        // The webhook and return URLs default to egypay's routes.
        let sent = &fake.checkouts()[0];
        assert_eq!(
            sent.webhook_url.as_deref(),
            Some("https://shop.test/egypay/webhooks/fake")
        );
        assert_eq!(
            sent.return_url.as_deref(),
            Some("https://shop.test/egypay/return/fake")
        );

        let found = payments
            .find_or_fail(&started.payment.reference)
            .await
            .unwrap();
        assert_eq!(found.amount, Money::egp(150_00));
        let history = payments.history(&found.reference).await.unwrap();
        assert_eq!(history.len(), 1);
        assert_eq!(history[0].to_status, "pending");
        assert_eq!(history[0].source, "checkout");
        assert!(matches!(
            payments.find_or_fail("pay_missing").await,
            Err(Error::NotFound(_))
        ));
    })
    .await;
    common::scenario("S-PAY-001");
}

#[tokio::test]
async fn idempotency_keys_replay_conflict_and_allow_retry_after_failure() {
    let app = common::app();
    app.scope(async || {
        let fake = common::fake().await;
        let payments = Payments::current().await.unwrap();
        let request = || CheckoutRequest::new(Money::egp(99_00)).idempotency_key("order-1");

        let first = payments.checkout("fake", request()).await.unwrap();
        let again = payments.checkout("fake", request()).await.unwrap();
        assert!(again.replayed);
        assert_eq!(again.payment.reference, first.payment.reference);
        assert_eq!(again.checkout.action, first.checkout.action);
        fake.assert_checkout_count(1);

        let conflict = payments
            .checkout(
                "fake",
                CheckoutRequest::new(Money::egp(100_00)).idempotency_key("order-1"),
            )
            .await;
        assert!(matches!(conflict, Err(Error::IdempotencyConflict(key)) if key == "order-1"));

        // A clear refusal leaves a failed row; the same key can try again.
        fake.fail_next(Error::Provider {
            driver: "fake".into(),
            status: Some(422),
            code: None,
            message: "refused".into(),
        });
        let failed = payments
            .checkout(
                "fake",
                CheckoutRequest::new(Money::egp(10_00)).idempotency_key("order-2"),
            )
            .await;
        assert!(matches!(failed, Err(Error::Provider { .. })));
        let retried = payments
            .checkout(
                "fake",
                CheckoutRequest::new(Money::egp(10_00)).idempotency_key("order-2"),
            )
            .await
            .unwrap();
        assert!(!retried.replayed);
        assert_eq!(retried.payment.status, PaymentStatus::Pending);

        // A server error may hide a payment the provider created: the row stays pending for
        // reconciliation and the key is not retried.
        fake.fail_next(Error::Provider {
            driver: "fake".into(),
            status: Some(502),
            code: None,
            message: "bad gateway".into(),
        });
        let unknown = payments
            .checkout(
                "fake",
                CheckoutRequest::new(Money::egp(10_00)).idempotency_key("order-3"),
            )
            .await;
        assert!(matches!(unknown, Err(Error::Provider { .. })));
        let again = payments
            .checkout(
                "fake",
                CheckoutRequest::new(Money::egp(10_00)).idempotency_key("order-3"),
            )
            .await;
        assert!(matches!(again, Err(Error::InvalidState { .. })));

        // A reference can't be reused.
        let reused = payments
            .checkout(
                "fake",
                CheckoutRequest::new(Money::egp(10_00)).reference(first.payment.reference.clone()),
            )
            .await;
        assert!(matches!(reused, Err(Error::InvalidRequest(_))));
    })
    .await;
    common::scenario("S-PAY-002");
}

#[tokio::test]
async fn inquiries_settle_with_events_and_never_go_backwards() {
    let app = common::app();
    app.scope(async || {
        let events = laravel::event::fake();
        let fake = common::fake().await;
        let payments = Payments::current().await.unwrap();
        let reference = paid(&payments, &fake, 50_00).await;
        events.assert_dispatched_times::<PaymentSucceeded>(1);
        events.assert_dispatched_where::<PaymentStatusChanged>(|event| {
            event.from == PaymentStatus::Pending && event.to == PaymentStatus::Paid
        });
        let payment = payments.find_or_fail(&reference).await.unwrap();
        assert!(payment.paid_at.is_some());

        // A later "failed" report doesn't undo a payment.
        fake.set_status(&reference, PaymentStatus::Failed);
        assert_eq!(
            payments.sync(&reference).await.unwrap().status,
            PaymentStatus::Paid
        );
        events.assert_dispatched_times::<PaymentSucceeded>(1);
        assert_eq!(payments.history(&reference).await.unwrap().len(), 2);
    })
    .await;
    common::scenario("S-PAY-003");
}

#[tokio::test]
async fn a_different_amount_is_recorded_and_never_settled() {
    let app = common::app();
    app.scope(async || {
        let events = laravel::event::fake();
        let fake = common::fake().await;
        let payments = Payments::current().await.unwrap();
        let started = payments
            .checkout("fake", CheckoutRequest::new(Money::egp(500_00)))
            .await
            .unwrap();
        let reference = started.payment.reference;
        fake.set_status(&reference, PaymentStatus::Paid);
        fake.set_amount(&reference, Money::egp(1_00));
        let payment = payments.sync(&reference).await.unwrap();
        assert_eq!(payment.status, PaymentStatus::Pending);
        assert!(payment.last_error.unwrap().contains("amount mismatch"));
        events.assert_dispatched_where::<AmountMismatch>(|event| {
            event.expected == Money::egp(500_00) && event.received == Some(Money::egp(1_00))
        });
        events.assert_not_dispatched::<PaymentSucceeded>();
        let history = payments.history(&reference).await.unwrap();
        assert!(
            history
                .last()
                .unwrap()
                .note
                .as_deref()
                .unwrap()
                .contains("amount mismatch")
        );
    })
    .await;
    common::scenario("S-PAY-004");
}

#[tokio::test]
async fn refunds_are_reserved_bounded_idempotent_and_tracked() {
    let app = common::app();
    app.scope(async || {
        let events = laravel::event::fake();
        let fake = common::fake().await;
        let payments = Payments::current().await.unwrap();
        let reference = paid(&payments, &fake, 100_00).await;

        let first = payments
            .refund(
                &reference,
                RefundRequest::new(Money::egp(30_00)).refund_reference("r-1"),
            )
            .await
            .unwrap();
        assert_eq!(first.status, "succeeded");
        let payment = payments.find_or_fail(&reference).await.unwrap();
        assert_eq!(payment.status, PaymentStatus::PartiallyRefunded);
        assert_eq!(payment.refunded, Money::egp(30_00));
        fake.assert_refunded(&reference, &Money::egp(30_00));

        // Same reference: the first refund, no second provider call.
        let again = payments
            .refund(
                &reference,
                RefundRequest::new(Money::egp(30_00)).refund_reference("r-1"),
            )
            .await
            .unwrap();
        assert_eq!(again.id, first.id);
        assert_eq!(fake.refunds().len(), 1);
        let conflict = payments
            .refund(
                &reference,
                RefundRequest::new(Money::egp(31_00)).refund_reference("r-1"),
            )
            .await;
        assert!(matches!(conflict, Err(Error::IdempotencyConflict(_))));

        // Never above what was paid.
        let too_much = payments
            .refund(&reference, RefundRequest::new(Money::egp(70_01)))
            .await;
        assert!(matches!(too_much, Err(Error::RefundExceedsPaid { .. })));
        let wrong_currency = payments
            .refund(
                &reference,
                RefundRequest::new(Money::new(1_00, "USD".parse().unwrap())),
            )
            .await;
        assert!(matches!(wrong_currency, Err(Error::InvalidRequest(_))));

        payments
            .refund(&reference, RefundRequest::new(Money::egp(20_00)))
            .await
            .unwrap();
        let payment = payments.find_or_fail(&reference).await.unwrap();
        assert_eq!(payment.status, PaymentStatus::PartiallyRefunded);
        assert_eq!(payment.refunded, Money::egp(50_00));

        payments
            .refund(&reference, RefundRequest::new(Money::egp(50_00)))
            .await
            .unwrap();
        let payment = payments.find_or_fail(&reference).await.unwrap();
        assert_eq!(payment.status, PaymentStatus::Refunded);
        assert_eq!(payment.refundable(), Money::egp(0));
        assert_eq!(payments.refunds(&reference).await.unwrap().len(), 3);
        events.assert_dispatched_times::<PaymentRefunded>(3);

        let after = payments
            .refund(&reference, RefundRequest::new(Money::egp(1)))
            .await;
        assert!(matches!(after, Err(Error::InvalidState { .. })));
    })
    .await;
    common::scenario("S-PAY-005");
}

#[tokio::test]
async fn a_failed_provider_refund_releases_the_reservation() {
    let app = common::app();
    app.scope(async || {
        let fake = common::fake().await;
        let payments = Payments::current().await.unwrap();
        let reference = paid(&payments, &fake, 100_00).await;
        fake.fail_next(Error::Provider {
            driver: "fake".into(),
            status: Some(400),
            code: Some("refund_rejected".into()),
            message: "rejected".into(),
        });
        let failed = payments
            .refund(&reference, RefundRequest::new(Money::egp(100_00)))
            .await;
        assert!(matches!(failed, Err(Error::Provider { .. })));
        let refunds = payments.refunds(&reference).await.unwrap();
        assert_eq!(refunds[0].status, "failed");
        // The full amount is still refundable.
        payments
            .refund(&reference, RefundRequest::new(Money::egp(100_00)))
            .await
            .unwrap();
        assert_eq!(
            payments.find_or_fail(&reference).await.unwrap().status,
            PaymentStatus::Refunded
        );
    })
    .await;
    common::scenario("S-PAY-006");
}

#[tokio::test]
async fn void_capture_cancel_and_manual_marks_follow_the_status_machine() {
    let app = common::app();
    app.scope(async || {
        let fake = common::fake().await;
        let payments = Payments::current().await.unwrap();

        let open = payments
            .checkout("fake", CheckoutRequest::new(Money::egp(10_00)))
            .await
            .unwrap();
        assert!(matches!(
            payments.void(&open.payment.reference).await,
            Err(Error::InvalidState { .. })
        ));
        assert!(matches!(
            payments.capture(&open.payment.reference, None).await,
            Err(Error::InvalidState { .. })
        ));
        let cancelled = payments.cancel(&open.payment.reference).await.unwrap();
        assert_eq!(cancelled.status, PaymentStatus::Cancelled);
        assert!(cancelled.cancelled_at.is_some());

        let authorized = payments
            .checkout("fake", CheckoutRequest::new(Money::egp(20_00)))
            .await
            .unwrap();
        fake.set_status(&authorized.payment.reference, PaymentStatus::Authorized);
        payments.sync(&authorized.payment.reference).await.unwrap();
        let captured = payments
            .capture(&authorized.payment.reference, None)
            .await
            .unwrap();
        assert_eq!(captured.status, PaymentStatus::Paid);
        let voided = payments.void(&authorized.payment.reference).await.unwrap();
        assert_eq!(voided.status, PaymentStatus::Voided);
        assert_eq!(fake.voids(), vec![authorized.payment.reference.clone()]);

        let manual = payments
            .checkout("fake", CheckoutRequest::new(Money::egp(30_00)))
            .await
            .unwrap();
        let marked = payments
            .mark(
                &manual.payment.reference,
                PaymentStatus::Paid,
                "paid at the branch",
            )
            .await
            .unwrap();
        assert_eq!(marked.status, PaymentStatus::Paid);
        let history = payments.history(&manual.payment.reference).await.unwrap();
        assert_eq!(
            history.last().unwrap().note.as_deref(),
            Some("paid at the branch")
        );
        assert_eq!(history.last().unwrap().source, "manual");
        let backwards = payments
            .mark(&manual.payment.reference, PaymentStatus::Pending, "undo")
            .await;
        assert!(matches!(backwards, Err(Error::InvalidState { .. })));
    })
    .await;
    common::scenario("S-PAY-007");
}

#[tokio::test]
async fn reconcile_inquires_stale_open_payments() {
    let app = common::app();
    app.scope(async || {
        let fake = common::fake().await;
        let payments = Payments::current().await.unwrap();
        let a = payments
            .checkout("fake", CheckoutRequest::new(Money::egp(10_00)))
            .await
            .unwrap();
        let b = payments
            .checkout("fake", CheckoutRequest::new(Money::egp(20_00)))
            .await
            .unwrap();
        fake.set_status(&a.payment.reference, PaymentStatus::Paid);
        fake.set_status(&b.payment.reference, PaymentStatus::Expired);

        // Nothing is old enough yet.
        let report = payments
            .reconcile(laravel::time::SignedDuration::from_mins(15), 100)
            .await
            .unwrap();
        assert_eq!(report.checked, 0);

        app.travel(laravel::time::SignedDuration::from_mins(20));
        let report = payments
            .reconcile(laravel::time::SignedDuration::from_mins(15), 100)
            .await
            .unwrap();
        assert_eq!((report.checked, report.changed), (2, 2));
        assert_eq!(
            payments
                .find_or_fail(&a.payment.reference)
                .await
                .unwrap()
                .status,
            PaymentStatus::Paid
        );
        assert_eq!(
            payments
                .find_or_fail(&b.payment.reference)
                .await
                .unwrap()
                .status,
            PaymentStatus::Expired
        );
    })
    .await;
    common::scenario("S-PAY-008");
}

#[tokio::test]
async fn an_ambiguous_refund_failure_keeps_the_reservation() {
    let app = common::app();
    app.scope(async || {
        let fake = common::fake().await;
        let payments = Payments::current().await.unwrap();
        let reference = paid(&payments, &fake, 100_00).await;
        fake.fail_next(Error::Http {
            connected: true,
            driver: "fake".into(),
            message: "timed out".into(),
            timeout: true,
        });
        let timed_out = payments
            .refund(
                &reference,
                RefundRequest::new(Money::egp(100_00)).refund_reference("r-timeout"),
            )
            .await;
        assert!(matches!(timed_out, Err(Error::Http { .. })));
        assert_eq!(
            payments.refunds(&reference).await.unwrap()[0].status,
            "pending"
        );

        // The pending reservation still counts: nothing more can be refunded.
        let second = payments
            .refund(&reference, RefundRequest::new(Money::egp(1_00)))
            .await;
        assert!(matches!(second, Err(Error::RefundExceedsPaid { .. })));

        // The provider confirms it later.
        let done = payments
            .complete_refund("r-timeout", egypay::OperationStatus::Succeeded, None)
            .await
            .unwrap();
        assert_eq!(done.status, "succeeded");
        assert_eq!(
            payments.find_or_fail(&reference).await.unwrap().status,
            PaymentStatus::Refunded
        );
    })
    .await;
    common::scenario("S-PAY-009");
}

#[tokio::test]
async fn a_refund_an_inquiry_already_counted_is_not_counted_twice() {
    let app = common::app();
    app.scope(async || {
        let fake = common::fake().await;
        let payments = Payments::current().await.unwrap();
        let reference = paid(&payments, &fake, 100_00).await;
        fake.fail_next(Error::Http {
            connected: true,
            driver: "fake".into(),
            message: "timed out".into(),
            timeout: true,
        });
        let _ = payments
            .refund(
                &reference,
                RefundRequest::new(Money::egp(30_00)).refund_reference("r-late"),
            )
            .await;
        // The provider did refund; an inquiry reports the total first.
        fake.record_refund(&reference, Money::egp(30_00));
        let synced = payments.sync(&reference).await.unwrap();
        assert_eq!(synced.status, PaymentStatus::PartiallyRefunded);
        assert_eq!(synced.refunded, Money::egp(30_00));

        payments
            .complete_refund("r-late", egypay::OperationStatus::Succeeded, None)
            .await
            .unwrap();
        let payment = payments.find_or_fail(&reference).await.unwrap();
        assert_eq!(payment.refunded, Money::egp(30_00));
        assert_eq!(payment.status, PaymentStatus::PartiallyRefunded);
    })
    .await;
    common::scenario("S-PAY-010");
}

#[tokio::test]
async fn provider_calls_are_refused_inside_a_database_transaction() {
    let app = common::app();
    app.scope(async || {
        let fake = common::fake().await;
        let result = egypay::store::transaction(async || {
            let payments = Payments::current().await?;
            payments
                .checkout("fake", CheckoutRequest::new(Money::egp(100_00)))
                .await
        })
        .await;
        assert!(matches!(result, Err(Error::Framework(_))), "{result:?}");
        // Nothing reached the provider.
        assert!(fake.checkouts().is_empty());

        // Outside the transaction the same checkout goes through.
        let payments = Payments::current().await.unwrap();
        payments
            .checkout("fake", CheckoutRequest::new(Money::egp(100_00)))
            .await
            .unwrap();
        assert_eq!(fake.checkouts().len(), 1);
    })
    .await;
    common::scenario("S-PAY-011");
}
