//! Laravel `Crypt` payloads produced by PHP (`fixtures/laravel-crypt.json`, generated with
//! Laravel's documented `Encrypter::encrypt` algorithm and fixed IVs), and merchant accounts read
//! from a `spatie/laravel-settings` table, central and per tenant.

// Amounts are written as pounds_piasters (`150_25` is 150.25 EGP).
#![allow(clippy::inconsistent_digit_grouping)]

mod common;

use egypay::crypt::{LaravelCrypt, php_serialize};
use serde_json::Value;

fn fixture() -> Value {
    serde_json::from_str(include_str!("../fixtures/laravel-crypt.json")).unwrap()
}

#[test]
fn php_encrypted_values_decrypt() {
    let fixture = fixture();
    let crypt = LaravelCrypt::new(fixture["app_key"].as_str().unwrap()).unwrap();
    let other = LaravelCrypt::new(fixture["other_key"].as_str().unwrap()).unwrap();
    for vector in fixture["vectors"].as_array().unwrap() {
        let name = vector["name"].as_str().unwrap();
        let payload = vector["payload"].as_str().unwrap();
        if vector["serialized"].as_bool().unwrap() {
            assert_eq!(
                crypt.decrypt(payload).unwrap(),
                vector["expected"],
                "{name}"
            );
            assert_eq!(
                php_serialize(&vector["expected"]).unwrap(),
                vector["php_serialized"].as_str().unwrap(),
                "{name}"
            );
            // A round trip through egypay decrypts with the same key.
            let ours = crypt.encrypt(&vector["expected"]).unwrap();
            assert_eq!(crypt.decrypt(&ours).unwrap(), vector["expected"], "{name}");
        } else {
            assert_eq!(
                crypt.decrypt_string(payload).unwrap(),
                vector["expected"].as_str().unwrap()
            );
        }
        assert!(other.decrypt(payload).is_err(), "{name} with another key");
    }
}

#[test]
fn a_tampered_payload_is_refused() {
    use base64::Engine as _;
    let fixture = fixture();
    let crypt = LaravelCrypt::new(fixture["app_key"].as_str().unwrap()).unwrap();
    let payload = fixture["vectors"][0]["payload"].as_str().unwrap();
    let engine = base64::engine::general_purpose::STANDARD;
    let mut envelope: Value = serde_json::from_slice(&engine.decode(payload).unwrap()).unwrap();
    let mac = envelope["mac"].as_str().unwrap().to_owned();
    let last = if mac.ends_with('0') { "1" } else { "0" };
    envelope["mac"] = Value::String(format!("{}{last}", &mac[..mac.len() - 1]));
    let tampered = engine.encode(envelope.to_string());
    assert!(crypt.decrypt(&tampered).is_err());
}

#[cfg(all(feature = "tenancy", feature = "sqlite"))]
mod table {
    use super::*;
    use std::sync::Arc;

    use egypay::drivers::fake::{FakeGateway, TEST_SECRET};
    use egypay::overrides::{DatabaseSettings, SettingsProvider as _};
    use egypay::settings_credentials::{CredentialMap, SettingsCredentials};
    use egypay::{CheckoutRequest, Error, Money, Owner, PaymentStatus, Payments, Scope};
    use laravel::Application;
    use serde_json::json;
    use tenancy::provision::Provisioner;
    use tenancy::{Tenancy, TenancyServiceProvider, Tenant};

    const GROUP: &str = "payment_gateway_fake";

    fn app() -> Application {
        let key = fixture()["app_key"].as_str().unwrap().to_owned();
        common::configure(&[
            ("TENANCY_ISOLATION", "none"),
            ("TENANCY_CENTRAL_DOMAINS", "central.test"),
            ("APP_KEY", &key),
        ])
        .with_migrations(egypay::migrations::settings_table())
        .with_providers(|providers| {
            providers.add(TenancyServiceProvider::new().bootstrappers(|builder| builder));
        })
        .create()
    }

