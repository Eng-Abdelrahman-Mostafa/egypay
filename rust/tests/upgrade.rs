//! Upgrading a 0.1 schema with data in it: `tenant_key` becomes `tenant_id`, the new columns and
//! tables appear, and the payments stored by 0.1 keep working (settle, dedupe, history).

// Amounts are written as pounds_piasters (`150_25` is 150.25 EGP).
#![allow(clippy::inconsistent_digit_grouping)]
#![cfg(feature = "sqlite")]

mod common;

use common::isolated::{migrate, with_migrations};
use egypay::drivers::fake::FakeGateway;
use egypay::{Money, PaymentStatus, Payments, Scope};
use laravel::db::{Values, col};

laravel::db::migrations!(fn migrations_0_1 = "tests/fixtures/migrations-0.1");
laravel::db::migrations!(fn migrations_0_2 = "tests/fixtures/migrations-0.2");

async fn insert_0_1_payment(tenant: &str, reference: &str, status: &str) -> i64 {
    insert_payment("tenant_key", tenant, reference, status).await
}

async fn insert_payment(owner_column: &str, tenant: &str, reference: &str, status: &str) -> i64 {
    let now = laravel::time::Timestamp::now();
    laravel::db::table("payment_transactions")
        .insert(
            Values::new()
                .set(owner_column, tenant.to_owned())
                .set("provider", "fake".to_owned())
                .set("driver", "fake".to_owned())
                .set("reference", reference.to_owned())
                .set("amount_minor", 250_00_i64)
                .set("refunded_minor", 0_i64)
                .set("currency", "EGP".to_owned())
                .set("status", status.to_owned())
                .set("metadata", "{}".to_owned())
                .set("created_at", now)
                .set("updated_at", now),
        )
        .await
        .unwrap();
    #[derive(laravel::db::FromRow)]
    struct Id {
        id: i64,
    }
    let row = laravel::db::table("payment_transactions")
        .filter(col("reference").eq(reference.to_owned()))
        .first::<Id>()
        .await
        .unwrap()
        .unwrap();
    let mut event = Values::new().set("payment_transaction_id", row.id);
    if owner_column == "tenant_id" {
        event = event.set("tenant_id", tenant.to_owned());
    }
    laravel::db::table("payment_transaction_events")
        .insert(
            event
                .set("to_status", "pending".to_owned())
                .set("source", "checkout".to_owned())
                .set("created_at", now),
        )
        .await
        .unwrap();
    row.id
}

#[tokio::test]
async fn a_0_1_database_upgrades_with_its_payments() {
    with_migrations(migrations_0_1(), async |database| {
        let central = insert_0_1_payment("", "pay_old_central", "pending").await;
        let tenant = insert_0_1_payment("7", "pay_old_tenant", "paid").await;
        laravel::db::table("payment_webhook_receipts")
            .insert(
                Values::new()
                    .set("tenant_key", String::new())
                    .set("provider", "fake".to_owned())
                    .set("event_key", "evt_old".to_owned())
                    .set("status", "processed".to_owned())
                    .set("attempts", 1_i64)
                    .set("event", "{}".to_owned())
                    .set("created_at", laravel::time::Timestamp::now())
                    .set("updated_at", laravel::time::Timestamp::now()),
            )
            .await
            .unwrap();

        // Upgrade: only the 0.2 migrations run.
        migrate(database.connection, &egypay::migrations::all()).await;

        #[derive(laravel::db::FromRow)]
        struct Owner {
            tenant_id: String,
        }
        let owners: Vec<String> = laravel::db::table("payment_transaction_events")
            .order_by(col("id").asc())
            .get::<Owner>()
            .await
            .unwrap()
            .into_iter()
            .map(|row| row.tenant_id)
            .collect();
        assert_eq!(owners, ["", "7"]);

        let payments = Payments::current().await.unwrap();
        let old = payments.find_or_fail("pay_old_central").await.unwrap();
        assert_eq!(old.id, central);
        assert_eq!(old.tenant_id, "");
        assert!(!old.needs_review);
        let theirs = payments
            .scope(Scope::tenant(7))
            .find_or_fail("pay_old_tenant")
            .await
            .unwrap();
        assert_eq!(theirs.id, tenant);
        assert_eq!(theirs.status, PaymentStatus::Paid);
        assert!(payments.find("pay_old_tenant").await.unwrap().is_none());

        // A 0.1 payment still settles through a webhook, with the 0.2 pipeline.
        common::fake().await;
        let response = egypay::webhook::handle(
            &payments,
            "fake",
            &FakeGateway::paid_webhook("pay_old_central", &Money::egp(250_00)),
        )
        .await;
        assert_eq!(response.status, 200);
        let settled = payments.find_or_fail("pay_old_central").await.unwrap();
        assert_eq!(settled.status, PaymentStatus::Paid);
        assert_eq!(settled.paid, Some(Money::egp(250_00)));
        assert_eq!(payments.history("pay_old_central").await.unwrap().len(), 2);
        assert_eq!(payments.outbox("pay_old_central").await.unwrap().len(), 1);

        // A new payment works next to them.
        let new = payments
            .checkout("fake", egypay::CheckoutRequest::new(Money::egp(10_00)))
            .await
            .unwrap();
        assert_eq!(new.payment.tenant_id, "");
    })
    .await;
    common::scenario("S-UPG-001");
}

