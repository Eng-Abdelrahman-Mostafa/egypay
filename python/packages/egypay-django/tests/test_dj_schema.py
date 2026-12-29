"""``manage.py migrate`` creates exactly the specification's tables (the golden catalogue of
spec/vectors/egypay/schema), recorded so the core's runner (and every other port) finds nothing to
run, and back again."""

from __future__ import annotations

import importlib
import json
import sys
from io import StringIO
from pathlib import Path
from typing import Any

import pytest
from django.core.management import call_command
from django.db import connections
from egypay.db.database import Database
from egypay.migrations import (
    all_migrations,
    migrate,
    pending_migrations,
    settings_table_migrations,
)
from egypay_django.database import connection_database, engine_of
from egypay_django.operations import SETTINGS_MIGRATION

pytestmark = pytest.mark.django_db(transaction=True, databases="__all__")

PYTHON_ROOT = Path(__file__).resolve().parents[3]
REPO_ROOT = PYTHON_ROOT.parent
CORE_TESTS = PYTHON_ROOT / "packages" / "egypay" / "tests"
GOLDENS = REPO_ROOT / "spec" / "vectors" / "egypay" / "schema"


def _reader() -> Any:
    """The core's catalogue reader (packages/egypay/tests/conformance/handlers/schema.py)."""
    if str(CORE_TESTS) not in sys.path:
        sys.path.insert(0, str(CORE_TESTS))
    return importlib.import_module("conformance.handlers.schema").read_schema


def _golden(engine: str) -> dict[str, Any]:
    document = json.loads((GOLDENS / f"{engine}.json").read_text(encoding="utf-8"))
    expected: dict[str, Any] = document["cases"][0]["expected"]
    return expected


def _database(alias: str) -> Database:
    return connection_database(connections[alias])


def _catalogue(alias: str) -> dict[str, Any]:
    connection = connections[alias]
    engine = engine_of(connection)
    snapshot: dict[str, Any] = _reader()(_database(alias), engine, connection.settings_dict["NAME"])
    return snapshot


def test_pinned_migrations_are_the_cores() -> None:
    initial = importlib.import_module("egypay_django.migrations.0001_initial")
    core = [m.name for m in settings_table_migrations() + all_migrations()]
    assert core == initial.CORE_MIGRATIONS


def test_migrate_yields_the_golden_catalogue(alias: str) -> None:
    engine = engine_of(connections[alias])
    golden = _golden(engine)
    catalogue = _catalogue(alias)
    assert {name: catalogue.get(name) for name in golden} == golden
    egypay_tables = {name for name in catalogue if name.startswith("payment_") or name == "settings"}
    assert egypay_tables == set(golden)
    db = _database(alias)
    assert pending_migrations(db, settings_table_migrations() + all_migrations()) == []
    assert migrate(db, settings_table_migrations() + all_migrations()) == 0  # nothing runs twice


def test_migrate_backwards_and_forwards_and_an_existing_settings_table(alias: str) -> None:
    engine = engine_of(connections[alias])
    out = StringIO()
    call_command("migrate", "egypay_django", "zero", database=alias, stdout=out, verbosity=0)
    db = _database(alias)
    catalogue = _catalogue(alias)
    assert not [name for name in catalogue if name.startswith("payment_") or name == "settings"]
    assert pending_migrations(db, all_migrations()) == [m.name for m in all_migrations()]
    # An application that already has spatie's settings table (under another migration name).
    for statement in settings_table_migrations()[0].statements(_context(engine)):
        db.execute(statement.sql, statement.params)
    call_command("migrate", "egypay_django", database=alias, stdout=out, verbosity=0)
    assert {name: _catalogue(alias).get(name) for name in _golden(engine)} == _golden(engine)
    assert SETTINGS_MIGRATION in pending_migrations(db, settings_table_migrations())
    assert pending_migrations(db, all_migrations()) == []


def _context(engine: Any) -> Any:
    from egypay.migrations import MigrationContext

    return MigrationContext(engine)


def test_sqlmigrate_shows_the_cores_ddl(alias: str) -> None:
    out = StringIO()
    call_command("sqlmigrate", "egypay_django", "0001", database=alias, stdout=out)
    sql = out.getvalue().lower()
    assert "create table" in sql and "payment_transactions" in sql and "payment_routing_rules" in sql


def test_no_model_changes_without_a_migration() -> None:
    call_command("makemigrations", "egypay_django", "--check", "--dry-run", stdout=StringIO())
