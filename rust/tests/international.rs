//! Stripe and PayPal on a real connection pool: signed webhooks delivered many times at once,
//! duplicates, disputes, and PayPal's capture-once completion.

#![allow(clippy::inconsistent_digit_grouping)]
#![cfg(feature = "sqlite")]

mod common;

use common::isolated::with_database_env;
#[cfg(feature = "paypal")]
use egypay::Egypay;
use egypay::{CheckoutRequest, Currency, Money, PaymentStatus, Payments, RefundRequest};
use laravel::db::col;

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

fn usd(minor: i64) -> Money {
    Money::new(minor, Currency::USD)
}

fn driver_env(driver: &str, extra: &[(&str, &str)]) -> Vec<(String, String)> {
    let config = egypay::testing::test_config(driver);
    let keys = egypay::drivers::config_keys(driver);
    let prefix = format!("EGYPAY_{}_", driver.to_uppercase());
    let mut envs = vec![("EGYPAY_DRIVERS".to_owned(), driver.to_owned())];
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
    for (key, value) in extra {
        envs.push(((*key).to_owned(), (*value).to_owned()));
    }
    envs
}

/// Deliver `request` `PARALLEL` times at once, with inquiries mixed in; every delivery is
/// acknowledged.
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
async fn parallel_stripe_webhooks_settle_once_and_disputes_fire_once() {
    let env = driver_env("stripe", &[]);
    let env: Vec<(&str, &str)> = env.iter().map(|(k, v)| (k.as_str(), v.as_str())).collect();
    with_database_env(&env, async |_| {
        let events = laravel::event::fake();
        let http = egypay::testing::fake_provider("stripe");
        let payments = Payments::current().await.unwrap();
        let started = payments
            .checkout(
                "stripe",
                CheckoutRequest::new(usd(20_73))
                    .reference("pay_fixture")
                    .return_url("https://shop.example/return"),
            )
            .await
            .unwrap();
        assert_eq!(
            started.checkout.link(),
            Some("https://checkout.stripe.com/c/pay/cs_test_fixture")
        );
        let create = &http.sent()[0];
        assert_eq!(create.header("Stripe-Version"), Some("2026-12-16.endive"));
        assert_eq!(
            create.header("Idempotency-Key"),
            Some("egypay:pay_fixture:checkout")
        );

        let config = egypay::testing::test_config("stripe");
        let paid = egypay::testing::fixture("stripe/webhook_paid.json").unwrap();
        let request = egypay::testing::signed_webhook(&config, &paid).unwrap();
        race_webhooks(&payments, "stripe", request.clone(), "pay_fixture").await;
        paid_once(&payments, "pay_fixture").await;
        // A later redelivery is acknowledged and changes nothing.
        assert_eq!(
            egypay::webhook::handle(&payments, "stripe", &request)
                .await
                .status,
            200
        );
        paid_once(&payments, "pay_fixture").await;
        events.assert_dispatched_times::<egypay::events::PaymentSucceeded>(1);
        let payment = payments.find_or_fail("pay_fixture").await.unwrap();
        assert_eq!(payment.amount, usd(20_73));

        // A dispute, delivered many times at once: one event.
        let dispute = egypay::testing::fixture("stripe/webhook_dispute.json").unwrap();
        let request = egypay::testing::signed_webhook(&config, &dispute).unwrap();
        let mut tasks = Vec::new();
        for _ in 0..PARALLEL {
            let payments = payments.clone();
            let request = request.clone();
            tasks.push(async move {
                egypay::webhook::handle(&payments, "stripe", &request)
                    .await
                    .status
            });
        }
        assert!(spawn_all(tasks).await.iter().all(|s| *s == 200));
        events.assert_dispatched_times::<egypay::events::PaymentDisputed>(1);

        // A forged delivery is refused before anything is looked up.
        let forged = egypay::IncomingRequest::post(paid.to_string().into_bytes()).header(
            "Stripe-Signature",
            egypay::drivers::stripe::signature_header("whsec_other", 1, b"{}"),
        );
        assert_eq!(
            egypay::webhook::handle(&payments, "stripe", &forged)
                .await
                .status,
            401
        );

        let refund = payments
            .refund(
                "pay_fixture",
                RefundRequest::new(usd(5_00)).refund_reference("rf_stripe"),
            )
            .await
            .unwrap();
        assert_eq!(refund.status, "succeeded");
        let sent = http.sent();
        let refund_call = sent
            .iter()
            .find(|r| r.url().ends_with("/v1/refunds"))
            .unwrap();
        assert_eq!(
            refund_call.header("Idempotency-Key"),
            Some("egypay:rf_stripe:refund")
        );

        // Stripe's own refund event, delivered many times at once, counts nothing twice: the
        // refunded total stays the refund egypay made.
        let refunded = serde_json::json!({
            "id": "evt_test_fixture_refunded", "object": "event",
            "api_version": "2026-12-16.endive", "type": "charge.refunded",
            "data": {"object": {"id": "ch_test_fixture", "object": "charge", "amount": 2073,
                "amount_refunded": 500, "currency": "usd", "payment_intent": "pi_test_fixture",
                "metadata": {"egypay_reference": "pay_fixture"}}}
        });
        let request = egypay::testing::signed_webhook(&config, &refunded).unwrap();
        race_webhooks(&payments, "stripe", request, "pay_fixture").await;
        let payment = payments.find_or_fail("pay_fixture").await.unwrap();
        assert_eq!(payment.status, PaymentStatus::PartiallyRefunded);
        assert_eq!(payment.refunded, usd(5_00));
    })
    .await;
    common::scenario("S-INTL-001");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
async fn a_stripe_card_saved_from_the_webhook_alone_is_charged_off_session() {
    let env = driver_env("stripe", &[]);
    let env: Vec<(&str, &str)> = env.iter().map(|(k, v)| (k.as_str(), v.as_str())).collect();
    with_database_env(&env, async |_| {
        let http = egypay::testing::fake_provider("stripe");
        let payments = Payments::current().await.unwrap();
        let customer =
            egypay::Customer::new("Test", "Customer", "c@example.com", "0123").id("cust-1");
        payments
            .checkout(
                "stripe",
                CheckoutRequest::new(usd(20_73))
                    .reference("pay_fixture")
                    .customer(customer.clone())
                    .return_url("https://shop.example/return")
                    .save_card(),
            )
            .await
            .unwrap();
        let create = http.sent()[0].clone();
        let form = String::from_utf8(create.body().to_vec()).unwrap();
        assert!(form.contains("customer_creation=always"), "{form}");
        assert!(
            form.contains("payment_intent_data%5Bsetup_future_usage%5D=off_session"),
            "{form}"
        );

        // Only the signed webhook arrives: the card comes from the inquiry it triggers.
        let config = egypay::testing::test_config("stripe");
        let paid = egypay::testing::fixture("stripe/webhook_paid.json").unwrap();
        let request = egypay::testing::signed_webhook(&config, &paid).unwrap();
        assert_eq!(
            egypay::webhook::handle(&payments, "stripe", &request)
                .await
                .status,
            200
        );
        paid_once(&payments, "pay_fixture").await;
        let inquiry = http
            .sent()
            .into_iter()
            .find(|r| r.method() == laravel::http::Method::GET)
            .expect("an inquiry");
        let url = inquiry.url().to_owned();
        for expand in [
            "expand%5B%5D=payment_intent",
            "expand%5B%5D=payment_intent.latest_charge.balance_transaction",
            "expand%5B%5D=payment_intent.payment_method",
        ] {
            assert!(url.contains(expand), "{url}");
        }
        let payment = payments.find_or_fail("pay_fixture").await.unwrap();
        assert_eq!(payment.payer_country.as_deref(), Some("DE"));
        assert_eq!(payment.settled, Some(usd(19_83)));
        let cards = payments.saved_cards("cust-1").await.unwrap();
        assert_eq!(cards.len(), 1);
        assert_eq!(
            cards[0].provider_customer.as_deref(),
            Some("cus_test_fixture")
        );
        assert_eq!(cards[0].last_four.as_deref(), Some("4242"));

        let charged = payments
            .charge_saved_card(
                cards[0].id,
                CheckoutRequest::new(usd(20_73))
                    .reference("pay_charge")
                    .customer(customer),
            )
            .await
            .unwrap();
        assert_eq!(charged.payment.status, PaymentStatus::Paid);
        let charge = http
            .sent()
            .into_iter()
            .find(|r| r.url().ends_with("/v1/payment_intents"))
            .expect("an off-session charge");
        let form = String::from_utf8(charge.body().to_vec()).unwrap();
        for field in [
            "customer=cus_test_fixture",
            "payment_method=pm_test_fixture",
            "off_session=true",
            "confirm=true",
        ] {
            assert!(form.contains(field), "{form}");
        }
        assert_eq!(
            charge.header("Idempotency-Key"),
            Some("egypay:pay_charge:charge")
        );
    })
    .await;
    common::scenario("S-INTL-002");
}

#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
async fn a_card_from_another_country_flags_a_payment_settled_by_webhook() {
    // A country-sensitive route for FR; the card (reported only by the follow-up inquiry, after
    // the signed webhook settled the payment) is from DE.
    let rules = r#"{"version":"1","rules":[{"id":"world","kind":"route",
        "when":{"all":[{"attr":"customer.country","op":"exists"}]},
        "then":{"gateways":[{"gateway":"stripe"}],"country_sensitive":true}}]}"#;
    let env = driver_env("stripe", &[("EGYPAY_ROUTING_RULES", rules)]);
    let env: Vec<(&str, &str)> = env.iter().map(|(k, v)| (k.as_str(), v.as_str())).collect();
    with_database_env(&env, async |_| {
        let _http = egypay::testing::fake_provider("stripe");
        let payments = Payments::current().await.unwrap();
        let mut request = CheckoutRequest::new(usd(20_73))
            .idempotency_key("order-fr")
            .return_url("https://shop.example/return");
        request.customer.country = Some("FR".into());
        let started = payments.checkout_routed(request, None).await.unwrap();
        let reference = started.payment.reference.clone();
        assert_eq!(started.payment.routing_rule.as_deref(), Some("world"));

        let config = egypay::testing::test_config("stripe");
        let paid = egypay::testing::fixture("stripe/webhook_paid.json")
            .unwrap()
            .to_string()
            .replace("pay_fixture", &reference);
        let paid: serde_json::Value = serde_json::from_str(&paid).unwrap();
        let request = egypay::testing::signed_webhook(&config, &paid).unwrap();
        // One delivery first, so the webhook (not a racing inquiry) settles it.
        assert_eq!(
            egypay::webhook::handle(&payments, "stripe", &request)
                .await
                .status,
            200
        );
        race_webhooks(&payments, "stripe", request, &reference).await;
        paid_once(&payments, &reference).await;

        let payment = payments.find_or_fail(&reference).await.unwrap();
        assert_eq!(payment.payer_country.as_deref(), Some("DE"));
        assert!(payment.needs_review, "a DE card on a route chosen for FR");
        let reviews = count(
            "payment_outbox",
            col("payment_transaction_id").eq(payment.id)
                & col("kind").eq("needs_review".to_owned()),
        )
        .await;
        assert_eq!(reviews, 1, "the review is announced once");
    })
    .await;
    common::scenario("S-INTL-003");
}

