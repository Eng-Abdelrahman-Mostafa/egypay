use laravel::db::Transaction;

/// Events and mirror syncs written in the transaction that changed a payment, delivered after the
/// commit and retried until delivered.
pub async fn migrate(tx: &mut Transaction<'_>) -> laravel::Result<()> {
    tx.schema()
        .create("payment_outbox", |table| {
            table.id();
            table.string("tenant_id").length(64).default("");
            table.big_integer("payment_transaction_id");
            table.string("kind").length(32);
            table.string("dedupe_key").length(191);
            table.text("payload");
            table.string("status").length(16);
            table.integer("attempts").default(0);
            table.text("last_error").nullable();
            table.timestamp("claimed_at").nullable();
            table.timestamp("delivered_at").nullable();
            table.timestamps();
            table
                .unique(["tenant_id", "dedupe_key"])
                .name("payment_outbox_tenant_dedupe_unique");
            table
                .index(["status", "updated_at"])
                .name("payment_outbox_status_updated_index");
        })
        .await
}
