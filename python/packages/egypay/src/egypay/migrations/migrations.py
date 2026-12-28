"""egypay's tables.

The migration names and the resulting tables, columns and indexes are the same as every other
egypay implementation's (spec/schema.yaml and the db.schema vectors), so applications in different
languages can share one database: a database migrated by one implementation is up to date for the
others.

Each migration is a list of SQL statements for an engine (:attr:`Migration.statements`), so an
application framework can run the same DDL itself (:func:`migration_statements`,
:func:`schema_sql`); :func:`egypay.migrations.migrate` runs and records them.
"""

from __future__ import annotations

from collections.abc import Callable, Sequence
from dataclasses import dataclass
from typing import Any, NamedTuple

from egypay.db.database import Database
from egypay.migrations.blueprint import Blueprint, alter_sql, create_sql, quote
from egypay.migrations.dialect import Dialect


@dataclass(frozen=True)
class MigrationContext:
    """What a migration runs with."""

    dialect: Dialect
    """The database engine."""
    tenant: str | None = None
    """The tenant whose own database this is (database-per-tenant), or None."""


class Statement(NamedTuple):
    """One SQL statement of a migration, with ``?`` placeholders for its params."""

    sql: str
    params: tuple[Any, ...] = ()


@dataclass(frozen=True)
class Migration:
    """A named schema change, run once and recorded in the `migrations` table."""

    name: str
    """The unique name; names sort in the order the migrations run."""
    statements: Callable[[MigrationContext], list[Statement]]
    """The statements the change runs on an engine, in order."""

    def run(self, db: Database, ctx: MigrationContext) -> None:
        """Applies the change on db (inside the migration's transaction)."""
        for s in self.statements(ctx):
            db.execute(s.sql, s.params)


def _plain(statements: list[str]) -> list[Statement]:
    return [Statement(sql) for sql in statements]


def _create(
    name: str, define: Callable[[Blueprint], object]
) -> Callable[[MigrationContext], list[Statement]]:
    def statements(ctx: MigrationContext) -> list[Statement]:
        t = Blueprint(ctx.dialect)
        define(t)
        return _plain(create_sql(name, t))

    return statements


def _alter(ctx: MigrationContext, name: str, define: Callable[[Blueprint], object]) -> list[Statement]:
    t = Blueprint(ctx.dialect)
    define(t)
    return _plain(alter_sql(name, t))


_TIMESTAMPS_7 = (
    "authorized_at",
    "paid_at",
    "failed_at",
    "refunded_at",
    "voided_at",
    "expired_at",
    "cancelled_at",
)


def _payment_transactions(t: Blueprint) -> None:
    t.id()
    t.string("tenant_key", 64).default("")
    t.string("provider", 64)
    t.string("driver", 64)
    t.string("reference", 64)
    t.string("provider_reference").nullable()
    t.string("transaction_id").nullable()
    t.string("idempotency_key").nullable()
    t.string("fingerprint", 64).nullable()
    t.big_integer("amount_minor")
    t.big_integer("refunded_minor").default_number(0)
    t.string("currency", 3)
    t.string("status", 32)
    t.string("raw_status").nullable()
    t.string("method").nullable()
    t.string("description").nullable()
    t.text("action").nullable()
    t.text("customer").nullable()
    t.text("metadata").nullable()
    t.text("raw_request").nullable()
    t.text("raw_response").nullable()
    t.text("last_error").nullable()
    for c in _TIMESTAMPS_7:
        t.timestamp(c).nullable()
    t.timestamps()
    t.unique("payment_tx_tenant_reference_unique", "tenant_key", "reference")
    t.unique("payment_tx_tenant_idempotency_unique", "tenant_key", "idempotency_key")
    t.index("payment_tx_tenant_provider_ref_index", "tenant_key", "provider", "provider_reference")
    t.index("payment_tx_tenant_provider_txn_index", "tenant_key", "provider", "transaction_id")
    t.index("payment_tx_status_created_index", "status", "created_at")


def _payment_transaction_events(t: Blueprint) -> None:
    t.id()
    t.big_integer("payment_transaction_id")
    t.string("from_status", 32).nullable()
    t.string("to_status", 32)
    t.string("source", 32)
    t.string("raw_status").nullable()
    t.text("note").nullable()
    t.text("payload").nullable()
    t.timestamp("created_at").nullable()
    t.index("payment_tx_events_tx_index", "payment_transaction_id")


