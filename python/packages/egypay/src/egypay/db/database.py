"""egypay's database access: a thin layer over DB-API 2.0 connections (sqlite3, PyMySQL, psycopg 3).

SQL is written with ``?`` placeholders; they become ``%s`` on MySQL and PostgreSQL (a literal
``%`` is escaped for those drivers). Rows come back as dicts.

Two ways to own the connection:

- **egypay-owned** (``Database(engine, connect)`` or ``Database.from_url(url)``): one connection
  per thread, opened lazily by the factory and configured by egypay (autocommit, UTC session time
  zone, SQLite busy timeout and WAL). egypay issues BEGIN/COMMIT itself.
- **application-owned** (``Database.external(engine, connection, on_commit=...)``): the connection
  getter returns the application's DB-API connection for the current thread (Django:
  ``lambda: connections[alias].connection`` after ``ensure_connection()``). egypay never commits a
  transaction it does not own: when the application already has a transaction open (the
  connection is not in autocommit mode or has a transaction open, or the ``in_transaction``
  callable you pass says so, e.g. Django's ``connection.in_atomic_block``), egypay's transactions
  join it with savepoints, and after-commit callbacks are handed to ``on_commit`` (Django:
  ``transaction.on_commit``). Pass both callables with Django.

Transactions are tracked in a context variable (:mod:`egypay.db.context`): code inside one sees
it, provider calls inside one are refused, and a nested ``transaction()`` becomes a savepoint. A
transaction the database cancels (deadlock, lock timeout, busy) runs again from the start, up to
``ATTEMPTS`` times.
"""

from __future__ import annotations

import random
import re
import sqlite3
import threading
import time
import uuid
import weakref
from collections.abc import Callable, Iterator, Mapping, Sequence
from contextlib import contextmanager
from dataclasses import dataclass, field
from datetime import UTC, date, datetime
from decimal import Decimal
from typing import Any, Literal, TypeAlias, TypeVar
from urllib.parse import parse_qs, unquote, urlsplit

from egypay.db.context import (
    TransactionFrame,
    current_transaction,
    outside_transaction,
    run_in_frame,
)
from egypay.gateway.errors import Code, EgypayError, as_error, err_config, err_database
from egypay.gateway.json import JsonNumber, js_number_string

T = TypeVar("T")

Engine: TypeAlias = Literal["sqlite", "mysql", "postgres"]
ENGINES: tuple[Engine, ...] = ("sqlite", "mysql", "postgres")

ATTEMPTS = 8
"""How many times a transaction runs when the database cancels it (deadlock, lock timeout, busy)."""

_retries = 0
_retries_lock = threading.Lock()


def transaction_retries() -> int:
    """How many times, in this process, a transaction ran again because the database cancelled
    it. The lock-order tests read it."""
    return _retries


def _count_retry() -> None:
    global _retries
    with _retries_lock:
        _retries += 1


Failure: TypeAlias = Literal["deadlock", "lock_timeout", "lost_connection", ""]
"""Why the database refused a statement, when it is one egypay treats specially."""

_PG_DEADLOCK = ("40P01", "40001")
_PG_LOCK_TIMEOUT = ("55P03",)
_PG_LOST = ("57P01", "57P02", "57P03", "08006", "08003", "08000", "08001")
_MYSQL_LOST = (2006, 2013, 2055, 4031)


def _failure_one(error: BaseException) -> Failure:
    module = type(error).__module__
    sqlstate = getattr(error, "sqlstate", None)
    if isinstance(sqlstate, str):
        # PostgreSQL SQLSTATEs (psycopg).
        if sqlstate in _PG_DEADLOCK:
            return "deadlock"
        if sqlstate in _PG_LOCK_TIMEOUT:
            return "lock_timeout"
        if sqlstate in _PG_LOST:
            return "lost_connection"
        return ""
    if module.startswith(("pymysql", "MySQLdb", "mysql.connector")):
        errno = error.args[0] if error.args and isinstance(error.args[0], int) else 0
        if errno == 1213:
            return "deadlock"
        if errno == 1205:
            return "lock_timeout"
        if errno in _MYSQL_LOST:
            return "lost_connection"
        return ""
    if module.startswith("psycopg"):
        # A psycopg error without a SQLSTATE comes from the client: the connection broke.
        if type(error).__name__ in ("OperationalError", "InterfaceError"):
            return "lost_connection"
        return ""
    name = getattr(error, "sqlite_errorname", None)
    if isinstance(name, str):
        if name.startswith(("SQLITE_BUSY", "SQLITE_LOCKED")):
            return "lock_timeout"
        return ""
    if isinstance(error, sqlite3.OperationalError) and (
        "database is locked" in str(error) or "database table is locked" in str(error)
    ):
        return "lock_timeout"
    if isinstance(error, ConnectionResetError | BrokenPipeError):
        return "lost_connection"
    return ""


