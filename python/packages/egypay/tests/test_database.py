"""egypay.db.database on SQLite always, and on MySQL / PostgreSQL when EGYPAY_TEST_MYSQL_URL /
EGYPAY_TEST_POSTGRES_URL name a server."""

from __future__ import annotations

import sqlite3
import threading
from collections.abc import Iterator
from datetime import UTC, datetime
from pathlib import Path

import pytest
from egypay.db import (
    ATTEMPTS,
    Database,
    Engine,
    convert_placeholders,
    failure_of,
    in_transaction,
    outside_transaction,
    to_big_int,
    to_bool,
    to_date,
    transaction_retries,
    wrap,
)
from egypay.gateway import Code, DriverConfig, EgypayError, Http, background, err_database
from egypay.testing.testdb import ENGINES, FreshDatabase, fresh_database, server

_AUTO = {
    "sqlite": "INTEGER PRIMARY KEY AUTOINCREMENT",
    "mysql": "BIGINT AUTO_INCREMENT PRIMARY KEY",
    "postgres": "BIGSERIAL PRIMARY KEY",
}
_JSON = {"sqlite": "TEXT", "mysql": "JSON", "postgres": "JSON"}
_TS = {"sqlite": "TEXT", "mysql": "DATETIME", "postgres": "TIMESTAMP"}
_BOOL = {"sqlite": "INTEGER", "mysql": "TINYINT(1)", "postgres": "BOOLEAN"}


def _engines() -> list[object]:
    out: list[object] = []
    for engine in ENGINES:
        if server(engine) is None:
            out.append(pytest.param(engine, marks=pytest.mark.skip(reason=f"{engine} not configured")))
        else:
            out.append(engine)
    return out


@pytest.fixture(params=_engines())
def fresh(request: pytest.FixtureRequest) -> Iterator[FreshDatabase]:
    engine: Engine = request.param
    f = fresh_database(engine)
    db = f.database
    db.execute(
        f"CREATE TABLE items (id {_AUTO[engine]}, k VARCHAR(64) NOT NULL UNIQUE, n BIGINT NOT NULL DEFAULT 0, "
        f"note VARCHAR(255) NULL, at {_TS[engine]} NULL, flag {_BOOL[engine]} NULL, j {_JSON[engine]} NULL)"
    )
    try:
        yield f
    finally:
        f.cleanup()


# -- SQL text --------------------------------------------------------------------------------


def test_placeholders_convert_outside_quotes() -> None:
    assert convert_placeholders("SELECT ? , '?' , \"?\" , `?` -- ?\n /* ? */ ?", "sqlite") == (
        "SELECT ? , '?' , \"?\" , `?` -- ?\n /* ? */ ?"
    )
    assert convert_placeholders("SELECT ?, '?%', x LIKE '10%' AND y = ? -- 5%", "postgres") == (
        "SELECT %s, '?%%', x LIKE '10%%' AND y = %s -- 5%%"
    )
    assert convert_placeholders("SELECT 'it''s ?', ?", "mysql") == "SELECT 'it''s ?', %s"
    assert convert_placeholders("SELECT 5 % 2", "mysql") == "SELECT 5 %% 2"


def test_literal_percent_with_and_without_params(fresh: FreshDatabase) -> None:
    db = fresh.database
    assert db.scalar("SELECT '100%'") == "100%"
    assert db.query("SELECT '50%' AS a, ? AS b", ["x"]) == [{"a": "50%", "b": "x"}]
    db.insert("items", {"k": "a%b", "note": "10% off"})
    assert db.scalar("SELECT note FROM items WHERE k LIKE ?", ["a%"]) == "10% off"
    assert db.scalar("SELECT COUNT(*) FROM items WHERE note LIKE '%off'") in (1, "1")


# -- helpers ---------------------------------------------------------------------------------


def test_insert_update_delete_and_ids(fresh: FreshDatabase) -> None:
    db = fresh.database
    first = db.insert_get_id("items", {"k": "a", "n": 1})
    second = db.insert_get_id("items", {"k": "b", "n": 2})
    assert second > first > 0
    assert db.insert_or_ignore("items", {"k": "a", "n": 9}) == 0
    assert db.insert_or_ignore("items", {"k": "c", "n": 3}) == 1
    assert db.update("items", {"note": "x"}, f"{db.quote('k')} IN ({', '.join('?' * 2)})", ["a", "b"]) == 2
    assert db.increment("items", "n", 10, "k = ?", ["a"]) == 1
    assert to_big_int(db.scalar("SELECT n FROM items WHERE k = ?", ["a"])) == 11
    assert db.delete("items", "k = ?", ["c"]) == 1
    rows = db.query("SELECT k, note FROM items ORDER BY k")
    assert rows == [{"k": "a", "note": "x"}, {"k": "b", "note": "x"}]
    assert db.first("SELECT k FROM items WHERE k = ?", ["zzz"]) is None