def _payment_refunds(t: Blueprint) -> None:
    t.id()
    t.big_integer("payment_transaction_id")
    t.string("tenant_key", 64).default("")
    t.string("refund_reference", 64)
    t.string("idempotency_key").nullable()
    t.big_integer("amount_minor")
    t.string("currency", 3)
    t.string("status", 32)
    t.string("reason").nullable()
    t.string("provider_id").nullable()
    t.text("raw").nullable()
    t.text("last_error").nullable()
    t.timestamps()
    t.index("payment_refunds_tx_index", "payment_transaction_id")
    t.unique("payment_refunds_tenant_reference_unique", "tenant_key", "refund_reference")
    t.unique("payment_refunds_tx_idempotency_unique", "payment_transaction_id", "idempotency_key")


def _payment_webhook_receipts(t: Blueprint) -> None:
    t.id()
    t.string("tenant_key", 64).default("")
    t.string("provider", 64)
    t.string("event_key", 191)
    t.string("status", 32)
    t.string("reference").nullable()
    t.integer("attempts").default_number(0)
    t.text("event")
    t.text("last_error").nullable()
    t.timestamp("processed_at").nullable()
    t.timestamps()
    t.unique("payment_webhooks_provider_tenant_event_unique", "provider", "tenant_key", "event_key")
    t.index("payment_webhooks_status_updated_index", "status", "updated_at")


def _payment_intents(t: Blueprint) -> None:
    t.id()
    t.string("tenant_id", 64).default("")
    t.string("reference", 64)
    t.string("idempotency_key").nullable()
    t.string("fingerprint", 64).nullable()
    t.big_integer("amount_minor")
    t.string("currency", 3)
    t.string("status", 32)
    t.string("description").nullable()
    t.text("customer").nullable()
    t.text("items").nullable()
    t.text("metadata").nullable()
    t.text("options").nullable()
    t.string("beneficiary_id", 64).default("")
    t.big_integer("paid_transaction_id").nullable()
    t.timestamp("paid_at").nullable()
    t.timestamps()
    t.unique("payment_intents_tenant_reference_unique", "tenant_id", "reference")
    t.unique("payment_intents_tenant_idempotency_unique", "tenant_id", "idempotency_key")


def _payment_outbox(t: Blueprint) -> None:
    t.id()
    t.string("tenant_id", 64).default("")
    t.big_integer("payment_transaction_id")
    t.string("kind", 32)
    t.string("dedupe_key", 191)
    t.text("payload")
    t.string("status", 16)
    t.integer("attempts").default_number(0)
    t.text("last_error").nullable()
    t.timestamp("claimed_at").nullable()
    t.timestamp("delivered_at").nullable()
    t.timestamps()
    t.unique("payment_outbox_tenant_dedupe_unique", "tenant_id", "dedupe_key")
    t.index("payment_outbox_status_updated_index", "status", "updated_at")


def _payment_saved_cards(t: Blueprint) -> None:
    t.id()
    t.string("tenant_id", 64).default("")
    t.string("provider", 64)
    t.string("customer", 191)
    t.string("reference", 64)
    t.string("status", 16)
    t.text("token").nullable()
    t.string("token_hash", 64).nullable()
    t.string("last_four", 4).nullable()
    t.string("brand", 32).nullable()
    t.integer("expiry_month").nullable()
    t.integer("expiry_year").nullable()
    t.flag("is_default", False)
    t.timestamps()
    t.unique("payment_cards_tenant_reference_unique", "tenant_id", "reference")
    t.index("payment_cards_tenant_customer_index", "tenant_id", "provider", "customer")
    t.index("payment_cards_tenant_token_index", "tenant_id", "provider", "token_hash")


def _payment_payouts(t: Blueprint) -> None:
    t.id()
    t.string("tenant_id", 64).default("")
    t.string("provider", 64)
    t.string("reference", 64)
    t.string("idempotency_key", 191)
    t.big_integer("amount_minor")
    t.string("currency", 3)
    t.string("method", 32)
    t.text("destination")
    t.string("destination_hint", 64).nullable()
    t.string("status", 16)
    t.string("provider_reference").nullable()
    t.text("raw").nullable()
    t.text("last_error").nullable()
    t.timestamp("completed_at").nullable()
    t.timestamps()
    t.unique("payment_payouts_tenant_reference_unique", "tenant_id", "reference")
    t.unique("payment_payouts_tenant_idempotency_unique", "tenant_id", "idempotency_key")
    t.index("payment_payouts_status_updated_index", "status", "updated_at")


