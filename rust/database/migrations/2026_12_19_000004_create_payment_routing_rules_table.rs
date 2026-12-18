use laravel::db::Transaction;

/// Routing rules edited one by one (an admin UI): one row per rule and owner.
pub async fn migrate(tx: &mut Transaction<'_>) -> laravel::Result<()> {
    tx.schema()
        .create("payment_routing_rules", |table| {
            table.id();
            table.string("tenant_id").length(64).default("");
            table.string("rule_id").length(64);
            table.integer("position").default(0);
            table.big_integer("priority").default(0);
            table.boolean("enabled").default(true);
            // Central rows only: tenants can't override or disable it.
            table.boolean("locked").default(false);
            // The rule as JSON.
            table.text("body");
            table.integer("version").default(1);
            table.string("updated_by").length(191).nullable();
            table.timestamps();
            table
                .unique(["tenant_id", "rule_id"])
                .name("payment_routing_rules_tenant_rule_unique");
            table
                .index(["tenant_id", "enabled"])
                .name("payment_routing_rules_tenant_enabled_index");
        })
        .await
}
