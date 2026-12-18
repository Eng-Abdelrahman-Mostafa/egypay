//! Routed checkout, failover, the picker, two-step intents and double payments.

// Amounts are written as pounds_piasters (`150_25` is 150.25 EGP).
#![allow(clippy::inconsistent_digit_grouping)]
#![cfg(feature = "sqlite")]

mod common;

use egypay::drivers::fake::{FakeGateway, TEST_SECRET};
use egypay::events::{PaymentNeedsReview, PaymentSucceeded};
use egypay::fees::{FeeRule, FeeSchedule};
use egypay::{
    CheckoutRequest, Error, Money, PaymentMethod, PaymentStatus, Payments, Route, Selection,
};
use laravel::Application;

/// Three fake gateways: `fake` (primary), `backup` and `spare`, routed in that order.
fn app(extra: &[(&str, &str)]) -> Application {
    let mut env = vec![
        ("EGYPAY_DRIVERS", "backup,spare"),
        ("EGYPAY_BACKUP_DRIVER", "fake"),
        ("EGYPAY_BACKUP_SECRET", TEST_SECRET),
        ("EGYPAY_BACKUP_LABEL", "Backup cards"),
        ("EGYPAY_BACKUP_LOGO", "backup"),
        ("EGYPAY_SPARE_DRIVER", "fake"),
        ("EGYPAY_SPARE_SECRET", TEST_SECRET),
        ("EGYPAY_ROUTE", "fake,backup,spare"),
    ];
    env.extend_from_slice(extra);
    common::configure(&env).create()
}

async fn fakes() -> (FakeGateway, FakeGateway, FakeGateway) {
    let egypay = common::egypay().await;
    (
        egypay.fake("fake"),
        egypay.fake("backup"),
        egypay.fake("spare"),
    )
}

async fn payments() -> Payments {
    Payments::current().await.unwrap()
}

fn order(minor: i64) -> CheckoutRequest {
    CheckoutRequest::new(Money::egp(minor))
}

#[tokio::test]
async fn the_primary_takes_the_payment_when_it_can() {
    let app = app(&[]);
    app.scope(async || {
        let (primary, backup, _) = fakes().await;
        let started = payments()
            .await
            .checkout_routed(order(100_00), None)
            .await
            .unwrap();
        assert_eq!(started.payment.provider, "fake");
        assert!(started.skipped.is_empty());
        assert!(started.intent.is_some());
        primary.assert_checkout_count(1);
        backup.assert_checkout_count(0);
    })
    .await;
    common::scenario("S-ROUTE-001");
}

#[tokio::test]
async fn a_refused_connection_fails_over_and_is_reported() {
    let app = app(&[]);
    app.scope(async || {
        let (primary, backup, spare) = fakes().await;
        primary.fail_checkouts(Error::connection_refused("fake"));
        let payments = payments().await;
        let started = payments.checkout_routed(order(100_00), None).await.unwrap();
        assert_eq!(started.payment.provider, "backup");
        assert_eq!(started.skipped.len(), 1);
        assert_eq!(started.skipped[0].gateway, "fake");
        // The refused attempt is stored as failed: the provider never saw it.
        let failed = started.skipped[0].reference.clone().unwrap();
        assert_eq!(
            payments.find_or_fail(&failed).await.unwrap().status,
            PaymentStatus::Failed
        );
        backup.assert_checkout_count(1);
        spare.assert_checkout_count(0);
        // Both attempts belong to the same intent.
        let intent = started.intent.unwrap();
        assert_eq!(payments.attempts(&intent.reference).await.unwrap().len(), 2);
    })
    .await;
    common::scenario("S-ROUTE-002");
}

