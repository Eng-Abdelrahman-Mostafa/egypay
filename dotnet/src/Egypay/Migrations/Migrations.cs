using Egypay.Db;

namespace Egypay.Migrations;

/// <summary>What a migration runs with.</summary>
/// <param name="Db">The database (statements join the migration's transaction).</param>
/// <param name="Tenant">The tenant whose own database this is (database-per-tenant), or null.</param>
public sealed record MigrationContext(Database Db, string? Tenant)
{
    /// <summary>The engine.</summary>
    public Engine Dialect => Db.Engine;
}

/// <summary>A named schema change, run once and recorded in the <c>migrations</c> table.</summary>
/// <param name="Name">The unique name; names sort in the order the migrations run.</param>
/// <param name="Run">Applies the change (inside the migration's transaction).</param>
public sealed record Migration(string Name, Func<MigrationContext, Task> Run);

/// <summary>
/// egypay's tables. The migration names and the resulting tables, columns and indexes are the same
/// as every other egypay implementation's (spec/schema.yaml and the db.schema vectors), so
/// applications in different languages can share one database.
/// </summary>
public static class EgypayMigrations
{
    private static async Task ExecAsync(MigrationContext ctx, IEnumerable<string> statements)
    {
        foreach (var sql in statements)
        {
            await ctx.Db.ExecuteAsync(sql);
        }
    }

    private static Func<MigrationContext, Task> Create(string table, Action<Blueprint> define) => async ctx =>
    {
        var t = new Blueprint(ctx.Dialect);
        define(t);
        await ExecAsync(ctx, t.CreateSql(table));
    };

    private static async Task AlterAsync(MigrationContext ctx, string table, Action<Blueprint> define)
    {
        var t = new Blueprint(ctx.Dialect);
        define(t);
        await ExecAsync(ctx, t.AlterSql(table));
    }

    private static readonly string[] Timestamps7 = ["authorized_at", "paid_at", "failed_at", "refunded_at", "voided_at", "expired_at", "cancelled_at"];

