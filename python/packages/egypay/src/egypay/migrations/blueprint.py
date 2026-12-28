"""The DDL each engine gets for a table definition, following the column types and statements of
Laravel's schema grammars (as the other egypay ports write them), so every port creates the same
columns, defaults and index names. Only the column kinds egypay's tables use are here.
"""

from __future__ import annotations

from dataclasses import dataclass, field
from typing import Literal, TypeAlias

from egypay.migrations.dialect import Dialect

TIME_PRECISION = 6
"""The fractional digits of every time column (microseconds)."""

Kind: TypeAlias = Literal[
    "bigIncrements", "increments", "bigInteger", "integer", "string", "text", "json", "boolean", "timestamp"
]


@dataclass(frozen=True)
class Default:
    """A column default: a raw SQL expression (numbers, booleans) or a string literal."""

    raw: str | None = None
    text: str | None = None


class Column:
    """A column of a table definition; the modifiers chain."""

    def __init__(self, name: str, kind: Kind, length: int = 255) -> None:
        self.name = name
        self.kind: Kind = kind
        self.length = length
        self.is_nullable = False
        self.default_value: Default | None = None

    def nullable(self) -> Column:
        """Allows NULL."""
        self.is_nullable = True
        return self

    def default(self, text: str) -> Column:
        """A string default, written as a quoted literal."""
        self.default_value = Default(text=text)
        return self

    def default_raw(self, sql: str) -> Column:
        """A raw default expression (a number, a boolean), written as is."""
        self.default_value = Default(raw=sql)
        return self

    def default_number(self, n: int) -> Column:
        """A numeric default, written unquoted (0, not '0')."""
        return self.default_raw(str(n))

    @property
    def auto_increment(self) -> bool:
        return self.kind in ("bigIncrements", "increments")


@dataclass(frozen=True)
class ColumnCommand:
    column: Column


@dataclass(frozen=True)
class RenameCommand:
    from_: str
    to: str


@dataclass(frozen=True)
class IndexCommand:
    unique: bool
    name: str
    columns: list[str] = field(default_factory=list)


Command: TypeAlias = ColumnCommand | RenameCommand | IndexCommand


class Blueprint:
    """A table definition: columns, renames and indexes, in the order they were added."""

    def __init__(self, dialect: Dialect) -> None:
        self.dialect: Dialect = dialect
        self.commands: list[Command] = []

    def _column(self, name: str, kind: Kind, length: int = 255) -> Column:
        c = Column(name, kind, length)
        self.commands.append(ColumnCommand(c))
        return c

    def id(self) -> Column:
        """An auto-incrementing unsigned big integer primary key named id."""
        return self._column("id", "bigIncrements")

    def increments(self, name: str) -> Column:
        """An auto-incrementing unsigned integer primary key."""
        return self._column(name, "increments")

    def big_integer(self, name: str) -> Column:
        return self._column(name, "bigInteger")

    def integer(self, name: str) -> Column:
        return self._column(name, "integer")

    def string(self, name: str, length: int = 255) -> Column:
        """A varchar column, 255 characters unless given."""
        return self._column(name, "string", length)

    def text(self, name: str) -> Column:
        return self._column(name, "text")

    def json(self, name: str) -> Column:
        return self._column(name, "json")

    def boolean(self, name: str) -> Column:
        return self._column(name, "boolean")

    def timestamp(self, name: str) -> Column:
        return self._column(name, "timestamp")

    def flag(self, name: str, value: bool) -> Column:
        """A boolean column with a default: true/false on PostgreSQL, 1/0 elsewhere."""
        c = self.boolean(name)
        if self.dialect == "postgres":
            return c.default_raw("true" if value else "false")
        return c.default_raw("1" if value else "0")

    def timestamps(self) -> None:
        """Nullable created_at and updated_at."""
        self.timestamp("created_at").nullable()
        self.timestamp("updated_at").nullable()

    def unique(self, name: str, *columns: str) -> None:
        self.commands.append(IndexCommand(True, name, list(columns)))

    def index(self, name: str, *columns: str) -> None:
        self.commands.append(IndexCommand(False, name, list(columns)))

    def rename_column(self, from_: str, to: str) -> None:
        self.commands.append(RenameCommand(from_, to))


def quote(dialect: Dialect, identifier: str) -> str:
    """An identifier quoted for the dialect."""
    if dialect == "mysql":
        return "`" + identifier.replace("`", "``") + "`"
    return '"' + identifier.replace('"', '""') + '"'


