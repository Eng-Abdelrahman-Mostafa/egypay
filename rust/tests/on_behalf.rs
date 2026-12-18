//! The central application collecting on a tenant's behalf: the payment is made with the central
//! account, mirrored into the tenant's payments from checkout on, and every change reaches the
//! tenant's listeners inside the tenant's scope. Events go through the outbox: a failing listener
//! is retried.

// Amounts are written as pounds_piasters (`150_25` is 150.25 EGP).
#![allow(clippy::inconsistent_digit_grouping)]
#![cfg(all(feature = "tenancy", feature = "sqlite"))]

mod common;

use std::sync::{Arc, Mutex};

use egypay::drivers::fake::FakeGateway;
use egypay::events::PaymentSucceeded;
use egypay::{
    CheckoutRequest, EgypayServiceProvider, Error, Money, PaymentStatus, Payments, Scope,
};
use laravel::Application;
use laravel::event::Event;
use laravel::foundation::ApplicationBuilder;
use tenancy::provision::Provisioner;
use tenancy::{Tenancy, TenancyServiceProvider, Tenant};

/// Who saw a `PaymentSucceeded`: (reference, payment owner, tenant scope the listener ran in).
/// The tests run in parallel: each reads only its own references.
static SEEN: Mutex<Vec<(String, String, Option<String>)>> = Mutex::new(Vec::new());
/// Fail the listener once for this reference.
static FAIL_ONCE: Mutex<Option<String>> = Mutex::new(None);

async fn record(event: Event<PaymentSucceeded>) -> laravel::Result<()> {
    {
        let mut fail = FAIL_ONCE.lock().unwrap();
        if fail.as_deref() == Some(event.payment.reference.as_str()) {
            *fail = None;
            return Err(laravel::Error::msg("the listener is down"));
        }
    }
    SEEN.lock().unwrap().push((
        event.payment.reference.clone(),
        event.payment.tenant_id.clone(),
        tenancy::current_id().map(|id| id.to_string()),
    ));
    Ok(())
}

fn with_listener(builder: ApplicationBuilder) -> ApplicationBuilder {
    builder.with_events(|events, _| {
        events.listen(record);
    })
}

fn shared_database() -> Application {
    with_listener(common::configure(&[
        ("TENANCY_ISOLATION", "none"),
        ("TENANCY_CENTRAL_DOMAINS", "central.test"),
    ]))
    .with_providers(|providers| {
        providers.add(TenancyServiceProvider::new().bootstrappers(|builder| builder));
    })
    .create()
}

async fn tenant(tenancy: &Tenancy) -> Arc<Tenant> {
    Arc::new(
        Provisioner::new(tenancy.clone())
            .provision(Tenant::new(0))
            .await
            .unwrap(),
    )
}

async fn collect_for(tenant: &Tenant) -> (Payments, String) {
    let payments = Payments::current().await.unwrap().scope(Scope::Central);
    let started = payments
        .checkout(
            "fake",
            CheckoutRequest::new(Money::egp(400_00)).on_behalf_of(&tenant.id),
        )
        .await
        .unwrap();
    assert_eq!(started.payment.beneficiary_id, tenant.id.to_string());
    (payments, started.payment.reference)
}

/// Who saw `reference` succeed, sorted, and forget it.
fn seen(reference: &str) -> Vec<(String, Option<String>)> {
    let mut all = SEEN.lock().unwrap();
    let mut mine: Vec<_> = all
        .iter()
        .filter(|(seen, _, _)| seen == reference)
        .map(|(_, owner, scope)| (owner.clone(), scope.clone()))
        .collect();
    all.retain(|(seen, _, _)| seen != reference);
    mine.sort();
    mine
}

#[tokio::test]
async fn a_payment_collected_for_a_tenant_is_mirrored_and_announced_in_its_scope() {
    let app = shared_database();
    app.scope(async || {
        let tenancy = Tenancy::current_instance().await.unwrap();
        let acme = tenant(&tenancy).await;
        let acme_id = acme.id.to_string();
        common::fake().await;

        let (central, reference) = collect_for(&acme).await;
        let theirs = central.scope(Scope::Tenant(acme_id.clone()));
        // Visible to the tenant from checkout on, as a mirror.
        let mirror = theirs.find_or_fail(&reference).await.unwrap();
        assert!(mirror.is_mirror());
        assert_eq!(mirror.status, PaymentStatus::Pending);
        assert_eq!(mirror.mirror_of.as_deref(), Some(reference.as_str()));

        // The central gateway settles it; the mirror follows.
        let response = egypay::webhook::handle(
            &central,
            "fake",
            &FakeGateway::paid_webhook(&reference, &Money::egp(400_00)),
        )
        .await;
        assert_eq!(response.status, 200);
        assert_eq!(
            central.find_or_fail(&reference).await.unwrap().status,
            PaymentStatus::Paid
        );
        assert_eq!(
            theirs.find_or_fail(&reference).await.unwrap().status,
            PaymentStatus::Paid
        );
        assert_eq!(
            seen(&reference),
            [
                (String::new(), None),
                (acme_id.clone(), Some(acme_id.clone()))
            ]
        );

        // The mirror can't be settled, refunded or marked on its own.
        let tenant_webhook = egypay::webhook::handle(
            &theirs,
            "fake",
            &FakeGateway::paid_webhook(&reference, &Money::egp(400_00)),
        )
        .await;
        assert_eq!(tenant_webhook.status, 401, "the tenant has no fake account");
        assert!(matches!(
            theirs
                .refund(&reference, egypay::RefundRequest::new(Money::egp(1_00)))
                .await,
            Err(Error::InvalidState { .. })
        ));
        assert!(matches!(
            theirs.mark(&reference, PaymentStatus::Refunded, "no").await,
            Err(Error::InvalidState { .. })
        ));

        // A central refund reaches the mirror.
        central
            .refund(&reference, egypay::RefundRequest::new(Money::egp(400_00)))
            .await
            .unwrap();
        assert_eq!(
            theirs.find_or_fail(&reference).await.unwrap().status,
            PaymentStatus::Refunded
        );
    })
    .await;
    common::scenario("S-BEHALF-001");
}

