use laravel::db::Transaction;

/// The owner on the history rows, attempts of a payment intent, collection on behalf of a tenant, review flags, the amount a
/// provider reported, and the receipt claim that lets exactly one request process a webhook.
pub async fn migrate(tx: &mut Transaction<'_>) -> laravel::Result<()> {
    tx.schema()
        .alter("payment_transactions", |table| {
            // The payment intent this transaction is an attempt of.
            table.big_integer("intent_id").nullable();
            // '' for the owner's own payments; 'central' for a mirror of a payment the central
            // application collected on this tenant's behalf.
            table.string("collector").length(16).default("");
            // For a central payment collected on a tenant's behalf: that tenant's id.
            table.string("beneficiary_id").length(64).default("");
            // For a mirror: the reference of the collecting payment.
            table.string("mirror_of").length(64).nullable();
            // Paid after it failed, expired or was cancelled, or a second paid attempt.
            table.boolean("needs_review").default(false);
            table.text("review_reason").nullable();
            // The amount the provider reported when it settled (may exceed the stored amount
            // under the `at_least` policy).
            table.big_integer("paid_minor").nullable();
            table
                .index(["tenant_id", "intent_id"])
                .name("payment_tx_tenant_intent_index");
            table
                .index(["beneficiary_id"])
                .name("payment_tx_beneficiary_index");
        })
        .await?;
    tx.schema()
        .alter("payment_transaction_events", |table| {
            table.string("tenant_id").length(64).default("");
        })
        .await?;
    tx.query(laravel::db::AssertSqlSafe(
        "UPDATE payment_transaction_events SET tenant_id = COALESCE((SELECT t.tenant_id FROM \
         payment_transactions t WHERE t.id = payment_transaction_events.payment_transaction_id), '')"
            .to_owned(),
    ))
    .update()
    .await?;
    tx.schema()
        .alter("payment_webhook_receipts", |table| {
            table.timestamp("claimed_at").nullable();
            table.string("format").length(64).nullable();
        })
        .await
}