    fn encrypted(value: &str) -> Value {
        let key = fixture()["app_key"].as_str().unwrap().to_owned();
        Value::String(
            LaravelCrypt::new(&key)
                .unwrap()
                .encrypt(&Value::String(value.to_owned()))
                .unwrap(),
        )
    }

    async fn use_settings_table() {
        let credentials = SettingsCredentials::new(DatabaseSettings::new()).map(
            "fake",
            CredentialMap::new(GROUP)
                .encrypted("secret", "webhook_secret")
                .field("label", "display_name")
                .mode_field("environment")
                .enabled_field("is_active"),
        );
        common::egypay().await.resolve_credentials_with(credentials);
    }

    async fn put(owner: &Owner, name: &str, value: Value) {
        DatabaseSettings::new()
            .put(owner, GROUP, name, &value, false)
            .await
            .unwrap();
    }

    #[tokio::test]
    async fn central_and_tenant_accounts_come_from_their_own_rows() {
        let app = app();
        app.scope(async || {
            let tenancy = Tenancy::current_instance().await.unwrap();
            let acme = Arc::new(
                Provisioner::new(tenancy.clone())
                    .provision(Tenant::new(0))
                    .await
                    .unwrap(),
            );
            let tenant = Owner::Tenant(acme.id.to_string());
            common::fake().await;
            use_settings_table().await;

            // The admin screens wrote these (secrets encrypted with the application key).
            put(&Owner::Central, "webhook_secret", encrypted(TEST_SECRET)).await;
            put(&Owner::Central, "environment", json!("sandbox")).await;
            put(&Owner::Central, "is_active", json!(true)).await;
            // Written with `Crypt::encryptString` (no PHP serialization): read as is.
            let key = fixture()["app_key"].as_str().unwrap().to_owned();
            let unserialized = LaravelCrypt::new(&key)
                .unwrap()
                .encrypt_string("acme-secret")
                .unwrap();
            put(&tenant, "webhook_secret", Value::String(unserialized)).await;
            put(&tenant, "environment", json!("production")).await;
            put(&tenant, "is_active", json!("1")).await;
            put(&tenant, "display_name", json!("Acme cards")).await;

            let central = Payments::current().await.unwrap().scope(Scope::Central);
            let theirs = central.scope(Scope::from(tenant.clone()));
            let driver = theirs.driver_for(&tenant, "fake").await.unwrap();
            assert!(driver.config().mode.is_live());
            assert_eq!(driver.config().label(), "Acme cards");

            let mine = central
                .checkout("fake", CheckoutRequest::new(Money::egp(10_00)))
                .await
                .unwrap()
                .payment
                .reference;
            let acme_payment = theirs
                .checkout("fake", CheckoutRequest::new(Money::egp(20_00)))
                .await
                .unwrap()
                .payment
                .reference;

            // Each webhook verifies with its owner's secret only.
            let crossed = egypay::webhook::handle(
                &theirs,
                "fake",
                &FakeGateway::paid_webhook(&acme_payment, &Money::egp(20_00)),
            )
            .await;
            assert_eq!(crossed.status, 401);
            let theirs_signed = FakeGateway::webhook(
                "acme-secret",
                &json!({"reference": acme_payment, "status": "paid", "amount_minor": 20_00, "currency": "EGP"}),
            );
            assert_eq!(
                egypay::webhook::handle(&theirs, "fake", &theirs_signed)
                    .await
                    .status,
                200
            );
            assert_eq!(
                theirs.find_or_fail(&acme_payment).await.unwrap().status,
                PaymentStatus::Paid
            );
            assert_eq!(
                egypay::webhook::handle(
                    &central,
                    "fake",
                    &FakeGateway::paid_webhook(&mine, &Money::egp(10_00))
                )
                .await
                .status,
                200
            );

            // Switched off in the admin: no new checkouts, but its payments still settle.
            put(&tenant, "is_active", json!(false)).await;
            let off = theirs
                .checkout("fake", CheckoutRequest::new(Money::egp(30_00)))
                .await;
            assert!(matches!(off, Err(Error::Unavailable { .. })), "{off:?}");

            // A plaintext value where a ciphertext belongs is a configuration error, not a key.
            put(&tenant, "webhook_secret", json!("not-encrypted")).await;
            assert!(matches!(
                theirs.driver_for(&tenant, "fake").await,
                Err(Error::Config(_))
            ));
        })
        .await;
        common::scenario("S-SET-001");
    }

