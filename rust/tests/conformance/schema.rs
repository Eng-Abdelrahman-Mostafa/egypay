//! The database schema check: the migrations, run on a fresh database of each engine, read back
//! from the engine's catalogue and compared with the golden snapshot of
//! `spec/vectors/egypay/schema/<engine>.json`. The neutral description of the same tables is
//! `spec/schema.yaml`; every port's migrations must produce these snapshots, so that apps in
//! different languages can share one database.

use laravel::Application;
use laravel::db::AssertSqlSafe;
use serde_json::{Map, Value, json};

use crate::support::{self, Outcome, text};

/// The operations of this module.
pub const OPERATIONS: &[&str] = &["db.schema"];

/// The server URL of an engine (`None`: not reachable in this run).
pub fn server(engine: &str) -> Option<(&'static str, String)> {
    match engine {
        "sqlite" if cfg!(feature = "sqlite") => Some(("sqlite", String::new())),
        "postgres" if cfg!(feature = "postgres") => std::env::var("EGYPAY_TEST_POSTGRES_URL")
            .ok()
            .map(|url| ("pgsql", url)),
        "mysql" if cfg!(feature = "mysql") => std::env::var("EGYPAY_TEST_MYSQL_URL")
            .ok()
            .map(|url| ("mysql", url)),
        _ => None,
    }
}

/// Run one case.
pub async fn run(_operation: &str, _suite: &Value, case: &Value) -> Outcome {
    let actual = snapshot(text(&case["input"], "engine")).await;
    support::expect_eq(&actual, &case["expected"])
}

fn app(connection: &str, url: &str) -> Application {
    Application::configure()
        .for_testing(env!("CARGO_MANIFEST_DIR"))
        .with_envs([
            ("DB_CONNECTION".to_owned(), connection.to_owned()),
            ("DATABASE_URL".to_owned(), url.to_owned()),
        ])
        .create()
}

async fn statement(connection: &str, sql: String) {
    laravel::db::connection(connection)
        .unwrap()
        .query(AssertSqlSafe(sql))
        .statement()
        .await
        .unwrap();
}

/// Rows of text columns.
async fn rows(connection: &str, sql: String) -> Vec<Vec<Option<String>>> {
    laravel::db::connection(connection)
        .unwrap()
        .query(AssertSqlSafe(sql.clone()))
        .select()
        .await
        .unwrap_or_else(|e| panic!("{sql}: {e}"))
        .iter()
        .map(|row| {
            (0..row.len())
                .map(|i| {
                    row.try_get::<Option<String>>(i)
                        .unwrap_or_else(|e| panic!("{sql}: {e}"))
                })
                .collect()
        })
        .collect()
}

/// Migrate a fresh database of `engine` and read its schema.
pub async fn snapshot(engine: &str) -> Value {
    let (connection, server) = server(engine).expect("engine is reachable");
    static NEXT: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);
    let name = format!(
        "egypay_schema_{}_{}",
        std::process::id(),
        NEXT.fetch_add(1, std::sync::atomic::Ordering::Relaxed)
    );
    let directory = tempfile::tempdir().unwrap();
    let url = if engine == "sqlite" {
        format!(
            "sqlite://{}/schema.sqlite?mode=rwc",
            directory.path().display()
        )
    } else {
        let admin = app(connection, &server);
        let sql = format!("CREATE DATABASE {name}");
        admin.scope(async || statement(connection, sql).await).await;
        format!("{}/{name}", server.rsplit_once('/').unwrap().0)
    };
    let migrated = app(connection, &url);
    let engine_owned = engine.to_owned();
    let snapshot = migrated
        .scope(async || {
            for migrations in [
                egypay::migrations::settings_table(),
                egypay::migrations::all(),
            ] {
                laravel_database::db::migrations::Migrator {
                    connection: laravel::db::connection(connection).unwrap(),
                    migrations: &migrations,
                }
                .migrate(|_| {})
                .await
                .unwrap();
            }
            read(&engine_owned, connection, &name).await
        })
        .await;
    drop(migrated);
    if engine != "sqlite" {
        let admin = app(connection, &server);
        let sql = format!("DROP DATABASE {name}");
        admin.scope(async || statement(connection, sql).await).await;
    }
    snapshot
}

fn opt(value: &Option<String>) -> Value {
    value.as_ref().map_or(Value::Null, |v| json!(v))
}