def _quote_all(dialect: Dialect, identifiers: list[str]) -> str:
    return ", ".join(quote(dialect, i) for i in identifiers)


def literal(dialect: Dialect, text: str) -> str:
    """A quoted SQL string; MySQL reads a backslash as an escape, so it is doubled there."""
    t = text.replace("\\", "\\\\") if dialect == "mysql" else text
    return "'" + t.replace("'", "''") + "'"


def _column_type(d: Dialect, c: Column) -> str:
    match c.kind:
        case "increments":
            return "serial" if d == "postgres" else "integer" if d == "sqlite" else "int"
        case "bigIncrements":
            return "bigserial" if d == "postgres" else "integer" if d == "sqlite" else "bigint"
        case "integer":
            return "int" if d == "mysql" else "integer"
        case "bigInteger":
            return "integer" if d == "sqlite" else "bigint"
        case "boolean":
            return "boolean" if d == "postgres" else "tinyint(1)"
        case "string":
            return "varchar" if d == "sqlite" else f"varchar({c.length})"
        case "text":
            return "text"
        case "json":
            return "text" if d == "sqlite" else "json"
        case "timestamp":
            if d == "postgres":
                return f"timestamp({TIME_PRECISION}) without time zone"
            return "datetime" if d == "sqlite" else f"datetime({TIME_PRECISION})"


def _default_sql(d: Dialect, c: Column) -> str | None:
    v = c.default_value
    if v is None:
        return None
    if v.raw is not None:
        return v.raw
    return literal(d, v.text or "")


def _column_sql(d: Dialect, c: Column) -> str:
    """A column's definition: its name, type and modifiers."""
    sql = quote(d, c.name) + " " + _column_type(d, c)
    nullability = " null" if c.is_nullable else " not null"
    default = _default_sql(d, c)
    if d == "postgres":
        sql += nullability
        if default is not None:
            sql += " default " + default
        if c.auto_increment:
            sql += " primary key"
    elif d == "mysql":
        if c.auto_increment:
            sql += " unsigned"
        sql += nullability
        if default is not None:
            sql += " default " + default
        if c.auto_increment:
            sql += " auto_increment primary key"
    else:
        if c.auto_increment:
            sql += " primary key autoincrement"
        sql += nullability
        if default is not None:
            sql += " default " + default
    return sql


def _index_sql(d: Dialect, table: str, index: IndexCommand) -> str:
    t = quote(d, table)
    name = quote(d, index.name)
    columns = _quote_all(d, index.columns)
    if d == "mysql":
        return f"alter table {t} add {'unique' if index.unique else 'index'} {name} ({columns})"
    if d == "sqlite":
        return f"create {'unique ' if index.unique else ''}index {name} on {t} ({columns})"
    # A unique index is a constraint on PostgreSQL.
    if index.unique:
        return f"alter table {t} add constraint {name} unique ({columns})"
    return f"create index {name} on {t} ({columns})"


def create_sql(table: str, b: Blueprint) -> list[str]:
    """The statements that create a table: the create table statement, then its indexes."""
    d = b.dialect
    columns = [_column_sql(d, c.column) for c in b.commands if isinstance(c, ColumnCommand)]
    out = [f"create table {quote(d, table)} ({', '.join(columns)})"]
    for c in b.commands:
        if isinstance(c, IndexCommand):
            out.append(_index_sql(d, table, c))
        elif isinstance(c, RenameCommand):
            raise ValueError(f"a new table can't rename the column `{c.from_}`")
    return out


def alter_sql(table: str, b: Blueprint) -> list[str]:
    """The statements that alter a table. Every change egypay makes (a nullable or
    constant-default column, a rename, an index) is one SQLite makes in place, so no engine
    rebuilds the table."""
    d = b.dialect
    t = quote(d, table)
    out: list[str] = []
    for c in b.commands:
        if isinstance(c, ColumnCommand):
            col = c.column
            if col.auto_increment or (not col.is_nullable and col.default_value is None):
                raise ValueError(f"the column `{col.name}` can't be added in place")
            out.append(f"alter table {t} add {'' if d == 'mysql' else 'column '}{_column_sql(d, col)}")
        elif isinstance(c, RenameCommand):
            out.append(f"alter table {t} rename column {quote(d, c.from_)} to {quote(d, c.to)}")
        else:
            out.append(_index_sql(d, table, c))
    return out