    private static readonly Migration[] All =
    [
        new("2026_01_01_000001_create_payment_transactions_table", Create("payment_transactions", t =>
        {
            t.Id();
            t.String("tenant_key", 64).Default("");
            t.String("provider", 64);
            t.String("driver", 64);
            t.String("reference", 64);
            t.String("provider_reference").Nullable();
            t.String("transaction_id").Nullable();
            t.String("idempotency_key").Nullable();
            t.String("fingerprint", 64).Nullable();
            t.BigInteger("amount_minor");
            t.BigInteger("refunded_minor").DefaultNumber(0);
            t.String("currency", 3);
            t.String("status", 32);
            t.String("raw_status").Nullable();
            t.String("method").Nullable();
            t.String("description").Nullable();
            t.Text("action").Nullable();
            t.Text("customer").Nullable();
            t.Text("metadata").Nullable();
            t.Text("raw_request").Nullable();
            t.Text("raw_response").Nullable();
            t.Text("last_error").Nullable();
            foreach (var c in Timestamps7)
            {
                t.Timestamp(c).Nullable();
            }
            t.Timestamps();
            t.Unique("payment_tx_tenant_reference_unique", "tenant_key", "reference");
            t.Unique("payment_tx_tenant_idempotency_unique", "tenant_key", "idempotency_key");
            t.Index("payment_tx_tenant_provider_ref_index", "tenant_key", "provider", "provider_reference");
            t.Index("payment_tx_tenant_provider_txn_index", "tenant_key", "provider", "transaction_id");
            t.Index("payment_tx_status_created_index", "status", "created_at");
        })),
        new("2026_01_01_000002_create_payment_transaction_events_table", Create("payment_transaction_events", t =>
        {
            t.Id();
            t.BigInteger("payment_transaction_id");
            t.String("from_status", 32).Nullable();
            t.String("to_status", 32);
            t.String("source", 32);
            t.String("raw_status").Nullable();
            t.Text("note").Nullable();
            t.Text("payload").Nullable();
            t.Timestamp("created_at").Nullable();
            t.Index("payment_tx_events_tx_index", "payment_transaction_id");
        })),
        new("2026_01_01_000003_create_payment_refunds_table", Create("payment_refunds", t =>
        {
            t.Id();
            t.BigInteger("payment_transaction_id");
            t.String("tenant_key", 64).Default("");
            t.String("refund_reference", 64);
            t.String("idempotency_key").Nullable();
            t.BigInteger("amount_minor");
            t.String("currency", 3);
            t.String("status", 32);
            t.String("reason").Nullable();
            t.String("provider_id").Nullable();
            t.Text("raw").Nullable();
            t.Text("last_error").Nullable();
            t.Timestamps();
            t.Index("payment_refunds_tx_index", "payment_transaction_id");
            t.Unique("payment_refunds_tenant_reference_unique", "tenant_key", "refund_reference");
            t.Unique("payment_refunds_tx_idempotency_unique", "payment_transaction_id", "idempotency_key");
        })),
        new("2026_01_01_000004_create_payment_webhook_receipts_table", Create("payment_webhook_receipts", t =>
        {
            t.Id();
            t.String("tenant_key", 64).Default("");
            t.String("provider", 64);
            t.String("event_key", 191);
            t.String("status", 32);
            t.String("reference").Nullable();
            t.Integer("attempts").DefaultNumber(0);
            t.Text("event");
            t.Text("last_error").Nullable();
            t.Timestamp("processed_at").Nullable();
            t.Timestamps();
            t.Unique("payment_webhooks_provider_tenant_event_unique", "provider", "tenant_key", "event_key");
            t.Index("payment_webhooks_status_updated_index", "status", "updated_at");
        })),
        new("2026_12_18_000001_rename_tenant_key_to_tenant_id", RenameTenantKeyAsync),
        new("2026_12_18_000002_add_routing_columns_to_payment_tables", AddRoutingColumnsAsync),
        new("2026_12_18_000003_create_payment_intents_table", Create("payment_intents", t =>
        {
            t.Id();
            t.String("tenant_id", 64).Default("");
            t.String("reference", 64);
            t.String("idempotency_key").Nullable();
            t.String("fingerprint", 64).Nullable();
            t.BigInteger("amount_minor");
            t.String("currency", 3);
            t.String("status", 32);
            t.String("description").Nullable();
            t.Text("customer").Nullable();
            t.Text("items").Nullable();
            t.Text("metadata").Nullable();
            t.Text("options").Nullable();
            t.String("beneficiary_id", 64).Default("");
            t.BigInteger("paid_transaction_id").Nullable();
            t.Timestamp("paid_at").Nullable();
            t.Timestamps();
            t.Unique("payment_intents_tenant_reference_unique", "tenant_id", "reference");
            t.Unique("payment_intents_tenant_idempotency_unique", "tenant_id", "idempotency_key");
        })),
        new("2026_12_18_000004_create_payment_outbox_table", Create("payment_outbox", t =>
        {
            t.Id();
            t.String("tenant_id", 64).Default("");
            t.BigInteger("payment_transaction_id");
            t.String("kind", 32);
            t.String("dedupe_key", 191);
            t.Text("payload");
            t.String("status", 16);
            t.Integer("attempts").DefaultNumber(0);
            t.Text("last_error").Nullable();
            t.Timestamp("claimed_at").Nullable();
            t.Timestamp("delivered_at").Nullable();
            t.Timestamps();
            t.Unique("payment_outbox_tenant_dedupe_unique", "tenant_id", "dedupe_key");
            t.Index("payment_outbox_status_updated_index", "status", "updated_at");
        })),
        new("2026_12_18_000005_create_payment_saved_cards_table", Create("payment_saved_cards", t =>
        {
            t.Id();
            t.String("tenant_id", 64).Default("");
            t.String("provider", 64);
            t.String("customer", 191);
            t.String("reference", 64);
            t.String("status", 16);
            t.Text("token").Nullable();
            t.String("token_hash", 64).Nullable();
            t.String("last_four", 4).Nullable();
            t.String("brand", 32).Nullable();
            t.Integer("expiry_month").Nullable();
            t.Integer("expiry_year").Nullable();
            t.Flag("is_default", false);
            t.Timestamps();
            t.Unique("payment_cards_tenant_reference_unique", "tenant_id", "reference");
            t.Index("payment_cards_tenant_customer_index", "tenant_id", "provider", "customer");
            t.Index("payment_cards_tenant_token_index", "tenant_id", "provider", "token_hash");
        })),
        new("2026_12_18_000006_create_payment_payouts_table", Create("payment_payouts", t =>
        {
            t.Id();
            t.String("tenant_id", 64).Default("");
            t.String("provider", 64);
            t.String("reference", 64);
            t.String("idempotency_key", 191);
            t.BigInteger("amount_minor");
            t.String("currency", 3);
            t.String("method", 32);
            t.Text("destination");
            t.String("destination_hint", 64).Nullable();
            t.String("status", 16);
            t.String("provider_reference").Nullable();
            t.Text("raw").Nullable();
            t.Text("last_error").Nullable();
            t.Timestamp("completed_at").Nullable();
            t.Timestamps();
            t.Unique("payment_payouts_tenant_reference_unique", "tenant_id", "reference");
            t.Unique("payment_payouts_tenant_idempotency_unique", "tenant_id", "idempotency_key");
            t.Index("payment_payouts_status_updated_index", "status", "updated_at");
        })),
        new("2026_12_19_000001_add_multi_currency_columns", AddMultiCurrencyColumnsAsync),
        new("2026_12_19_000002_create_payment_fx_quotes_table", Create("payment_fx_quotes", t =>
        {
            t.Id();
            t.String("tenant_id", 64).Default("");
            t.String("reference", 32);
            t.BigInteger("intent_id");
            t.Integer("generation").DefaultNumber(1);
            t.BigInteger("base_minor");
            t.String("base_currency", 3);
            t.String("presentment_currency", 3);
            t.String("rate", 64);
            t.String("per", 64);
            t.String("rate_date", 10).Nullable();
            t.String("rate_provider", 64);
            t.String("rounding", 16);
            t.Integer("markup_bps").DefaultNumber(0);
            t.Timestamp("expires_at");
            t.Timestamps();
            t.Unique("payment_fx_quotes_tenant_reference_unique", "tenant_id", "reference");
            t.Unique("payment_fx_quotes_intent_currency_unique", "tenant_id", "intent_id", "presentment_currency", "generation");
        })),
        new("2026_12_19_000003_create_payment_provider_customers_table", Create("payment_provider_customers", t =>
        {
            t.Id();
            t.String("tenant_id", 64).Default("");
            t.String("provider", 64);
            t.String("customer", 191);
            t.String("provider_customer_id", 191);
            t.Timestamps();
            t.Unique("payment_provider_customers_unique", "tenant_id", "provider", "customer");
        })),
        new("2026_12_19_000004_create_payment_routing_rules_table", Create("payment_routing_rules", t =>
        {
            t.Id();
            t.String("tenant_id", 64).Default("");
            t.String("rule_id", 64);
            t.Integer("position").DefaultNumber(0);
            t.BigInteger("priority").DefaultNumber(0);
            t.Flag("enabled", true);
            t.Flag("locked", false);
            t.Text("body");
            t.Integer("version").DefaultNumber(1);
            t.String("updated_by", 191).Nullable();
            t.Timestamps();
            t.Unique("payment_routing_rules_tenant_rule_unique", "tenant_id", "rule_id");
            t.Index("payment_routing_rules_tenant_enabled_index", "tenant_id", "enabled");
        })),
    ];

