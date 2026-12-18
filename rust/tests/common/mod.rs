//! A test application: sync queue, the egypay provider with the fake driver as default.
//!
//! The database is SQLite in memory (one database per test), or the server `EGYPAY_TEST_BACKEND`
//! names, so the whole suite runs on any database:
//!
//! - `EGYPAY_TEST_BACKEND=postgres` with `EGYPAY_TEST_POSTGRES_URL`
//!   (`postgres://user:password@host:5432/database`; the `postgres` feature);
//! - `EGYPAY_TEST_BACKEND=mysql` with `EGYPAY_TEST_MYSQL_URL`
//!   (`mysql://user:password@host:3306/database`; the `mysql` feature).
//!
//! Each test borrows its own numbered copy of that database (`refresh_database`) and rolls back
//! what it changed. Without the URL the server tests are skipped, unless `EGYPAY_TEST_STRICT=1`,
//! which turns a skipped backend into a failure.

#![allow(dead_code)]

pub mod isolated;

use egypay::drivers::fake::{FakeGateway, TEST_SECRET};
use egypay::{Egypay, EgypayServiceProvider};
use laravel::Application;
use laravel::foundation::ApplicationBuilder;

/// An environment variable, `None` when unset or empty.
pub fn env(name: &str) -> Option<String> {
    std::env::var(name).ok().filter(|value| !value.is_empty())
}

/// Whether `EGYPAY_TEST_STRICT` asks to fail instead of skipping a backend.
pub fn strict() -> bool {
    env("EGYPAY_TEST_STRICT").is_some_and(|value| value != "0")
}

/// A database the tests run against.
#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum Backend {
    Sqlite,
    Postgres,
    Mysql,
}

impl Backend {
    /// The backend every test runs on: SQLite, or the one `EGYPAY_TEST_BACKEND` (`sqlite`,
    /// `postgres` or `mysql`) names.
    pub fn primary() -> Backend {
        match env("EGYPAY_TEST_BACKEND").as_deref() {
            None | Some("sqlite") => Backend::Sqlite,
            Some("postgres" | "pgsql") => Backend::Postgres,
            Some("mysql") => Backend::Mysql,
            Some(other) => panic!("EGYPAY_TEST_BACKEND={other} isn't sqlite, postgres or mysql"),
        }
    }

    /// The connection name and URL, or `None` (with the reason printed) when the backend's
    /// driver isn't built in or its URL isn't set. Strict mode panics instead.
    pub fn database(self) -> Option<(&'static str, String)> {
        let (connection, feature, variable) = match self {
            Backend::Sqlite => return Some(("sqlite", "sqlite::memory:".to_owned())),
            Backend::Postgres => (
                "pgsql",
                cfg!(feature = "postgres"),
                "EGYPAY_TEST_POSTGRES_URL",
            ),
            Backend::Mysql => ("mysql", cfg!(feature = "mysql"), "EGYPAY_TEST_MYSQL_URL"),
        };
        let reason = if feature {
            match env(variable) {
                Some(url) => return Some((connection, url)),
                None => format!("{variable} isn't set"),
            }
        } else {
            format!("the {connection} driver isn't built in")
        };
        assert!(
            !strict(),
            "EGYPAY_TEST_STRICT is set, but {self:?} can't be tested: {reason}"
        );
        eprintln!("{self:?} isn't tested: {reason}");
        None
    }
}

/// The database environment of the primary backend.
fn database_env() -> Vec<(String, String)> {
    let (connection, url) = Backend::primary()
        .database()
        .unwrap_or_else(|| panic!("EGYPAY_TEST_BACKEND={:?} can't be used", Backend::primary()));
    vec![
        ("DB_CONNECTION".to_owned(), connection.to_owned()),
        ("DATABASE_URL".to_owned(), url),
    ]
}

pub const ENV: &[(&str, &str)] = &[
    ("CACHE_STORE", "memory"),
    ("QUEUE_CONNECTION", "sync"),
    ("SESSION_DRIVER", "memory"),
    ("APP_URL", "https://shop.test"),
    // The key of `fixtures/laravel-crypt.json` (saved card tokens and payout destinations are
    // encrypted with the application key).
    (
        "APP_KEY",
        "base64:KioqKioqKioqKioqKioqKhcXFxcXFxcXFxcXFxcXFxc=",
    ),
    ("EGYPAY_DEFAULT", "fake"),
    ("EGYPAY_FAKE_SECRET", TEST_SECRET),
    ("EGYPAY_STATUS_ROUTE", "true"),
    ("EGYPAY_RETURN_SUCCESS_URL", "/paid"),
    ("EGYPAY_RETURN_FAILURE_URL", "/failed"),
    ("EGYPAY_RETURN_PENDING_URL", "/pending"),
];

/// The builder, with extra environment variables on top of [`ENV`].
pub fn configure(extra: &[(&str, &str)]) -> ApplicationBuilder {
    configure_without_provider(extra).with_providers(|providers| {
        providers.add(EgypayServiceProvider::new());
    })
}

/// The builder without the egypay provider, for tests that register it themselves.
pub fn configure_without_provider(extra: &[(&str, &str)]) -> ApplicationBuilder {
    let mut vars = database_env();
    vars.extend(ENV.iter().map(|(k, v)| ((*k).to_owned(), (*v).to_owned())));
    vars.extend(
        extra
            .iter()
            .map(|(k, v)| ((*k).to_owned(), (*v).to_owned())),
    );
    Application::configure()
        .for_testing(env!("CARGO_MANIFEST_DIR"))
        .with_envs(vars)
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

/// Record that a conformance scenario passed (`spec/scenarios`): call it as the last statement of
/// the test, after every assertion. Writes `<target>/conformance/scenarios/<id>.json`.
#[allow(dead_code)]
pub fn scenario(id: &str) {
    // A test whose database server isn't reachable returned early: it proved nothing.
    if Backend::primary().database().is_none() {
        return;
    }
    let target = std::env::var_os("CARGO_TARGET_DIR").map_or_else(
        || std::path::PathBuf::from(env!("CARGO_MANIFEST_DIR")).join("target"),
        std::path::PathBuf::from,
    );
    let directory = target.join("conformance").join("scenarios");
    std::fs::create_dir_all(&directory).unwrap();
    std::fs::write(
        directory.join(format!("{id}.json")),
        serde_json::json!({ "scenarios_passed": [id] }).to_string(),
    )
    .unwrap();
}