def failure_of(error: object) -> Failure:
    """The kind of failure an error from a driver is (wrapping exceptions are looked through)."""
    current: object = error
    for _ in range(6):
        if not isinstance(current, BaseException):
            return ""
        if isinstance(current, EgypayError):
            current = current.cause
            continue
        failure = _failure_one(current)
        if failure != "":
            return failure
        current = current.__cause__ if current.__cause__ is not None else current.__context__
    return ""


def wrap(error: object) -> EgypayError:
    """A database error as an egypay `database` error (egypay errors pass through)."""
    if isinstance(error, EgypayError):
        return error
    return err_database(error, failure_of(error) != "")


def _retryable(error: object) -> bool:
    if isinstance(error, EgypayError):
        if error.code != Code.DATABASE:
            return False
        if error.retryable:
            return True
        return failure_of(error.cause) in ("deadlock", "lock_timeout")
    return failure_of(error) in ("deadlock", "lock_timeout")


# ---------------------------------------------------------------------------------------------
# SQL text


def convert_placeholders(sql: str, engine: Engine) -> str:
    """SQL written with ``?`` placeholders in the engine's paramstyle.

    On MySQL and PostgreSQL every ``?`` outside quotes and comments becomes ``%s`` and every
    literal ``%`` becomes ``%%`` (the drivers format the whole text). SQLite takes ``?`` as is.
    """
    if engine == "sqlite":
        return sql
    out: list[str] = []
    i = 0
    n = len(sql)
    while i < n:
        c = sql[i]
        if c in ("'", '"', "`"):
            j = i + 1
            while j < n:
                if sql[j] == c:
                    if j + 1 < n and sql[j + 1] == c:
                        j += 2
                        continue
                    break
                if c == "'" and engine == "mysql" and sql[j] == "\\":
                    j += 2
                    continue
                j += 1
            out.append(sql[i : j + 1].replace("%", "%%"))
            i = j + 1
            continue
        if c == "-" and sql.startswith("--", i):
            j = sql.find("\n", i)
            j = n if j == -1 else j
            out.append(sql[i:j].replace("%", "%%"))
            i = j
            continue
        if c == "/" and sql.startswith("/*", i):
            j = sql.find("*/", i + 2)
            j = n if j == -1 else j + 2
            out.append(sql[i:j].replace("%", "%%"))
            i = j
            continue
        if c == "?":
            out.append("%s")
        elif c == "%":
            out.append("%%")
        else:
            out.append(c)
        i += 1
    return "".join(out)


def quote_identifier(engine: Engine, name: str) -> str:
    """A table or column name quoted for the engine (backticks on MySQL, double quotes elsewhere)."""
    if engine == "mysql":
        return "`" + name.replace("`", "``") + "`"
    return '"' + name.replace('"', '""') + '"'


def placeholders(n: int) -> str:
    """`?, ?, ?`: n placeholders for an IN list or a VALUES row."""
    return ", ".join("?" * n)


# ---------------------------------------------------------------------------------------------
# Values


def timestamp_text(at: datetime) -> str:
    """A UTC timestamp as stored: `YYYY-MM-DD HH:MM:SS` (naive datetimes are taken as UTC)."""
    if at.tzinfo is not None:
        at = at.astimezone(UTC)
    return f"{at.year:04d}-{at.month:02d}-{at.day:02d} {at.hour:02d}:{at.minute:02d}:{at.second:02d}"


_TIMESTAMP = re.compile(r"^(\d{4})-(\d{2})-(\d{2})[ T](\d{2}):(\d{2}):(\d{2})(?:\.(\d+))?", re.ASCII)


