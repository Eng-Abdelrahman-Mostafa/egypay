use laravel::db::Transaction;

pub async fn migrate(tx: &mut Transaction<'_>) -> laravel::Result<()> {
    tx.schema()
        .create("payment_webhook_receipts", |table| {
            table.id();
            table.string("tenant_key").length(64).default("");
            table.string("provider").length(64);
            table.string("event_key").length(191);
            table.string("status").length(32);
            table.string("reference").nullable();
            table.integer("attempts").default(0);
            table.text("event");
            table.text("last_error").nullable();
            table.timestamp("processed_at").nullable();
            table.timestamps();
            table
                .unique(["provider", "tenant_key", "event_key"])
                .name("payment_webhooks_provider_tenant_event_unique");
            table
                .index(["status", "updated_at"])
                .name("payment_webhooks_status_updated_index");
        })
        .await
}