    /// <summary>Every payment table's migrations, in order.</summary>
    public static IReadOnlyList<Migration> AllMigrations() => [.. All];

    /// <summary>The central database's migrations: every payment table.</summary>
    public static IReadOnlyList<Migration> Central() => AllMigrations();

    /// <summary>
    /// Each tenant database's migrations (database-per-tenant isolation): the same set as the
    /// central one. Run it with a tenant so the rows already there become the tenant's.
    /// </summary>
    public static IReadOnlyList<Migration> Tenant() => AllMigrations();

    /// <summary>The spatie/laravel-settings <c>settings</c> table, for the settings reader.</summary>
    public static IReadOnlyList<Migration> SettingsTable() =>
    [
        new("2019_12_31_000001_create_settings_table", Create("settings", t =>
        {
            t.Id();
            t.String("group");
            t.String("name");
            t.Flag("locked", false);
            t.Json("payload");
            t.Timestamps();
            t.Unique("settings_group_name_unique", "group", "name");
        })),
    ];

    private static readonly string[] LegacyTables = ["payment_transactions", "payment_refunds", "payment_webhook_receipts"];

    private static async Task RenameTenantKeyAsync(MigrationContext ctx)
    {
        foreach (var name in LegacyTables)
        {
            await AlterAsync(ctx, name, t => t.RenameColumn("tenant_key", "tenant_id"));
        }
        if (!string.IsNullOrEmpty(ctx.Tenant))
        {
            foreach (var name in LegacyTables)
            {
                var d = ctx.Dialect;
                await ctx.Db.ExecuteAsync(
                    $"update {Blueprint.Quote(d, name)} set {Blueprint.Quote(d, "tenant_id")} = ? where {Blueprint.Quote(d, "tenant_id")} = ?",
                    ctx.Tenant,
                    "");
            }
        }
    }

