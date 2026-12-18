//! Tenants: each with its own merchant account, webhooks verified with the tenant's secret and
//! scoped to the tenant's payments.

// Amounts are written as pounds_piasters (`150_25` is 150.25 EGP).
#![allow(clippy::inconsistent_digit_grouping)]
#![cfg(all(feature = "tenancy", feature = "sqlite"))]

mod common;

use egypay::credentials::CredentialsResolver;
use egypay::drivers::fake::FakeGateway;
use egypay::events::{PaymentSucceeded, WebhookRejected};
use egypay::tenancy::TenantCredentials;
use egypay::{CheckoutRequest, Error, IncomingRequest, Money, PaymentStatus, Payments};
use laravel::Application;
use laravel::testing::TestResponse;
use laravel::testing::prelude::*;
use serde_json::json;
use std::sync::Arc;
use tenancy::provision::Provisioner;
use tenancy::{Tenancy, TenancyServiceProvider, Tenant};

fn app() -> Application {
    common::configure(&[
        ("TENANCY_ISOLATION", "none"),
        ("TENANCY_CENTRAL_DOMAINS", "central.test"),
    ])
    .with_providers(|providers| {
        providers.add(TenancyServiceProvider::new().bootstrappers(|builder| builder));
    })
    .create()
}

async fn post(app: &Application, uri: &str, request: &IncomingRequest) -> TestResponse {
    let mut call = app.post(uri);
    for (name, value) in &request.headers {
        call = call.header(name, value);
    }
    call.body(request.body.clone()).await
}

async fn tenant(tenancy: &Tenancy, secret: Option<&str>) -> Arc<Tenant> {
    let mut tenant = Tenant::new(0);
    if let Some(secret) = secret {
        tenant = tenant.with(
            "egypay",
            json!({"default": "fake", "drivers": {"fake": {"secret": secret}}}),
        );
    }
    Arc::new(
        Provisioner::new(tenancy.clone())
            .provision(tenant)
            .await
            .unwrap(),
    )
}

fn signed(secret: &str, reference: &str, minor: i64) -> IncomingRequest {
    FakeGateway::webhook(
        secret,
        &json!({"event_id": format!("evt_{reference}"), "reference": reference, "status": "paid", "amount_minor": minor, "currency": "EGP"}),
    )
}

#[tokio::test]
async fn each_tenant_is_verified_with_its_own_secret_and_sees_only_its_payments() {
    let app = app();
    app.scope(async || {
        let events = laravel::event::fake();
        let tenancy = Tenancy::current_instance().await.unwrap();
        let acme = tenant(&tenancy, Some("acme-secret")).await;
        let globex = tenant(&tenancy, Some("globex-secret")).await;
        common::fake().await;

        let reference = tenancy
            .run(Arc::clone(&acme), async {
                let payments = Payments::current().await.unwrap();
                let started = payments
                    .checkout("fake", CheckoutRequest::new(Money::egp(90_00)))
                    .await
                    .unwrap();
                assert_eq!(started.payment.tenant_id, acme.id.to_string());
                started.payment.reference
            })
            .await
            .unwrap();
        let acme_url = format!("/egypay/webhooks/fake/{}", acme.id);
        let globex_url = format!("/egypay/webhooks/fake/{}", globex.id);

        // Acme's webhook URL carries the tenant.
        let started = tenancy
            .run(Arc::clone(&acme), async {
                Payments::current().await.unwrap().webhook_url("fake")
            })
            .await
            .unwrap();
        assert_eq!(started, format!("https://shop.test{acme_url}"));

        // The central secret and Globex's secret don't verify on Acme's URL.
        post(
            &app,
            &acme_url,
            &signed(egypay::drivers::fake::TEST_SECRET, &reference, 90_00),
        )
        .await
        .assert_status(401);
        post(&app, &acme_url, &signed("globex-secret", &reference, 90_00))
            .await
            .assert_status(401);
        events.assert_dispatched_times::<WebhookRejected>(2);

        // Globex's own valid webhook can't reach Acme's payment.
        post(
            &app,
            &globex_url,
            &signed("globex-secret", &reference, 90_00),
        )
        .await
        .assert_status(200);
        events.assert_not_dispatched::<PaymentSucceeded>();

        // The central scope doesn't see it either.
        post(
            &app,
            "/egypay/webhooks/fake",
            &signed(egypay::drivers::fake::TEST_SECRET, &reference, 90_00),
        )
        .await
        .assert_status(200);
        events.assert_not_dispatched::<PaymentSucceeded>();

        // Acme's own webhook settles it.
        post(&app, &acme_url, &signed("acme-secret", &reference, 90_00))
            .await
            .assert_status(200);
        events.assert_dispatched_times::<PaymentSucceeded>(1);
        let status = tenancy
            .run(Arc::clone(&acme), async {
                Payments::current()
                    .await
                    .unwrap()
                    .find_or_fail(&reference)
                    .await
                    .unwrap()
                    .status
            })
            .await
            .unwrap();
        assert_eq!(status, PaymentStatus::Paid);

        // Unknown tenants are 404.
        post(
            &app,
            "/egypay/webhooks/fake/999999",
            &signed("acme-secret", &reference, 90_00),
        )
        .await
        .assert_status(404);
    })
    .await;
    common::scenario("S-TEN-001");
}

#[tokio::test]
async fn a_tenant_without_settings_never_falls_back_to_the_central_account() {
    let app = app();
    app.scope(async || {
        let tenancy = Tenancy::current_instance().await.unwrap();
        let bare = tenant(&tenancy, None).await;
        let resolved = tenancy
            .run(Arc::clone(&bare), async {
                let egypay = common::egypay().await;
                let config = egypay.config().clone();
                let owner = egypay::Owner::current();
                (
                    TenantCredentials::new()
                        .resolve(&owner, "fake", &config)
                        .await,
                    TenantCredentials::new()
                        .fallback_to_central(true)
                        .resolve(&owner, "fake", &config)
                        .await,
                )
            })
            .await
            .unwrap();
        let (strict, shared) = resolved;
        assert!(matches!(
            strict.unwrap().secret("secret"),
            Err(Error::NotConfigured { .. })
        ));
        assert!(shared.unwrap().secret("secret").is_ok());

        // Its webhook URL refuses even a centrally signed webhook.
        post(
            &app,
            &format!("/egypay/webhooks/fake/{}", bare.id),
            &signed(egypay::drivers::fake::TEST_SECRET, "pay_x", 1_00),
        )
        .await
        .assert_status(401);
    })
    .await;
    common::scenario("S-TEN-002");
}