#[cfg(feature = "paypal")]
async fn paypal_payments() -> Payments {
    let egypay = Egypay::clone(&*laravel::resolve::<Egypay>().await.unwrap());
    egypay.set_key_store(egypay::testing::paypal_test_keys());
    Payments::current().await.unwrap()
}

#[cfg(feature = "paypal")]
async fn start_paypal(payments: &Payments) {
    let started = payments
        .checkout(
            "paypal",
            CheckoutRequest::new(usd(20_73))
                .reference(egypay::testing::PAYPAL_TEST_REFERENCE)
                .return_url("https://shop.example/return"),
        )
        .await
        .unwrap();
    assert_eq!(
        started.checkout.link(),
        Some("https://www.sandbox.paypal.com/checkoutnow?token=5O190127TN364715T")
    );
}

#[cfg(feature = "paypal")]
#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
async fn parallel_paypal_webhooks_settle_once() {
    let env = driver_env("paypal", &[("EGYPAY_PAYPAL_WEBHOOK_TOLERANCE", "0")]);
    let env: Vec<(&str, &str)> = env.iter().map(|(k, v)| (k.as_str(), v.as_str())).collect();
    with_database_env(&env, async |_| {
        let events = laravel::event::fake();
        let _http = egypay::testing::fake_provider("paypal");
        let payments = paypal_payments().await;
        start_paypal(&payments).await;
        let reference = egypay::testing::PAYPAL_TEST_REFERENCE;
        let request = egypay::testing::paypal_delivery("capture_completed").unwrap();
        race_webhooks(&payments, "paypal", request.clone(), reference).await;
        paid_once(&payments, reference).await;
        assert_eq!(
            egypay::webhook::handle(&payments, "paypal", &request)
                .await
                .status,
            200
        );
        paid_once(&payments, reference).await;
        events.assert_dispatched_times::<egypay::events::PaymentSucceeded>(1);

        // One changed byte and the signature no longer holds.
        let mut body = request.body.clone();
        let at = body.len() - 10;
        body[at] ^= 1;
        let mut forged = egypay::IncomingRequest::post(body);
        for name in egypay::drivers::paypal::HEADERS {
            forged = forged.header(name, request.header_value(name).unwrap());
        }
        assert_eq!(
            egypay::webhook::handle(&payments, "paypal", &forged)
                .await
                .status,
            401
        );
    })
    .await;
    common::scenario("S-INTL-004");
}

