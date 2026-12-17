//! The payment tables' migrations.
//!
//! The service provider adds them to the application's migrations, so the tables live on the
//! central connection, and egypay queries them there even inside a tenant scope with one database
//! per tenant (see [`EgypayConfig::connection`](crate::config::EgypayConfig::connection)).
//!
//! To keep each tenant's payments in the tenant's own database instead, add them to the tenant
//! migrations (`TenancyBuilder::tenant_migrations`) and register the provider with
//! [`without_migrations`](crate::EgypayServiceProvider::without_migrations): egypay then follows
//! the scope's default connection. If you copy them into your own central migrations, set
//! `EGYPAY_DB_CONNECTION` to the central connection.

laravel::db::migrations!(fn egypay_migrations = "database/migrations");

/// The migrations creating `payment_transactions`, `payment_transaction_events`,
/// `payment_refunds` and `payment_webhook_receipts`.
#[must_use]
pub fn migrations() -> laravel::db::Migrations {
    egypay_migrations()
}
