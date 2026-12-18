//! One database per tenant: the payment tables stay where their migrations created them.
//!
//! - Registered by the provider, the migrations run on the central connection, so checkout inside
//!   a tenant scope (whose default connection is the tenant's database) still reads and writes
//!   the central tables.
//! - With `without_migrations()` (or `EGYPAY_STORAGE=scoped`) and the migrations added to the
//!   tenant migrations, every tenant has its own tables and egypay follows the tenant's
//!   connection.

// Amounts are written as pounds_piasters (`150_25` is 150.25 EGP).
#![allow(clippy::inconsistent_digit_grouping)]
#![cfg(all(feature = "tenancy", feature = "sqlite"))]

mod common;

use std::sync::Arc;

use egypay::{CheckoutRequest, EgypayServiceProvider, Money, Payments};
use laravel::Application;
use laravel::foundation::ApplicationBuilder;
use serde_json::json;
use tenancy::provision::Provisioner;
use tenancy::{Tenancy, TenancyServiceProvider, Tenant};

/// A test application on a SQLite file in its own directory (one database per tenant can't use
/// in-memory SQLite), with database-per-tenant isolation and without the egypay provider.
fn builder(directory: &tempfile::TempDir) -> ApplicationBuilder {
    let url = format!(
        "sqlite://{}/central.sqlite?mode=rwc",
        directory.path().display()
    );
    common::configure_without_provider(&[
        ("DB_CONNECTION", "sqlite"),
        ("DATABASE_URL", &url),
        ("TENANCY_ISOLATION", "database"),
        ("TENANCY_CENTRAL_DOMAINS", "central.test"),
    ])
}

async fn tenant(tenancy: &Tenancy) -> Arc<Tenant> {
    let tenant = Tenant::new(0).with(
        "egypay",
        json!({"default": "fake", "drivers": {"fake": {"secret": "tenant-secret"}}}),
    );
    Arc::new(
        Provisioner::new(tenancy.clone())
            .provision(tenant)
            .await
            .unwrap(),
    )
}

async fn count(connection: Option<&str>) -> u64 {
    let query = laravel::db::table("payment_transactions");
    let query = match connection {
        Some(name) => query.connection(name),
        None => query,
    };
    query.count().await.unwrap()
}

#[tokio::test]
async fn checkout_in_a_tenant_uses_the_central_tables() {
    let directory = tempfile::tempdir().unwrap();
    let app = builder(&directory)
        .with_providers(|providers| {
            providers.add(EgypayServiceProvider::new());
            providers.add(TenancyServiceProvider::new());
        })
        .create();
    app.scope(async || {
        let tenancy = Tenancy::current_instance().await.unwrap();
        let acme = tenant(&tenancy).await;
        common::fake().await;

        let (started, found, default) = tenancy
            .run(Arc::clone(&acme), async {
                let payments = Payments::current().await.unwrap();
                let started = payments
                    .checkout("fake", CheckoutRequest::new(Money::egp(75_00)))
                    .await
                    .unwrap();
                let found = payments.find(&started.payment.reference).await.unwrap();
                let default = laravel::db::manager().default_connection_name();
                (started, found, default)
            })
            .await
            .unwrap();
        // The scope really ran on the tenant's own database.
        assert!(default.starts_with("tenancy_db_"), "{default}");
        assert_eq!(started.payment.tenant_id, acme.id.to_string());
        assert!(found.is_some());
        // The row is in the central table.
        assert_eq!(count(None).await, 1);
    })
    .await;
    common::scenario("S-TEN-003");
}

#[tokio::test]
async fn tables_in_each_tenant_database_follow_the_tenant_connection() {
    let directory = tempfile::tempdir().unwrap();
    let app = builder(&directory)
        .with_providers(|providers| {
            providers.add(EgypayServiceProvider::new().without_migrations());
            providers.add(TenancyServiceProvider::new().bootstrappers(|builder| {
                builder
                    .default_bootstrappers()
                    .tenant_migrations(egypay::migrations())
            }));
        })
        .create();
    app.scope(async || {
        let egypay = common::egypay().await;
        assert_eq!(egypay.config().storage, egypay::Storage::Scoped);
        let tenancy = Tenancy::current_instance().await.unwrap();
        let acme = tenant(&tenancy).await;
        common::fake().await;

        let in_tenant = tenancy
            .run(Arc::clone(&acme), async {
                let payments = Payments::current().await.unwrap();
                payments
                    .checkout("fake", CheckoutRequest::new(Money::egp(75_00)))
                    .await
                    .unwrap();
                count(None).await
            })
            .await
            .unwrap();
        assert_eq!(in_tenant, 1);
    })
    .await;
    common::scenario("S-TEN-004");
}

#[tokio::test]
async fn storage_comes_from_the_environment() {
    let app = common::configure(&[("EGYPAY_STORAGE", "scoped")]).create();
    app.scope(async || {
        let egypay = common::egypay().await;
        assert_eq!(egypay.config().storage, egypay::Storage::Scoped);
    })
    .await;
    common::scenario("S-TEN-005");
}

#[tokio::test]
async fn central_storage_is_the_default() {
    let app: Application = common::app();
    app.scope(async || {
        let egypay = common::egypay().await;
        assert_eq!(egypay.config().storage, egypay::Storage::Central);
    })
    .await;
    common::scenario("S-TEN-006");
}