def test_values_round_trip(fresh: FreshDatabase) -> None:
    db = fresh.database
    at = datetime(2026, 12, 18, 12, 30, 45, 999_000, tzinfo=UTC)
    db.insert(
        "items",
        {"k": "t", "at": at, "flag": True, "n": 2**62, "j": '{"x": 1.10, "y": 123456789012345678901}'},
    )
    row = db.first("SELECT at, flag, n, j FROM items WHERE k = ?", ["t"])
    assert row is not None
    assert to_date(row["at"]) == datetime(2026, 12, 18, 12, 30, 45, tzinfo=UTC)
    assert to_bool(row["flag"]) is True
    assert to_big_int(row["n"]) == 2**62
    # JSON columns come back as text, numbers as written (MySQL's JSON type normalizes them).
    assert isinstance(row["j"], str)
    if db.engine != "mysql":
        assert row["j"] == '{"x": 1.10, "y": 123456789012345678901}'


def test_postgres_jsonb_is_text() -> None:
    url = server("postgres")
    if url is None:
        pytest.skip("postgres not configured")
    db = Database.from_url(url)
    try:
        row = db.first("""SELECT '{"x": 1.10}'::json AS j, '{"y": 123456789012345678901}'::jsonb AS b""")
        assert row == {"j": '{"x": 1.10}', "b": '{"y": 123456789012345678901}'}
    finally:
        db.close()


def test_lock_for_update_suffix(fresh: FreshDatabase) -> None:
    db = fresh.database
    sql = db.lock_for_update("SELECT * FROM items WHERE k = ?")
    assert sql.endswith("FOR UPDATE") == (db.engine != "sqlite")
    db.insert("items", {"k": "l"})
    assert db.transaction(lambda: db.query(sql, ["l"]))[0]["k"] == "l"


# -- transactions ----------------------------------------------------------------------------


def _count(db: Database) -> int:
    return to_big_int(db.scalar("SELECT COUNT(*) FROM items"))


def test_transaction_commits_and_rolls_back(fresh: FreshDatabase) -> None:
    db = fresh.database
    assert db.transaction(lambda: db.insert("items", {"k": "a"})) == 1
    assert _count(db) == 1

    def boom() -> None:
        db.insert("items", {"k": "b"})
        raise RuntimeError("boom")

    with pytest.raises(EgypayError) as raised:
        db.transaction(boom)
    assert raised.value.code == Code.DATABASE
    assert isinstance(raised.value.__cause__, RuntimeError)
    assert _count(db) == 1

    def egypay_error() -> None:
        raise err_database("kept", False)

    with pytest.raises(EgypayError, match="kept"):
        db.transaction(egypay_error)


def test_nested_transaction_is_a_savepoint(fresh: FreshDatabase) -> None:
    db = fresh.database

    def outer() -> None:
        db.insert("items", {"k": "outer"})

        def inner() -> None:
            db.insert("items", {"k": "inner"})
            raise RuntimeError("inner fails")

        with pytest.raises(EgypayError):
            db.transaction(inner)
        assert db.in_transaction()
        db.transaction(lambda: db.insert("items", {"k": "inner2"}))

    db.transaction(outer)
    assert [r["k"] for r in db.query("SELECT k FROM items ORDER BY k")] == ["inner2", "outer"]


def test_after_commit_runs_after_the_outermost_commit(fresh: FreshDatabase) -> None:
    db = fresh.database
    seen: list[str] = []

    def hook() -> None:
        # Hooks run outside the transaction and see the committed rows.
        seen.append(f"hook in_transaction={in_transaction()} count={_count(db)}")

    def work() -> None:
        db.insert("items", {"k": "a"})
        db.transaction(lambda: db.after_commit(hook))
        seen.append("body done")

    db.transaction(work)
    assert seen == ["body done", "hook in_transaction=False count=1"]

    dropped: list[str] = []

    def rolled_back() -> None:
        db.after_commit(lambda: dropped.append("ran"))
        raise RuntimeError("no")

    with pytest.raises(EgypayError):
        db.transaction(rolled_back)
    assert dropped == []

    now: list[str] = []
    db.after_commit(lambda: now.append("now"))
    assert now == ["now"]


def test_provider_calls_refused_inside_a_transaction(fresh: FreshDatabase) -> None:
    db = fresh.database
    http = Http(DriverConfig("x"))

    def call() -> None:
        http.get(background, "https://example.invalid/", [])

    with pytest.raises(EgypayError) as raised:
        db.transaction(call)
    assert raised.value.code == Code.FRAMEWORK
    assert "inside a database transaction" in str(raised.value)
    assert outside_transaction(lambda: in_transaction()) is False