async fn read(engine: &str, connection: &str, database: &str) -> Value {
    let tables: Vec<String> = match engine {
        "sqlite" => rows(connection, "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name".into()).await,
        "postgres" => rows(connection, "SELECT CAST(table_name AS TEXT) FROM information_schema.tables WHERE table_schema = 'public' ORDER BY table_name".into()).await,
        _ => rows(connection, format!("SELECT CAST(TABLE_NAME AS CHAR) FROM information_schema.TABLES WHERE TABLE_SCHEMA = '{database}' ORDER BY TABLE_NAME")).await,
    }
    .into_iter()
    .filter_map(|row| row[0].clone())
    .filter(|table| table != "migrations")
    .collect();
    let mut out = Map::new();
    for table in tables {
        let columns: Vec<Value> = match engine {
            "sqlite" => rows(connection, format!("SELECT name, type, CAST(\"notnull\" AS TEXT), dflt_value, CAST(pk AS TEXT) FROM pragma_table_info('{table}') ORDER BY cid")).await
                .iter()
                .map(|r| json!({"name": opt(&r[0]), "type": r[1].as_deref().unwrap_or("").to_lowercase(), "nullable": r[2].as_deref() == Some("0") && r[4].as_deref() == Some("0"), "default": opt(&r[3]), "primary": r[4].as_deref() != Some("0")}))
                .collect(),
            "postgres" => rows(connection, format!("SELECT CAST(column_name AS TEXT), CAST(data_type AS TEXT), CAST(character_maximum_length AS TEXT), CAST(numeric_precision AS TEXT), CAST(numeric_scale AS TEXT), CAST(is_nullable AS TEXT), CAST(column_default AS TEXT) FROM information_schema.columns WHERE table_schema = 'public' AND table_name = '{table}' ORDER BY ordinal_position")).await
                .iter()
                .map(|r| {
                    let mut kind = r[1].clone().unwrap_or_default();
                    if let Some(length) = &r[2] {
                        kind = format!("{kind}({length})");
                    } else if kind == "numeric" && let (Some(p), Some(s)) = (&r[3], &r[4]) {
                        kind = format!("numeric({p},{s})");
                    }
                    json!({"name": opt(&r[0]), "type": kind, "nullable": r[5].as_deref() == Some("YES"), "default": opt(&r[6])})
                })
                .collect(),
            _ => rows(connection, format!("SELECT CAST(COLUMN_NAME AS CHAR), CAST(COLUMN_TYPE AS CHAR), CAST(IS_NULLABLE AS CHAR), CAST(COLUMN_DEFAULT AS CHAR), CAST(EXTRA AS CHAR) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = '{database}' AND TABLE_NAME = '{table}' ORDER BY ORDINAL_POSITION")).await
                .iter()
                .map(|r| json!({"name": opt(&r[0]), "type": opt(&r[1]), "nullable": r[2].as_deref() == Some("YES"), "default": opt(&r[3]), "extra": r[4].as_deref().unwrap_or("")}))
                .collect(),
        };
        let indexes: Vec<Value> = match engine {
            "sqlite" => {
                let mut list = Vec::new();
                for r in rows(connection, format!("SELECT name, CAST(\"unique\" AS TEXT), origin FROM pragma_index_list('{table}') ORDER BY name")).await {
                    let name = r[0].clone().unwrap_or_default();
                    let columns: Vec<String> = rows(connection, format!("SELECT name FROM pragma_index_info('{name}') ORDER BY seqno")).await
                        .into_iter()
                        .filter_map(|c| c[0].clone())
                        .collect();
                    list.push(json!({"name": if r[2].as_deref() == Some("c") { json!(name) } else { json!(format!("({})", r[2].as_deref().unwrap_or(""))) }, "columns": columns, "unique": r[1].as_deref() == Some("1")}));
                }
                list
            }
            "postgres" => rows(connection, format!("SELECT CAST(i.relname AS TEXT), CAST(ix.indisunique AS TEXT), CAST(ix.indisprimary AS TEXT), array_to_string(ARRAY(SELECT CAST(a.attname AS TEXT) FROM unnest(ix.indkey) WITH ORDINALITY AS k(attnum, ord) JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = k.attnum ORDER BY k.ord), ',') FROM pg_index ix JOIN pg_class t ON t.oid = ix.indrelid JOIN pg_class i ON i.oid = ix.indexrelid JOIN pg_namespace n ON n.oid = t.relnamespace WHERE n.nspname = 'public' AND t.relname = '{table}' ORDER BY i.relname")).await
                .iter()
                .map(|r| json!({"name": if r[2].as_deref() == Some("true") { json!("(primary)") } else { opt(&r[0]) }, "columns": r[3].as_deref().unwrap_or("").split(',').collect::<Vec<_>>(), "unique": r[1].as_deref() == Some("true")}))
                .collect(),
            _ => rows(connection, format!("SELECT CAST(INDEX_NAME AS CHAR), CAST(NON_UNIQUE AS CHAR), CAST(GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX SEPARATOR ',') AS CHAR) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = '{database}' AND TABLE_NAME = '{table}' GROUP BY INDEX_NAME, NON_UNIQUE ORDER BY INDEX_NAME")).await
                .iter()
                .map(|r| json!({"name": if r[0].as_deref() == Some("PRIMARY") { json!("(primary)") } else { opt(&r[0]) }, "columns": r[2].as_deref().unwrap_or("").split(',').collect::<Vec<_>>(), "unique": r[1].as_deref() == Some("0")}))
                .collect(),
        };
        out.insert(table, json!({"columns": columns, "indexes": indexes}));
    }
    Value::Object(out)
}

/// The engines with a snapshot.
pub const ENGINES: &[&str] = &["sqlite", "postgres", "mysql"];
