"""db.schema: migrate a fresh database and read its catalogue. Engines not configured are skipped.

It also holds the catalogue reader (spec/behaviour/persistence.md, Schema snapshots) the
migration tests use.
"""

from __future__ import annotations

from typing import Any

from egypay.db.database import Database, Engine
from egypay.migrations import central_migrations, migrate, settings_table_migrations
from egypay.migrations.dialect import raw_rows
from egypay.testing.testdb import fresh_database, server

from ..vectors import Case, NotPorted, str_

Cell = str | None
Snapshot = dict[str, dict[str, list[dict[str, Any]]]]


def _cell(v: Any) -> Cell:
    if v is None:
        return None
    if isinstance(v, bytes | bytearray | memoryview):
        return bytes(v).decode("utf-8")
    return str(v)


def _rows(db: Database, sql: str) -> list[list[Cell]]:
    """A query's rows as text cells, in the select list's order (every column aliased c0, c1, ...)."""
    out: list[list[Cell]] = []
    for row in raw_rows(db, sql):
        cells: list[Cell] = []
        i = 0
        while f"c{i}" in row:
            cells.append(_cell(row[f"c{i}"]))
            i += 1
        out.append(cells)
    return out


def _val(s: Cell) -> str:
    return s if s is not None else ""


def snapshot(engine: Engine) -> Snapshot:
    """Migrates a fresh database of engine (the settings table, then the central set) and reads it."""
    fresh = fresh_database(engine)
    try:
        for migrations in (settings_table_migrations(), central_migrations()):
            migrate(fresh.database, migrations)
        return read_schema(fresh.database, engine, fresh.name)
    finally:
        fresh.cleanup()


def read_schema(db: Database, engine: Engine, database: str) -> Snapshot:
    """Every table but `migrations`, by name, as {columns, indexes}."""
    if engine == "sqlite":
        q = "SELECT name AS c0 FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name"
    elif engine == "postgres":
        q = (
            "SELECT CAST(table_name AS TEXT) AS c0 FROM information_schema.tables "
            "WHERE table_schema = 'public' ORDER BY table_name"
        )
    else:
        q = (
            "SELECT CAST(TABLE_NAME AS CHAR) AS c0 FROM information_schema.TABLES "
            f"WHERE TABLE_SCHEMA = '{database}' ORDER BY TABLE_NAME"
        )
    out: Snapshot = {}
    for (t,) in _rows(db, q):
        table = _val(t)
        if table == "migrations":
            continue
        columns: list[dict[str, Any]] = []
        indexes: list[dict[str, Any]] = []
        if engine == "sqlite":
            for r in _rows(
                db,
                'SELECT name AS c0, type AS c1, CAST("notnull" AS TEXT) AS c2, dflt_value AS c3, '
                f"CAST(pk AS TEXT) AS c4 FROM pragma_table_info('{table}') ORDER BY cid",
            ):
                columns.append(
                    {
                        "name": r[0],
                        "type": _val(r[1]).lower(),
                        "nullable": r[2] == "0" and r[4] == "0",
                        "default": r[3],
                        "primary": r[4] != "0",
                    }
                )
            for r in _rows(
                db,
                f"SELECT name AS c0, CAST(\"unique\" AS TEXT) AS c1, origin AS c2 FROM pragma_index_list('{table}') "
                "ORDER BY name",
            ):
                cols = _rows(db, f"SELECT name AS c0 FROM pragma_index_info('{_val(r[0])}') ORDER BY seqno")
                names = [c[0] for c in cols if c[0] is not None]
                name = _val(r[0]) if r[2] == "c" else f"({_val(r[2])})"
                indexes.append({"name": name, "columns": names, "unique": r[1] == "1"})
        elif engine == "postgres":
            for r in _rows(
                db,
                "SELECT CAST(column_name AS TEXT) AS c0, CAST(data_type AS TEXT) AS c1, "
                "CAST(character_maximum_length AS TEXT) AS c2, CAST(numeric_precision AS TEXT) AS c3, "
                "CAST(numeric_scale AS TEXT) AS c4, CAST(is_nullable AS TEXT) AS c5, "
                "CAST(column_default AS TEXT) AS c6 FROM information_schema.columns "
                f"WHERE table_schema = 'public' AND table_name = '{table}' ORDER BY ordinal_position",
            ):
                kind = _val(r[1])
                if r[2] is not None:
                    kind = f"{kind}({r[2]})"
                elif kind == "numeric" and r[3] is not None and r[4] is not None:
                    kind = f"numeric({r[3]},{r[4]})"
                columns.append({"name": r[0], "type": kind, "nullable": r[5] == "YES", "default": r[6]})
            for r in _rows(
                db,
                "SELECT CAST(i.relname AS TEXT) AS c0, CAST(ix.indisunique AS TEXT) AS c1, "
                "CAST(ix.indisprimary AS TEXT) AS c2, array_to_string(ARRAY(SELECT CAST(a.attname AS TEXT) "
                "FROM unnest(ix.indkey) WITH ORDINALITY AS k(attnum, ord) JOIN pg_attribute a "
                "ON a.attrelid = t.oid AND a.attnum = k.attnum ORDER BY k.ord), ',') AS c3 FROM pg_index ix "
                "JOIN pg_class t ON t.oid = ix.indrelid JOIN pg_class i ON i.oid = ix.indexrelid "
                "JOIN pg_namespace n ON n.oid = t.relnamespace "
                f"WHERE n.nspname = 'public' AND t.relname = '{table}' ORDER BY i.relname",
            ):
                indexes.append(
                    {
                        "name": "(primary)" if r[2] == "true" else r[0],
                        "columns": _val(r[3]).split(","),
                        "unique": r[1] == "true",
                    }
                )
        else:
            for r in _rows(
                db,
                "SELECT CAST(COLUMN_NAME AS CHAR) AS c0, CAST(COLUMN_TYPE AS CHAR) AS c1, "
                "CAST(IS_NULLABLE AS CHAR) AS c2, CAST(COLUMN_DEFAULT AS CHAR) AS c3, CAST(EXTRA AS CHAR) AS c4 "
                f"FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = '{database}' AND TABLE_NAME = '{table}' "
                "ORDER BY ORDINAL_POSITION",
            ):
                columns.append(
                    {
                        "name": r[0],
                        "type": r[1],
                        "nullable": r[2] == "YES",
                        "default": r[3],
                        "extra": _val(r[4]),
                    }
                )
            for r in _rows(
                db,
                "SELECT CAST(INDEX_NAME AS CHAR) AS c0, CAST(NON_UNIQUE AS CHAR) AS c1, "
                "CAST(GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX SEPARATOR ',') AS CHAR) AS c2 "
                f"FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = '{database}' AND TABLE_NAME = '{table}' "
                "GROUP BY INDEX_NAME, NON_UNIQUE ORDER BY INDEX_NAME",
            ):
                indexes.append(
                    {
                        "name": "(primary)" if r[0] == "PRIMARY" else r[0],
                        "columns": _val(r[2]).split(","),
                        "unique": r[1] == "0",
                    }
                )
        out[table] = {"columns": columns, "indexes": indexes}
    return out


def _schema(ctx: Any, c: Case) -> Snapshot:
    engine = str_(c.input, "engine")
    if engine not in ("sqlite", "mysql", "postgres"):
        raise ValueError(f"unknown engine `{engine}`")
    e: Engine = engine  # type: ignore[assignment]
    if server(e) is None:
        raise NotPorted(f"{engine} is not configured in this run")
    return snapshot(e)


HANDLERS = {"db.schema": _schema}