def test_retries_a_cancelled_transaction(fresh: FreshDatabase) -> None:
    db = fresh.database
    before = transaction_retries()
    attempts: list[int] = []

    def flaky() -> None:
        attempts.append(1)
        db.insert("items", {"k": f"a{len(attempts)}"})
        if len(attempts) < 3:
            raise sqlite3.OperationalError("database is locked")

    db.transaction(flaky)
    assert len(attempts) == 3
    assert transaction_retries() - before == 2
    assert [r["k"] for r in db.query("SELECT k FROM items")] == ["a3"]

    always: list[int] = []

    def never() -> None:
        always.append(1)
        raise sqlite3.OperationalError("database is locked")

    with pytest.raises(EgypayError) as raised:
        db.transaction(never)
    assert len(always) == ATTEMPTS
    assert raised.value.retryable


def test_threads_get_their_own_connections(fresh: FreshDatabase) -> None:
    db = fresh.database
    errors: list[BaseException] = []

    def worker(i: int) -> None:
        try:
            for j in range(5):
                db.transaction(lambda j=j: db.insert("items", {"k": f"t{i}_{j}"}))
        except BaseException as error:  # pragma: no cover - reported below
            errors.append(error)

    threads = [threading.Thread(target=worker, args=(i,)) for i in range(4)]
    for t in threads:
        t.start()
    for t in threads:
        t.join()
    assert errors == []
    assert _count(db) == 20


# -- failure classification ------------------------------------------------------------------


class _PgError(Exception):
    def __init__(self, sqlstate: str) -> None:
        super().__init__(sqlstate)
        self.sqlstate = sqlstate


def test_failure_of() -> None:
    assert failure_of(_PgError("40P01")) == "deadlock"
    assert failure_of(_PgError("40001")) == "deadlock"
    assert failure_of(_PgError("55P03")) == "lock_timeout"
    assert failure_of(_PgError("57P01")) == "lost_connection"
    assert failure_of(_PgError("23505")) == ""
    assert failure_of(sqlite3.OperationalError("database is locked")) == "lock_timeout"
    assert failure_of(ValueError("x")) == ""
    wrapped = RuntimeError("wrapper")
    wrapped.__cause__ = _PgError("40P01")
    assert failure_of(wrapped) == "deadlock"
    assert failure_of(wrap(_PgError("55P03"))) == "lock_timeout"
    assert wrap(_PgError("55P03")).retryable
    assert not wrap(ValueError("x")).retryable
    try:
        import pymysql

        assert failure_of(pymysql.err.OperationalError(1213, "Deadlock")) == "deadlock"
        assert failure_of(pymysql.err.OperationalError(1205, "Lock wait timeout")) == "lock_timeout"
        assert failure_of(pymysql.err.OperationalError(2013, "Lost connection")) == "lost_connection"
        assert failure_of(pymysql.err.IntegrityError(1062, "Duplicate")) == ""
    except ImportError:  # pragma: no cover
        pass


# -- the application's connection ------------------------------------------------------------


def test_external_connection_joins_the_application_transaction(tmp_path: Path) -> None:
    path = str(tmp_path / "app.sqlite")
    app = sqlite3.connect(path, isolation_level=None, check_same_thread=False)
    app.execute("CREATE TABLE items (id INTEGER PRIMARY KEY, k TEXT UNIQUE)")
    pending: list[object] = []
    db = Database.external("sqlite", lambda: app, on_commit=pending.append)
    try:
        # Outside an application transaction egypay owns its transaction (and commits it).
        ran: list[str] = []
        db.transaction(lambda: (db.insert("items", {"k": "own"}), db.after_commit(lambda: ran.append("own"))))
        assert not app.in_transaction
        assert ran == ["own"]

        # Inside one, egypay joins with a savepoint, commits nothing, and hands hooks to on_commit.
        app.execute("BEGIN")
        db.transaction(
            lambda: (db.insert("items", {"k": "joined"}), db.after_commit(lambda: ran.append("joined")))
        )
        assert app.in_transaction
        assert ran == ["own"] and len(pending) == 1
        app.execute("ROLLBACK")
        assert [r[0] for r in app.execute("SELECT k FROM items ORDER BY k")] == ["own"]

        # within_transaction: a foreign frame; nested transactions are savepoints.
        app.execute("BEGIN")
        db.within_transaction(lambda: db.transaction(lambda: db.insert("items", {"k": "within"})))
        assert app.in_transaction
        app.execute("COMMIT")
        assert [r[0] for r in app.execute("SELECT k FROM items ORDER BY k")] == ["own", "within"]

        with pytest.raises(EgypayError), db.dedicated():
            pass
    finally:
        db.close()
        app.close()


