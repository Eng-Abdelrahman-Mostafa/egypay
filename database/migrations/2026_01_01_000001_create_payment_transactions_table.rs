use laravel::db::Transaction;

pub async fn migrate(tx: &mut Transaction<'_>) -> laravel::Result<()> {
    tx.schema()
        .create("payment_transactions", |table| {
            table.id();
            table.string("tenant_key").length(64).default("");
            table.string("provider").length(64);
            table.string("driver").length(64);
            table.string("reference").length(64);
            table.string("provider_reference").nullable();
            table.string("transaction_id").nullable();
            table.string("idempotency_key").nullable();
            table.string("fingerprint").length(64).nullable();
            table.big_integer("amount_minor");
            table.big_integer("refunded_minor").default(0);
            table.string("currency").length(3);
            table.string("status").length(32);
            table.string("raw_status").nullable();
            table.string("method").nullable();
            table.string("description").nullable();
            table.text("action").nullable();
            table.text("customer").nullable();
            table.text("metadata").nullable();
            table.text("raw_request").nullable();
            table.text("raw_response").nullable();
            table.text("last_error").nullable();
            table.timestamp("authorized_at").nullable();
            table.timestamp("paid_at").nullable();
            table.timestamp("failed_at").nullable();
            table.timestamp("refunded_at").nullable();
            table.timestamp("voided_at").nullable();
            table.timestamp("expired_at").nullable();
            table.timestamp("cancelled_at").nullable();
            table.timestamps();
            table.unique(["tenant_key", "reference"]);
            table.unique(["tenant_key", "idempotency_key"]);
            table.index(["tenant_key", "provider", "provider_reference"]);
            table.index(["tenant_key", "provider", "transaction_id"]);
            table.index(["status", "created_at"]);
        })
        .await
}
