use laravel::db::Transaction;

pub async fn migrate(tx: &mut Transaction<'_>) -> laravel::Result<()> {
    tx.schema()
        .create("payment_transaction_events", |table| {
            table.id();
            table.big_integer("payment_transaction_id");
            table.string("from_status").length(32).nullable();
            table.string("to_status").length(32);
            table.string("source").length(32);
            table.string("raw_status").nullable();
            table.text("note").nullable();
            table.text("payload").nullable();
            table.timestamp("created_at").nullable();
            table
                .index(["payment_transaction_id"])
                .name("payment_tx_events_tx_index");
        })
        .await
}
