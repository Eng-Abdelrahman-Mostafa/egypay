//! The `egypay:*` console commands.

use laravel::console::{Console, clap};
use laravel::container::Registrar;
use laravel::time::SignedDuration;

use crate::error::Result;
use crate::payments::Payments;

/// Register every command.
pub fn register(app: &mut Registrar) {
    let commands = app.commands();
    commands.add::<ListDrivers>();
    commands.add::<Reconcile>();
    commands.add::<RetryWebhooks>();
}

/// Which scopes a command runs in.
#[derive(Debug, Clone, Default, clap::Args)]
pub struct ScopeSelection {
    /// Run for this tenant id (repeatable). Needs the `tenancy` feature.
    #[arg(long = "tenant", value_name = "ID")]
    pub tenant: Vec<String>,
    /// Run for every tenant, then central. Needs the `tenancy` feature.
    #[arg(long = "all-tenants")]
    pub all_tenants: bool,
}

impl ScopeSelection {
    /// The tenant keys to run in (`""` is central).
    ///
    /// # Errors
    ///
    /// Tenancy errors.
    pub async fn keys(&self) -> Result<Vec<String>> {
        if self.all_tenants {
            #[cfg(feature = "tenancy")]
            {
                let mut keys = crate::tenancy::tenant_keys().await?;
                keys.push(String::new());
                return Ok(keys);
            }
            #[cfg(not(feature = "tenancy"))]
            {
                return Err(crate::Error::Config(
                    "--all-tenants needs the `tenancy` feature".into(),
                ));
            }
        }
        if self.tenant.is_empty() {
            Ok(vec![String::new()])
        } else {
            Ok(self.tenant.clone())
        }
    }
}

fn scope_label(key: &str) -> String {
    if key.is_empty() {
        "central".to_owned()
    } else {
        format!("tenant {key}")
    }
}

/// List the drivers, their capabilities and whether they are configured.
#[derive(Debug, clap::Parser)]
#[command(name = "egypay:drivers")]
pub struct ListDrivers {}

#[laravel::console::command]
impl ListDrivers {
    async fn handle(self, console: &mut Console) -> laravel::Result<u8> {
        let payments = Payments::current().await?;
        let egypay = payments.egypay();
        let mut rows = Vec::new();
        let mut names: Vec<String> = egypay.config().drivers.keys().cloned().collect();
        for name in egypay.names() {
            if !names.contains(&name) {
                names.push(name);
            }
        }
        names.sort();
        for name in names {
            let Ok(driver) = egypay.driver(&name).await else {
                continue;
            };
            let capabilities = driver.capabilities();
            let keys = driver.gateway().config_keys();
            let missing: Vec<&str> = keys
                .required
                .iter()
                .copied()
                .filter(|key| {
                    driver.config().get(key).is_none() && driver.config().secret(key).is_err()
                })
                .collect();
            let configured = if missing.is_empty() {
                "yes".to_owned()
            } else {
                format!("no (missing {})", missing.join(", "))
            };
            let operations: Vec<String> = capabilities
                .operations
                .iter()
                .map(|operation| format!("{operation:?}").to_lowercase())
                .collect();
            rows.push([
                name.clone(),
                driver.config().driver.clone(),
                driver.config().mode.as_str().to_owned(),
                configured,
                operations.join(", "),
                capabilities.methods.join(", "),
                if capabilities.signature_covers_outcome {
                    "signature".to_owned()
                } else {
                    "inquiry".to_owned()
                },
            ]);
        }
        console.table(
            [
                "Name",
                "Driver",
                "Mode",
                "Configured",
                "Operations",
                "Methods",
                "Webhook proof",
            ],
            rows,
        );
        console.info(format!("default driver: {}", egypay.config().default));
        Ok(0)
    }
}

/// Inquire open payments older than a threshold and apply the results.
#[derive(Debug, clap::Parser)]
#[command(name = "egypay:reconcile")]
pub struct Reconcile {
    /// Minutes since creation (default: `EGYPAY_RECONCILE_AFTER`).
    #[arg(long = "older-than", value_name = "MINUTES")]
    older_than: Option<u64>,
    /// At most this many payments per scope.
    #[arg(long, default_value_t = 500)]
    limit: u64,
    #[command(flatten)]
    scope: ScopeSelection,
}

#[laravel::console::command]
impl Reconcile {
    async fn handle(self, console: &mut Console) -> laravel::Result<u8> {
        let mut failures = 0;
        for key in self.scope.keys().await? {
            let older_than = self.older_than;
            let limit = self.limit;
            let report = crate::scope::in_tenant(&key, async move {
                let payments = Payments::current().await?;
                let minutes =
                    older_than.unwrap_or(payments.egypay().config().reconcile_after_minutes);
                let minutes = i64::try_from(minutes).unwrap_or(i64::MAX / 60);
                payments
                    .reconcile(SignedDuration::from_mins(minutes), limit)
                    .await
            })
            .await
            .and_then(|report| report);
            match report {
                Ok(report) => {
                    console.info(format!(
                        "{}: {} checked, {} changed, {} failed",
                        scope_label(&key),
                        report.checked,
                        report.changed,
                        report.failed.len()
                    ));
                    for (reference, error) in &report.failed {
                        console.warn(format!("{reference}: {error}"));
                    }
                    failures += report.failed.len();
                }
                Err(error) => {
                    console.error(format!("{}: {error}", scope_label(&key)));
                    failures += 1;
                }
            }
        }
        Ok(u8::from(failures > 0))
    }
}

/// Reprocess webhooks whose processing failed.
#[derive(Debug, clap::Parser)]
#[command(name = "egypay:webhooks:retry")]
pub struct RetryWebhooks {
    /// Only receipts last touched at least this many minutes ago.
    #[arg(long = "older-than", value_name = "MINUTES", default_value_t = 1)]
    older_than: u64,
    /// At most this many receipts per scope.
    #[arg(long, default_value_t = 500)]
    limit: u64,
    /// Skip receipts that already failed this many times.
    #[arg(long = "max-attempts", default_value_t = 20)]
    max_attempts: i64,
    #[command(flatten)]
    scope: ScopeSelection,
}

#[laravel::console::command]
impl RetryWebhooks {
    async fn handle(self, console: &mut Console) -> laravel::Result<u8> {
        let mut failures = 0;
        for key in self.scope.keys().await? {
            let older_than = i64::try_from(self.older_than).unwrap_or(i64::MAX / 60);
            let (limit, max_attempts) = (self.limit, self.max_attempts);
            let result = crate::scope::in_tenant(&key, async move {
                let payments = Payments::current().await?;
                crate::webhook::retry_failed(
                    &payments,
                    SignedDuration::from_mins(older_than),
                    limit,
                    max_attempts,
                )
                .await
            })
            .await
            .and_then(|result| result);
            match result {
                Ok((retried, succeeded)) => {
                    console.info(format!(
                        "{}: {retried} retried, {succeeded} processed",
                        scope_label(&key)
                    ));
                    failures += retried - succeeded;
                }
                Err(error) => {
                    console.error(format!("{}: {error}", scope_label(&key)));
                    failures += 1;
                }
            }
        }
        Ok(u8::from(failures > 0))
    }
}
