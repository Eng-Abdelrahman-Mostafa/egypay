use laravel::db::Transaction;

/// The provider's customer record for each of your customers (Stripe `cus_…`), so saved
/// instruments of one customer stay together.
pub async fn migrate(tx: &mut Transaction<'_>) -> laravel::Result<()> {
    tx.schema()
        .create("payment_provider_customers", |table| {
            table.id();
            table.string("tenant_id").length(64).default("");
            table.string("provider").length(64);
            table.string("customer").length(191);
            table.string("provider_customer_id").length(191);
            table.timestamps();
            table
                .unique(["tenant_id", "provider", "customer"])
                .name("payment_provider_customers_unique");
        })
        .await
}
