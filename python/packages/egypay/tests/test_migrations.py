"""The migrations on every configured engine: a fresh run and an upgrade of a 0.1 database (the four
original tables, with rows in them) both end at the golden db.schema snapshot, and the runner
records what it ran the way Laravel does. The DDL an application framework reuses
(``schema_sql``) gives the same schema."""

from __future__ import annotations

import json
from collections.abc import Iterator
from typing import Any

import pytest
from conformance.handlers.schema import read_schema
from conformance.vectors import SPEC
from egypay.db.database import Engine
from egypay.migrations import (
    Migration,
    MigrationError,
    all_migrations,
    central_migrations,
    migrate,
    pending_migrations,
    schema_sql,
    settings_table_migrations,
    tenant_migrations,
)
from egypay.testing.testdb import ENGINES, FreshDatabase, fresh_database, server

MIGRATIONS_0_1 = [
    "2026_01_01_000001_create_payment_transactions_table",
    "2026_01_01_000002_create_payment_transaction_events_table",
    "2026_01_01_000003_create_payment_refunds_table",
    "2026_01_01_000004_create_payment_webhook_receipts_table",
]
"""The migrations egypay 0.1 shipped."""

NOW = "2026-01-01 00:00:00"


def golden(engine: Engine) -> Any:
    suite = json.loads((SPEC / "vectors" / "egypay" / "schema" / f"{engine}.json").read_text("utf-8"))
    return suite["cases"][0]["expected"]


def v01() -> list[Migration]:
    return [m for m in all_migrations() if m.name in MIGRATIONS_0_1]


def insert_payment(db: FreshDatabase, owner: str, reference: str) -> None:
    d = db.database
    d.insert(
        "payment_transactions",
        {
            "tenant_key": owner,
            "provider": "fake",
            "driver": "fake",
            "reference": reference,
            "amount_minor": 25000,
            "refunded_minor": 0,
            "currency": "EGP",
            "status": "pending",
            "metadata": "{}",
            "created_at": NOW,
            "updated_at": NOW,
        },
    )
    row = d.first("SELECT id FROM payment_transactions WHERE reference = ?", [reference])
    assert row is not None
    d.insert(
        "payment_transaction_events",
        {
            "payment_transaction_id": row["id"],
            "to_status": "pending",
            "source": "checkout",
            "created_at": NOW,
        },
    )


def seed01(db: FreshDatabase) -> None:
    insert_payment(db, "", "pay_old_central")
    insert_payment(db, "7", "pay_old_tenant")
    db.database.insert(
        "payment_webhook_receipts",
        {
            "tenant_key": "",
            "provider": "fake",
            "event_key": "evt_old",
            "status": "processed",
            "attempts": 1,
            "event": "{}",
            "created_at": NOW,
            "updated_at": NOW,
        },
    )


def owners(db: FreshDatabase, table: str) -> list[str]:
    return [str(r["tenant_id"]) for r in db.database.query(f"SELECT tenant_id FROM {table} ORDER BY id")]


def batches(db: FreshDatabase) -> dict[str, int]:
    rows = db.database.query(f"SELECT migration, batch FROM {db.database.quote('migrations')} ORDER BY id")
    return {str(r["migration"]): int(r["batch"]) for r in rows}


def _engines() -> list[object]:
    out: list[object] = []
    for engine in ENGINES:
        if server(engine) is None:
            out.append(pytest.param(engine, marks=pytest.mark.skip(reason=f"{engine} not configured")))
        else:
            out.append(engine)
    return out


@pytest.fixture(params=_engines())
def fresh(request: pytest.FixtureRequest) -> Iterator[tuple[Engine, FreshDatabase]]:
    engine: Engine = request.param
    f = fresh_database(engine)
    try:
        yield engine, f
    finally:
        f.cleanup()


def test_central_and_tenant_are_the_same_set_settings_is_separate() -> None:
    def names(migrations: list[Migration]) -> list[str]:
        return [m.name for m in migrations]

    assert names(tenant_migrations()) == names(central_migrations())
    assert len(names(central_migrations())) == 14
    assert names(settings_table_migrations()) == ["2019_12_31_000001_create_settings_table"]


def test_duplicate_or_empty_names_are_refused() -> None:
    m = central_migrations()[0]
    db = fresh_database("sqlite")
    try:
        with pytest.raises(MigrationError, match="two migrations"):
            migrate(db.database, [m, m])
        with pytest.raises(MigrationError, match="no name"):
            migrate(db.database, [Migration("", m.statements)])
    finally:
        db.cleanup()


def test_a_fresh_database_matches_the_golden_snapshot_and_is_up_to_date(
    fresh: tuple[Engine, FreshDatabase],
) -> None:
    engine, db = fresh
    assert len(pending_migrations(db.database, central_migrations())) == 14
    started: list[str] = []
    assert migrate(db.database, settings_table_migrations(), starting=started.append) == 1
    assert started == ["2019_12_31_000001_create_settings_table"]
    assert migrate(db.database, central_migrations()) == 14
    assert read_schema(db.database, engine, db.name) == golden(engine)
    assert pending_migrations(db.database, central_migrations()) == []
    assert migrate(db.database, central_migrations()) == 0
    recorded = batches(db)
    assert recorded["2019_12_31_000001_create_settings_table"] == 1
    assert {recorded[m.name] for m in central_migrations()} == {2}


def test_a_0_1_database_upgrades_to_the_golden_snapshot_with_its_rows(
    fresh: tuple[Engine, FreshDatabase],
) -> None:
    engine, db = fresh
    assert migrate(db.database, v01()) == 4
    seed01(db)
    assert len(pending_migrations(db.database, central_migrations())) == 10

    assert migrate(db.database, settings_table_migrations()) == 1
    assert migrate(db.database, central_migrations()) == 10
    assert read_schema(db.database, engine, db.name) == golden(engine)

    # The events took their payment's owner; central rows stay ''.
    assert owners(db, "payment_transaction_events") == ["", "7"]
    assert owners(db, "payment_transactions") == ["", "7"]
    recorded = batches(db)
    assert recorded[MIGRATIONS_0_1[0]] == 1
    assert recorded["2019_12_31_000001_create_settings_table"] == 2
    assert recorded["2026_12_19_000004_create_payment_routing_rules_table"] == 3


def test_a_tenants_0_1_database_gives_the_tenant_its_unowned_rows(
    fresh: tuple[Engine, FreshDatabase],
) -> None:
    _engine, db = fresh
    migrate(db.database, v01())
    seed01(db)
    migrate(db.database, tenant_migrations(), tenant="9")
    assert owners(db, "payment_transactions") == ["9", "7"]
    assert owners(db, "payment_webhook_receipts") == ["9"]
    assert owners(db, "payment_transaction_events") == ["9", "7"]


def test_schema_sql_run_raw_gives_the_golden_snapshot(fresh: tuple[Engine, FreshDatabase]) -> None:
    engine, db = fresh
    for sql in schema_sql(engine):
        db.database.execute(sql)
    assert read_schema(db.database, engine, db.name) == golden(engine)