def _payment_fx_quotes(t: Blueprint) -> None:
    t.id()
    t.string("tenant_id", 64).default("")
    t.string("reference", 32)
    t.big_integer("intent_id")
    t.integer("generation").default_number(1)
    t.big_integer("base_minor")
    t.string("base_currency", 3)
    t.string("presentment_currency", 3)
    t.string("rate", 64)
    t.string("per", 64)
    t.string("rate_date", 10).nullable()
    t.string("rate_provider", 64)
    t.string("rounding", 16)
    t.integer("markup_bps").default_number(0)
    t.timestamp("expires_at")
    t.timestamps()
    t.unique("payment_fx_quotes_tenant_reference_unique", "tenant_id", "reference")
    t.unique(
        "payment_fx_quotes_intent_currency_unique",
        "tenant_id",
        "intent_id",
        "presentment_currency",
        "generation",
    )


def _payment_provider_customers(t: Blueprint) -> None:
    t.id()
    t.string("tenant_id", 64).default("")
    t.string("provider", 64)
    t.string("customer", 191)
    t.string("provider_customer_id", 191)
    t.timestamps()
    t.unique("payment_provider_customers_unique", "tenant_id", "provider", "customer")


def _payment_routing_rules(t: Blueprint) -> None:
    t.id()
    t.string("tenant_id", 64).default("")
    t.string("rule_id", 64)
    t.integer("position").default_number(0)
    t.big_integer("priority").default_number(0)
    t.flag("enabled", True)
    t.flag("locked", False)
    t.text("body")
    t.integer("version").default_number(1)
    t.string("updated_by", 191).nullable()
    t.timestamps()
    t.unique("payment_routing_rules_tenant_rule_unique", "tenant_id", "rule_id")
    t.index("payment_routing_rules_tenant_enabled_index", "tenant_id", "enabled")


_LEGACY_TABLES = ("payment_transactions", "payment_refunds", "payment_webhook_receipts")


def _rename_tenant_key(ctx: MigrationContext) -> list[Statement]:
    out: list[Statement] = []
    for name in _LEGACY_TABLES:
        out += _alter(ctx, name, lambda t: t.rename_column("tenant_key", "tenant_id"))
    if ctx.tenant is not None and ctx.tenant != "":
        column = quote(ctx.dialect, "tenant_id")
        for name in _LEGACY_TABLES:
            out.append(
                Statement(
                    f"update {quote(ctx.dialect, name)} set {column} = ? where {column} = ?",
                    (ctx.tenant, ""),
                )
            )
    return out


def _add_routing_columns(ctx: MigrationContext) -> list[Statement]:
    def transactions(t: Blueprint) -> None:
        t.big_integer("intent_id").nullable()
        t.string("collector", 16).default("")
        t.string("beneficiary_id", 64).default("")
        t.string("mirror_of", 64).nullable()
        t.flag("needs_review", False)
        t.text("review_reason").nullable()
        t.big_integer("paid_minor").nullable()
        t.index("payment_tx_tenant_intent_index", "tenant_id", "intent_id")
        t.index("payment_tx_beneficiary_index", "beneficiary_id")

    def receipts(t: Blueprint) -> None:
        t.timestamp("claimed_at").nullable()
        t.string("format", 64).nullable()

    out = _alter(ctx, "payment_transactions", transactions)
    out += _alter(ctx, "payment_transaction_events", lambda t: t.string("tenant_id", 64).default(""))
    out.append(
        Statement(
            "UPDATE payment_transaction_events SET tenant_id = COALESCE((SELECT t.tenant_id FROM "
            "payment_transactions t WHERE t.id = payment_transaction_events.payment_transaction_id), '')"
        )
    )
    out += _alter(ctx, "payment_webhook_receipts", receipts)
    return out


def _add_multi_currency_columns(ctx: MigrationContext) -> list[Statement]:
    def intents(t: Blueprint) -> None:
        t.text("routing_decision").nullable()
        t.string("rules_hash", 64).nullable()
        t.string("country", 2).nullable()
        t.text("context").nullable()

    def transactions(t: Blueprint) -> None:
        t.big_integer("fx_quote_id").nullable()
        t.big_integer("base_amount_minor").nullable()
        t.string("base_currency", 3).nullable()
        t.string("routing_rule", 64).nullable()
        t.big_integer("settled_minor").nullable()
        t.string("settled_currency", 3).nullable()
        t.string("payer_country", 2).nullable()
        t.big_integer("customer_paid_minor").nullable()
        t.string("customer_paid_currency", 3).nullable()
        t.timestamp("completion_requested_at").nullable()

    def cards(t: Blueprint) -> None:
        t.string("provider_customer", 191).nullable()
        t.string("kind", 16).default("card")

    steps: list[tuple[str, Callable[[Blueprint], object]]] = [
        ("payment_intents", intents),
        ("payment_transactions", transactions),
        ("payment_refunds", lambda t: t.big_integer("base_amount_minor").nullable()),
        ("payment_saved_cards", cards),
    ]
    out: list[Statement] = []
    for name, define in steps:
        out += _alter(ctx, name, define)
    return out


