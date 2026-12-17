//! The payment tables' migrations.
//!
//! Every table has a `tenant_id` column (`''` for the central application). Where the tables must
//! exist depends on the [`Storage`](crate::config::Storage) and the tenancy layout:
//!
//! | Layout | `migrate` (central) | `tenants:migrate` |
//! |---|---|---|
//! | `Storage::Central` (default), any layout | [`central`] (the provider adds it) | nothing |
//! | `Storage::Scoped`, no tenancy or one shared database (`none`, `rls`) | [`central`] | nothing |
//! | `Storage::Scoped`, database (or schema) per tenant, tenant payments only | nothing (`without_migrations()`) | [`tenant`] |
//! | `Storage::Scoped`, database per tenant, central and tenant payments | [`central`] | [`tenant`] |
//!
//! The service provider adds [`central`] to the application's migrations unless it was registered
//! [`without_migrations`](crate::EgypayServiceProvider::without_migrations).

laravel::db::migrations!(fn egypay_migrations = "database/migrations");
laravel::db::migrations!(fn settings_migrations = "database/settings");

/// Every payment table: `payment_transactions`, `payment_transaction_events`, `payment_refunds`,
/// `payment_webhook_receipts`, `payment_intents`, `payment_outbox`, `payment_saved_cards` and
/// `payment_payouts`.
#[must_use]
pub fn all() -> laravel::db::Migrations {
    egypay_migrations()
}

/// The migrations for the central database: the same set as [`all`].
#[must_use]
pub fn central() -> laravel::db::Migrations {
    egypay_migrations()
}

/// The migrations for each tenant's own database (`Storage::Scoped` with database-per-tenant
/// isolation), for `TenancyBuilder::tenant_migrations`: the same set as [`all`]. Running them on an
/// existing tenant database marks the rows already there as that tenant's.
#[must_use]
pub fn tenant() -> laravel::db::Migrations {
    egypay_migrations()
}

/// The `spatie/laravel-settings` table, for [`DatabaseSettings`](crate::overrides::DatabaseSettings)
/// and [`SettingsCredentials`](crate::settings_credentials::SettingsCredentials).
#[must_use]
pub fn settings_table() -> laravel::db::Migrations {
    settings_migrations()
}

/// Every payment table (the 0.1 name of [`all`]).
#[must_use]
pub fn migrations() -> laravel::db::Migrations {
    egypay_migrations()
}