#[tokio::test]
async fn only_the_central_application_collects_and_only_for_real_tenants() {
    let app = shared_database();
    app.scope(async || {
        let tenancy = Tenancy::current_instance().await.unwrap();
        let acme = tenant(&tenancy).await;
        common::fake().await;
        let central = Payments::current().await.unwrap().scope(Scope::Central);
        let unknown = central
            .checkout(
                "fake",
                CheckoutRequest::new(Money::egp(10_00)).on_behalf_of("999999"),
            )
            .await;
        assert!(matches!(unknown, Err(Error::NotFound(_))), "{unknown:?}");

        let from_tenant = central
            .scope(Scope::Tenant(acme.id.to_string()))
            .checkout(
                "fake",
                CheckoutRequest::new(Money::egp(10_00)).on_behalf_of(&acme.id),
            )
            .await;
        assert!(matches!(from_tenant, Err(Error::InvalidRequest(_))));
    })
    .await;
    common::scenario("S-BEHALF-002");
}

#[tokio::test]
async fn a_failing_listener_is_retried_from_the_outbox() {
    let app = shared_database();
    app.scope(async || {
        let fake = common::fake().await;
        let payments = Payments::current().await.unwrap();
        let reference = payments
            .checkout("fake", CheckoutRequest::new(Money::egp(60_00)))
            .await
            .unwrap()
            .payment
            .reference;
        fake.set_status(&reference, PaymentStatus::Paid);

        *FAIL_ONCE.lock().unwrap() = Some(reference.clone());
        payments.sync(&reference).await.unwrap();
        // The change is committed; its delivery failed and waits.
        assert_eq!(
            payments.find_or_fail(&reference).await.unwrap().status,
            PaymentStatus::Paid
        );
        let outbox = payments.outbox(&reference).await.unwrap();
        assert_eq!(outbox.len(), 1);
        assert_eq!(outbox[0].status, "pending");
        assert!(outbox[0].last_error.is_some());
        assert!(seen(&reference).is_empty());

        let (tried, delivered) = payments
            .deliver_outbox(laravel::time::SignedDuration::from_secs(-60), 10)
            .await
            .unwrap();
        assert_eq!((tried, delivered), (1, 1));
        assert_eq!(seen(&reference).len(), 1);
        assert_eq!(
            payments.outbox(&reference).await.unwrap()[0].status,
            "delivered"
        );

        // Delivered rows are not delivered again.
        let (tried, _) = payments
            .deliver_outbox(laravel::time::SignedDuration::from_secs(-60), 10)
            .await
            .unwrap();
        assert_eq!(tried, 0);
        assert!(seen(&reference).is_empty());
    })
    .await;
    common::scenario("S-BEHALF-003");
}

#[tokio::test]
async fn with_a_database_per_tenant_the_mirror_lives_in_the_tenant_database() {
    let directory = tempfile::tempdir().unwrap();
    let url = format!(
        "sqlite://{}/central.sqlite?mode=rwc",
        directory.path().display()
    );
    let app = with_listener(common::configure_without_provider(&[
        ("DB_CONNECTION", "sqlite"),
        ("DATABASE_URL", &url),
        ("TENANCY_ISOLATION", "database"),
        ("TENANCY_CENTRAL_DOMAINS", "central.test"),
        ("EGYPAY_STORAGE", "scoped"),
    ]))
    .with_providers(|providers| {
        providers.add(EgypayServiceProvider::new());
        providers.add(TenancyServiceProvider::new().bootstrappers(|builder| {
            builder
                .default_bootstrappers()
                .tenant_migrations(egypay::migrations::tenant())
        }));
    })
    .create();
    app.scope(async || {
        let tenancy = Tenancy::current_instance().await.unwrap();
        let acme = tenant(&tenancy).await;
        let acme_id = acme.id.to_string();
        common::fake().await;

        let (central, reference) = collect_for(&acme).await;
        let theirs = central.scope(Scope::Tenant(acme_id.clone()));
        assert!(theirs.find_or_fail(&reference).await.unwrap().is_mirror());

        let response = egypay::webhook::handle(
            &central,
            "fake",
            &FakeGateway::paid_webhook(&reference, &Money::egp(400_00)),
        )
        .await;
        assert_eq!(response.status, 200);
        assert_eq!(
            theirs.find_or_fail(&reference).await.unwrap().status,
            PaymentStatus::Paid
        );
        // Two databases, one row each.
        let in_tenant = tenancy
            .run(Arc::clone(&acme), async {
                laravel::db::table("payment_transactions")
                    .count()
                    .await
                    .unwrap()
            })
            .await
            .unwrap();
        assert_eq!(in_tenant, 1);
        assert_eq!(
            seen(&reference),
            [(String::new(), None), (acme_id.clone(), Some(acme_id))]
        );
    })
    .await;
    common::scenario("S-BEHALF-004");
}