/// An open intent as 0.2 stored it (no routing decision).
async fn insert_0_2_intent(reference: &str, country: &str) -> i64 {
    let now = laravel::time::Timestamp::now();
    let mut request = egypay::CheckoutRequest::new(Money::egp(1000_00));
    request.customer.country = Some(country.to_owned());
    request.reference = String::new();
    laravel::db::table("payment_intents")
        .insert(
            Values::new()
                .set("tenant_id", String::new())
                .set("reference", reference.to_owned())
                .set("amount_minor", 1000_00_i64)
                .set("currency", "EGP".to_owned())
                .set("status", "open".to_owned())
                .set(
                    "customer",
                    serde_json::to_string(&request.customer).unwrap(),
                )
                .set("items", "[]".to_owned())
                .set("metadata", "{}".to_owned())
                .set("options", serde_json::to_string(&request).unwrap())
                .set("beneficiary_id", String::new())
                .set("created_at", now)
                .set("updated_at", now),
        )
        .await
        .unwrap();
    #[derive(laravel::db::FromRow)]
    struct Id {
        id: i64,
    }
    laravel::db::table("payment_intents")
        .filter(col("reference").eq(reference.to_owned()))
        .first::<Id>()
        .await
        .unwrap()
        .unwrap()
        .id
}

#[tokio::test]
async fn a_0_2_database_upgrades_with_its_open_intents() {
    with_migrations(migrations_0_2(), async |database| {
        let id = insert_0_2_intent("pi_old_open", "DE").await;
        insert_payment("tenant_id", "", "pay_old_02", "pending").await;

        // Upgrade: only the 0.3 migrations run.
        migrate(database.connection, &egypay::migrations::all()).await;

        let egypay = common::egypay().await;
        egypay.fake("fake");
        let payments = Payments::current().await.unwrap();
        let intent = payments.intent("pi_old_open").await.unwrap().unwrap();
        assert_eq!(intent.id, id);
        assert!(intent.rules_hash.is_none());
        let old = payments.find_or_fail("pay_old_02").await.unwrap();
        assert_eq!(old.base_amount, None);
        assert_eq!(old.routing_rule, None);

        // With no rules, the old intent routes exactly as before.
        assert!(payments.decision("pi_old_open").await.unwrap().is_none());
        let options = payments.options("pi_old_open").await.unwrap();
        assert!(options.iter().all(|o| o.role.is_none() && o.rate.is_none()));

        // With rules, it is decided the next time it is used (its stored snapshot was NULL).
        egypay.set_rules_sources(egypay::routing::RulesSources::new().with(
            egypay::routing::StaticRules::new().central(
                egypay::routing::RuleSet::from_json(
                    r#"{ "version": "1", "rules": [
                        { "id": "abroad", "kind": "route",
                          "when": { "all": [ { "attr": "customer.country", "op": "ne", "value": "EG" } ] },
                          "then": { "gateways": [ { "gateway": "fake" } ] } } ] }"#,
                )
                .unwrap(),
            ),
        ));
        let started = payments
            .execute("pi_old_open", egypay::Selection::new("fake"))
            .await
            .unwrap();
        assert_eq!(started.payment.routing_rule.as_deref(), Some("abroad"));
        let intent = payments.intent("pi_old_open").await.unwrap().unwrap();
        assert_eq!(intent.country.as_deref(), Some("DE"));
        assert!(intent.rules_hash.is_some());
    })
    .await;
    common::scenario("S-UPG-002");
}