def to_date(value: Any) -> datetime | None:
    """A stored timestamp (text, or a datetime a driver parsed) as a UTC datetime (milliseconds)."""
    if value is None or value == "" or value == b"":
        return None
    if isinstance(value, datetime):
        # Drivers return zone-less timestamps as naive datetimes: the wall clock is UTC.
        at = value.replace(tzinfo=UTC) if value.tzinfo is None else value.astimezone(UTC)
        return at.replace(microsecond=at.microsecond // 1000 * 1000)
    if isinstance(value, date):
        return datetime(value.year, value.month, value.day, tzinfo=UTC)
    if isinstance(value, bytes | bytearray | memoryview):
        value = bytes(value).decode("utf-8", errors="replace")
    text = str(value).strip()
    match = _TIMESTAMP.match(text)
    if not match:
        try:
            parsed = datetime.fromisoformat(text)
        except ValueError:
            return None
        return parsed.replace(tzinfo=UTC) if parsed.tzinfo is None else parsed.astimezone(UTC)
    ms = int(match.group(7)[:3].ljust(3, "0")) if match.group(7) else 0
    try:
        return datetime(
            int(match.group(1)),
            int(match.group(2)),
            int(match.group(3)),
            int(match.group(4)),
            int(match.group(5)),
            int(match.group(6)),
            ms * 1000,
            tzinfo=UTC,
        )
    except ValueError:
        return None


_INT_TEXT = re.compile(r"-?[0-9]+")


def to_big_int(value: Any) -> int:
    """A stored integer (int, Decimal or decimal text) as an int (0 when it isn't one)."""
    if isinstance(value, bool):
        return 1 if value else 0
    if isinstance(value, int):
        return value
    if isinstance(value, float):
        return int(value)
    if isinstance(value, Decimal):
        return int(value) if value.is_finite() else 0
    if isinstance(value, JsonNumber):
        b = value.to_big_int()
        return 0 if b is None else b
    if isinstance(value, bytes | bytearray | memoryview):
        value = bytes(value).decode("utf-8", errors="replace")
    if isinstance(value, str) and _INT_TEXT.fullmatch(value.strip()):
        return int(value.strip())
    return 0


def to_big_int_or_null(value: Any) -> int | None:
    """A stored integer as an int, or None."""
    return None if value is None else to_big_int(value)


def to_number(value: Any) -> int:
    """A stored integer as an int."""
    return to_big_int(value)


def to_bool(value: Any) -> bool:
    """A stored boolean (True/False, 0/1, '0'/'1')."""
    if isinstance(value, bool):
        return value
    if isinstance(value, int | float | Decimal):
        return value != 0
    if isinstance(value, bytes | bytearray | memoryview):
        value = bytes(value).decode("utf-8", errors="replace")
    if isinstance(value, str):
        return value != "" and value != "0" and value.lower() != "false"
    return False


def to_text(value: Any) -> str | None:
    """A stored string, or None."""
    if value is None:
        return None
    if isinstance(value, str):
        return value
    if isinstance(value, bytes | bytearray | memoryview):
        return bytes(value).decode("utf-8", errors="replace")
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, datetime):
        return timestamp_text(value)
    if isinstance(value, float):
        return js_number_string(value)
    return str(value)


# ---------------------------------------------------------------------------------------------
# Connections


@dataclass
class Result:
    """What a statement did: rows changed, the last inserted id, and the rows it returned."""

    rowcount: int
    lastrowid: int | None
    rows: list[dict[str, Any]] = field(default_factory=list)


class Session:
    """One DB-API connection and how to run egypay's SQL on it."""

    def __init__(self, engine: Engine, raw: Any, owned: bool) -> None:
        self.engine: Engine = engine
        self.raw = raw
        """The DB-API connection."""
        self.owned = owned
        """egypay opened it (and closes it)."""
        self.broken = False

    def run(self, sql: str, params: Sequence[Any] = ()) -> Result:
        """Run one statement written with ``?`` placeholders."""
        text = convert_placeholders(sql, self.engine)
        args = tuple(_bind(self.engine, p) for p in params)
        cursor = self.raw.cursor()
        if self.engine == "postgres" and not self.owned:
            # The application's connection: keep json/jsonb as text on this cursor only.
            _text_json(cursor)
        try:
            cursor.execute(text, args)
            rows: list[dict[str, Any]] = []
            if cursor.description:
                names = [d[0] for d in cursor.description]
                rows = [dict(zip(names, row, strict=False)) for row in cursor.fetchall()]
            rowcount = cursor.rowcount if isinstance(cursor.rowcount, int) else -1
            lastrowid = getattr(cursor, "lastrowid", None)
            return Result(rowcount, lastrowid if isinstance(lastrowid, int) else None, rows)
        except Exception as error:
            if failure_of(error) == "lost_connection":
                self.broken = True
            raise
        finally:
            try:
                cursor.close()
            except Exception:
                pass

    def execute(self, sql: str, params: Sequence[Any] = ()) -> int:
        """Run a statement; the number of rows it changed."""
        return self.run(sql, params).rowcount

    def query(self, sql: str, params: Sequence[Any] = ()) -> list[dict[str, Any]]:
        """The rows of a query, as dicts."""
        return self.run(sql, params).rows

    def first(self, sql: str, params: Sequence[Any] = ()) -> dict[str, Any] | None:
        """The first row of a query, or None."""
        rows = self.query(sql, params)
        return rows[0] if rows else None

    def begin(self, write: bool = True) -> None:
        """Start a transaction (SQLite: BEGIN IMMEDIATE for writes, so writers queue up front)."""
        if self.engine == "sqlite":
            self.execute("BEGIN IMMEDIATE" if write else "BEGIN")
        elif self.engine == "mysql":
            self.execute("START TRANSACTION")
        else:
            self.execute("BEGIN")

    def commit(self) -> None:
        self.execute("COMMIT")

    def rollback(self) -> None:
        self.execute("ROLLBACK")

    def savepoint(self, name: str) -> None:
        self.execute("SAVEPOINT " + name)

    def release_savepoint(self, name: str) -> None:
        self.execute("RELEASE SAVEPOINT " + name)

    def rollback_to_savepoint(self, name: str) -> None:
        self.execute("ROLLBACK TO SAVEPOINT " + name)

    def in_transaction(self) -> bool:
        """Whether the connection has a transaction open (best effort per driver)."""
        return _raw_in_transaction(self.engine, self.raw)

    def close(self) -> None:
        try:
            self.raw.close()
        except Exception:
            pass

    def __del__(self) -> None:
        # The thread that opened an egypay-owned connection ended (a server's worker thread
        # retired): nothing references the session any more, so its connection is closed here.
        if self.owned:
            self.close()


