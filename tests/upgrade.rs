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

async fn insert_0_1_payment(tenant: &str, reference: &str, status: &str) -> i64 {
    let now = laravel::time::Timestamp::now();
    laravel::db::table("payment_transactions")
        .insert(
            Values::new()
                .set("tenant_key", tenant.to_owned())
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
    laravel::db::table("payment_transaction_events")
        .insert(
            Values::new()
                .set("payment_transaction_id", row.id)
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
}
