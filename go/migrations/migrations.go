// Package migrations creates egypay's tables. The migration names and the resulting tables,
// columns and indexes are the same as every other egypay implementation's (spec/schema.yaml and
// the db.schema vectors), so applications in different languages can share one database: a
// database migrated by one implementation is up to date for the others.
package migrations

import (
	"context"
	"strconv"

	"go.laravel.com/db"
	"go.laravel.com/schema"
)

// table is a blueprint that knows its dialect, for literal defaults: numbers and booleans are
// written unquoted (0, not '0'), and booleans as true/false on PostgreSQL.
type table struct {
	*schema.Blueprint
	postgres bool
}

func wrap(ctx context.Context, define func(t *table)) func(b *schema.Blueprint) {
	pg := db.From(ctx).Dialect() == db.Postgres
	return func(b *schema.Blueprint) { define(&table{Blueprint: b, postgres: pg}) }
}

func create(name string, define func(t *table)) func(ctx context.Context) error {
	return func(ctx context.Context) error { return schema.Create(ctx, name, wrap(ctx, define)) }
}

func alter(ctx context.Context, name string, define func(t *table)) error {
	return schema.Alter(ctx, name, wrap(ctx, define))
}

// number is a numeric column default.
func number(n int) db.Expr { return db.Raw(strconv.Itoa(n)) }

// flag is a boolean column with a default.
func (t *table) flag(name string, value bool) *db.Column {
	switch {
	case t.postgres:
		return t.Boolean(name).Default(db.Raw(strconv.FormatBool(value)))
	case value:
		return t.Boolean(name).Default(db.Raw("1"))
	default:
		return t.Boolean(name).Default(db.Raw("0"))
	}
}

// The column helpers mirror the reference implementation's blueprint: strings default to 255
// characters, timestamps keep microseconds.
func str(t *table, name string, length int) *db.Column {
	return t.String(name).Length(length)
}

func timestamps(t *table) {
	t.Timestamp("created_at").Nullable()
	t.Timestamp("updated_at").Nullable()
}

