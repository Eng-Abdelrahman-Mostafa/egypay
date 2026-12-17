use laravel::db::Transaction;

pub async fn migrate(tx: &mut Transaction<'_>) -> laravel::Result<()> {
    tx.schema()
        .create("payment_refunds", |table| {
            table.id();
            table.big_integer("payment_transaction_id").index();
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
            table.unique(["tenant_key", "refund_reference"]);
            table.unique(["payment_transaction_id", "idempotency_key"]);
        })
        .await
}
