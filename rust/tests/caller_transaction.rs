//! egypay called inside a transaction of the application: its own transaction becomes a savepoint
//! of the caller's, its events wait for the caller's commit (and are never dispatched when the
//! caller rolls back), and a cancelled transaction is not run again inside it.

#![allow(clippy::inconsistent_digit_grouping)]
#![cfg(feature = "sqlite")]

mod common;

use egypay::events::PaymentSucceeded;
use egypay::{CheckoutRequest, Error, Money, PaymentStatus, Payments};
use laravel::db::col;
use laravel::event::Event;

async fn listener_down(_event: Event<PaymentSucceeded>) -> laravel::Result<()> {
    Err(laravel::Error::msg("the listener is down"))
}

async fn pending(payments: &Payments) -> String {
    payments
        .checkout("fake", CheckoutRequest::new(Money::egp(75_00)))
        .await
        .unwrap()
        .payment
        .reference
}

async fn outbox_rows(reference: &str) -> u64 {
    let payments = Payments::current().await.unwrap();
    let id = payments.find_or_fail(reference).await.unwrap().id;
    laravel::db::table("payment_outbox")
        .filter(col("payment_transaction_id").eq(id))
        .count()
        .await
        .unwrap()
}

#[tokio::test]
async fn events_wait_for_the_callers_commit() {
    let app = common::app();
    app.scope(async || {
        let events = laravel::event::fake();
        common::fake().await;
        let payments = Payments::current().await.unwrap();
        let reference = pending(&payments).await;

        let inside = payments.clone();
        let marked = reference.clone();
        let observed = &events;
        laravel::db::transaction(async move |_| {
            let payment = inside
                .mark(&marked, PaymentStatus::Paid, "paid at the counter")
                .await?;
            assert_eq!(payment.status, PaymentStatus::Paid);
            // Not yet: the caller may still roll back.
            observed.assert_dispatched_times::<PaymentSucceeded>(0);
            Ok(())
        })
        .await
        .unwrap();

        events.assert_dispatched_times::<PaymentSucceeded>(1);
        let payment = payments.find_or_fail(&reference).await.unwrap();
        assert_eq!(payment.status, PaymentStatus::Paid);
    })
    .await;
}

#[tokio::test]
async fn a_rolled_back_caller_dispatches_nothing() {
    let app = common::app();
    app.scope(async || {
        let events = laravel::event::fake();
        common::fake().await;
        let payments = Payments::current().await.unwrap();
        let reference = pending(&payments).await;
        let before = outbox_rows(&reference).await;

        let inside = payments.clone();
        let marked = reference.clone();
        let result: laravel::Result<()> = laravel::db::transaction(async move |_| {
            inside
                .mark(&marked, PaymentStatus::Paid, "paid at the counter")
                .await?;
            Err(laravel::Error::msg("the order could not be saved"))
        })
        .await;
        assert!(result.is_err());

        events.assert_dispatched_times::<PaymentSucceeded>(0);
        let payment = payments.find_or_fail(&reference).await.unwrap();
        assert_eq!(payment.status, PaymentStatus::Pending);
        assert_eq!(outbox_rows(&reference).await, before);
    })
    .await;
}

#[tokio::test]
async fn a_cancelled_transaction_runs_once_inside_the_callers() {
    let app = common::app();
    app.scope(async || {
        let runs = std::sync::Arc::new(std::sync::atomic::AtomicU32::new(0));
        let cancelled = |runs: std::sync::Arc<std::sync::atomic::AtomicU32>| {
            async move || {
                runs.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
                Err::<(), _>(Error::Database {
                    message: "Deadlock found when trying to get lock".into(),
                    retryable: true,
                })
            }
        };

        // On its own, egypay runs a cancelled transaction again from the start.
        let alone = egypay::store::transaction(cancelled(runs.clone())).await;
        assert!(matches!(alone, Err(Error::Database { .. })));
        assert!(runs.load(std::sync::atomic::Ordering::SeqCst) > 1);

        // Inside the caller's transaction a deadlock cancelled the caller's work too: running a
        // savepoint again can't bring it back, so the error goes to the caller (whose own retry
        // starts everything again).
        runs.store(0, std::sync::atomic::Ordering::SeqCst);
        let inner = runs.clone();
        let nested: laravel::Result<()> = laravel::db::transaction(async move |_| {
            egypay::store::transaction(cancelled(inner)).await?;
            Ok(())
        })
        .await;
        assert!(nested.is_err());
        assert_eq!(runs.load(std::sync::atomic::Ordering::SeqCst), 1);
    })
    .await;
}

/// A listener that fails after the caller's commit leaves the outbox row pending for a retry (it
/// was not delivered), and the caller's commit succeeds.
#[tokio::test]
async fn a_listener_failing_after_the_callers_commit_is_retried_from_the_outbox() {
    let app = common::configure(&[])
        .with_events(|events, _| {
            events.listen(listener_down);
        })
        .create();
    app.scope(async || {
        common::fake().await;
        let payments = Payments::current().await.unwrap();
        let reference = pending(&payments).await;

        let inside = payments.clone();
        let marked = reference.clone();
        laravel::db::transaction(async move |_| {
            inside
                .mark(&marked, PaymentStatus::Paid, "paid at the counter")
                .await?;
            Ok(())
        })
        .await
        .expect("the caller's transaction commits");

        let id = payments.find_or_fail(&reference).await.unwrap().id;
        let (status, error) = laravel::db::table("payment_outbox")
            .select(["status", "last_error"])
            .filter(
                col("payment_transaction_id").eq(id) & col("kind").eq("status_changed".to_owned()),
            )
            .first::<(String, Option<String>)>()
            .await
            .unwrap()
            .unwrap();
        assert_eq!(status, "pending", "left for egypay:outbox to deliver again");
        assert!(error.unwrap().contains("the listener is down"));
    })
    .await;
}
