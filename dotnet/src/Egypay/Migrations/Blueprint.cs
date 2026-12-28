using System.Globalization;
using Egypay.Db;

namespace Egypay.Migrations;

/// <summary>The kind of a column (only the kinds egypay's tables use).</summary>
public enum ColumnKind
{
    /// <summary>Auto-incrementing unsigned big integer primary key.</summary>
    BigIncrements,

    /// <summary>Auto-incrementing unsigned integer primary key.</summary>
    Increments,

    /// <summary>Big integer.</summary>
    BigInteger,

    /// <summary>Integer.</summary>
    Integer,

    /// <summary>varchar(length).</summary>
    String,

    /// <summary>Text.</summary>
    Text,

    /// <summary>JSON (text on SQLite).</summary>
    Json,

    /// <summary>Boolean (tinyint(1) outside PostgreSQL).</summary>
    Boolean,

    /// <summary>Timestamp without time zone, microsecond precision.</summary>
    Timestamp,
}

/// <summary>A column of a table definition; the modifiers chain.</summary>
public sealed class Column(string name, ColumnKind kind, int length = 255)
{
    /// <summary>The column name.</summary>
    public string Name { get; } = name;

    /// <summary>The column kind.</summary>
    public ColumnKind Kind { get; } = kind;

    /// <summary>The varchar length.</summary>
    public int Length { get; } = length;

    /// <summary>Whether NULL is allowed.</summary>
    public bool IsNullable { get; private set; }

    internal string? DefaultRawSql { get; private set; }

    internal string? DefaultText { get; private set; }

    internal bool HasDefault => DefaultRawSql is not null || DefaultText is not null;

    internal bool AutoIncrement => Kind is ColumnKind.BigIncrements or ColumnKind.Increments;

    /// <summary>Allows NULL.</summary>
    public Column Nullable()
    {
        IsNullable = true;
        return this;
    }

    /// <summary>A string default, written as a quoted literal.</summary>
    public Column Default(string text)
    {
        DefaultText = text;
        DefaultRawSql = null;
        return this;
    }

    /// <summary>A raw default expression, written as is.</summary>
    public Column DefaultRaw(string sql)
    {
        DefaultRawSql = sql;
        DefaultText = null;
        return this;
    }

    /// <summary>A numeric default, written unquoted.</summary>
    public Column DefaultNumber(long n) => DefaultRaw(n.ToString(CultureInfo.InvariantCulture));
}

/// <summary>
/// A table definition: columns, renames and indexes in the order they were added, written as each
/// engine's DDL following Laravel's schema grammars (as every egypay port does), so every port
/// creates the same columns, defaults and index names.
/// </summary>
public sealed class Blueprint(Engine dialect)
{
    private abstract record Command;

    private sealed record ColumnCommand(Column Column) : Command;

    private sealed record RenameCommand(string From, string To) : Command;

    private sealed record IndexCommand(bool Unique, string Name, string[] Columns) : Command;

    private readonly List<Command> _commands = [];

    /// <summary>The engine.</summary>
    public Engine Dialect { get; } = dialect;

    private Column Add(string name, ColumnKind kind, int length = 255)
    {
        var c = new Column(name, kind, length);
        _commands.Add(new ColumnCommand(c));
        return c;
    }

    /// <summary>An auto-incrementing unsigned big integer primary key named id.</summary>
    public Column Id() => Add("id", ColumnKind.BigIncrements);

    /// <summary>An auto-incrementing unsigned integer primary key.</summary>
    public Column Increments(string name) => Add(name, ColumnKind.Increments);

    /// <summary>A big integer column.</summary>
    public Column BigInteger(string name) => Add(name, ColumnKind.BigInteger);

    /// <summary>An integer column.</summary>
    public Column Integer(string name) => Add(name, ColumnKind.Integer);

    /// <summary>A varchar column, 255 characters unless given.</summary>
    public Column String(string name, int length = 255) => Add(name, ColumnKind.String, length);

    /// <summary>A text column.</summary>
    public Column Text(string name) => Add(name, ColumnKind.Text);

    /// <summary>A JSON column.</summary>
    public Column Json(string name) => Add(name, ColumnKind.Json);

    /// <summary>A boolean column.</summary>
    public Column Boolean(string name) => Add(name, ColumnKind.Boolean);

    /// <summary>A timestamp column.</summary>
    public Column Timestamp(string name) => Add(name, ColumnKind.Timestamp);

    /// <summary>A boolean column with a default: true/false on PostgreSQL, 1/0 elsewhere.</summary>
    public Column Flag(string name, bool value)
    {
        var c = Boolean(name);
        return Dialect == Engine.Postgres ? c.DefaultRaw(value ? "true" : "false") : c.DefaultRaw(value ? "1" : "0");
    }

    /// <summary>Nullable created_at and updated_at.</summary>
    public void Timestamps()
    {
        Timestamp("created_at").Nullable();
        Timestamp("updated_at").Nullable();
    }

    /// <summary>A unique index.</summary>
    public void Unique(string name, params string[] columns) => _commands.Add(new IndexCommand(true, name, columns));

    /// <summary>An index.</summary>
    public void Index(string name, params string[] columns) => _commands.Add(new IndexCommand(false, name, columns));

    /// <summary>Rename a column.</summary>
    public void RenameColumn(string from, string to) => _commands.Add(new RenameCommand(from, to));

