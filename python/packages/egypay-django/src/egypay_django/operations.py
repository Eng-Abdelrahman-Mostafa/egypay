"""The Django migration operation that creates egypay's tables.

egypay's tables are shared by every egypay port (PHP, Node.js, Go, Java, .NET, Rust, Python), so
their DDL is egypay's, not Django's: :class:`RunEgypayMigrations` runs the core's own migrations,
by name, on the migration's connection with the core's runner. The runner records each one in the
Laravel-style ``migrations`` table every port reads, and skips those already recorded there. So:

- on a fresh database, ``manage.py migrate`` creates exactly the tables of the specification
  (``spec/schema.yaml``) for the vendor, plus the ``migrations`` bookkeeping table;
- on a database another port (or ``egypay migrate``) already migrated, it creates nothing and Django
  just records its own migration as applied;
- afterwards, any other port (or ``egypay migrate``) finds nothing to run.

The DDL never runs twice, whichever side migrates first.
"""

from __future__ import annotations

import re
from collections.abc import Sequence
from typing import Any

from django.db import router
from django.db.backends.base.schema import BaseDatabaseSchemaEditor
from django.db.migrations.operations.base import Operation
from django.db.migrations.state import ProjectState
from egypay.db.database import Database, to_number
from egypay.migrations import (
    MIGRATIONS_TABLE,
    Migration,
    central_migrations,
    migrate,
    migration_statements,
    settings_table_migrations,
)
from egypay.migrations.blueprint import quote

from egypay_django.database import connection_database, engine_of

__all__ = ["SETTINGS_MIGRATION", "RunEgypayMigrations", "core_migrations"]

SETTINGS_MIGRATION = "2019_12_31_000001_create_settings_table"
"""The core migration creating the spatie ``settings`` table."""

_CREATES = re.compile(r"_create_([a-z0-9_]+)_table$")


def core_migrations() -> dict[str, Migration]:
    """Every core migration (the settings table's and the payment tables'), by name."""
    return {m.name: m for m in [*settings_table_migrations(), *central_migrations()]}


def _has_table(db: Database, table: str) -> bool:
    if db.engine == "sqlite":
        sql = "select count(*) as n from sqlite_master where type = 'table' and name = ?"
    elif db.engine == "mysql":
        sql = (
            "select count(*) as n from information_schema.tables where table_schema = database() "
            "and table_name = ? and table_type = 'BASE TABLE'"
        )
    else:
        sql = (
            "select count(*) as n from information_schema.tables where table_schema = current_schema() "
            "and table_name = ? and table_type = 'BASE TABLE'"
        )
    return to_number(db.scalar(sql, [table])) > 0


def _recorded(db: Database) -> set[str]:
    if not _has_table(db, MIGRATIONS_TABLE):
        return set()
    column = quote(db.engine, "migration")
    rows = db.query(f"select {column} as m from {quote(db.engine, MIGRATIONS_TABLE)}")
    return {str(row["m"]) for row in rows}


class RunEgypayMigrations(Operation):
    """Runs the named core migrations with egypay's runner (see the module documentation).

    The settings table's migration is skipped when a ``settings`` table already exists under
    another migration's name (an application that already has spatie's table). Like ``RunSQL``,
    it runs on every database the migration is applied to unless a router's ``allow_migrate``
    says no.
    """

    reduces_to_sql = True  # sqlmigrate prints the DDL a fresh database gets
    reversible = True

    def __init__(self, names: Sequence[str], hints: dict[str, Any] | None = None) -> None:
        self.names = list(names)
        self.hints = hints or {}

    def deconstruct(self) -> tuple[str, list[Any], dict[str, Any]]:
        kwargs: dict[str, Any] = {"names": self.names}
        if self.hints:
            kwargs["hints"] = self.hints
        return (self.__class__.__name__, [], kwargs)

    def describe(self) -> str:
        return f"Run egypay's core migrations ({len(self.names)})"

    @property
    def migration_name_fragment(self) -> str:
        return "egypay_core"

    def state_forwards(self, app_label: str, state: ProjectState) -> None:
        pass  # no Django models: the tables are egypay's

    def _migrations(self) -> list[Migration]:
        known = core_migrations()
        unknown = [name for name in self.names if name not in known]
        if unknown:
            raise ValueError("unknown egypay migrations: " + ", ".join(unknown))
        return [known[name] for name in self.names]

    def database_forwards(
        self,
        app_label: str,
        schema_editor: BaseDatabaseSchemaEditor,
        from_state: ProjectState,
        to_state: ProjectState,
    ) -> None:
        connection = schema_editor.connection
        if not router.allow_migrate(connection.alias, app_label, **self.hints):
            return
        migrations = self._migrations()
        if schema_editor.collect_sql:
            # sqlmigrate: the statements the core would run on a fresh database.
            for s in migration_statements(migrations, engine_of(connection)):
                schema_editor.collected_sql.append(s.sql.rstrip(";") + ";")
            return
        db = connection_database(connection)
        if SETTINGS_MIGRATION in self.names and SETTINGS_MIGRATION not in _recorded(db):
            if _has_table(db, "settings"):
                migrations = [m for m in migrations if m.name != SETTINGS_MIGRATION]
        migrate(db, migrations)

    def database_backwards(
        self,
        app_label: str,
        schema_editor: BaseDatabaseSchemaEditor,
        from_state: ProjectState,
        to_state: ProjectState,
    ) -> None:
        connection = schema_editor.connection
        if not router.allow_migrate(connection.alias, app_label, **self.hints):
            return
        if schema_editor.collect_sql:
            return
        db = connection_database(connection)
        recorded = _recorded(db)

        def drop() -> None:
            table = quote(db.engine, MIGRATIONS_TABLE)
            column = quote(db.engine, "migration")
            for name in reversed(self.names):
                if name not in recorded:
                    continue
                created = _CREATES.search(name)
                if created is not None and _has_table(db, created.group(1)):
                    db.execute(f"drop table {quote(db.engine, created.group(1))}")
                db.execute(f"delete from {table} where {column} = ?", [name])

        db.transaction(drop)