#[tokio::test]
async fn an_explicit_refusal_fails_over_but_a_timeout_never_does() {
    let app = app(&[]);
    app.scope(async || {
        let (primary, backup, _) = fakes().await;

        // A 4xx refusal proves the provider holds nothing.
        primary.fail_checkouts(Error::Provider {
            driver: "fake".into(),
            status: Some(422),
            code: None,
            message: "merchant disabled".into(),
        });
        let started = payments()
            .await
            .checkout_routed(order(50_00), None)
            .await
            .unwrap();
        assert_eq!(started.payment.provider, "backup");

        // A timeout may hide a payment the provider created: routing stops, no second gateway
        // is charged, and the attempt stays pending for reconciliation.
        primary.fail_checkouts(Error::timed_out("fake"));
        let payments = payments().await;
        let timed_out = payments.checkout_routed(order(60_00), None).await;
        assert!(matches!(timed_out, Err(Error::Http { timeout: true, .. })));
        backup.assert_checkout_count(1);

        // So does a server error.
        primary.fail_checkouts(Error::Provider {
            driver: "fake".into(),
            status: Some(503),
            code: None,
            message: "unavailable".into(),
        });
        let server_error = payments.checkout_routed(order(70_00), None).await;
        assert!(matches!(server_error, Err(Error::Provider { .. })));
        backup.assert_checkout_count(1);
    })
    .await;
    common::scenario("S-ROUTE-003");
}

#[tokio::test]
async fn a_retry_after_an_unknown_outcome_never_starts_a_second_attempt() {
    let app = app(&[]);
    app.scope(async || {
        let (primary, backup, _) = fakes().await;
        primary.fail_checkouts(Error::timed_out("fake"));
        let payments = payments().await;
        let request = || order(80_00).idempotency_key("order-80");
        assert!(payments.checkout_routed(request(), None).await.is_err());
        primary.clear_checkout_failures();

        // Same key again: the first attempt may still be paid at the provider.
        let again = payments.checkout_routed(request(), None).await;
        assert!(
            matches!(again, Err(Error::InvalidState { .. })),
            "{again:?}"
        );
        backup.assert_checkout_count(0);
        primary.assert_checkout_count(0);

        // Once reconciliation learns the provider never took it, a new attempt may start.
        let attempts = {
            let intent = payments.create_intent(request()).await.unwrap().reference;
            payments.attempts(&intent).await.unwrap()
        };
        let stuck = &attempts[0];
        primary.set_status(&stuck.reference, PaymentStatus::Failed);
        payments.sync(&stuck.reference).await.unwrap();
        let retried = payments.checkout_routed(request(), None).await.unwrap();
        assert!(!retried.replayed);
        assert_eq!(retried.payment.provider, "fake");
    })
    .await;
    common::scenario("S-ROUTE-004");
}

#[tokio::test]
async fn a_repeated_routed_checkout_returns_the_open_attempt() {
    let app = app(&[]);
    app.scope(async || {
        let (primary, _, _) = fakes().await;
        let payments = payments().await;
        let request = || order(90_00).idempotency_key("order-90");
        let first = payments.checkout_routed(request(), None).await.unwrap();
        let again = payments.checkout_routed(request(), None).await.unwrap();
        assert!(again.replayed);
        assert_eq!(again.payment.reference, first.payment.reference);
        primary.assert_checkout_count(1);

        let conflict = payments
            .checkout_routed(order(91_00).idempotency_key("order-90"), None)
            .await;
        assert!(matches!(conflict, Err(Error::IdempotencyConflict(_))));
    })
    .await;
    common::scenario("S-ROUTE-005");
}