// All is every payment table, in order.
func All() []db.Migration {
	return []db.Migration{
		{Name: "2026_01_01_000001_create_payment_transactions_table", Run: create("payment_transactions", func(t *table) {
			t.ID()
			str(t, "tenant_key", 64).Default("")
			str(t, "provider", 64)
			str(t, "driver", 64)
			str(t, "reference", 64)
			t.String("provider_reference").Nullable()
			t.String("transaction_id").Nullable()
			t.String("idempotency_key").Nullable()
			str(t, "fingerprint", 64).Nullable()
			t.BigInteger("amount_minor")
			t.BigInteger("refunded_minor").Default(number(0))
			str(t, "currency", 3)
			str(t, "status", 32)
			t.String("raw_status").Nullable()
			t.String("method").Nullable()
			t.String("description").Nullable()
			t.Text("action").Nullable()
			t.Text("customer").Nullable()
			t.Text("metadata").Nullable()
			t.Text("raw_request").Nullable()
			t.Text("raw_response").Nullable()
			t.Text("last_error").Nullable()
			for _, c := range []string{"authorized_at", "paid_at", "failed_at", "refunded_at", "voided_at", "expired_at", "cancelled_at"} {
				t.Timestamp(c).Nullable()
			}
			timestamps(t)
			t.Unique("tenant_key", "reference").Name("payment_tx_tenant_reference_unique")
			t.Unique("tenant_key", "idempotency_key").Name("payment_tx_tenant_idempotency_unique")
			t.Index("tenant_key", "provider", "provider_reference").Name("payment_tx_tenant_provider_ref_index")
			t.Index("tenant_key", "provider", "transaction_id").Name("payment_tx_tenant_provider_txn_index")
			t.Index("status", "created_at").Name("payment_tx_status_created_index")
		})},
		{Name: "2026_01_01_000002_create_payment_transaction_events_table", Run: create("payment_transaction_events", func(t *table) {
			t.ID()
			t.BigInteger("payment_transaction_id")
			str(t, "from_status", 32).Nullable()
			str(t, "to_status", 32)
			str(t, "source", 32)
			t.String("raw_status").Nullable()
			t.Text("note").Nullable()
			t.Text("payload").Nullable()
			t.Timestamp("created_at").Nullable()
			t.Index("payment_transaction_id").Name("payment_tx_events_tx_index")
		})},
		{Name: "2026_01_01_000003_create_payment_refunds_table", Run: create("payment_refunds", func(t *table) {
			t.ID()
			t.BigInteger("payment_transaction_id")
			str(t, "tenant_key", 64).Default("")
			str(t, "refund_reference", 64)
			t.String("idempotency_key").Nullable()
			t.BigInteger("amount_minor")
			str(t, "currency", 3)
			str(t, "status", 32)
			t.String("reason").Nullable()
			t.String("provider_id").Nullable()
			t.Text("raw").Nullable()
			t.Text("last_error").Nullable()
			timestamps(t)
			t.Index("payment_transaction_id").Name("payment_refunds_tx_index")
			t.Unique("tenant_key", "refund_reference").Name("payment_refunds_tenant_reference_unique")
			t.Unique("payment_transaction_id", "idempotency_key").Name("payment_refunds_tx_idempotency_unique")
		})},
		{Name: "2026_01_01_000004_create_payment_webhook_receipts_table", Run: create("payment_webhook_receipts", func(t *table) {
			t.ID()
			str(t, "tenant_key", 64).Default("")
			str(t, "provider", 64)
			str(t, "event_key", 191)
			str(t, "status", 32)
			t.String("reference").Nullable()
			t.Integer("attempts").Default(number(0))
			t.Text("event")
			t.Text("last_error").Nullable()
			t.Timestamp("processed_at").Nullable()
			timestamps(t)
			t.Unique("provider", "tenant_key", "event_key").Name("payment_webhooks_provider_tenant_event_unique")
			t.Index("status", "updated_at").Name("payment_webhooks_status_updated_index")
		})},
		{Name: "2026_12_18_000001_rename_tenant_key_to_tenant_id", Run: renameTenantKey},
		{Name: "2026_12_18_000002_add_routing_columns_to_payment_tables", Run: addRoutingColumns},
		{Name: "2026_12_18_000003_create_payment_intents_table", Run: create("payment_intents", func(t *table) {
			t.ID()
			str(t, "tenant_id", 64).Default("")
			str(t, "reference", 64)
			t.String("idempotency_key").Nullable()
			str(t, "fingerprint", 64).Nullable()
			t.BigInteger("amount_minor")
			str(t, "currency", 3)
			str(t, "status", 32)
			t.String("description").Nullable()
			t.Text("customer").Nullable()
			t.Text("items").Nullable()
			t.Text("metadata").Nullable()
			t.Text("options").Nullable()
			str(t, "beneficiary_id", 64).Default("")
			t.BigInteger("paid_transaction_id").Nullable()
			t.Timestamp("paid_at").Nullable()
			timestamps(t)
			t.Unique("tenant_id", "reference").Name("payment_intents_tenant_reference_unique")
			t.Unique("tenant_id", "idempotency_key").Name("payment_intents_tenant_idempotency_unique")
		})},
		{Name: "2026_12_18_000004_create_payment_outbox_table", Run: create("payment_outbox", func(t *table) {
			t.ID()
			str(t, "tenant_id", 64).Default("")
			t.BigInteger("payment_transaction_id")
			str(t, "kind", 32)
			str(t, "dedupe_key", 191)
			t.Text("payload")
			str(t, "status", 16)
			t.Integer("attempts").Default(number(0))
			t.Text("last_error").Nullable()
			t.Timestamp("claimed_at").Nullable()
			t.Timestamp("delivered_at").Nullable()
			timestamps(t)
			t.Unique("tenant_id", "dedupe_key").Name("payment_outbox_tenant_dedupe_unique")
			t.Index("status", "updated_at").Name("payment_outbox_status_updated_index")
		})},
		{Name: "2026_12_18_000005_create_payment_saved_cards_table", Run: create("payment_saved_cards", func(t *table) {
			t.ID()
			str(t, "tenant_id", 64).Default("")
			str(t, "provider", 64)
			str(t, "customer", 191)
			str(t, "reference", 64)
			str(t, "status", 16)
			t.Text("token").Nullable()
			str(t, "token_hash", 64).Nullable()
			str(t, "last_four", 4).Nullable()
			str(t, "brand", 32).Nullable()
			t.Integer("expiry_month").Nullable()
			t.Integer("expiry_year").Nullable()
			t.flag("is_default", false)
			timestamps(t)
			t.Unique("tenant_id", "reference").Name("payment_cards_tenant_reference_unique")
			t.Index("tenant_id", "provider", "customer").Name("payment_cards_tenant_customer_index")
			t.Index("tenant_id", "provider", "token_hash").Name("payment_cards_tenant_token_index")
		})},
		{Name: "2026_12_18_000006_create_payment_payouts_table", Run: create("payment_payouts", func(t *table) {
			t.ID()
			str(t, "tenant_id", 64).Default("")
			str(t, "provider", 64)
			str(t, "reference", 64)
			str(t, "idempotency_key", 191)
			t.BigInteger("amount_minor")
			str(t, "currency", 3)
			str(t, "method", 32)
			t.Text("destination")
			str(t, "destination_hint", 64).Nullable()
			str(t, "status", 16)
			t.String("provider_reference").Nullable()
			t.Text("raw").Nullable()
			t.Text("last_error").Nullable()
			t.Timestamp("completed_at").Nullable()
			timestamps(t)
			t.Unique("tenant_id", "reference").Name("payment_payouts_tenant_reference_unique")
			t.Unique("tenant_id", "idempotency_key").Name("payment_payouts_tenant_idempotency_unique")
			t.Index("status", "updated_at").Name("payment_payouts_status_updated_index")
		})},
		{Name: "2026_12_19_000001_add_multi_currency_columns", Run: addMultiCurrencyColumns},
		{Name: "2026_12_19_000002_create_payment_fx_quotes_table", Run: create("payment_fx_quotes", func(t *table) {
			t.ID()
			str(t, "tenant_id", 64).Default("")
			str(t, "reference", 32)
			t.BigInteger("intent_id")
			t.Integer("generation").Default(number(1))
			t.BigInteger("base_minor")
			str(t, "base_currency", 3)
			str(t, "presentment_currency", 3)
			str(t, "rate", 64)
			str(t, "per", 64)
			str(t, "rate_date", 10).Nullable()
			str(t, "rate_provider", 64)
			str(t, "rounding", 16)
			t.Integer("markup_bps").Default(number(0))
			t.Timestamp("expires_at")
			timestamps(t)
			t.Unique("tenant_id", "reference").Name("payment_fx_quotes_tenant_reference_unique")
			t.Unique("tenant_id", "intent_id", "presentment_currency", "generation").Name("payment_fx_quotes_intent_currency_unique")
		})},
		{Name: "2026_12_19_000003_create_payment_provider_customers_table", Run: create("payment_provider_customers", func(t *table) {
			t.ID()
			str(t, "tenant_id", 64).Default("")
			str(t, "provider", 64)
			str(t, "customer", 191)
			str(t, "provider_customer_id", 191)
			timestamps(t)
			t.Unique("tenant_id", "provider", "customer").Name("payment_provider_customers_unique")
		})},
		{Name: "2026_12_19_000004_create_payment_routing_rules_table", Run: create("payment_routing_rules", func(t *table) {
			t.ID()
			str(t, "tenant_id", 64).Default("")
			str(t, "rule_id", 64)
			t.Integer("position").Default(number(0))
			t.BigInteger("priority").Default(number(0))
			t.flag("enabled", true)
			t.flag("locked", false)
			t.Text("body")
			t.Integer("version").Default(number(1))
			str(t, "updated_by", 191).Nullable()
			timestamps(t)
			t.Unique("tenant_id", "rule_id").Name("payment_routing_rules_tenant_rule_unique")
			t.Index("tenant_id", "enabled").Name("payment_routing_rules_tenant_enabled_index")
		})},
	}
}