    private static async Task AddRoutingColumnsAsync(MigrationContext ctx)
    {
        await AlterAsync(ctx, "payment_transactions", t =>
        {
            t.BigInteger("intent_id").Nullable();
            t.String("collector", 16).Default("");
            t.String("beneficiary_id", 64).Default("");
            t.String("mirror_of", 64).Nullable();
            t.Flag("needs_review", false);
            t.Text("review_reason").Nullable();
            t.BigInteger("paid_minor").Nullable();
            t.Index("payment_tx_tenant_intent_index", "tenant_id", "intent_id");
            t.Index("payment_tx_beneficiary_index", "beneficiary_id");
        });
        await AlterAsync(ctx, "payment_transaction_events", t => t.String("tenant_id", 64).Default(""));
        await ctx.Db.ExecuteAsync(
            "UPDATE payment_transaction_events SET tenant_id = COALESCE((SELECT t.tenant_id FROM " +
            "payment_transactions t WHERE t.id = payment_transaction_events.payment_transaction_id), '')");
        await AlterAsync(ctx, "payment_webhook_receipts", t =>
        {
            t.Timestamp("claimed_at").Nullable();
            t.String("format", 64).Nullable();
        });
    }

    private static async Task AddMultiCurrencyColumnsAsync(MigrationContext ctx)
    {
        await AlterAsync(ctx, "payment_intents", t =>
        {
            t.Text("routing_decision").Nullable();
            t.String("rules_hash", 64).Nullable();
            t.String("country", 2).Nullable();
            t.Text("context").Nullable();
        });
        await AlterAsync(ctx, "payment_transactions", t =>
        {
            t.BigInteger("fx_quote_id").Nullable();
            t.BigInteger("base_amount_minor").Nullable();
            t.String("base_currency", 3).Nullable();
            t.String("routing_rule", 64).Nullable();
            t.BigInteger("settled_minor").Nullable();
            t.String("settled_currency", 3).Nullable();
            t.String("payer_country", 2).Nullable();
            t.BigInteger("customer_paid_minor").Nullable();
            t.String("customer_paid_currency", 3).Nullable();
            t.Timestamp("completion_requested_at").Nullable();
        });
        await AlterAsync(ctx, "payment_refunds", t => t.BigInteger("base_amount_minor").Nullable());
        await AlterAsync(ctx, "payment_saved_cards", t =>
        {
            t.String("provider_customer", 191).Nullable();
            t.String("kind", 16).Default("card");
        });
    }
}