#[tokio::test]
async fn unavailable_gateways_are_skipped_without_a_call() {
    let app = app(&[
        ("EGYPAY_FAKE_ENABLED", "false"),
        ("EGYPAY_BACKUP_MAX_MINOR", "10000"),
    ]);
    app.scope(async || {
        let (primary, backup, spare) = fakes().await;
        let started = payments()
            .await
            .checkout_routed(order(150_00), None)
            .await
            .unwrap();
        assert_eq!(started.payment.provider, "spare");
        let skipped: Vec<_> = started.skipped.iter().map(|s| s.gateway.as_str()).collect();
        assert_eq!(skipped, ["fake", "backup"]);
        primary.assert_checkout_count(0);
        backup.assert_checkout_count(0);
        spare.assert_checkout_count(1);

        // A plain checkout on a disabled gateway is refused.
        let refused = payments().await.checkout("fake", order(10_00)).await;
        assert!(matches!(refused, Err(Error::Unavailable { .. })));

        // An explicit route wins over the configured one.
        let started = payments()
            .await
            .checkout_routed(order(20_00), Some(Route::primary("backup")))
            .await
            .unwrap();
        assert_eq!(started.payment.provider, "backup");
    })
    .await;
    common::scenario("S-ROUTE-006");
}

#[tokio::test]
async fn a_disabled_gateway_still_settles_what_it_created() {
    let app = app(&[("EGYPAY_BACKUP_ENABLED", "false")]);
    app.scope(async || {
        fakes().await;
        let payments = payments().await;
        // The payment started while the gateway was enabled (another manager, same database).
        let mut config = common::egypay().await.config().clone();
        config
            .drivers
            .get_mut("backup")
            .unwrap()
            .options
            .insert("enabled".into(), "true".into());
        let enabled = egypay::Egypay::new(config);
        enabled.fake("backup");
        let started = Payments::new(enabled)
            .checkout("backup", order(40_00))
            .await
            .unwrap();
        assert!(matches!(
            payments.checkout("backup", order(40_00)).await,
            Err(Error::Unavailable { .. })
        ));
        let response = egypay::webhook::handle(
            &payments,
            "backup",
            &FakeGateway::paid_webhook(&started.payment.reference, &Money::egp(40_00)),
        )
        .await;
        assert_eq!(response.status, 200);
        assert_eq!(
            payments
                .find_or_fail(&started.payment.reference)
                .await
                .unwrap()
                .status,
            PaymentStatus::Paid
        );
    })
    .await;
    common::scenario("S-ROUTE-007");
}

#[tokio::test]
async fn the_circuit_opens_after_repeated_outages_and_routing_moves_on() {
    let app = app(&[("EGYPAY_CIRCUIT_THRESHOLD", "2")]);
    app.scope(async || {
        let (primary, backup, _) = fakes().await;
        primary.fail_checkouts(Error::connection_refused("fake"));
        let payments = payments().await;
        for _ in 0..2 {
            let started = payments.checkout_routed(order(10_00), None).await.unwrap();
            assert!(started.skipped[0].reference.is_some());
        }
        // Open: the primary isn't tried at all now (no attempt is stored for it).
        let started = payments.checkout_routed(order(10_00), None).await.unwrap();
        assert_eq!(started.payment.provider, "backup");
        assert!(
            started.skipped[0].reason.contains("circuit"),
            "{:?}",
            started.skipped
        );
        assert!(started.skipped[0].reference.is_none());
        backup.assert_checkout_count(3);
    })
    .await;
    common::scenario("S-ROUTE-008");
}

