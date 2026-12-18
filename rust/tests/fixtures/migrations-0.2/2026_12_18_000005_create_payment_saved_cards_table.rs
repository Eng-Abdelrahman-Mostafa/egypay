use laravel::db::Transaction;

pub async fn migrate(tx: &mut Transaction<'_>) -> laravel::Result<()> {
    tx.schema()
        .create("payment_saved_cards", |table| {
            table.id();
            table.string("tenant_id").length(64).default("");
            table.string("provider").length(64);
            table.string("customer").length(191);
            // The tokenization session's reference, until the provider reports the card.
            table.string("reference").length(64);
            table.string("status").length(16);
            // The token, encrypted with the application key; its SHA-256 for de-duplication.
            table.text("token").nullable();
            table.string("token_hash").length(64).nullable();
            table.string("last_four").length(4).nullable();
            table.string("brand").length(32).nullable();
            table.integer("expiry_month").nullable();
            table.integer("expiry_year").nullable();
            table.boolean("is_default").default(false);
            table.timestamps();
            table
                .unique(["tenant_id", "reference"])
                .name("payment_cards_tenant_reference_unique");
            table
                .index(["tenant_id", "provider", "customer"])
                .name("payment_cards_tenant_customer_index");
            table
                .index(["tenant_id", "provider", "token_hash"])
                .name("payment_cards_tenant_token_index");
        })
        .await
}
