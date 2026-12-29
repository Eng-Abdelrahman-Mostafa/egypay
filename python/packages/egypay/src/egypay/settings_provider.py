"""Settings read from a spatie/laravel-settings table, and the credentials resolver over them."""

from __future__ import annotations

import re
from typing import TYPE_CHECKING, Any, Literal, TypeAlias

from egypay.db.database import Database, to_number, to_text
from egypay.gateway.config import DriverConfig
from egypay.gateway.ctx import Ctx
from egypay.gateway.errors import err_config, err_not_found
from egypay.gateway.json import decode_json, encode_json
from egypay.gateway.scope import CENTRAL_OWNER, Owner
from egypay.settings.credentials import Credentials, Provider, Value, Values

if TYPE_CHECKING:
    from egypay.config import Config
    from egypay.storage import TenantDatabases

TenantRows: TypeAlias = Literal["auto", "tenant_database", "central_table"]
"""Where DatabaseSettings keeps a tenant's rows:

- ``auto``: ``tenant_database`` when the settings were given TenantDatabases that return a database
  for the tenant, ``central_table`` otherwise;
- ``tenant_database``: the ``settings`` table of the tenant's own database, under the plain group
  name (stancl/tenancy + spatie/laravel-settings);
- ``central_table``: the central table, under the group name made from the tenant template
  (``tenant:{tenant}:{group}`` by default).
"""

_TABLE_NAME = re.compile(r"[A-Za-z0-9_.]+")


class DatabaseSettings:
    """Setting values in a spatie/laravel-settings table: one row per property (`group`, `name`,
    `locked`, `payload`), `payload` holding the JSON-encoded value as spatie writes it. Central
    values are the rows of the group in the central database. A tenant's values are, per
    TenantRows, the rows of the group in its own database or the rows of group
    `tenant:<id>:<group>` in the central table. A row's `locked` makes a central value final for
    tenants.

    An application migrated from PHP keeps using its table; a new one can create it with the
    settings table migrations.
    """

    def __init__(self) -> None:
        self._table = "settings"
        self._conn: Database | None = None
        self._tenants: TenantDatabases | None = None
        self._tenant_rows: TenantRows = "auto"
        self._tenant_group = "tenant:{tenant}:{group}"

    def table(self, table: str) -> DatabaseSettings:
        """Read another table (letters, digits, `_` and `.`); raises on an invalid name."""
        if not _TABLE_NAME.fullmatch(table):
            raise ValueError("invalid settings table name `" + table + "`")
        self._table = table
        return self

    def connection(self, conn: Database) -> DatabaseSettings:
        """Read central rows (and central-table tenant rows) on conn instead of the caller's
        connection."""
        self._conn = conn
        return self

    def tenant_databases(self, tenants: TenantDatabases) -> DatabaseSettings:
        """Each tenant's own database (database-per-tenant isolation); with `auto` a tenant it
        returns a database for keeps its rows there."""
        self._tenants = tenants
        return self

    def tenant_rows(self, rows: TenantRows) -> DatabaseSettings:
        """Where tenants' rows are."""
        self._tenant_rows = rows
        return self

    def tenant_group(self, template: str) -> DatabaseSettings:
        """The group name of a tenant's rows in the central table; {tenant} and {group} are
        replaced. Default `tenant:{tenant}:{group}`."""
        self._tenant_group = template
        return self

    def _place(self, ctx: Ctx, owner: Owner, group: str) -> tuple[Database, str]:
        """The connection holding owner's rows of group and their group name there."""

        def central() -> Database:
            conn = self._conn if self._conn is not None else ctx.db
            if conn is None:
                raise err_config("the settings table needs a database connection")
            return conn

        if owner == CENTRAL_OWNER:
            return central(), group
        if self._tenant_rows != "central_table" and self._tenants is not None:
            conn = self._tenants.tenant_database(ctx, owner)
            if conn:
                return conn, group
        if self._tenant_rows == "tenant_database":
            raise err_not_found("the database of tenant `" + owner + "`")
        name = self._tenant_group.replace("{tenant}", owner).replace("{group}", group)
        return central(), name

    def _quoted_table(self, conn: Database) -> str:
        return ".".join(conn.quote(part) for part in self._table.split("."))

    def load(self, ctx: Ctx, owner: Owner, group: str) -> Values:
        """The values of group stored for owner."""
        conn, name = self._place(ctx, owner, group)
        q = conn.quote
        rows = conn.query(
            f"SELECT {q('name')} AS name, {_payload_text(conn)} AS payload,"
            f" CASE WHEN {q('locked')} THEN 1 ELSE 0 END AS locked"
            f" FROM {self._quoted_table(conn)} WHERE {q('group')} = ?",
            [name],
        )
        out: Values = {}
        for row in rows:
            row_name = to_text(row.get("name")) or ""
            payload = row.get("payload")
            value: Any = None
            if payload is not None:
                try:
                    value = decode_json(to_text(payload) or "")
                except Exception as error:
                    raise err_config(
                        f"settings row {name}.{row_name}: payload isn't JSON: {error}"
                    ) from error
            out[row_name] = Value(value, to_number(row.get("locked")) != 0)
        return out

    def put(self, ctx: Ctx, owner: Owner, group: str, name: str, value: Any, locked: bool) -> None:
        """Store group.name for owner (insert or replace), as an admin screen would."""
        conn, group_name = self._place(ctx, owner, group)
        q = conn.quote
        table = self._quoted_table(conn)
        payload = encode_json(value)
        where = f"{q('group')} = ? AND {q('name')} = ?"
        changed = conn.execute(
            f"UPDATE {table} SET {q('payload')} = {_json_param(conn)}, {q('locked')} = ?,"
            f" {q('updated_at')} = CURRENT_TIMESTAMP WHERE {where}",
            [payload, locked, group_name, name],
        )
        if changed > 0:
            return
        # MySQL may count changed rows only: an unchanged value updates nothing but exists.
        found = conn.query(f"SELECT 1 AS found FROM {table} WHERE {where}", [group_name, name])
        if len(found) > 0:
            return
        conn.execute(
            f"INSERT INTO {table} ({q('group')}, {q('name')}, {q('locked')}, {q('payload')},"
            f" {q('created_at')}, {q('updated_at')})"
            f" VALUES (?, ?, ?, {_json_param(conn)}, CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)",
            [group_name, name, locked, payload],
        )

    def forget(self, ctx: Ctx, owner: Owner, group: str, name: str) -> None:
        """Delete group.name of owner."""
        conn, group_name = self._place(ctx, owner, group)
        q = conn.quote
        conn.execute(
            f"DELETE FROM {self._quoted_table(conn)} WHERE {q('group')} = ? AND {q('name')} = ?",
            [group_name, name],
        )


