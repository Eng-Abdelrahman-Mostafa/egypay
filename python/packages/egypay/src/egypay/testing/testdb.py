"""Fresh, throwaway databases for tests: SQLite always, MySQL and PostgreSQL when
EGYPAY_TEST_MYSQL_URL / EGYPAY_TEST_POSTGRES_URL name a server (a URL whose database part is
replaced by a new database per call)."""

from __future__ import annotations

import itertools
import os
import secrets
import shutil
import tempfile
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import Path

from egypay.db.database import ENGINES, Database, Engine

__all__ = [
    "ENGINES",
    "Engine",
    "FreshDatabase",
    "fresh_database",
    "open_database",
    "server",
    "with_database_name",
]


@dataclass
class FreshDatabase:
    """A fresh database and the cleanup that drops it."""

    database: Database
    name: str
    """The database's name (the SQLite file's base name)."""
    cleanup: Callable[[], None]
    url: str
    """Where it lives: the server URL with the new database, or the SQLite file path."""


def server(engine: Engine) -> str | None:
    """The server URL of an engine ('' for SQLite), None when the engine is not configured."""
    if engine == "sqlite":
        return ""
    if engine == "mysql":
        return os.environ.get("EGYPAY_TEST_MYSQL_URL") or None
    return os.environ.get("EGYPAY_TEST_POSTGRES_URL") or None


def with_database_name(url: str, name: str) -> str:
    """url with its database replaced by name."""
    q = url.find("?")
    base = url if q < 0 else url[:q]
    query = "" if q < 0 else url[q + 1 :]
    i = base.rfind("/")
    if i < len("postgres://"):
        base += "/"
        i = len(base) - 1
    return base[: i + 1] + name + ("" if query == "" else "?" + query)


def open_database(engine: Engine, target: str) -> Database:
    """An egypay-owned database for an engine (SQLite takes a file path, the others a URL)."""
    if engine == "sqlite":
        return Database.from_url("sqlite:" + target)
    return Database.from_url(target)


_next = itertools.count(1)


def fresh_database(engine: Engine) -> FreshDatabase:
    """A new empty database on engine, and a cleanup that drops it."""
    url = server(engine)
    if url is None:
        raise RuntimeError(f"{engine} is not configured")
    name = f"egypay_py_t{os.getpid()}_{next(_next)}_{secrets.token_hex(3)}"
    if engine == "sqlite":
        directory = tempfile.mkdtemp(prefix="egypay-db-")
        path = str(Path(directory) / f"{name}.sqlite")
        database = open_database("sqlite", path)

        def cleanup_sqlite() -> None:
            database.close()
            shutil.rmtree(directory, ignore_errors=True)

        return FreshDatabase(database, name, cleanup_sqlite, path)
    admin = open_database(engine, url)
    try:
        admin.execute(f"CREATE DATABASE {name}")
    except BaseException:
        admin.close()
        raise
    target = with_database_name(url, name)
    database = open_database(engine, target)

    def cleanup() -> None:
        database.close()
        try:
            admin.execute(f"DROP DATABASE {name}")
        finally:
            admin.close()

    return FreshDatabase(database, name, cleanup, target)