#[cfg(feature = "paypal")]
#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
async fn an_approved_paypal_order_is_captured_once() {
    let env = driver_env("paypal", &[("EGYPAY_PAYPAL_WEBHOOK_TOLERANCE", "0")]);
    let env: Vec<(&str, &str)> = env.iter().map(|(k, v)| (k.as_str(), v.as_str())).collect();
    with_database_env(&env, async |_| {
        let events = laravel::event::fake();
        let http = egypay::testing::fake_provider("paypal");
        let payments = paypal_payments().await;
        start_paypal(&payments).await;
        let reference = egypay::testing::PAYPAL_TEST_REFERENCE;

        // The return, the approval webhook and reconciliation all reach the order at once.
        let mut tasks = Vec::new();
        for _ in 0..PARALLEL {
            let payments = payments.clone();
            tasks.push(async move {
                let _ = payments.sync(reference).await;
            });
        }
        spawn_all(tasks).await;
        paid_once(&payments, reference).await;
        let captures: Vec<_> = http
            .sent()
            .into_iter()
            .filter(|r| r.url().ends_with("/capture"))
            .collect();
        assert_eq!(captures.len(), 1, "captured once");
        assert_eq!(
            captures[0].header("PayPal-Request-Id"),
            Some(format!("egypay:{reference}:complete").as_str())
        );
        events.assert_dispatched_times::<egypay::events::PaymentSucceeded>(1);
        let payment = payments.find_or_fail(reference).await.unwrap();
        assert_eq!(payment.payer_country.as_deref(), Some("DE"));
        assert_eq!(payment.settled, Some(usd(19_70)));
        assert_eq!(payment.transaction_id.as_deref(), Some("2GG279541U471931P"));

        drop(http);

        // From now on PayPal reports the captured order.
        let captured = egypay::testing::fixture("paypal/order_capture.json").unwrap();
        let mut http = laravel::http::client::fake()
            .prevent_stray_requests()
            .with(
                "*/v2/checkout/orders/*/capture",
                laravel::http::client::response().json(captured.clone()),
            )
            .with(
                "*/v2/checkout/orders/*",
                laravel::http::client::response().json(captured),
            );
        for name in ["oauth_token", "refund"] {
            let (_, pattern, body) = egypay::testing::FIXTURES
                .iter()
                .find(|(path, _, _)| *path == format!("paypal/{name}.json"))
                .unwrap();
            http = http.with(
                pattern,
                laravel::http::client::response()
                    .json(serde_json::from_str::<serde_json::Value>(body).unwrap()),
            );
        }
        let refund = payments
            .refund(
                reference,
                RefundRequest::new(usd(5_00)).refund_reference("rf_paypal"),
            )
            .await
            .unwrap();
        assert_eq!(refund.status, "succeeded");
        let refund_call = http
            .sent()
            .into_iter()
            .find(|r| {
                r.url()
                    .ends_with("/v2/payments/captures/2GG279541U471931P/refund")
            })
            .expect("the capture is refunded");
        assert_eq!(
            refund_call.header("PayPal-Request-Id"),
            Some("egypay:rf_paypal:refund")
        );

        // PayPal's own refund event, many times at once: the total stays 5.00.
        let delivery = egypay::testing::paypal_delivery("capture_refunded").unwrap();
        race_webhooks(&payments, "paypal", delivery, reference).await;
        let payment = payments.find_or_fail(reference).await.unwrap();
        assert_eq!(payment.status, PaymentStatus::PartiallyRefunded);
        assert_eq!(payment.refunded, usd(5_00));

        // A reversal is a dispute: one event, however often it arrives.
        let delivery = egypay::testing::paypal_delivery("capture_reversed").unwrap();
        let mut tasks = Vec::new();
        for _ in 0..PARALLEL {
            let payments = payments.clone();
            let delivery = delivery.clone();
            tasks.push(async move {
                egypay::webhook::handle(&payments, "paypal", &delivery)
                    .await
                    .status
            });
        }
        assert!(spawn_all(tasks).await.iter().all(|s| *s == 200));
        events.assert_dispatched_times::<egypay::events::PaymentDisputed>(1);
        // One token for everything (the cache outlives the HTTP fake).
        let tokens = http
            .sent()
            .iter()
            .filter(|r| r.url().ends_with("/v1/oauth2/token"))
            .count();
        assert!(tokens <= 1, "{tokens} token requests");
    })
    .await;
    common::scenario("S-INTL-005");
}

