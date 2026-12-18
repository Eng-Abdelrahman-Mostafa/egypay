//! The global lock order: a transaction that locks both an attempt (its `payment_transactions`
//! row) and the attempt's intent (its `payment_intents` row) locks the attempt first. Settlement
//! (the first paid attempt pays its intent) and the completion claim (PayPal's capture, refused
//! while another attempt holds one) both do, so a capture racing a settlement of the same attempt
//! waits instead of deadlocking.
//!
//! A deadlock doesn't show in the outcome (the database cancels one transaction and egypay runs
//! it again), so these tests count the transactions that had to run again: on MySQL and
//! PostgreSQL, none may. This file is a test binary of its own, so no other test moves the
//! counter. On SQLite (one writer at a time) there is nothing to deadlock, and the outcome is
//! checked alone.

#![allow(clippy::inconsistent_digit_grouping)]
#![cfg(all(feature = "sqlite", feature = "paypal"))]

mod common;

use common::Backend;
use common::isolated::with_database_env;
use egypay::{CheckoutRequest, Currency, Egypay, Money, PaymentStatus, Payments};
use laravel::db::col;

const PARALLEL: usize = 16;
const ROUNDS: usize = 6;

/// The retry counter is per process: the tests take turns.
static SERIAL: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

fn driver_env() -> Vec<(String, String)> {
    let config = egypay::testing::test_config("paypal");
    let keys = egypay::drivers::config_keys("paypal");
    let mut envs = vec![("EGYPAY_DRIVERS".to_owned(), "paypal".to_owned())];
    for key in keys.secrets.iter().chain(keys.options.iter()) {
        let value = config
            .secret(key)
            .map(|secret| secret.expose().to_owned())
            .ok()
            .or_else(|| config.get(key).map(str::to_owned));
        if let Some(value) = value {
            envs.push((format!("EGYPAY_PAYPAL_{}", key.to_uppercase()), value));
        }
    }
    // Every routed checkout goes to PayPal, as an attempt of an intent.
    envs.push((
        "EGYPAY_ROUTING_RULES".to_owned(),
        r#"{"version":"1","rules":[{"id":"paypal","kind":"route",
            "when":{"all":[{"attr":"customer.country","op":"exists"}]},
            "then":{"gateways":[{"gateway":"paypal"}]}}]}"#
            .to_owned(),
    ));
    envs
}

async fn paypal_payments() -> Payments {
    let egypay = Egypay::clone(&*laravel::resolve::<Egypay>().await.unwrap());
    egypay.set_key_store(egypay::testing::paypal_test_keys());
    Payments::current().await.unwrap()
}

/// A routed checkout of 20.73 USD: the reference of its attempt, approved by the payer (the
/// recorded PayPal order), waiting for egypay's capture.
async fn approved_attempt(payments: &Payments) -> String {
    let mut request = CheckoutRequest::new(Money::new(20_73, Currency::USD))
        .idempotency_key("order-lock-order")
        .return_url("https://shop.example/return");
    request.customer.country = Some("DE".into());
    let started = payments.checkout_routed(request, None).await.unwrap();
    assert!(
        started.payment.intent_id.is_some(),
        "an attempt of an intent"
    );
    started.payment.reference
}

async fn paid_once(payments: &Payments, reference: &str) {
    let payment = payments.find_or_fail(reference).await.unwrap();
    assert_eq!(payment.status, PaymentStatus::Paid);
    let paid_rows = laravel::db::table("payment_transaction_events")
        .filter(
            col("payment_transaction_id").eq(payment.id)
                & col("to_status").eq("paid".to_owned())
                & col("from_status").ne("paid".to_owned()),
        )
        .count()
        .await
        .unwrap();
    assert_eq!(paid_rows, 1);
    let intent = laravel::db::table("payment_intents")
        .select(["paid_transaction_id"])
        .filter(col("id").eq(payment.intent_id.unwrap()))
        .first::<(Option<i64>,)>()
        .await
        .unwrap()
        .unwrap();
    assert_eq!(intent.0, Some(payment.id), "the attempt paid its intent");
}

