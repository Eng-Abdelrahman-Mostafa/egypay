//! A test application: SQLite in memory (one database per test), sync queue, the egypay provider
//! with the fake driver as default.

#![allow(dead_code)]

use egypay::drivers::fake::{FakeGateway, TEST_SECRET};
use egypay::{Egypay, EgypayServiceProvider};
use laravel::Application;
use laravel::foundation::ApplicationBuilder;

pub const ENV: &[(&str, &str)] = &[
    ("DB_CONNECTION", "sqlite"),
    ("DATABASE_URL", "sqlite::memory:"),
    ("CACHE_STORE", "memory"),
    ("QUEUE_CONNECTION", "sync"),
    ("SESSION_DRIVER", "memory"),
    ("APP_URL", "https://shop.test"),
    ("EGYPAY_DEFAULT", "fake"),
    ("EGYPAY_FAKE_SECRET", TEST_SECRET),
    ("EGYPAY_STATUS_ROUTE", "true"),
    ("EGYPAY_RETURN_SUCCESS_URL", "/paid"),
    ("EGYPAY_RETURN_FAILURE_URL", "/failed"),
    ("EGYPAY_RETURN_PENDING_URL", "/pending"),
];

/// The builder, with extra environment variables on top of [`ENV`].
pub fn configure(extra: &[(&str, &str)]) -> ApplicationBuilder {
    let mut vars: Vec<(String, String)> = ENV
        .iter()
        .map(|(k, v)| ((*k).to_owned(), (*v).to_owned()))
        .collect();
    vars.extend(
        extra
            .iter()
            .map(|(k, v)| ((*k).to_owned(), (*v).to_owned())),
    );
    Application::configure()
        .for_testing(env!("CARGO_MANIFEST_DIR"))
        .with_envs(vars)
        .with_providers(|providers| {
            providers.add(EgypayServiceProvider::new());
        })
        .refresh_database()
}

/// The application.
pub fn app() -> Application {
    configure(&[]).create()
}

/// The manager of the running application.
pub async fn egypay() -> Egypay {
    Egypay::clone(&*laravel::resolve::<Egypay>().await.unwrap())
}

/// Replace the `fake` driver with a fresh fake and return it.
pub async fn fake() -> FakeGateway {
    egypay().await.fake("fake")
}