// Central is the central database's migrations: the same set as [All].
func Central() []db.Migration { return All() }

// Tenant is each tenant database's migrations (database-per-tenant isolation): the same set as
// [All]; on a tenant's database, run it with ctx carrying that tenant ([WithTenant]) so the rows
// already there become the tenant's.
func Tenant() []db.Migration { return All() }

// SettingsTable is the spatie/laravel-settings `settings` table, for the settings reader.
func SettingsTable() []db.Migration {
	return []db.Migration{{Name: "2019_12_31_000001_create_settings_table", Run: create("settings", func(t *table) {
		t.ID()
		t.String("group")
		t.String("name")
		t.flag("locked", false)
		t.JSON("payload")
		timestamps(t)
		t.Unique("group", "name")
	})}}
}

var legacyTables = []string{"payment_transactions", "payment_refunds", "payment_webhook_receipts"}

type tenantKey struct{}

// WithTenant marks ctx as migrating tenant id's own database: rows written before tenant ids
// existed become the tenant's.
func WithTenant(ctx context.Context, id string) context.Context {
	return context.WithValue(ctx, tenantKey{}, id)
}

func renameTenantKey(ctx context.Context) error {
	for _, name := range legacyTables {
		if err := alter(ctx, name, func(t *table) { t.RenameColumn("tenant_key", "tenant_id") }); err != nil {
			return err
		}
	}
	if tenant, ok := ctx.Value(tenantKey{}).(string); ok && tenant != "" {
		for _, name := range legacyTables {
			if _, err := db.Table(name).Where("tenant_id", "=", "").Update(ctx, db.Values{"tenant_id": tenant}); err != nil {
				return err
			}
		}
	}
	return nil
}

