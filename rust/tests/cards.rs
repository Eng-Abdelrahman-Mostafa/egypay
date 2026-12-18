//! Saved cards (tokens kept only from verified sources, encrypted, charged on the gateway that
//! saved them) and payouts (idempotent, destination encrypted, unknown outcomes kept pending).

// Amounts are written as pounds_piasters (`150_25` is 150.25 EGP).
#![allow(clippy::inconsistent_digit_grouping)]
#![cfg(feature = "sqlite")]

mod common;

use egypay::drivers::fake::{FakeGateway, TEST_SECRET};
use egypay::events::PaymentSucceeded;
use egypay::payouts::{FakePayouts, PayoutRequest, PayoutStatus};
use egypay::{CheckoutRequest, Customer, Error, Money, PaymentStatus, Payments};
use serde_json::json;

fn customer(id: &str) -> Customer {
    Customer::new("Mona", "Adel", "mona@example.test", "+201000000000").id(id)
}

async fn save_a_card(payments: &Payments, customer_id: &str) -> String {
    let reference = payments
        .checkout(
            "fake",
            CheckoutRequest::new(Money::egp(10_00))
                .customer(customer(customer_id))
                .save_card(),
        )
        .await
        .unwrap()
        .payment
        .reference;
    // The provider's signed webhook carries the token.
    let webhook = FakeGateway::webhook(
        TEST_SECRET,
        &json!({
            "reference": reference,
            "status": "paid",
            "amount_minor": 10_00,
            "currency": "EGP",
            "card_token": FakeGateway::token_for(&reference),
            "card_last_four": "4242",
            "card_brand": "visa",
        }),
    );
    assert_eq!(
        egypay::webhook::handle(payments, "fake", &webhook)
            .await
            .status,
        200
    );
    reference
}

#[tokio::test]
async fn a_saved_card_is_charged_on_its_gateway_for_its_customer_only() {
    let app = common::app();
    app.scope(async || {
        let events = laravel::event::fake();
        let fake = common::fake().await;
        let payments = Payments::current().await.unwrap();
        let first = save_a_card(&payments, "cust-1").await;

        let cards = payments.saved_cards("cust-1").await.unwrap();
        assert_eq!(cards.len(), 1);
        let card = &cards[0];
        assert_eq!(card.last_four.as_deref(), Some("4242"));
        assert_eq!(card.provider, "fake");
        assert_eq!(card.reference, first);
        // Stored encrypted, never serialized.
        assert_ne!(card.token.as_deref(), Some(FakeGateway::token_for(&first).as_str()));
        assert!(serde_json::to_value(card).unwrap().get("token").is_none());

        // Saving the same card again keeps one row.
        let webhook_again = FakeGateway::webhook(
            TEST_SECRET,
            &json!({"event_id": "evt_again", "reference": first, "status": "paid", "amount_minor": 10_00, "currency": "EGP", "card_token": FakeGateway::token_for(&first)}),
        );
        egypay::webhook::handle(&payments, "fake", &webhook_again).await;
        assert_eq!(payments.saved_cards("cust-1").await.unwrap().len(), 1);

        let charged = payments
            .charge_saved_card(
                card.id,
                CheckoutRequest::new(Money::egp(75_00)).customer(customer("cust-1")),
            )
            .await
            .unwrap();
        assert_eq!(charged.payment.status, PaymentStatus::Paid);
        assert_eq!(charged.payment.provider, "fake");
        assert_eq!(
            fake.saved_card_charges(),
            [(
                charged.payment.reference.clone(),
                FakeGateway::token_for(&first)
            )]
        );
        events.assert_dispatched_times::<PaymentSucceeded>(2);

        // Another customer can't use it.
        let stolen = payments
            .charge_saved_card(
                card.id,
                CheckoutRequest::new(Money::egp(75_00)).customer(customer("cust-2")),
            )
            .await;
        assert!(matches!(stolen, Err(Error::InvalidRequest(_))));

        payments.delete_saved_card(card.id).await.unwrap();
        assert!(payments.saved_cards("cust-1").await.unwrap().is_empty());
        assert!(matches!(
            payments
                .charge_saved_card(
                    card.id,
                    CheckoutRequest::new(Money::egp(75_00)).customer(customer("cust-1"))
                )
                .await,
            Err(Error::NotFound(_))
        ));
    })
    .await;
    common::scenario("S-CARD-001");
}