    #[tokio::test]
    async fn the_routing_order_is_a_setting_per_owner() {
        let app = common::configure_without_provider(&[
            ("TENANCY_ISOLATION", "none"),
            ("TENANCY_CENTRAL_DOMAINS", "central.test"),
            ("EGYPAY_DRIVERS", "backup"),
            ("EGYPAY_BACKUP_DRIVER", "fake"),
            ("EGYPAY_BACKUP_SECRET", TEST_SECRET),
            ("EGYPAY_ROUTE", "fake,backup"),
        ])
        .with_migrations(egypay::migrations::settings_table())
        .with_providers(|providers| {
            providers.add(TenancyServiceProvider::new().bootstrappers(|builder| builder));
            providers.add(
                egypay::EgypayServiceProvider::new()
                    .without_routes()
                    .settings(DatabaseSettings::new()),
            );
        })
        .create();
        app.scope(async || {
            let egypay = common::egypay().await;
            egypay.fake("fake");
            egypay.fake("backup");
            let tenancy = Tenancy::current_instance().await.unwrap();
            // The tenant's own accounts for both gateways (its tenant data).
            let acme = Provisioner::new(tenancy.clone())
                .provision(Tenant::new(0).with(
                    "egypay",
                    json!({"drivers": {"fake": {"secret": TEST_SECRET}, "backup": {"secret": TEST_SECRET}}}),
                ))
                .await
                .unwrap();
            let tenant = Owner::Tenant(acme.id.to_string());
            DatabaseSettings::new()
                .put(&tenant, "egypay", "route", &json!(["backup", "fake"]), false)
                .await
                .unwrap();
            // The central application turns the primary off for everyone (a locked value).
            DatabaseSettings::new()
                .put(
                    &Owner::Central,
                    "egypay",
                    "gateways",
                    &json!({"fake": {"max_minor": 5000}}),
                    true,
                )
                .await
                .unwrap();
            assert!(
                !DatabaseSettings::new()
                    .load(&tenant, "egypay")
                    .await
                    .unwrap()
                    .is_empty()
            );

            let central = Payments::current().await.unwrap().scope(Scope::Central);
            let routed = central
                .checkout_routed(CheckoutRequest::new(Money::egp(10_00)), None)
                .await
                .unwrap();
            assert_eq!(routed.payment.provider, "fake");

            let theirs = central.scope(Scope::from(tenant));
            let routed = theirs
                .checkout_routed(CheckoutRequest::new(Money::egp(10_00)), None)
                .await
                .unwrap();
            assert_eq!(routed.payment.provider, "backup");

            // Over the central cap: the primary is skipped everywhere.
            let routed = central
                .checkout_routed(CheckoutRequest::new(Money::egp(60_00)), None)
                .await
                .unwrap();
            assert_eq!(routed.payment.provider, "backup");
        })
        .await;
        common::scenario("S-SET-002");
    }