def new_database_settings() -> DatabaseSettings:
    """Reads the `settings` table; central rows on the connection the caller's context carries."""
    return DatabaseSettings()


def _json_param(conn: Database) -> str:
    return "?" if conn.engine == "sqlite" else "CAST(? AS JSON)"


def _payload_text(conn: Database) -> str:
    column = conn.quote("payload")
    return f"CAST({column} AS CHAR)" if conn.engine == "mysql" else f"CAST({column} AS TEXT)"


class _ConfigBase:
    """The configuration as the settings credentials' base: each gateway's driver, mode and
    common options."""

    def __init__(self, base: Config) -> None:
        self._base = base

    def driver(self, name: str) -> DriverConfig:
        from egypay.config import config_driver

        return config_driver(self._base, name)


class SettingsCredentials(Credentials):
    """Resolves each owner's gateway configs from settings groups (see Credentials); the
    configuration supplies each gateway's driver, mode and common options."""

    def resolve(self, ctx: Ctx, owner: Owner, name: str, base: Config) -> DriverConfig:
        """Implements CredentialsResolver."""
        return self.read(ctx, owner, name, _ConfigBase(base))


def new_settings_credentials(provider: Provider) -> SettingsCredentials:
    """A resolver reading credentials through provider (normally new_database_settings()); map
    each gateway with map."""
    return SettingsCredentials(provider)


__all__ = [
    "DatabaseSettings",
    "SettingsCredentials",
    "TenantRows",
    "new_database_settings",
    "new_settings_credentials",
]
