//! The payment tables' migrations.
//!
//! The service provider adds them to the application's migrations. With per-tenant databases,
//! add them to the tenant migrations instead (`TenancyBuilder::tenant_migrations`) and register
//! the provider with [`without_migrations`](crate::EgypayServiceProvider::without_migrations).

laravel::db::migrations!(fn egypay_migrations = "database/migrations");

/// The migrations creating `payment_transactions`, `payment_transaction_events`,
/// `payment_refunds` and `payment_webhook_receipts`.
#[must_use]
pub fn migrations() -> laravel::db::Migrations {
    egypay_migrations()
}