def _bind(engine: Engine, value: Any) -> Any:
    if isinstance(value, datetime):
        return timestamp_text(value)
    if isinstance(value, bool) and engine != "postgres":
        return 1 if value else 0
    if isinstance(value, JsonNumber):
        return value.text
    return value


def _raw_autocommit(engine: Engine, raw: Any) -> bool:
    """Whether the connection is in autocommit mode. A connection that isn't (Django inside
    atomic(), or a connection the application drives itself) has its transactions owned by the
    application, even before its first statement."""
    if engine == "sqlite":
        return getattr(raw, "isolation_level", None) is None
    if engine == "postgres":
        return bool(getattr(raw, "autocommit", True))
    get = getattr(raw, "get_autocommit", None)
    if callable(get):
        return bool(get())
    return bool(getattr(raw, "autocommit_mode", True))


def _raw_in_transaction(engine: Engine, raw: Any) -> bool:
    if engine == "sqlite":
        return bool(getattr(raw, "in_transaction", False))
    if engine == "postgres":
        info = getattr(raw, "info", None)
        status = getattr(info, "transaction_status", None)
        if status is not None:
            return int(status) != 0  # psycopg.pq.TransactionStatus.IDLE
        return False
    server_status = getattr(raw, "server_status", None)
    if isinstance(server_status, int):
        return bool(server_status & 1)  # SERVER_STATUS_IN_TRANS
    return False


def configure_connection(engine: Engine, raw: Any, busy_timeout_ms: int = 5000) -> Any:
    """Configure a connection egypay owns: autocommit (egypay sends BEGIN/COMMIT), the UTC session
    time zone, JSON columns read as text (PostgreSQL), the busy timeout and WAL (SQLite files)."""
    if engine == "sqlite":
        raw.isolation_level = None
        cursor = raw.cursor()
        try:
            cursor.execute(f"PRAGMA busy_timeout = {int(busy_timeout_ms)}")
            cursor.execute("PRAGMA database_list")
            files = [row[2] for row in cursor.fetchall() if row[1] == "main"]
            if files and files[0]:
                cursor.execute("PRAGMA journal_mode = WAL")
                cursor.fetchall()
        finally:
            cursor.close()
    elif engine == "mysql":
        autocommit = getattr(raw, "autocommit", None)
        if callable(autocommit):
            autocommit(True)
        else:
            raw.autocommit = True
        cursor = raw.cursor()
        try:
            cursor.execute("SET time_zone = '+00:00'")
        finally:
            cursor.close()
    else:
        raw.autocommit = True
        _text_json(raw)
        cursor = raw.cursor()
        try:
            cursor.execute("SET TIME ZONE 'UTC'")
        finally:
            cursor.close()
    return raw


def _text_json(raw: Any) -> None:
    """Read PostgreSQL json/jsonb as text, so numbers keep their source text (JsonNumber). raw is
    a psycopg connection or cursor."""
    try:
        from psycopg.types.string import TextLoader
    except ImportError:  # not psycopg
        return
    adapters = getattr(raw, "adapters", None)
    if adapters is not None:
        adapters.register_loader("json", TextLoader)
        adapters.register_loader("jsonb", TextLoader)


