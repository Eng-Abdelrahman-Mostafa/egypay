use laravel::db::Transaction;

/// Exchange rates locked for an intent: one row per (intent, presentment currency, generation).
pub async fn migrate(tx: &mut Transaction<'_>) -> laravel::Result<()> {
    tx.schema()
        .create("payment_fx_quotes", |table| {
            table.id();
            table.string("tenant_id").length(64).default("");
            table.string("reference").length(32);
            table.big_integer("intent_id");
            table.integer("generation").default(1);
            table.big_integer("base_minor");
            table.string("base_currency").length(3);
            table.string("presentment_currency").length(3);
            // Exact decimal strings: `rate` units of the presentment currency per `per` units of
            // the base currency.
            table.string("rate").length(64);
            table.string("per").length(64);
            // YYYY-MM-DD, as the rate source reported it.
            table.string("rate_date").length(10).nullable();
            table.string("rate_provider").length(64);
            table.string("rounding").length(16);
            table.integer("markup_bps").default(0);
            table.timestamp("expires_at");
            table.timestamps();
            table
                .unique(["tenant_id", "reference"])
                .name("payment_fx_quotes_tenant_reference_unique");
            table
                .unique(["tenant_id", "intent_id", "presentment_currency", "generation"])
                .name("payment_fx_quotes_intent_currency_unique");
        })
        .await
}
