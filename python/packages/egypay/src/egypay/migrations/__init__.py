"""egypay's database migrations and the runner that records them the way Laravel does.

Besides :func:`migrate`, the DDL itself is available per engine (:func:`schema_sql`,
:func:`migration_statements`) for an application framework that runs migrations its own way.
"""

from egypay.migrations.dialect import Dialect, dialect_of
from egypay.migrations.migrations import (
    Migration,
    MigrationContext,
    Statement,
    all_migrations,
    central_migrations,
    migration_statements,
    schema_sql,
    settings_table_migrations,
    tenant_migrations,
)
from egypay.migrations.runner import MIGRATIONS_TABLE, MigrationError, migrate, pending_migrations

__all__ = [
    "MIGRATIONS_TABLE",
    "Dialect",
    "Migration",
    "MigrationContext",
    "MigrationError",
    "Statement",
    "all_migrations",
    "central_migrations",
    "dialect_of",
    "migrate",
    "migration_statements",
    "pending_migrations",
    "schema_sql",
    "settings_table_migrations",
    "tenant_migrations",
]
