"""The database engines egypay's migrations write DDL for."""

from __future__ import annotations

from collections.abc import Sequence
from typing import Any, TypeAlias

from egypay.db.database import Database, Engine

Dialect: TypeAlias = Engine
"""The database engines egypay supports: "sqlite", "mysql" or "postgres"."""


def dialect_of(db: Database) -> Dialect:
    """The engine of a database."""
    return db.engine


def raw_rows(db: Database, sql: str, bindings: Sequence[Any] = ()) -> list[dict[str, Any]]:
    """The rows of a raw query (``?`` placeholders) as dicts."""
    return db.query(sql, bindings)
