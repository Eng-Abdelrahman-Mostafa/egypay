//! The `egypay:*` console commands.

use laravel::console::{Console, clap};
use laravel::container::Registrar;
use laravel::time::SignedDuration;

use crate::error::Result;
use crate::payments::Payments;
use crate::scope::{Owner, Scope};

/// Register every command.
pub fn register(app: &mut Registrar) {
    let commands = app.commands();
    commands.add::<ListDrivers>();
    commands.add::<Reconcile>();
    commands.add::<RetryWebhooks>();
    commands.add::<DeliverOutbox>();
    commands.add::<SimulateRouting>();
    commands.add::<ValidateRouting>();
    commands.add::<ExportRouting>();
}

/// Payments for the owner `key` (`""`: central), run inside that owner's scope.
async fn in_owner<T, F>(key: &str, work: F) -> Result<T>
where
    F: AsyncFnOnce(Payments) -> Result<T>,
{
    let scope = Scope::from(Owner::from_key(key));
    // Boxed: the payment futures are large, and a command's future lives on the caller's stack.
    let work = Box::pin(async {
        let payments = Payments::current().await?.scope(scope.clone());
        Box::pin(work(payments)).await
    });
    Box::pin(scope.run(work)).await?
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
    /// Also run for the central application (the default when no tenant is named).
    #[arg(long = "central")]
    pub central: bool,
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
            let mut keys = self.tenant.clone();
            if self.central {
                keys.push(String::new());
            }
            Ok(keys)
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
        let owner = payments.owner();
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
            let Ok(driver) = payments.driver_for(&owner, &name).await else {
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
            let configured = if driver.config().is_enabled() {
                configured
            } else {
                format!("{configured}, disabled")
            };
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

/// Minutes as a duration count, capped at 100 years so time arithmetic stays in range.
fn clamp_minutes(minutes: u64) -> i64 {
    i64::try_from(minutes.min(52_560_000)).unwrap_or(52_560_000)
}

/// Inquire open payments older than a threshold and apply the results.
#[derive(Debug, clap::Parser)]
#[command(name = "egypay:reconcile")]
pub struct Reconcile {
    /// Minutes since the payment was last checked (default: `EGYPAY_RECONCILE_AFTER`).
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
            let report = in_owner(&key, async move |payments| {
                let minutes =
                    older_than.unwrap_or(payments.egypay().config().reconcile_after_minutes);
                let minutes = clamp_minutes(minutes);
                payments
                    .reconcile(SignedDuration::from_mins(minutes), limit)
                    .await
            })
            .await;
            match report {
                Ok(report) => {
                    console.line(format!(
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
            let older_than = clamp_minutes(self.older_than);
            let (limit, max_attempts) = (self.limit, self.max_attempts);
            let result = in_owner(&key, async move |payments| {
                crate::webhook::retry_failed(
                    &payments,
                    SignedDuration::from_mins(older_than),
                    limit,
                    max_attempts,
                )
                .await
            })
            .await;
            match result {
                Ok((retried, succeeded)) => {
                    console.line(format!(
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

/// Deliver payment events whose delivery failed (listener errors, a crash after the commit).
#[derive(Debug, clap::Parser)]
#[command(name = "egypay:outbox")]
pub struct DeliverOutbox {
    /// Only rows last touched at least this many minutes ago.
    #[arg(long = "older-than", value_name = "MINUTES", default_value_t = 1)]
    older_than: u64,
    /// At most this many rows per scope.
    #[arg(long, default_value_t = 500)]
    limit: u64,
    #[command(flatten)]
    scope: ScopeSelection,
}

#[laravel::console::command]
impl DeliverOutbox {
    async fn handle(self, console: &mut Console) -> laravel::Result<u8> {
        let mut failures = 0;
        for key in self.scope.keys().await? {
            let older_than = clamp_minutes(self.older_than);
            let limit = self.limit;
            let result = in_owner(&key, async move |payments| {
                payments
                    .deliver_outbox(SignedDuration::from_mins(older_than), limit)
                    .await
            })
            .await;
            match result {
                Ok((tried, delivered)) => {
                    console.line(format!(
                        "{}: {tried} pending, {delivered} delivered",
                        scope_label(&key)
                    ));
                    failures += tried - delivered;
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

/// Show which gateways the routing rules pick for a payment, and why. Writes nothing.
#[derive(Debug, clap::Parser)]
#[command(name = "egypay:routing:simulate")]
pub struct SimulateRouting {
    /// The amount in major units (`1500.00`).
    #[arg(long)]
    amount: String,
    /// The amount's currency.
    #[arg(long, default_value = "EGP")]
    currency: String,
    /// The customer's country (ISO 3166-1 alpha-2), as an explicit signal.
    #[arg(long)]
    country: Option<String>,
    /// The billing country signal.
    #[arg(long = "billing-country")]
    billing_country: Option<String>,
    /// The IP country signal.
    #[arg(long = "ip-country")]
    ip_country: Option<String>,
    /// A customer group (repeatable).
    #[arg(long = "group")]
    groups: Vec<String>,
    /// The channel (`web`, `mobile`, …).
    #[arg(long)]
    channel: Option<String>,
    /// The purpose (`course`, `top_up`, …).
    #[arg(long)]
    purpose: Option<String>,
    /// A method kind the customer asked for (repeatable).
    #[arg(long = "method")]
    methods: Vec<String>,
    /// The tenant to simulate for (default: central). Needs the `tenancy` feature.
    #[arg(long)]
    tenant: Option<String>,
    /// Print the whole decision as JSON (trace included).
    #[arg(long)]
    json: bool,
}

#[laravel::console::command]
impl SimulateRouting {
    async fn handle(self, console: &mut Console) -> laravel::Result<u8> {
        let currency = crate::money::Currency::new(&self.currency.to_ascii_uppercase())?;
        let amount = crate::money::Money::from_decimal(&self.amount, currency)?;
        let mut signals = crate::routing::CountrySignals::default();
        if let Some(country) = &self.country {
            signals = signals.explicit(country.clone());
        }
        if let Some(country) = &self.billing_country {
            signals = signals.billing(country.clone());
        }
        if let Some(country) = &self.ip_country {
            signals = signals.ip(country.clone());
        }
        let mut context = crate::routing::RoutingContext::new(amount)
            .country_signals(signals)
            .methods(self.methods.clone());
        for group in &self.groups {
            context = context.group(group.clone());
        }
        if let Some(channel) = &self.channel {
            context = context.channel(channel.clone());
        }
        if let Some(purpose) = &self.purpose {
            context = context.purpose(purpose.clone());
        }
        let key = self.tenant.clone().unwrap_or_default();
        let decision = in_owner(&key, async move |payments| {
            payments.simulate(&context).await
        })
        .await?;
        if self.json {
            console.line(serde_json::to_string_pretty(&decision).unwrap_or_default());
            return Ok(u8::from(decision.error.is_some()));
        }
        console.line(format!(
            "{}: rule {} (rules {}), country {}",
            scope_label(&key),
            decision.route_rule.as_deref().unwrap_or("(default route)"),
            decision.rules_hash.get(..12).unwrap_or(""),
            decision.country.value.as_deref().unwrap_or("unknown"),
        ));
        let rows: Vec<[String; 3]> = decision
            .candidates
            .iter()
            .map(|candidate| {
                [
                    candidate.gateway.clone(),
                    format!("{:?}", candidate.role).to_lowercase(),
                    candidate
                        .amount
                        .as_ref()
                        .map(|amount| format!("{} {}", amount.to_decimal_string(), amount.currency))
                        .unwrap_or_default(),
                ]
            })
            .collect();
        console.table(["Gateway", "Role", "Amount"], rows);
        for dropped in &decision.dropped {
            console.warn(format!(
                "dropped {}: {}",
                dropped.gateway,
                dropped.reason.as_deref().unwrap_or("")
            ));
        }
        if let Some(error) = &decision.error {
            console.error(error.clone());
            return Ok(1);
        }
        Ok(0)
    }
}

/// Validate the routing rules against each scope's live gateways.
#[derive(Debug, clap::Parser)]
#[command(name = "egypay:routing:validate")]
pub struct ValidateRouting {
    #[command(flatten)]
    scope: ScopeSelection,
}

#[laravel::console::command]
impl ValidateRouting {
    async fn handle(self, console: &mut Console) -> laravel::Result<u8> {
        let mut failed = false;
        for key in self.scope.keys().await? {
            match in_owner(&key, async move |payments| {
                payments.validate_routing_rules().await
            })
            .await
            {
                Ok(report) => {
                    for diagnostic in &report.errors {
                        console.error(format!(
                            "{}: {} {}: {}",
                            scope_label(&key),
                            diagnostic.code,
                            diagnostic.rule.as_deref().unwrap_or("-"),
                            diagnostic.message
                        ));
                    }
                    for diagnostic in &report.warnings {
                        console.warn(format!(
                            "{}: {} {}: {}",
                            scope_label(&key),
                            diagnostic.code,
                            diagnostic.rule.as_deref().unwrap_or("-"),
                            diagnostic.message
                        ));
                    }
                    if report.is_ok() {
                        console.line(format!(
                            "{}: ok ({} warnings)",
                            scope_label(&key),
                            report.warnings.len()
                        ));
                    } else {
                        failed = true;
                    }
                }
                Err(error) => {
                    console.error(format!("{}: {error}", scope_label(&key)));
                    failed = true;
                }
            }
        }
        Ok(u8::from(failed))
    }
}

/// Print the rule set that routes exactly as the current (0.2) route does.
#[derive(Debug, clap::Parser)]
#[command(name = "egypay:routing:export")]
pub struct ExportRouting {
    /// The tenant whose route to export (default: central). Needs the `tenancy` feature.
    #[arg(long)]
    tenant: Option<String>,
}

#[laravel::console::command]
impl ExportRouting {
    async fn handle(self, console: &mut Console) -> laravel::Result<u8> {
        let key = self.tenant.clone().unwrap_or_default();
        let rules = in_owner(&key, async move |payments| {
            payments.export_routing_rules().await
        })
        .await?;
        console.line(serde_json::to_string_pretty(&rules).unwrap_or_default());
        Ok(0)
    }
}
