//! The conformance runner: every vector under `spec/vectors` (the PHP and Go ports run the same
//! files), dispatched by its `operation`, with a report of the passed ids for
//! `spec/tools/parity/parity.py`.
//!
//! - An unknown operation, an unreadable file or a case that throws is a failure, never a skip.
//! - The report (`target/conformance/vectors.json`) is written only by a build with every
//!   feature the vectors need (`sqlite`, `paypal`, `tenancy`, `money`); other builds still run
//!   every case they can and fail on a mismatch.
//! - `cargo test --all-features --test conformance -- --ignored extract` rewrites the suites
//!   recorded from this implementation (`extract.rs`); the hand-written and provider-sourced
//!   suites are never rewritten.

// Amounts in tests are written as pounds_piasters (`150_25` is 150.25 EGP).
#![allow(clippy::inconsistent_digit_grouping)]

mod drivers;
mod extract;
mod pure;
mod routing;
mod schema;
mod signatures;
mod support;

use std::path::Path;

use serde_json::{Value, json};

use crate::support::Outcome;

/// Every operation this dispatcher runs (`spec/behaviour/operations.md`).
pub fn operations() -> Vec<&'static str> {
    let mut all = Vec::new();
    all.extend(routing::OPERATIONS);
    all.extend(pure::OPERATIONS);
    all.extend(drivers::OPERATIONS);
    all.extend(signatures::OPERATIONS);
    all.extend(schema::OPERATIONS);
    all.sort_unstable();
    all
}

/// Run one case.
async fn run(operation: &str, suite: &Value, case: &Value) -> Outcome {
    if routing::OPERATIONS.contains(&operation) {
        routing::run(operation, case).await
    } else if pure::OPERATIONS.contains(&operation) {
        pure::run(operation, case).await
    } else if drivers::OPERATIONS.contains(&operation) {
        drivers::run(operation, case).await
    } else if signatures::OPERATIONS.contains(&operation) {
        signatures::run(operation, case)
    } else if schema::OPERATIONS.contains(&operation) {
        schema::run(operation, suite, case).await
    } else {
        Err(format!("no operation `{operation}` in the Rust dispatcher"))
    }
}

/// Every vector file, sorted.
fn files(dir: &Path, out: &mut Vec<std::path::PathBuf>) {
    let mut entries: Vec<_> = std::fs::read_dir(dir)
        .unwrap_or_else(|e| panic!("{}: {e}", dir.display()))
        .map(|entry| entry.unwrap().path())
        .collect();
    entries.sort();
    for path in entries {
        let name = path.file_name().unwrap().to_string_lossy().to_string();
        if name.starts_with("._") {
            continue;
        }
        if path.is_dir() {
            files(&path, out);
        } else if name.ends_with(".json") {
            out.push(path);
        }
    }
}

/// Whether this build has every feature the full vector set needs.
const FULL_BUILD: bool = cfg!(all(
    feature = "sqlite",
    feature = "paypal",
    feature = "tenancy",
    feature = "money"
));

#[tokio::test(flavor = "multi_thread")]
async fn vectors() {
    let mut paths = Vec::new();
    files(&support::vectors_dir(), &mut paths);
    assert!(!paths.is_empty(), "no vectors under spec/vectors");
    let mut passed = Vec::new();
    let mut failed = Vec::new();
    let mut skipped = Vec::new();
    for path in &paths {
        let shown = path
            .strip_prefix(support::repo())
            .unwrap_or(path)
            .display()
            .to_string();
        let suite: Value = match std::fs::read_to_string(path)
            .map_err(|e| e.to_string())
            .and_then(|text| serde_json::from_str(&text).map_err(|e| e.to_string()))
        {
            Ok(suite) => suite,
            Err(error) => {
                failed.push(json!({"id": shown, "message": error}));
                continue;
            }
        };
        let Some(cases) = suite["cases"].as_array() else {
            failed.push(json!({"id": shown, "message": "no `cases`"}));
            continue;
        };
        for case in cases {
            let id = case["id"].as_str().unwrap_or("?").to_owned();
            let operation = case
                .get("operation")
                .or_else(|| suite.get("operation"))
                .and_then(Value::as_str)
                .unwrap_or("?")
                .to_owned();
            if let Some(feature) = drivers::missing_feature(&operation, case) {
                skipped.push(format!("{id} (needs the `{feature}` feature)"));
                continue;
            }
            let outcome = {
                let suite = suite.clone();
                let case = case.clone();
                let operation = operation.clone();
                tokio::spawn(async move { run(&operation, &suite, &case).await }).await
            };
            match outcome {
                Ok(Ok(())) => passed.push(id),
                Ok(Err(message)) => failed.push(json!({"id": id, "message": message})),
                Err(panic) => {
                    failed.push(json!({"id": id, "message": format!("panicked: {panic}")}))
                }
            }
        }
    }
    if FULL_BUILD {
        let dir = support::report_dir();
        std::fs::create_dir_all(&dir).unwrap();
        let report = json!({
            "impl": "rust",
            "impl_version": env!("CARGO_PKG_VERSION"),
            "spec": std::fs::read_to_string(support::repo().join("spec/SPEC_VERSION"))
                .unwrap_or_default()
                .trim(),
            "operations": operations(),
            "passed": passed,
            "failed": failed,
        });
        std::fs::write(
            dir.join("vectors.json"),
            serde_json::to_string_pretty(&report).unwrap(),
        )
        .unwrap();
    }
    eprintln!(
        "conformance: {} passed, {} failed, {} skipped in this build",
        passed.len(),
        failed.len(),
        skipped.len()
    );
    assert!(
        failed.is_empty(),
        "{} failing vector(s):\n{}",
        failed.len(),
        failed
            .iter()
            .map(|f| format!(
                "{}: {}",
                f["id"].as_str().unwrap_or("?"),
                f["message"].as_str().unwrap_or("")
            ))
            .collect::<Vec<_>>()
            .join("\n")
    );
}

/// Rewrite the suites recorded from this implementation (see `extract.rs`).
#[tokio::test(flavor = "multi_thread")]
#[ignore = "rewrites spec/vectors: run on purpose"]
async fn extract() {
    extract::all().await;
}