#[cfg(feature = "paypal")]
#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
async fn parallel_paypal_approvals_capture_once() {
    let env = driver_env("paypal", &[("EGYPAY_PAYPAL_WEBHOOK_TOLERANCE", "0")]);
    let env: Vec<(&str, &str)> = env.iter().map(|(k, v)| (k.as_str(), v.as_str())).collect();
    with_database_env(&env, async |_| {
        let events = laravel::event::fake();
        let http = egypay::testing::fake_provider("paypal");
        let payments = paypal_payments().await;
        start_paypal(&payments).await;
        let reference = egypay::testing::PAYPAL_TEST_REFERENCE;
        let delivery = egypay::testing::paypal_delivery("order_approved").unwrap();
        race_webhooks(&payments, "paypal", delivery, reference).await;
        paid_once(&payments, reference).await;
        let captures = http
            .sent()
            .iter()
            .filter(|r| r.url().ends_with("/capture"))
            .count();
        assert_eq!(captures, 1, "captured once");
        events.assert_dispatched_times::<egypay::events::PaymentSucceeded>(1);
    })
    .await;
    common::scenario("S-INTL-006");
}

#[cfg(feature = "paypal")]
#[tokio::test(flavor = "multi_thread", worker_threads = 8)]
async fn a_paypal_payer_from_another_country_is_flagged_once() {
    let rules = r#"{"version":"1","rules":[{"id":"world","kind":"route",
        "when":{"all":[{"attr":"customer.country","op":"exists"}]},
        "then":{"gateways":[{"gateway":"paypal"}],"country_sensitive":true}}]}"#;
    let env = driver_env("paypal", &[("EGYPAY_ROUTING_RULES", rules)]);
    let env: Vec<(&str, &str)> = env.iter().map(|(k, v)| (k.as_str(), v.as_str())).collect();
    with_database_env(&env, async |_| {
        let http = egypay::testing::fake_provider("paypal");
        let payments = paypal_payments().await;
        let mut request = CheckoutRequest::new(usd(20_73))
            .idempotency_key("order-fr")
            .return_url("https://shop.example/return");
        request.customer.country = Some("FR".into());
        let started = payments.checkout_routed(request, None).await.unwrap();
        let reference = started.payment.reference.clone();
        // The approved order (payer from DE) is captured by whichever sync gets there first;
        // the others read the approval and store the country before the capture lands.
        let tasks: Vec<_> = (0..PARALLEL)
            .map(|_| {
                let payments = payments.clone();
                let reference = reference.clone();
                async move { payments.sync(&reference).await.map(|_| ()) }
            })
            .collect();
        for result in spawn_all(tasks).await {
            result.unwrap();
        }
        paid_once(&payments, &reference).await;
        let captures = http
            .sent()
            .iter()
            .filter(|r| r.url().ends_with("/capture"))
            .count();
        assert_eq!(captures, 1, "captured once");
        let payment = payments.find_or_fail(&reference).await.unwrap();
        assert_eq!(payment.payer_country.as_deref(), Some("DE"));
        assert!(payment.needs_review, "a DE payer on a route chosen for FR");
        let reviews = count(
            "payment_outbox",
            col("payment_transaction_id").eq(payment.id)
                & col("kind").eq("needs_review".to_owned()),
        )
        .await;
        assert_eq!(reviews, 1, "the review is announced once");
    })
    .await;
    common::scenario("S-INTL-007");
}