    #[tokio::test]
    async fn a_tenant_account_in_its_own_database_settings_table() {
        let directory = tempfile::tempdir().unwrap();
        let url = format!(
            "sqlite://{}/central.sqlite?mode=rwc",
            directory.path().display()
        );
        let app = common::configure_without_provider(&[
            ("DB_CONNECTION", "sqlite"),
            ("DATABASE_URL", &url),
            ("TENANCY_ISOLATION", "database"),
            ("TENANCY_CENTRAL_DOMAINS", "central.test"),
        ])
        .with_providers(|providers| {
            providers.add(egypay::EgypayServiceProvider::new());
            providers.add(TenancyServiceProvider::new().bootstrappers(|builder| {
                let mut migrations = egypay::migrations::tenant();
                migrations.add(egypay::migrations::settings_table());
                builder
                    .default_bootstrappers()
                    .tenant_migrations(migrations)
            }));
        })
        .create();
        app.scope(async || {
            let tenancy = Tenancy::current_instance().await.unwrap();
            let acme = Arc::new(
                Provisioner::new(tenancy.clone())
                    .provision(Tenant::new(0))
                    .await
                    .unwrap(),
            );
            let tenant = Owner::Tenant(acme.id.to_string());
            common::fake().await;
            use_settings_table().await;
            put(&tenant, "webhook_secret", encrypted("acme-own-db")).await;
            put(&tenant, "environment", json!("test")).await;
            put(&tenant, "is_active", json!(true)).await;

            // The rows are in the tenant's database.
            let rows = tenancy
                .run(Arc::clone(&acme), async {
                    laravel::db::table("settings").count().await.unwrap()
                })
                .await
                .unwrap();
            assert_eq!(rows, 3);

            let theirs = Payments::current()
                .await
                .unwrap()
                .scope(Scope::from(tenant.clone()));
            let reference = theirs
                .checkout("fake", CheckoutRequest::new(Money::egp(25_00)))
                .await
                .unwrap()
                .payment
                .reference;
            let signed = FakeGateway::webhook(
                "acme-own-db",
                &json!({"reference": reference, "status": "paid", "amount_minor": 25_00, "currency": "EGP"}),
            );
            let forged = FakeGateway::paid_webhook(&reference, &Money::egp(25_00));
            assert_eq!(
                egypay::webhook::handle(&theirs, "fake", &forged).await.status,
                401
            );
            assert_eq!(
                egypay::webhook::handle(&theirs, "fake", &signed).await.status,
                200
            );
            assert_eq!(
                theirs.find_or_fail(&reference).await.unwrap().status,
                PaymentStatus::Paid
            );
        })
        .await;
        common::scenario("S-SET-003");
    }

    #[tokio::test]
    async fn myfatoorah_credentials_come_from_the_settings_table() {
        let app = app();
        app.scope(async || {
            const MF: &str = "payment_gateway_myfatoorah";
            let credentials = SettingsCredentials::new(DatabaseSettings::new()).map(
                "myfatoorah",
                CredentialMap::new(MF)
                    .encrypted("api_key", "token")
                    .encrypted("webhook_secret", "webhook_secret")
                    .field("country", "country")
                    .mode_field("environment")
                    .enabled_field("is_active"),
            );
            common::egypay().await.resolve_credentials_with(credentials);
            let settings = DatabaseSettings::new();
            for (name, value) in [
                ("token", encrypted("mf-token")),
                ("webhook_secret", encrypted("mf-secret")),
                ("country", json!("SAU")),
                ("environment", json!("production")),
                ("is_active", json!(true)),
            ] {
                settings
                    .put(&Owner::Central, MF, name, &value, false)
                    .await
                    .unwrap();
            }
            let payments = Payments::current().await.unwrap().scope(Scope::Central);
            let driver = payments
                .driver_for(&Owner::Central, "myfatoorah")
                .await
                .unwrap();
            let config = driver.config();
            assert!(config.mode.is_live());
            assert_eq!(config.get("country"), Some("SAU"));
            assert_eq!(config.secret("api_key").unwrap().expose(), "mf-token");
            assert_eq!(
                config.secret("webhook_secret").unwrap().expose(),
                "mf-secret"
            );
        })
        .await;
        common::scenario("S-SET-004");
    }
}