func addRoutingColumns(ctx context.Context) error {
	if err := alter(ctx, "payment_transactions", func(t *table) {
		t.BigInteger("intent_id").Nullable()
		str(t, "collector", 16).Default("")
		str(t, "beneficiary_id", 64).Default("")
		str(t, "mirror_of", 64).Nullable()
		t.flag("needs_review", false)
		t.Text("review_reason").Nullable()
		t.BigInteger("paid_minor").Nullable()
		t.Index("tenant_id", "intent_id").Name("payment_tx_tenant_intent_index")
		t.Index("beneficiary_id").Name("payment_tx_beneficiary_index")
	}); err != nil {
		return err
	}
	if err := alter(ctx, "payment_transaction_events", func(t *table) {
		str(t, "tenant_id", 64).Default("")
	}); err != nil {
		return err
	}
	if _, err := db.Exec(ctx, "UPDATE payment_transaction_events SET tenant_id = COALESCE((SELECT t.tenant_id FROM "+
		"payment_transactions t WHERE t.id = payment_transaction_events.payment_transaction_id), '')"); err != nil {
		return err
	}
	return alter(ctx, "payment_webhook_receipts", func(t *table) {
		t.Timestamp("claimed_at").Nullable()
		str(t, "format", 64).Nullable()
	})
}

func addMultiCurrencyColumns(ctx context.Context) error {
	steps := []struct {
		name   string
		define func(t *table)
	}{
		{"payment_intents", func(t *table) {
			t.Text("routing_decision").Nullable()
			str(t, "rules_hash", 64).Nullable()
			str(t, "country", 2).Nullable()
			t.Text("context").Nullable()
		}},
		{"payment_transactions", func(t *table) {
			t.BigInteger("fx_quote_id").Nullable()
			t.BigInteger("base_amount_minor").Nullable()
			str(t, "base_currency", 3).Nullable()
			str(t, "routing_rule", 64).Nullable()
			t.BigInteger("settled_minor").Nullable()
			str(t, "settled_currency", 3).Nullable()
			str(t, "payer_country", 2).Nullable()
			t.BigInteger("customer_paid_minor").Nullable()
			str(t, "customer_paid_currency", 3).Nullable()
			t.Timestamp("completion_requested_at").Nullable()
		}},
		{"payment_refunds", func(t *table) { t.BigInteger("base_amount_minor").Nullable() }},
		{"payment_saved_cards", func(t *table) {
			str(t, "provider_customer", 191).Nullable()
			str(t, "kind", 16).Default("card")
		}},
	}
	for _, s := range steps {
		if err := alter(ctx, s.name, s.define); err != nil {
			return err
		}
	}
	return nil
}