fn server(backend: Backend) -> bool {
    matches!(backend, Backend::Mysql | Backend::Postgres)
}

/// 16 syncs of one approved attempt at once: each inquires, the first to claim captures and
/// settles (locks the attempt, then pays the intent), and the others try to claim the capture
/// (lock the attempt, then read the intent) while it does. Six rounds, each on a database of its
/// own.
#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
async fn a_capture_racing_a_settlement_of_the_same_attempt_never_deadlocks() {
    let _serial = SERIAL.lock().await;
    let env = driver_env();
    let env: Vec<(&str, &str)> = env.iter().map(|(k, v)| (k.as_str(), v.as_str())).collect();
    let before = egypay::store::transaction_retries();
    let mut backend = None;
    for _ in 0..ROUNDS {
        with_database_env(&env, async |database| {
            backend = Some(database.backend);
            let http = egypay::testing::fake_provider("paypal");
            let payments = paypal_payments().await;
            let reference = approved_attempt(&payments).await;
            let handles: Vec<_> = (0..PARALLEL)
                .map(|_| {
                    let payments = payments.clone();
                    let reference = reference.clone();
                    laravel::task::spawn(async move { payments.sync(&reference).await.map(|_| ()) })
                })
                .collect();
            for handle in handles {
                handle.await.unwrap().unwrap();
            }
            paid_once(&payments, &reference).await;
            let captures = http
                .sent()
                .iter()
                .filter(|request| request.url().ends_with("/capture"))
                .count();
            assert_eq!(captures, 1, "captured once");
        })
        .await;
    }
    if backend.is_some_and(server) {
        assert_eq!(
            egypay::store::transaction_retries() - before,
            0,
            "a transaction was cancelled (deadlock) and ran again"
        );
    }
}

/// A transaction of the application that follows the documented order (the attempt, then its
/// intent) holds the attempt while a sync claims the capture: the claim waits for the attempt
/// without holding the intent, so the application's transaction gets the intent and commits.
#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
async fn the_completion_claim_waits_for_the_attempt_before_the_intent() {
    let _serial = SERIAL.lock().await;
    let env = driver_env();
    let env: Vec<(&str, &str)> = env.iter().map(|(k, v)| (k.as_str(), v.as_str())).collect();
    with_database_env(&env, async |database| {
        if !server(database.backend) {
            return;
        }
        let _http = egypay::testing::fake_provider("paypal");
        let payments = paypal_payments().await;
        let reference = approved_attempt(&payments).await;
        let payment = payments.find_or_fail(&reference).await.unwrap();
        let (id, intent_id) = (payment.id, payment.intent_id.unwrap());
        let before = egypay::store::transaction_retries();

        let (locked, attempt_locked) = tokio::sync::oneshot::channel::<()>();
        let (go, take_intent) = tokio::sync::oneshot::channel::<()>();
        let holder = laravel::task::spawn(async move {
            laravel::db::transaction(async move |_| {
                laravel::db::table("payment_transactions")
                    .select(["id"])
                    .filter(col("id").eq(id))
                    .lock_for_update()
                    .first::<(i64,)>()
                    .await?;
                locked.send(()).unwrap();
                take_intent.await.unwrap();
                laravel::db::table("payment_intents")
                    .select(["id"])
                    .filter(col("id").eq(intent_id))
                    .lock_for_update()
                    .first::<(i64,)>()
                    .await?;
                Ok(())
            })
            .await
        });
        attempt_locked.await.unwrap();
        let sync = {
            let payments = payments.clone();
            let reference = reference.clone();
            laravel::task::spawn(async move { payments.sync(&reference).await })
        };
        // Let the sync inquire and reach its claim, then ask for the intent.
        tokio::time::sleep(std::time::Duration::from_millis(500)).await;
        go.send(()).unwrap();
        holder
            .await
            .unwrap()
            .expect("the application's transaction got the intent");
        sync.await.unwrap().unwrap();
        paid_once(&payments, &reference).await;
        assert_eq!(egypay::store::transaction_retries() - before, 0);
    })
    .await;
}
