//! A database of a test's own, outside the test harness's transaction: a real connection pool for
//! races, and a schema the test migrates step by step (upgrades).

use super::Backend;
use egypay::EgypayServiceProvider;
use egypay::drivers::fake::TEST_SECRET;
use laravel::Application;
use laravel::db::AssertSqlSafe;

/// A database of the test's own, dropped on drop.
pub struct Database {
    pub backend: Backend,
    pub connection: &'static str,
    server: String,
    url: String,
    name: String,
    _directory: Option<tempfile::TempDir>,
}

impl Database {
    async fn create() -> Option<Database> {
        let backend = Backend::primary();
        let (connection, server) = backend.database()?;
        static NEXT: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);
        let name = format!(
            "egypay_race_{}_{}",
            std::process::id(),
            NEXT.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
        );
        if backend == Backend::Sqlite {
            let directory = tempfile::tempdir().unwrap();
            let url = format!(
                "sqlite://{}/race.sqlite?mode=rwc",
                directory.path().display()
            );
            return Some(Database {
                backend,
                connection,
                server,
                url,
                name,
                _directory: Some(directory),
            });
        }
        admin(connection, &server, &format!("CREATE DATABASE {name}")).await;
        let base = server.rsplit_once('/').unwrap().0;
        Some(Database {
            backend,
            connection,
            url: format!("{base}/{name}"),
            server,
            name,
            _directory: None,
        })
    }

    async fn drop_database(&self) {
        if self.backend != Backend::Sqlite {
            admin(
                self.connection,
                &self.server,
                &format!("DROP DATABASE IF EXISTS {}", self.name),
            )
            .await;
        }
    }

    fn app(&self, extra: &[(&str, &str)]) -> Application {
        let mut vars: Vec<(String, String)> = vec![
            ("DB_CONNECTION".into(), self.connection.into()),
            ("DATABASE_URL".into(), self.url.clone()),
        ];
        vars.extend(
            super::ENV
                .iter()
                .map(|(k, v)| ((*k).to_owned(), (*v).to_owned())),
        );
        vars.extend([
            ("EGYPAY_DRIVERS".into(), "backup".into()),
            ("EGYPAY_BACKUP_DRIVER".into(), "fake".into()),
            ("EGYPAY_BACKUP_SECRET".into(), TEST_SECRET.into()),
        ]);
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
            .create()
    }
}

/// Run one statement on the server's own database (create or drop a test database).
async fn admin(connection: &str, server: &str, sql: &str) {
    let app = Application::configure()
        .for_testing(env!("CARGO_MANIFEST_DIR"))
        .with_envs([
            ("DB_CONNECTION".to_owned(), connection.to_owned()),
            ("DATABASE_URL".to_owned(), server.to_owned()),
        ])
        .create();
    let sql = sql.to_owned();
    app.scope(async || {
        laravel::db::connection(connection)
            .unwrap()
            .query(AssertSqlSafe(sql))
            .statement()
            .await
            .unwrap();
    })
    .await;
}

/// Run the pending `migrations` on `connection`.
pub async fn migrate(connection: &str, migrations: &laravel::db::Migrations) {
    laravel_database::db::migrations::Migrator {
        connection: laravel::db::connection(connection).unwrap(),
        migrations,
    }
    .migrate(|_| {})
    .await
    .unwrap();
}

/// Run `test` on a database of its own, migrated with egypay's migrations.
pub async fn with_database(test: impl AsyncFnOnce(&Database)) {
    with_migrations(egypay::migrations::all(), test).await;
}

/// [`with_database`] with extra environment variables (a real driver's credentials).
#[allow(dead_code)]
pub async fn with_database_env(extra: &[(&str, &str)], test: impl AsyncFnOnce(&Database)) {
    with_migrations_env(egypay::migrations::all(), extra, test).await;
}

/// Run `test` on a database of its own, migrated with `migrations` first.
pub async fn with_migrations(
    migrations: laravel::db::Migrations,
    test: impl AsyncFnOnce(&Database),
) {
    with_migrations_env(migrations, &[], test).await;
}

async fn with_migrations_env(
    migrations: laravel::db::Migrations,
    extra: &[(&str, &str)],
    test: impl AsyncFnOnce(&Database),
) {
    let Some(database) = Database::create().await else {
        return;
    };
    let app = database.app(extra);
    app.scope(async || {
        migrate(database.connection, &migrations).await;
        test(&database).await;
    })
    .await;
    drop(app);
    database.drop_database().await;
}
