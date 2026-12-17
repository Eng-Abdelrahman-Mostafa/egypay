use laravel::db::Transaction;

pub async fn migrate(tx: &mut Transaction<'_>) -> laravel::Result<()> {
    tx.schema()
        .create("payment_intents", |table| {
            table.id();
            table.string("tenant_id").length(64).default("");
            table.string("reference").length(64);
            table.string("idempotency_key").nullable();
            table.string("fingerprint").length(64).nullable();
            table.big_integer("amount_minor");
            table.string("currency").length(3);
            table.string("status").length(32);
            table.string("description").nullable();
            table.text("customer").nullable();
            table.text("items").nullable();
            table.text("metadata").nullable();
            table.text("options").nullable();
            table.string("beneficiary_id").length(64).default("");
            table.big_integer("paid_transaction_id").nullable();
            table.timestamp("paid_at").nullable();
            table.timestamps();
            table
                .unique(["tenant_id", "reference"])
                .name("payment_intents_tenant_reference_unique");
            table
                .unique(["tenant_id", "idempotency_key"])
                .name("payment_intents_tenant_idempotency_unique");
        })
        .await
}