def connect_sqlite(path: str, busy_timeout_ms: int = 5000) -> sqlite3.Connection:
    """A SQLite connection egypay owns (file path, or a ``file:`` URI)."""
    raw = sqlite3.connect(
        path,
        timeout=busy_timeout_ms / 1000,
        isolation_level=None,
        check_same_thread=False,
        uri=path.startswith("file:"),
    )
    configure_connection("sqlite", raw, busy_timeout_ms)
    return raw


_FOUND_ROWS = 2  # CLIENT_FOUND_ROWS


def mysql_options(url: str) -> dict[str, Any]:
    """PyMySQL connect() arguments from a ``mysql://user:pass@host:port/db`` URL."""
    u = urlsplit(url)
    database = unquote(u.path.lstrip("/"))
    options: dict[str, Any] = {
        "host": u.hostname or "127.0.0.1",
        "port": u.port or 3306,
        "user": unquote(u.username or ""),
        "password": unquote(u.password or ""),
        "charset": "utf8mb4",
        "autocommit": True,
        # UPDATE counts the rows it matched, as on SQLite and PostgreSQL (and Node's mysql2).
        "client_flag": _FOUND_ROWS,
    }
    if database:
        options["database"] = database
    query = parse_qs(u.query)
    if "charset" in query:
        options["charset"] = query["charset"][0]
    if "unix_socket" in query:
        options["unix_socket"] = query["unix_socket"][0]
    return options


def connect_mysql(url: str) -> Any:
    """A MySQL connection egypay owns (PyMySQL, the `mysql` extra)."""
    try:
        import pymysql
    except ImportError as error:
        raise err_config("MySQL needs PyMySQL: install egypay[mysql]") from error
    raw = pymysql.connect(**mysql_options(url))
    configure_connection("mysql", raw)
    return raw


def connect_postgres(url: str) -> Any:
    """A PostgreSQL connection egypay owns (psycopg 3, the `postgres` extra)."""
    try:
        import psycopg
    except ImportError as error:
        raise err_config("PostgreSQL needs psycopg: install egypay[postgres]") from error
    raw = psycopg.connect(url, autocommit=True)
    configure_connection("postgres", raw)
    return raw


def engine_of_url(url: str) -> Engine:
    """The engine a URL names: mysql://, postgres:// (postgresql://), else SQLite (a path)."""
    scheme = url.split(":", 1)[0].lower() if "://" in url else ""
    if scheme.startswith("mysql") or scheme == "mariadb":
        return "mysql"
    if scheme in ("postgres", "postgresql", "pgsql"):
        return "postgres"
    return "sqlite"


def _sqlite_target(url: str) -> str:
    if url.startswith("sqlite://"):
        return url[len("sqlite://") :]
    if url.startswith("sqlite:"):
        return url[len("sqlite:") :]
    return url


# ---------------------------------------------------------------------------------------------
# The database

Hook: TypeAlias = Callable[[], None]
OnCommit: TypeAlias = Callable[[Hook], None]


def _run_hooks(hooks: list[Hook]) -> None:
    for hook in hooks:
        outside_transaction(hook)


