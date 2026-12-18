use laravel::db::Transaction;

/// Name the owner column the way every Laravel Rust package does: `tenant_id` is `''` for the
/// central application's rows and the tenant's id for a tenant's. The indexes follow the column.
///
/// Run by `tenants:migrate` on an existing tenant database (with the `tenancy` feature), it marks
/// rows without an owner as that tenant's, so they stay visible in the tenant's scope.
pub async fn migrate(tx: &mut Transaction<'_>) -> laravel::Result<()> {
    for table in [
        "payment_transactions",
        "payment_refunds",
        "payment_webhook_receipts",
    ] {
        tx.schema()
            .alter(table, |table| {
                table.rename_column("tenant_key", "tenant_id");
            })
            .await?;
    }

    #[cfg(feature = "tenancy")]
    if let Some(tenant) = ::tenancy::current_id() {
        let tenant = tenant.to_string();
        for table in [
            "payment_transactions",
            "payment_refunds",
            "payment_webhook_receipts",
        ] {
            let placeholder = if tx.driver() == laravel::db::Driver::Postgres {
                "$1"
            } else {
                "?"
            };
            tx.query(laravel::db::AssertSqlSafe(format!(
                "UPDATE {table} SET tenant_id = {placeholder} WHERE tenant_id = ''"
            )))
            .bind(tenant.clone())
            .update()
            .await?;
        }
    }
    Ok(())
}
