use laravel::db::Transaction;

pub async fn migrate(tx: &mut Transaction<'_>) -> laravel::Result<()> {
    tx.schema()
        .create("payment_payouts", |table| {
            table.id();
            table.string("tenant_id").length(64).default("");
            table.string("provider").length(64);
            table.string("reference").length(64);
            table.string("idempotency_key").length(191);
            table.big_integer("amount_minor");
            table.string("currency").length(3);
            table.string("method").length(32);
            // The destination (account, wallet number), encrypted with the application key.
            table.text("destination");
            table.string("destination_hint").length(64).nullable();
            table.string("status").length(16);
            table.string("provider_reference").nullable();
            table.text("raw").nullable();
            table.text("last_error").nullable();
            table.timestamp("completed_at").nullable();
            table.timestamps();
            table
                .unique(["tenant_id", "reference"])
                .name("payment_payouts_tenant_reference_unique");
            table
                .unique(["tenant_id", "idempotency_key"])
                .name("payment_payouts_tenant_idempotency_unique");
            table
                .index(["status", "updated_at"])
                .name("payment_payouts_status_updated_index");
        })
        .await
}