def test_external_without_on_commit_refuses_hooks_inside_the_application_transaction(tmp_path: Path) -> None:
    app = sqlite3.connect(str(tmp_path / "app.sqlite"), isolation_level=None, check_same_thread=False)
    app.execute("CREATE TABLE items (id INTEGER PRIMARY KEY, k TEXT)")
    db = Database.external("sqlite", lambda: app)
    try:
        app.execute("BEGIN")
        with pytest.raises(EgypayError) as raised:
            db.within_transaction(lambda: db.after_commit(lambda: None))
        assert raised.value.code == Code.CONFIG
        app.execute("ROLLBACK")
    finally:
        app.close()


def test_memory_database_is_shared_between_threads() -> None:
    db = Database.from_url(":memory:")
    try:
        db.execute("CREATE TABLE t (x INTEGER)")
        t = threading.Thread(target=lambda: db.insert("t", {"x": 1}))
        t.start()
        t.join()
        assert to_big_int(db.scalar("SELECT COUNT(*) FROM t")) == 1
    finally:
        db.close()


def test_update_counts_matched_rows(fresh: FreshDatabase) -> None:
    db = fresh.database
    db.insert("items", {"k": "same", "n": 5})
    assert db.update("items", {"n": 5}, "k = ?", ["same"]) == 1


def _app_connection(engine: Engine, url: str) -> object:
    if engine == "postgres":
        import psycopg

        return psycopg.connect(url, autocommit=False)
    import pymysql
    from egypay.db import mysql_options

    return pymysql.connect(**{**mysql_options(url), "autocommit": False})


def test_external_non_autocommit_connection_is_the_applications(fresh: FreshDatabase) -> None:
    """A connection outside autocommit (Django inside atomic()) belongs to the application even
    before its first statement: egypay joins it and commits nothing."""
    engine = fresh.database.engine
    if engine == "sqlite":
        pytest.skip("covered by the sqlite external tests")
    app = _app_connection(engine, fresh.url)
    db = Database.external(engine, lambda: app)
    try:
        db.transaction(lambda: db.insert("items", {"k": "joined", "j": '{"x": 1.10}'}))
        if engine == "postgres":
            assert db.scalar("SELECT j FROM items WHERE k = ?", ["joined"]) == '{"x": 1.10}'
        with pytest.raises(EgypayError):
            db.transaction(lambda: db.after_commit(lambda: None))
        app.rollback()  # type: ignore[attr-defined]
        assert _count(fresh.database) == 0
    finally:
        app.close()  # type: ignore[attr-defined]


def test_django_atomic(tmp_path: Path) -> None:
    pytest.importorskip("django")
    import django
    from django.conf import settings

    if not settings.configured:
        settings.configure(
            DATABASES={
                "default": {"ENGINE": "django.db.backends.sqlite3", "NAME": str(tmp_path / "dj.sqlite")}
            },
            USE_TZ=True,
        )
        django.setup()
    from django.db import connection, transaction

    connection.ensure_connection()
    with connection.cursor() as c:
        c.execute("CREATE TABLE items (id INTEGER PRIMARY KEY, k TEXT UNIQUE)")

    def raw() -> object:
        connection.ensure_connection()
        return connection.connection

    db = Database.external(
        "sqlite", raw, on_commit=transaction.on_commit, in_transaction=lambda: connection.in_atomic_block
    )
    ran: list[str] = []

    def keys() -> list[str]:
        with connection.cursor() as c:
            c.execute("SELECT k FROM items ORDER BY k")
            return [r[0] for r in c.fetchall()]

    # Rolled back by the application: nothing stays, no hook runs.
    with pytest.raises(RuntimeError), transaction.atomic():
        db.transaction(lambda: (db.insert("items", {"k": "a"}), db.after_commit(lambda: ran.append("a"))))
        raise RuntimeError("app fails")
    assert keys() == [] and ran == []

    # Committed by the application: the hook runs after its commit.
    with transaction.atomic():
        db.transaction(lambda: (db.insert("items", {"k": "b"}), db.after_commit(lambda: ran.append("b"))))
        assert ran == []
    assert keys() == ["b"] and ran == ["b"]

    # Outside atomic() egypay owns the transaction.
    db.transaction(lambda: (db.insert("items", {"k": "c"}), db.after_commit(lambda: ran.append("c"))))
    assert keys() == ["b", "c"] and ran == ["b", "c"]
    connection.close()