#[tokio::test]
async fn the_picker_lists_gateways_and_methods_with_surcharges() {
    let app = app(&[("EGYPAY_SPARE_ENABLED", "false")]);
    app.scope(async || {
        fakes().await;
        common::egypay().await.set_fees(
            FeeSchedule::new()
                .surcharge(FeeRule::fixed(5_00).provider("backup").method("card"))
                .gateway(FeeRule::percent_bps(200).named("card processing")),
        );
        let payments = payments().await;
        let intent = payments.create_intent(order(200_00)).await.unwrap();
        let options = payments.options(&intent.reference).await.unwrap();

        let card = options
            .iter()
            .find(|o| o.gateway == "backup" && o.method == "card")
            .unwrap();
        assert!(card.available);
        assert_eq!(card.label, "Backup cards");
        assert_eq!(card.logo, "backup");
        assert_eq!(card.surcharge, Money::egp(5_00));
        assert_eq!(card.total, Money::egp(205_00));
        assert_eq!(card.fees.rules, ["card processing"]);

        let spare = options.iter().find(|o| o.gateway == "spare").unwrap();
        assert!(!spare.available);
        assert!(spare.reason.as_deref().unwrap().contains("disabled"));
        // Gateways this owner has no credentials for aren't options.
        assert!(
            options
                .iter()
                .all(|o| o.gateway != "paymob" && o.gateway != "kashier")
        );

        // The choice runs on that gateway, with the surcharge added.
        let started = payments
            .execute(
                &intent.reference,
                Selection::new("backup").method(PaymentMethod::Card),
            )
            .await
            .unwrap();
        assert_eq!(started.payment.provider, "backup");
        assert_eq!(started.payment.amount, Money::egp(205_00));

        // The same choice again returns the same attempt.
        let again = payments
            .execute(
                &intent.reference,
                Selection::new("backup").method(PaymentMethod::Card),
            )
            .await
            .unwrap();
        assert!(again.replayed);
        assert_eq!(again.payment.reference, started.payment.reference);
    })
    .await;
    common::scenario("S-ROUTE-009");
}

#[tokio::test]
async fn a_second_paid_attempt_of_an_intent_is_flagged_for_review() {
    let app = app(&[]);
    app.scope(async || {
        let events = laravel::event::fake();
        fakes().await;
        let payments = payments().await;
        let intent = payments.create_intent(order(300_00)).await.unwrap();
        let first = payments
            .execute(&intent.reference, Selection::new("fake"))
            .await
            .unwrap();
        let second = payments
            .execute(&intent.reference, Selection::new("backup"))
            .await
            .unwrap();

        for (gateway, started) in [("fake", &first), ("backup", &second)] {
            let response = egypay::webhook::handle(
                &payments,
                gateway,
                &FakeGateway::paid_webhook(&started.payment.reference, &Money::egp(300_00)),
            )
            .await;
            assert_eq!(response.status, 200);
        }

        let paid = payments.intent(&intent.reference).await.unwrap().unwrap();
        assert_eq!(paid.status, "paid");
        assert_eq!(paid.paid_transaction_id, Some(first.payment.id));
        let second = payments
            .find_or_fail(&second.payment.reference)
            .await
            .unwrap();
        assert_eq!(second.status, PaymentStatus::Paid);
        assert!(second.needs_review);
        events.assert_dispatched_times::<PaymentSucceeded>(2);
        events.assert_dispatched_times::<PaymentNeedsReview>(1);

        // A paid intent takes no new attempts.
        let closed = payments
            .execute(&intent.reference, Selection::new("spare"))
            .await;
        assert!(matches!(closed, Err(Error::InvalidState { .. })));
    })
    .await;
    common::scenario("S-ROUTE-010");
}

#[tokio::test]
async fn a_payment_after_failure_needs_review() {
    let app = app(&[]);
    app.scope(async || {
        let events = laravel::event::fake();
        let (primary, _, _) = fakes().await;
        let payments = payments().await;
        let started = payments.checkout("fake", order(25_00)).await.unwrap();
        let reference = started.payment.reference;
        primary.set_status(&reference, PaymentStatus::Expired);
        payments.sync(&reference).await.unwrap();
        // The customer paid anyway.
        let response = egypay::webhook::handle(
            &payments,
            "fake",
            &FakeGateway::paid_webhook(&reference, &Money::egp(25_00)),
        )
        .await;
        assert_eq!(response.status, 200);
        let payment = payments.find_or_fail(&reference).await.unwrap();
        assert_eq!(payment.status, PaymentStatus::Paid);
        assert!(payment.needs_review);
        events.assert_dispatched_times::<PaymentNeedsReview>(1);
    })
    .await;
    common::scenario("S-ROUTE-011");
}
