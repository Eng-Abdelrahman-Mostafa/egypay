use laravel::db::Transaction;

pub async fn migrate(tx: &mut Transaction<'_>) -> laravel::Result<()> {
    tx.schema()
        .create("payment_refunds", |table| {
            table.id();
            table.big_integer("payment_transaction_id");
            table.string("tenant_key").length(64).default("");
            table.string("refund_reference").length(64);
            table.string("idempotency_key").nullable();
            table.big_integer("amount_minor");
            table.string("currency").length(3);
            table.string("status").length(32);
            table.string("reason").nullable();
            table.string("provider_id").nullable();
            table.text("raw").nullable();
            table.text("last_error").nullable();
            table.timestamps();
            table
                .index(["payment_transaction_id"])
                .name("payment_refunds_tx_index");
            table
                .unique(["tenant_key", "refund_reference"])
                .name("payment_refunds_tenant_reference_unique");
            table
                .unique(["payment_transaction_id", "idempotency_key"])
                .name("payment_refunds_tx_idempotency_unique");
        })
        .await
}
