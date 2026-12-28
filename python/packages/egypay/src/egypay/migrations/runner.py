"""Runs migrations and records them in Laravel's `migrations` table (`id`, `migration`, `batch`),
so a database migrated by Laravel or another egypay port is recognised as up to date."""

from __future__ import annotations

from collections.abc import Callable, Iterator, Sequence
from contextlib import contextmanager

from egypay.db.database import Database, Session, to_number
from egypay.migrations.blueprint import Blueprint, create_sql, quote
from egypay.migrations.dialect import Dialect, dialect_of, raw_rows
from egypay.migrations.migrations import Migration, MigrationContext

MIGRATIONS_TABLE = "migrations"
"""The table that records which migrations have run."""

_PG_LOCK = "30506441374066028"
"""The PostgreSQL advisory lock migrations hold: `laravel` in ASCII."""

_HAS_TABLE: dict[Dialect, str] = {
    "postgres": "select count(*) as n from information_schema.tables where table_schema = current_schema() "
    "and table_name = ? and table_type = 'BASE TABLE'",
    "mysql": "select count(*) as n from information_schema.tables where table_schema = database() "
    "and table_name = ? and table_type = 'BASE TABLE'",
    "sqlite": "select count(*) as n from sqlite_master where type = 'table' and name = ?",
}

_MYSQL_LOCK_NAME = "left(concat('laravel_migrations:', database()), 64)"


class MigrationError(RuntimeError):
    """A migration failed (its cause is the database's error), or the run couldn't start."""


def _has_table(db: Database, table: str) -> bool:
    rows = raw_rows(db, _HAS_TABLE[dialect_of(db)], [table])
    return bool(rows) and to_number(next(iter(rows[0].values()), 0)) > 0


def _sorted(migrations: Sequence[Migration]) -> list[Migration]:
    seen: set[str] = set()
    for m in migrations:
        if m.name == "":
            raise MigrationError("a migration has no name")
        if m.name in seen:
            raise MigrationError(f"two migrations are named `{m.name}`")
        seen.add(m.name)
    # Byte order (names are ASCII).
    return sorted(migrations, key=lambda m: m.name.encode("utf-8"))


def _create_table(db: Database) -> None:
    """Creates the migrations table, with Laravel's columns, when it doesn't exist."""

    def create() -> None:
        if _has_table(db, MIGRATIONS_TABLE):
            return
        t = Blueprint(dialect_of(db))
        t.increments("id")
        t.string("migration")
        t.integer("batch")
        for sql in create_sql(MIGRATIONS_TABLE, t):
            db.execute(sql)

    db.transaction(create)


def _ran(db: Database) -> dict[str, int]:
    """The migrations the database has run: name to batch."""
    d = dialect_of(db)
    rows = db.query(
        f"select {quote(d, 'migration')} as m, {quote(d, 'batch')} as b from {quote(d, MIGRATIONS_TABLE)} "
        f"order by {quote(d, 'id')}"
    )
    return {str(row["m"]): to_number(row["b"]) for row in rows}


def _quietly(f: Callable[[], object]) -> None:
    try:
        f()
    except Exception:
        pass


@contextmanager
def _locked(db: Database, dialect: Dialect) -> Iterator[None]:
    """Holds the migration lock so concurrent deployments don't run one migration twice: an
    advisory lock on PostgreSQL and a named lock on MySQL, each held by a transaction on a
    connection of its own. SQLite's write lock is taken per migration instead.

    On an application-owned database (no connection of egypay's own) the session-level forms of
    the same locks are held on the application's connection.
    """
    if dialect == "sqlite":
        yield
        return
    if db.is_external():
        with _session_locked(db.connection(), dialect):
            yield
        return
    with db.dedicated() as holder:
        release = ""
        try:
            holder.begin()
            if dialect == "postgres":
                holder.execute(
                    "select 1 from set_config('idle_in_transaction_session_timeout', '0', true), "
                    f"pg_advisory_xact_lock({_PG_LOCK})"
                )
            else:
                row = holder.first(f"select get_lock({_MYSQL_LOCK_NAME}, 86400) as acquired")
                if row is None or to_number(row["acquired"]) != 1:
                    raise MigrationError("another migrate held the migration lock for a day")
                release = f"select release_lock({_MYSQL_LOCK_NAME})"
        except BaseException:
            _quietly(holder.rollback)
            raise
        try:
            yield
        finally:
            # A failed release never hides the run's own error; the rollback ends the holder's
            # transaction (and the advisory lock with it) and the connection closes afterwards.
            if release != "":
                _quietly(lambda: holder.execute(release))
            _quietly(holder.rollback)


@contextmanager
def _session_locked(session: Session, dialect: Dialect) -> Iterator[None]:
    if dialect == "postgres":
        session.execute(f"select pg_advisory_lock({_PG_LOCK})")
        release = f"select pg_advisory_unlock({_PG_LOCK})"
    else:
        row = session.first(f"select get_lock({_MYSQL_LOCK_NAME}, 86400) as acquired")
        if row is None or to_number(row["acquired"]) != 1:
            raise MigrationError("another migrate held the migration lock for a day")
        release = f"select release_lock({_MYSQL_LOCK_NAME})"
    try:
        yield
    finally:
        _quietly(lambda: session.execute(release))


def migrate(
    db: Database,
    migrations: Sequence[Migration],
    *,
    tenant: str | None = None,
    starting: Callable[[str], None] | None = None,
) -> int:
    """Runs every pending migration of migrations in ascending name order and returns how many
    ran.

    The migrations of one call share one batch number; each runs in a transaction that also
    records it (MySQL commits DDL implicitly, so a failing migration there can leave earlier
    statements applied). A failure stops the run, keeping the migrations before it.

    tenant: the tenant whose own database this is (database-per-tenant): rows written before
    tenant ids existed become the tenant's. starting: called with each migration's name just
    before it runs.
    """
    dialect = dialect_of(db)
    ordered = _sorted(migrations)
    with _locked(db, dialect):
        _create_table(db)
        done = _ran(db)
        batch = max([1, *(b + 1 for b in done.values())])
        ctx = MigrationContext(dialect, tenant)
        table = quote(dialect, MIGRATIONS_TABLE)
        count = 0
        for migration in ordered:
            if migration.name in done:
                continue
            if starting is not None:
                starting(migration.name)
            applied = False

            def step(m: Migration = migration) -> None:
                nonlocal applied
                # Read again under the transaction: on SQLite its write lock is what keeps two
                # processes from running one migration.
                exists = db.first(
                    f"select {quote(dialect, 'id')} from {table} where {quote(dialect, 'migration')} = ?",
                    [m.name],
                )
                if exists is not None:
                    return
                m.run(db, ctx)
                db.insert(MIGRATIONS_TABLE, {"migration": m.name, "batch": batch})
                applied = True

            try:
                db.transaction(step)
            except Exception as error:
                raise MigrationError(f"migration `{migration.name}` failed: {error}") from error
            if applied:
                count += 1
        return count


def pending_migrations(db: Database, migrations: Sequence[Migration]) -> list[str]:
    """The names of migrations the database hasn't run yet, in the order they would run."""
    ordered = _sorted(migrations)
    done = _ran(db) if _has_table(db, MIGRATIONS_TABLE) else {}
    return [m.name for m in ordered if m.name not in done]