#[tokio::test]
async fn cards_are_kept_only_when_asked_and_for_a_known_customer() {
    let app = common::app();
    app.scope(async || {
        common::fake().await;
        let payments = Payments::current().await.unwrap();
        // Not asked to save: a token in the webhook is ignored.
        let reference = payments
            .checkout(
                "fake",
                CheckoutRequest::new(Money::egp(10_00)).customer(customer("cust-3")),
            )
            .await
            .unwrap()
            .payment
            .reference;
        let webhook = FakeGateway::webhook(
            TEST_SECRET,
            &json!({"reference": reference, "status": "paid", "amount_minor": 10_00, "currency": "EGP", "card_token": "tok_x"}),
        );
        egypay::webhook::handle(&payments, "fake", &webhook).await;
        assert!(payments.saved_cards("cust-3").await.unwrap().is_empty());

        // Asked, but a failed payment saves nothing.
        let reference = payments
            .checkout(
                "fake",
                CheckoutRequest::new(Money::egp(10_00))
                    .customer(customer("cust-3"))
                    .save_card(),
            )
            .await
            .unwrap()
            .payment
            .reference;
        let webhook = FakeGateway::webhook(
            TEST_SECRET,
            &json!({"reference": reference, "status": "failed", "card_token": "tok_y"}),
        );
        egypay::webhook::handle(&payments, "fake", &webhook).await;
        assert!(payments.saved_cards("cust-3").await.unwrap().is_empty());
    })
    .await;
    common::scenario("S-CARD-002");
}

#[tokio::test]
async fn payouts_are_idempotent_and_never_resent_when_the_outcome_is_unknown() {
    let app = common::app();
    app.scope(async || {
        let fake = FakePayouts::new();
        common::egypay().await.extend_payouts(fake.clone());
        let payouts = Payments::current().await.unwrap().payouts();
        let request = || {
            PayoutRequest::new(Money::egp(250_00), "wallet", "01012345678", "payout-1")
                .recipient_name("Mona Adel")
        };

        let sent = payouts.send("fake", request()).await.unwrap();
        assert_eq!(sent.destination_hint.as_deref(), Some("…5678"));
        assert_ne!(sent.destination, "01012345678");
        assert!(
            serde_json::to_value(&sent)
                .unwrap()
                .get("destination")
                .is_none()
        );
        let again = payouts.send("fake", request()).await.unwrap();
        assert_eq!(again.reference, sent.reference);
        assert_eq!(fake.sent().len(), 1);

        let conflict = payouts
            .send(
                "fake",
                PayoutRequest::new(Money::egp(250_00), "wallet", "01099999999", "payout-1"),
            )
            .await;
        assert!(matches!(conflict, Err(Error::IdempotencyConflict(_))));

        // A timeout: the transfer may have gone out. It stays pending; the same key returns it.
        fake.fail_next(Error::timed_out("fake"));
        let unknown = payouts
            .send(
                "fake",
                PayoutRequest::new(Money::egp(10_00), "wallet", "01011111111", "payout-2"),
            )
            .await;
        assert!(unknown.is_err());
        let pending = payouts
            .send(
                "fake",
                PayoutRequest::new(Money::egp(10_00), "wallet", "01011111111", "payout-2"),
            )
            .await
            .unwrap();
        assert_eq!(pending.payout_status(), PayoutStatus::Pending);
        assert_eq!(fake.sent().len(), 1);

        // The provider says it arrived.
        fake.set_status(&pending.reference, PayoutStatus::Succeeded);
        let done = payouts.sync(&pending.reference).await.unwrap();
        assert_eq!(done.payout_status(), PayoutStatus::Succeeded);
        assert!(done.completed_at.is_some());
    })
    .await;
    common::scenario("S-CARD-003");
}

#[tokio::test]
async fn payout_provider_calls_are_refused_inside_a_database_transaction() {
    let app = common::app();
    app.scope(async || {
        let fake = FakePayouts::new();
        common::egypay().await.extend_payouts(fake.clone());
        let request =
            || PayoutRequest::new(Money::egp(50_00), "wallet", "01012345678", "payout-tx");

        let refused = egypay::store::transaction(async || {
            Payments::current()
                .await?
                .payouts()
                .send("fake", request())
                .await
        })
        .await;
        assert!(matches!(refused, Err(Error::Framework(_))), "{refused:?}");
        assert!(fake.sent().is_empty(), "nothing reached the provider");
        let rows = laravel::db::table("payment_payouts").count().await.unwrap();
        assert_eq!(rows, 0, "no payout was stored");

        let payouts = Payments::current().await.unwrap().payouts();
        let sent = payouts.send("fake", request()).await.unwrap();
        assert_eq!(fake.sent().len(), 1);
        assert_eq!(sent.payout_status(), PayoutStatus::Pending);

        fake.set_status(&sent.reference, PayoutStatus::Succeeded);
        let reference = sent.reference.clone();
        let refused = egypay::store::transaction(async || {
            Payments::current().await?.payouts().sync(&reference).await
        })
        .await;
        assert!(matches!(refused, Err(Error::Framework(_))), "{refused:?}");
        let still = payouts.find(&sent.reference).await.unwrap().unwrap();
        assert_eq!(still.payout_status(), PayoutStatus::Pending);

        let done = payouts.sync(&sent.reference).await.unwrap();
        assert_eq!(done.payout_status(), PayoutStatus::Succeeded);
    })
    .await;
    common::scenario("S-CARD-004");
}
