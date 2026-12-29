"""egypay's database on Django's own connection.

egypay runs its queries on the DB-API connection Django opened for an alias, so its writes join
Django's transactions: inside ``transaction.atomic()`` egypay's transactions become savepoints of
yours, and the work egypay does after a commit (delivering events) waits for
``transaction.on_commit``. Outside an atomic block egypay begins and commits its own transactions
on that connection.
"""

from __future__ import annotations

from typing import Any

from django.core.exceptions import ImproperlyConfigured
from django.db import connections, transaction
from django.db.backends.base.base import BaseDatabaseWrapper
from egypay.db.database import Database, Engine

__all__ = ["VENDORS", "connection_database", "django_database", "engine_of", "utc_session"]

VENDORS: dict[str, Engine] = {"sqlite": "sqlite", "mysql": "mysql", "postgresql": "postgres"}
"""egypay's engine for each Django database vendor it supports."""


def engine_of(connection: BaseDatabaseWrapper) -> Engine:
    """egypay's engine for a Django connection (ImproperlyConfigured for other vendors)."""
    engine = VENDORS.get(connection.vendor)
    if engine is None:
        raise ImproperlyConfigured(
            f"egypay does not support the {connection.vendor!r} database of alias {connection.alias!r} "
            "(use SQLite, MySQL/MariaDB or PostgreSQL)"
        )
    return engine


_UTC_MARK = "_egypay_utc_session"


def utc_session(connection: BaseDatabaseWrapper) -> None:
    """Set the MySQL session time zone of connection's current DB-API connection to UTC, once per
    DB-API connection (egypay stores UTC timestamps, as every egypay port's MySQL session does)."""
    raw = connection.connection
    if connection.vendor != "mysql" or raw is None or getattr(connection, _UTC_MARK, None) is raw:
        return
    with connection.cursor() as cursor:
        cursor.execute("SET time_zone = '+00:00'")
    setattr(connection, _UTC_MARK, raw)


def django_database(alias: str = "default", *, mysql_utc: bool = True) -> Database:
    """egypay's database on Django's connection for alias (the connection of the calling thread,
    opened on first use). With mysql_utc, a MySQL session is switched to UTC before egypay's first
    query on it."""
    engine = engine_of(connections[alias])

    def raw() -> Any:
        connection = connections[alias]
        connection.ensure_connection()
        if mysql_utc and engine == "mysql":
            utc_session(connection)
        return connection.connection

    def on_commit(callback: Any) -> None:
        transaction.on_commit(callback, using=alias)

    def in_transaction() -> bool:
        return bool(connections[alias].in_atomic_block)

    return Database.external(engine, raw, on_commit=on_commit, in_transaction=in_transaction)


def connection_database(connection: BaseDatabaseWrapper) -> Database:
    """egypay's database on one given Django connection object (a migration's schema editor)."""
    engine = engine_of(connection)

    def raw() -> Any:
        connection.ensure_connection()
        utc_session(connection)
        return connection.connection

    def on_commit(callback: Any) -> None:
        transaction.on_commit(callback, using=connection.alias)

    return Database.external(
        engine, raw, on_commit=on_commit, in_transaction=lambda: bool(connection.in_atomic_block)
    )