_ALL: tuple[Migration, ...] = (
    Migration(
        "2026_01_01_000001_create_payment_transactions_table",
        _create("payment_transactions", _payment_transactions),
    ),
    Migration(
        "2026_01_01_000002_create_payment_transaction_events_table",
        _create("payment_transaction_events", _payment_transaction_events),
    ),
    Migration("2026_01_01_000003_create_payment_refunds_table", _create("payment_refunds", _payment_refunds)),
    Migration(
        "2026_01_01_000004_create_payment_webhook_receipts_table",
        _create("payment_webhook_receipts", _payment_webhook_receipts),
    ),
    Migration("2026_12_18_000001_rename_tenant_key_to_tenant_id", _rename_tenant_key),
    Migration("2026_12_18_000002_add_routing_columns_to_payment_tables", _add_routing_columns),
    Migration("2026_12_18_000003_create_payment_intents_table", _create("payment_intents", _payment_intents)),
    Migration("2026_12_18_000004_create_payment_outbox_table", _create("payment_outbox", _payment_outbox)),
    Migration(
        "2026_12_18_000005_create_payment_saved_cards_table",
        _create("payment_saved_cards", _payment_saved_cards),
    ),
    Migration("2026_12_18_000006_create_payment_payouts_table", _create("payment_payouts", _payment_payouts)),
    Migration("2026_12_19_000001_add_multi_currency_columns", _add_multi_currency_columns),
    Migration(
        "2026_12_19_000002_create_payment_fx_quotes_table", _create("payment_fx_quotes", _payment_fx_quotes)
    ),
    Migration(
        "2026_12_19_000003_create_payment_provider_customers_table",
        _create("payment_provider_customers", _payment_provider_customers),
    ),
    Migration(
        "2026_12_19_000004_create_payment_routing_rules_table",
        _create("payment_routing_rules", _payment_routing_rules),
    ),
)


def all_migrations() -> list[Migration]:
    """Every payment table's migrations, in order."""
    return list(_ALL)


def central_migrations() -> list[Migration]:
    """The central database's migrations: every payment table."""
    return all_migrations()


def tenant_migrations() -> list[Migration]:
    """Each tenant database's migrations (database-per-tenant isolation): the same set as the
    central one. Run it with the `tenant` option so the rows already there become the tenant's."""
    return all_migrations()


def _settings(t: Blueprint) -> None:
    t.id()
    t.string("group")
    t.string("name")
    t.flag("locked", False)
    t.json("payload")
    t.timestamps()
    t.unique("settings_group_name_unique", "group", "name")


def settings_table_migrations() -> list[Migration]:
    """The spatie/laravel-settings `settings` table, for the settings reader."""
    return [Migration("2019_12_31_000001_create_settings_table", _create("settings", _settings))]


def migration_statements(
    migrations: Sequence[Migration], dialect: Dialect, tenant: str | None = None
) -> list[Statement]:
    """Every statement of migrations on an engine, in the given order (each migration's
    statements in its own order). An application framework can run them itself (Django:
    ``RunSQL``, after turning ``?`` into ``%s``); it then records the migrations its own way."""
    ctx = MigrationContext(dialect, tenant)
    out: list[Statement] = []
    for m in migrations:
        out += m.statements(ctx)
    return out


def schema_sql(dialect: Dialect) -> list[str]:
    """The SQL that creates egypay's tables on a fresh database of an engine: the settings table,
    then every payment table, statement by statement (none takes params). Running them in order
    gives exactly the schema the migrations give (spec/schema.yaml)."""
    migrations = sorted(settings_table_migrations() + central_migrations(), key=lambda m: m.name)
    out: list[str] = []
    for s in migration_statements(migrations, dialect):
        assert s.params == (), "a fresh database's DDL takes no params"
        out.append(s.sql)
    return out