    /// <summary>An identifier quoted for the engine.</summary>
    public static string Quote(Engine d, string identifier) => d == Engine.MySql
        ? "`" + identifier.Replace("`", "``", StringComparison.Ordinal) + "`"
        : "\"" + identifier.Replace("\"", "\"\"", StringComparison.Ordinal) + "\"";

    /// <summary>A quoted SQL string; MySQL reads a backslash as an escape, so it is doubled there.</summary>
    public static string Literal(Engine d, string text)
    {
        var t = d == Engine.MySql ? text.Replace("\\", "\\\\", StringComparison.Ordinal) : text;
        return "'" + t.Replace("'", "''", StringComparison.Ordinal) + "'";
    }

    private static string ColumnType(Engine d, Column c) => c.Kind switch
    {
        ColumnKind.Increments => d == Engine.Postgres ? "serial" : d == Engine.Sqlite ? "integer" : "int",
        ColumnKind.BigIncrements => d == Engine.Postgres ? "bigserial" : d == Engine.Sqlite ? "integer" : "bigint",
        ColumnKind.Integer => d == Engine.MySql ? "int" : "integer",
        ColumnKind.BigInteger => d == Engine.Sqlite ? "integer" : "bigint",
        ColumnKind.Boolean => d == Engine.Postgres ? "boolean" : "tinyint(1)",
        ColumnKind.String => d == Engine.Sqlite ? "varchar" : string.Create(CultureInfo.InvariantCulture, $"varchar({c.Length})"),
        ColumnKind.Text => "text",
        ColumnKind.Json => d == Engine.Sqlite ? "text" : "json",
        ColumnKind.Timestamp => d == Engine.Postgres ? "timestamp(6) without time zone" : d == Engine.Sqlite ? "datetime" : "datetime(6)",
        _ => throw new InvalidOperationException("unknown column kind"),
    };

    private static string? DefaultSql(Engine d, Column c) =>
        c.DefaultRawSql ?? (c.DefaultText is { } text ? Literal(d, text) : null);

    private static string ColumnSql(Engine d, Column c)
    {
        var sql = Quote(d, c.Name) + " " + ColumnType(d, c);
        var nullability = c.IsNullable ? " null" : " not null";
        var def = DefaultSql(d, c);
        switch (d)
        {
            case Engine.Postgres:
                sql += nullability;
                if (def is not null)
                {
                    sql += " default " + def;
                }
                if (c.AutoIncrement)
                {
                    sql += " primary key";
                }
                break;
            case Engine.MySql:
                if (c.AutoIncrement)
                {
                    sql += " unsigned";
                }
                sql += nullability;
                if (def is not null)
                {
                    sql += " default " + def;
                }
                if (c.AutoIncrement)
                {
                    sql += " auto_increment primary key";
                }
                break;
            default:
                if (c.AutoIncrement)
                {
                    sql += " primary key autoincrement";
                }
                sql += nullability;
                if (def is not null)
                {
                    sql += " default " + def;
                }
                break;
        }
        return sql;
    }

    private static string IndexSql(Engine d, string table, IndexCommand index)
    {
        var t = Quote(d, table);
        var name = Quote(d, index.Name);
        var columns = string.Join(", ", index.Columns.Select(c => Quote(d, c)));
        if (d == Engine.MySql)
        {
            return $"alter table {t} add {(index.Unique ? "unique" : "index")} {name} ({columns})";
        }
        if (d == Engine.Sqlite)
        {
            return $"create {(index.Unique ? "unique " : "")}index {name} on {t} ({columns})";
        }
        // A unique index is a constraint on PostgreSQL.
        return index.Unique
            ? $"alter table {t} add constraint {name} unique ({columns})"
            : $"create index {name} on {t} ({columns})";
    }

    /// <summary>The statements that create a table: the create table statement, then its indexes.</summary>
    public IReadOnlyList<string> CreateSql(string table)
    {
        var columns = _commands.OfType<ColumnCommand>().Select(c => ColumnSql(Dialect, c.Column));
        var output = new List<string> { $"create table {Quote(Dialect, table)} ({string.Join(", ", columns)})" };
        foreach (var command in _commands)
        {
            switch (command)
            {
                case IndexCommand index:
                    output.Add(IndexSql(Dialect, table, index));
                    break;
                case RenameCommand rename:
                    throw new InvalidOperationException($"a new table can't rename the column `{rename.From}`");
            }
        }
        return output;
    }

    /// <summary>
    /// The statements that alter a table. Every change egypay makes (a nullable or constant-default
    /// column, a rename, an index) is one SQLite makes in place, so no engine rebuilds the table.
    /// </summary>
    public IReadOnlyList<string> AlterSql(string table)
    {
        var t = Quote(Dialect, table);
        var output = new List<string>();
        foreach (var command in _commands)
        {
            switch (command)
            {
                case ColumnCommand { Column: var c }:
                    if (c.AutoIncrement || (!c.IsNullable && !c.HasDefault))
                    {
                        throw new InvalidOperationException($"the column `{c.Name}` can't be added in place");
                    }
                    output.Add($"alter table {t} add {(Dialect == Engine.MySql ? "" : "column ")}{ColumnSql(Dialect, c)}");
                    break;
                case RenameCommand rename:
                    output.Add($"alter table {t} rename column {Quote(Dialect, rename.From)} to {Quote(Dialect, rename.To)}");
                    break;
                case IndexCommand index:
                    output.Add(IndexSql(Dialect, table, index));
                    break;
            }
        }
        return output;
    }
}