class Database:
    """A database egypay stores its tables in. See the module documentation for the two modes."""

    def __init__(
        self,
        engine: Engine,
        connect: Callable[[], Any] | None = None,
        *,
        connection: Callable[[], Any] | None = None,
        on_commit: OnCommit | None = None,
        in_transaction: Callable[[], bool] | None = None,
        busy_timeout_ms: int = 5000,
    ) -> None:
        if engine not in ENGINES:
            raise err_config(f"egypay does not support the database engine `{engine}`")
        if (connect is None) == (connection is None):
            raise err_config("a Database needs either a connection factory or an application connection")
        self.engine: Engine = engine
        self._connect = connect
        self._external = connection
        self._on_commit = on_commit
        self._app_in_transaction = in_transaction
        self._busy_timeout_ms = busy_timeout_ms
        self._local = threading.local()
        # Weak: a session lives as long as its thread's reference (or a transaction using it), so
        # threads that end do not leave their connections open; close() closes the live ones.
        self._owned: weakref.WeakSet[Session] = weakref.WeakSet()
        self._lock = threading.Lock()
        self._anchor: Any = None
        self._closed = False

    # -- construction -----------------------------------------------------------------------

    @classmethod
    def from_url(cls, url: str, *, busy_timeout_ms: int = 5000) -> Database:
        """An egypay-owned database: ``mysql://…``, ``postgres://…`` (``postgresql://``), or a
        SQLite path (``sqlite:path``, ``path``, ``:memory:``)."""
        engine = engine_of_url(url)
        if engine == "mysql":
            return cls("mysql", lambda: connect_mysql(url))
        if engine == "postgres":
            return cls("postgres", lambda: connect_postgres(url))
        target = _sqlite_target(url)
        anchor: sqlite3.Connection | None = None
        if target in (":memory:", ""):
            # One in-memory database shared by every thread's connection while the anchor lives.
            target = f"file:egypay_mem_{uuid.uuid4().hex}?mode=memory&cache=shared"
            anchor = connect_sqlite(target, busy_timeout_ms)
        db = cls("sqlite", lambda: connect_sqlite(target, busy_timeout_ms), busy_timeout_ms=busy_timeout_ms)
        db._anchor = anchor
        return db

    @classmethod
    def external(
        cls,
        engine: Engine,
        connection: Callable[[], Any],
        *,
        on_commit: OnCommit | None = None,
        in_transaction: Callable[[], bool] | None = None,
    ) -> Database:
        """A database on the application's connection (Django's, for instance)."""
        return cls(engine, connection=connection, on_commit=on_commit, in_transaction=in_transaction)

    def is_external(self) -> bool:
        """Whether the application owns the connections."""
        return self._external is not None

    # -- connections --------------------------------------------------------------------------

    def _frame(self) -> TransactionFrame | None:
        frame = current_transaction()
        while frame is not None:
            if frame.database is self:
                return frame
            frame = frame.parent
        return None

    def _thread_session(self) -> Session:
        if self._external is not None:
            return Session(self.engine, self._external(), owned=False)
        session: Session | None = getattr(self._local, "session", None)
        if session is not None and not session.broken:
            return session
        if session is not None:
            self._discard(session)
        if self._closed:
            raise err_config("the egypay database is closed")
        assert self._connect is not None
        try:
            raw = self._connect()
            configure_connection(self.engine, raw, self._busy_timeout_ms)
        except EgypayError:
            raise
        except Exception as error:
            raise wrap(error) from error
        session = Session(self.engine, raw, owned=True)
        self._local.session = session
        with self._lock:
            self._owned.add(session)
        return session

    def _discard(self, session: Session) -> None:
        if getattr(self._local, "session", None) is session:
            self._local.session = None
        with self._lock:
            self._owned.discard(session)
        session.close()

    def connection(self) -> Session:
        """The connection queries run on now: the current transaction's on this database, or the
        thread's."""
        frame = self._frame()
        if frame is not None:
            session: Session = frame.trx
            return session
        return self._thread_session()

    def in_transaction(self) -> bool:
        """Whether code runs inside a transaction on this database: egypay's, or (application-owned
        connection) one the application has open on this thread's connection."""
        return self._frame() is not None or self._app_transaction()

    def _app_transaction(self) -> bool:
        """Whether the application has a transaction open on this thread's connection (only an
        application-owned database has one egypay did not start)."""
        if self._external is None:
            return False
        return self._app_has_transaction(self._thread_session())

    @contextmanager
    def dedicated(self) -> Iterator[Session]:
        """A connection of its own, outside every frame, closed afterwards (the migration lock
        holder). Only for egypay-owned databases."""
        if self._connect is None:
            raise err_config("a dedicated connection needs an egypay-owned database")
        try:
            raw = self._connect()
            configure_connection(self.engine, raw, self._busy_timeout_ms)
        except EgypayError:
            raise
        except Exception as error:
            raise wrap(error) from error
        session = Session(self.engine, raw, owned=True)
        try:
            yield session
        finally:
            session.close()

    def release(self) -> None:
        """Close this thread's egypay-owned connection (the next query opens a new one)."""
        session: Session | None = getattr(self._local, "session", None)
        if session is not None:
            self._discard(session)

    def close(self) -> None:
        """Close every connection egypay opened."""
        self._closed = True
        with self._lock:
            sessions = list(self._owned)
            self._owned.clear()
        for session in sessions:
            session.close()
        self._local = threading.local()
        if self._anchor is not None:
            self._anchor.close()
            self._anchor = None

    # -- transactions -------------------------------------------------------------------------

    def _app_has_transaction(self, session: Session) -> bool:
        if self._app_in_transaction is not None and self._app_in_transaction():
            return True
        return not _raw_autocommit(self.engine, session.raw) or session.in_transaction()

    def transaction(self, fn: Callable[[], T], *, write: bool = True) -> T:
        """Run fn in a transaction; queries made in fn join it.

        A transaction the database cancels (deadlock, lock timeout, busy) runs again from the
        start, up to ATTEMPTS times; nested, fn runs once as a savepoint and only the outermost
        transaction runs again. Inside the application's transaction (external mode, or
        :meth:`within_transaction`) fn runs in a savepoint and nothing is committed. An error fn
        raises rolls back and comes out as a `database` error (egypay errors as they are).
        """
        outer = self._frame()
        if outer is not None:
            return self._savepoint(outer, fn)
        if self._external is not None:
            session = self._thread_session()
            if self._app_has_transaction(session):
                return self.within_transaction(lambda: self.transaction(fn, write=write))
        attempt = 0
        while True:
            attempt += 1
            hooks: list[Hook] = []
            session = self._thread_session()
            try:
                session.begin(write)
            except Exception as error:
                if session.broken and session.owned:
                    self._discard(session)
                if attempt < ATTEMPTS and _retryable(error):
                    _count_retry()
                    time.sleep((5 * attempt + random.randint(0, 6)) / 1000)
                    continue
                raise wrap(error) from error
            frame = TransactionFrame(
                trx=session, database=self, foreign=False, after_commit=hooks, parent=current_transaction()
            )
            try:
                result = run_in_frame(frame, fn)
                session.commit()
            except Exception as error:
                self._rollback(session)
                if attempt < ATTEMPTS and _retryable(error):
                    _count_retry()
                    time.sleep((5 * attempt + random.randint(0, 6)) / 1000)
                    continue
                raise wrap(error) from error
            except BaseException:
                self._rollback(session)
                raise
            try:
                _run_hooks(hooks)
            except Exception as error:
                raise wrap(error) from error
            return result

    def _rollback(self, session: Session) -> None:
        try:
            session.rollback()
        except Exception:
            session.broken = True
        if session.broken and session.owned:
            self._discard(session)

    def _savepoint(self, outer: TransactionFrame, fn: Callable[[], T]) -> T:
        session: Session = outer.trx
        depth = outer.depth + 1
        name = f"egypay_sp_{depth}"
        try:
            session.savepoint(name)
        except Exception as error:
            raise wrap(error) from error
        frame = TransactionFrame(
            trx=session,
            database=self,
            foreign=outer.foreign,
            after_commit=outer.after_commit,
            parent=current_transaction(),
            depth=depth,
        )
        try:
            result = run_in_frame(frame, fn)
        except BaseException as error:
            try:
                session.rollback_to_savepoint(name)
                session.release_savepoint(name)
            except Exception:
                pass
            if isinstance(error, Exception):
                raise wrap(error) from error
            raise
        try:
            session.release_savepoint(name)
        except Exception as error:
            raise wrap(error) from error
        return result

    def within_transaction(self, fn: Callable[[], T], *, on_commit: OnCommit | None = None) -> T:
        """Run fn inside the application's transaction on this database's connection for this
        thread: egypay's queries join it (nested ``transaction()`` calls are savepoints), provider
        calls are refused inside it, and after-commit callbacks wait until it commits (they never
        run when it rolls back). egypay commits nothing here.

        The callbacks are handed to on_commit (or the database's, e.g. Django's
        ``transaction.on_commit``); without one they run when fn returns if the connection has no
        transaction open any more, else a `config` error says to pass on_commit.
        """
        session = self._thread_session()
        hooks: list[Hook] = []
        frame = TransactionFrame(
            trx=session, database=self, foreign=True, after_commit=hooks, parent=current_transaction()
        )
        result = run_in_frame(frame, fn)
        if hooks:
            register = on_commit if on_commit is not None else self._on_commit
            if register is not None:
                register(lambda: _run_hooks(hooks))
            elif _raw_autocommit(self.engine, session.raw) and not session.in_transaction():
                _run_hooks(hooks)
            else:
                raise err_config(
                    "egypay ran inside an application transaction with after-commit work; "
                    "pass on_commit (Django: transaction.on_commit)"
                )
        return result

    def after_commit(self, cb: Hook) -> None:
        """Run cb after the current transaction on this database commits (now when there is none).
        Outside egypay's transactions, an application transaction open on an application-owned
        connection counts: cb is handed to on_commit as within_transaction does."""
        frame = self._frame()
        if frame is None:
            if self._app_transaction():
                self.within_transaction(lambda: self.after_commit(cb))
                return
            cb()
            return
        frame.after_commit.append(cb)

    # -- statements ---------------------------------------------------------------------------

    def run(self, sql: str, params: Sequence[Any] = ()) -> Result:
        """Run one statement (``?`` placeholders) on the current connection; database errors come
        out as `database` egypay errors."""
        session = self.connection()
        try:
            return session.run(sql, params)
        except Exception as error:
            if session.broken and session.owned and self._frame() is None:
                self._discard(session)
            raise wrap(error) from error

    def query(self, sql: str, params: Sequence[Any] = ()) -> list[dict[str, Any]]:
        """The rows of a query, as dicts."""
        return self.run(sql, params).rows

    def first(self, sql: str, params: Sequence[Any] = ()) -> dict[str, Any] | None:
        """The first row of a query, or None."""
        rows = self.run(sql, params).rows
        return rows[0] if rows else None

    def scalar(self, sql: str, params: Sequence[Any] = ()) -> Any:
        """The first column of the first row, or None."""
        row = self.first(sql, params)
        return None if row is None else next(iter(row.values()), None)

    def execute(self, sql: str, params: Sequence[Any] = ()) -> int:
        """Run a statement; the number of rows it changed."""
        return self.run(sql, params).rowcount

    def quote(self, name: str) -> str:
        """A table or column name quoted for this engine."""
        return quote_identifier(self.engine, name)

    def _insert_sql(
        self, table: str, values: Mapping[str, Any], verb: str = "INSERT"
    ) -> tuple[str, list[Any]]:
        prepared = self.prepare(values)
        columns = list(prepared)
        if not columns:
            body = " () VALUES ()" if self.engine == "mysql" else " DEFAULT VALUES"
            return f"{verb} INTO {self.quote(table)}{body}", []
        names = ", ".join(self.quote(c) for c in columns)
        sql = f"{verb} INTO {self.quote(table)} ({names}) VALUES ({placeholders(len(columns))})"
        return sql, [prepared[c] for c in columns]

    def insert(self, table: str, values: Mapping[str, Any]) -> int:
        """Insert a row; the number of rows inserted."""
        sql, params = self._insert_sql(table, values)
        return self.execute(sql, params)

    def insert_or_ignore(self, table: str, values: Mapping[str, Any]) -> int:
        """Insert a row unless a unique index already holds it; the number of rows inserted."""
        if self.engine == "mysql":
            sql, params = self._insert_sql(table, values, "INSERT IGNORE")
        else:
            sql, params = self._insert_sql(table, values)
            sql += " ON CONFLICT DO NOTHING"
        return max(self.execute(sql, params), 0)

    def insert_get_id(self, table: str, values: Mapping[str, Any]) -> int:
        """Insert a row; its id."""
        sql, params = self._insert_sql(table, values)
        if self.engine == "postgres":
            rows = self.query(sql + " RETURNING " + self.quote("id"), params)
            return to_big_int(rows[0]["id"]) if rows else 0
        result = self.run(sql, params)
        return to_big_int(result.lastrowid)

    def update(self, table: str, values: Mapping[str, Any], where: str, params: Sequence[Any] = ()) -> int:
        """Update the rows where matches (SQL with ``?`` placeholders); the number updated."""
        prepared = self.prepare(values)
        if not prepared:
            return 0
        sets = ", ".join(f"{self.quote(c)} = ?" for c in prepared)
        sql = f"UPDATE {self.quote(table)} SET {sets} WHERE {where}"
        return self.execute(sql, [*prepared.values(), *params])

    def increment(self, table: str, column: str, amount: int, where: str, params: Sequence[Any] = ()) -> int:
        """Add amount to a column of the rows where matches; the number updated."""
        q = self.quote(column)
        return self.execute(f"UPDATE {self.quote(table)} SET {q} = {q} + ? WHERE {where}", [amount, *params])

    def delete(self, table: str, where: str, params: Sequence[Any] = ()) -> int:
        """Delete the rows where matches; the number deleted."""
        return self.execute(f"DELETE FROM {self.quote(table)} WHERE {where}", params)

    def lock_for_update(self, sql: str) -> str:
        """A SELECT locking the rows it reads until the transaction ends (SQLite serializes
        writers, so it is unchanged there)."""
        return sql if self.engine == "sqlite" else sql + " FOR UPDATE"

    def prepare(self, values: Mapping[str, Any]) -> dict[str, Any]:
        """Values as the engine stores them (timestamps as UTC text, booleans as the engine's)."""
        return {key: self.value(value) for key, value in values.items()}

    def value(self, value: Any) -> Any:
        """One value as the engine stores it."""
        if isinstance(value, datetime):
            return timestamp_text(value)
        if isinstance(value, bool) and self.engine != "postgres":
            return 1 if value else 0
        return value


__all__ = [
    "ATTEMPTS",
    "ENGINES",
    "Database",
    "Engine",
    "Failure",
    "Hook",
    "OnCommit",
    "Result",
    "Session",
    "as_error",
    "configure_connection",
    "connect_mysql",
    "connect_postgres",
    "connect_sqlite",
    "convert_placeholders",
    "engine_of_url",
    "failure_of",
    "mysql_options",
    "placeholders",
    "quote_identifier",
    "timestamp_text",
    "to_big_int",
    "to_big_int_or_null",
    "to_bool",
    "to_date",
    "to_number",
    "to_text",
    "transaction_retries",
    "wrap",
]
