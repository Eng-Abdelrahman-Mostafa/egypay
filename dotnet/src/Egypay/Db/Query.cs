using System.Globalization;
using System.Text;

namespace Egypay.Db;

/// <summary>A set of where conditions joined with and/or (a query's, or a group's).</summary>
public class Conditions
{
    private readonly List<(bool Or, string Sql, List<object?> Bindings)> _parts = [];

    internal Conditions(Database db) => Db = db;

    internal Database Db { get; }

    private Conditions Add(bool or, string sql, IEnumerable<object?> bindings)
    {
        _parts.Add((or, sql, bindings.ToList()));
        return this;
    }

    private static readonly HashSet<string> Operators = new(StringComparer.Ordinal) { "=", "<", ">", "<=", ">=", "<>", "!=", "like" };

    private (string Sql, object?[] Bindings) Compare(string column, string op, object? value)
    {
        if (!Operators.Contains(op))
        {
            throw new ArgumentException("unsupported operator " + op, nameof(op));
        }
        if (value is null)
        {
            return op switch
            {
                "=" => (Db.Quote(column) + " is null", []),
                "<>" or "!=" => (Db.Quote(column) + " is not null", []),
                _ => throw new ArgumentException("null compared with " + op, nameof(value)),
            };
        }
        if (value is Raw raw)
        {
            return ($"{Db.Quote(column)} {op} {raw.Sql}", raw.Bindings);
        }
        return ($"{Db.Quote(column)} {op} ?", [value]);
    }

    /// <summary>column = value (null: IS NULL).</summary>
    public Conditions Where(string column, object? value) => Where(column, "=", value);

    /// <summary>column op value.</summary>
    public Conditions Where(string column, string op, object? value)
    {
        var (sql, bindings) = Compare(column, op, value);
        return Add(false, sql, bindings);
    }

    /// <summary>A parenthesised group of conditions.</summary>
    public Conditions Where(Action<Conditions> group) => Group(false, group);

    /// <summary>or column = value.</summary>
    public Conditions OrWhere(string column, object? value) => OrWhere(column, "=", value);

    /// <summary>or column op value.</summary>
    public Conditions OrWhere(string column, string op, object? value)
    {
        var (sql, bindings) = Compare(column, op, value);
        return Add(true, sql, bindings);
    }

    /// <summary>or a parenthesised group.</summary>
    public Conditions OrWhere(Action<Conditions> group) => Group(true, group);

    /// <summary>column in (values); false when values is empty.</summary>
    public Conditions WhereIn(string column, IEnumerable<object?> values)
    {
        var list = values.ToList();
        if (list.Count == 0)
        {
            return Add(false, "1 = 0", []);
        }
        return Add(false, $"{Db.Quote(column)} in ({string.Join(", ", list.Select(_ => "?"))})", list);
    }

    /// <summary>column in (values).</summary>
    public Conditions WhereIn(string column, params string[] values) => WhereIn(column, values.Cast<object?>());

    /// <summary>column not in (values).</summary>
    public Conditions WhereNotIn(string column, IEnumerable<object?> values)
    {
        var list = values.ToList();
        if (list.Count == 0)
        {
            return this;
        }
        return Add(false, $"{Db.Quote(column)} not in ({string.Join(", ", list.Select(_ => "?"))})", list);
    }

    /// <summary>column is null.</summary>
    public Conditions WhereNull(string column) => Add(false, Db.Quote(column) + " is null", []);

    /// <summary>or column is null.</summary>
    public Conditions OrWhereNull(string column) => Add(true, Db.Quote(column) + " is null", []);

    /// <summary>column is not null.</summary>
    public Conditions WhereNotNull(string column) => Add(false, Db.Quote(column) + " is not null", []);

    /// <summary>A raw condition with <c>?</c> placeholders.</summary>
    public Conditions WhereRaw(string sql, params object?[] bindings) => Add(false, sql, bindings);

    private Conditions Group(bool or, Action<Conditions> group)
    {
        var inner = new Conditions(Db);
        group(inner);
        var (sql, bindings) = inner.Build();
        return sql.Length == 0 ? this : Add(or, "(" + sql + ")", bindings);
    }

    internal (string Sql, List<object?> Bindings) Build()
    {
        var sql = new StringBuilder();
        var bindings = new List<object?>();
        foreach (var (or, part, b) in _parts)
        {
            if (sql.Length > 0)
            {
                sql.Append(or ? " or " : " and ");
            }
            sql.Append(part);
            bindings.AddRange(b);
        }
        return (sql.ToString(), bindings);
    }
}

/// <summary>
/// A query on one table: where conditions, order, limit and row locks, then a read, update or
/// delete. Queries join the current transaction on their database.
/// </summary>
public sealed class Query : Conditions
{
    private readonly string _table;
    private readonly List<string> _order = [];
    private readonly List<string> _select = [];
    private readonly List<object?> _selectBindings = [];
    private int? _limit;
    private bool _forUpdate;

    internal Query(Database db, string table)
        : base(db) => _table = table;

    /// <summary>The columns to read (default every column).</summary>
    public Query Select(params string[] columns)
    {
        _select.AddRange(columns.Select(c => c == "*" ? "*" : Db.Quote(c)));
        return this;
    }

    /// <summary>A raw select expression.</summary>
    public Query SelectRaw(string sql, params object?[] bindings)
    {
        _select.Add(sql);
        _selectBindings.AddRange(bindings);
        return this;
    }

    /// <summary>Order by a column.</summary>
    public Query OrderBy(string column, bool descending = false)
    {
        _order.Add(Db.Quote(column) + (descending ? " desc" : " asc"));
        return this;
    }

    /// <summary>Order by a column, descending.</summary>
    public Query OrderByDesc(string column) => OrderBy(column, true);

    /// <summary>At most n rows.</summary>
    public Query Limit(int n)
    {
        _limit = n;
        return this;
    }

    /// <summary>Lock the rows read until the transaction ends (SQLite serializes writers instead).</summary>
    public Query ForUpdate()
    {
        _forUpdate = true;
        return this;
    }

    /// <summary>Add a condition (fluent, typed as Query).</summary>
    public new Query Where(string column, object? value)
    {
        base.Where(column, value);
        return this;
    }

    /// <summary>Add a condition (fluent, typed as Query).</summary>
    public new Query Where(string column, string op, object? value)
    {
        base.Where(column, op, value);
        return this;
    }

    /// <summary>Add a group (fluent, typed as Query).</summary>
    public new Query Where(Action<Conditions> group)
    {
        base.Where(group);
        return this;
    }

    /// <summary>Add an in condition (fluent, typed as Query).</summary>
    public new Query WhereIn(string column, IEnumerable<object?> values)
    {
        base.WhereIn(column, values);
        return this;
    }

    /// <summary>Add an in condition (fluent, typed as Query).</summary>
    public new Query WhereIn(string column, params string[] values)
    {
        base.WhereIn(column, values);
        return this;
    }

    /// <summary>Add an is-null condition (fluent, typed as Query).</summary>
    public new Query WhereNull(string column)
    {
        base.WhereNull(column);
        return this;
    }

    /// <summary>Add an is-not-null condition (fluent, typed as Query).</summary>
    public new Query WhereNotNull(string column)
    {
        base.WhereNotNull(column);
        return this;
    }

    private string WhereSql(List<object?> bindings)
    {
        var (sql, b) = Build();
        bindings.AddRange(b);
        return sql.Length == 0 ? "" : " where " + sql;
    }

    private (string Sql, List<object?> Bindings) SelectSql(string? columns = null)
    {
        var bindings = new List<object?>(_selectBindings);
        var sql = new StringBuilder("select ");
        sql.Append(columns ?? (_select.Count == 0 ? "*" : string.Join(", ", _select)));
        if (columns is not null)
        {
            bindings.Clear();
        }
        sql.Append(" from ").Append(Db.Quote(_table));
        sql.Append(WhereSql(bindings));
        if (_order.Count > 0 && columns is null)
        {
            sql.Append(" order by ").Append(string.Join(", ", _order));
        }
        if (_limit is { } limit)
        {
            sql.Append(" limit ").Append(limit.ToString(CultureInfo.InvariantCulture));
        }
        if (_forUpdate && Db.Engine != Engine.Sqlite)
        {
            sql.Append(" for update");
        }
        return (sql.ToString(), bindings);
    }

    /// <summary>The rows.</summary>
    public Task<List<Row>> GetAsync(CancellationToken cancellation = default)
    {
        var (sql, bindings) = SelectSql();
        return Db.QueryAsync(sql, bindings, cancellation);
    }

    /// <summary>The first row, or null.</summary>
    public async Task<Row?> FirstAsync(CancellationToken cancellation = default)
    {
        _limit ??= 1;
        var rows = await GetAsync(cancellation);
        return rows.Count == 0 ? null : rows[0];
    }

    /// <summary>Whether a row matches.</summary>
    public async Task<bool> ExistsAsync(CancellationToken cancellation = default)
    {
        var (sql, bindings) = SelectSql("1 as " + Db.Quote("found"));
        var rows = await Db.QueryAsync(sql + (_limit is null ? " limit 1" : ""), bindings, cancellation);
        return rows.Count > 0;
    }

    /// <summary>The number of matching rows.</summary>
    public async Task<long> CountAsync(CancellationToken cancellation = default)
    {
        var (sql, bindings) = SelectSql("count(*) as " + Db.Quote("n"));
        var rows = await Db.QueryAsync(sql, bindings, cancellation);
        return rows.Count == 0 ? 0 : rows[0].Long("n");
    }

    /// <summary>The largest value of a column, or null.</summary>
    public async Task<object?> MaxAsync(string column, CancellationToken cancellation = default)
    {
        var (sql, bindings) = SelectSql($"max({Db.Quote(column)}) as {Db.Quote("m")}");
        var rows = await Db.QueryAsync(sql, bindings, cancellation);
        return rows.Count == 0 ? null : rows[0]["m"];
    }

    /// <summary>The smallest value of a column, or null.</summary>
    public async Task<object?> MinAsync(string column, CancellationToken cancellation = default)
    {
        var (sql, bindings) = SelectSql($"min({Db.Quote(column)}) as {Db.Quote("m")}");
        var rows = await Db.QueryAsync(sql, bindings, cancellation);
        return rows.Count == 0 ? null : rows[0]["m"];
    }

    /// <summary>The sum of a column (0 when no rows match).</summary>
    public async Task<long> SumAsync(string column, CancellationToken cancellation = default)
    {
        var (sql, bindings) = SelectSql($"coalesce(sum({Db.Quote(column)}), 0) as {Db.Quote("s")}");
        var rows = await Db.QueryAsync(sql, bindings, cancellation);
        return rows.Count == 0 ? 0 : rows[0].Long("s");
    }

    /// <summary>One column of every row.</summary>
    public async Task<List<object?>> PluckAsync(string column, CancellationToken cancellation = default)
    {
        Select(column);
        var rows = await GetAsync(cancellation);
        return rows.Select(r => r[column]).ToList();
    }

    /// <summary>Update the matching rows; the number matched.</summary>
    public Task<int> UpdateAsync(IReadOnlyDictionary<string, object?> values, CancellationToken cancellation = default)
    {
        if (values.Count == 0)
        {
            return Task.FromResult(0);
        }
        var bindings = new List<object?>();
        var sets = new List<string>();
        foreach (var (key, value) in values)
        {
            if (value is Raw raw)
            {
                sets.Add($"{Db.Quote(key)} = {raw.Sql}");
                bindings.AddRange(raw.Bindings);
            }
            else
            {
                sets.Add($"{Db.Quote(key)} = ?");
                bindings.Add(value);
            }
        }
        var sql = $"update {Db.Quote(_table)} set {string.Join(", ", sets)}" + WhereSql(bindings);
        return Db.ExecuteAsync(sql, bindings, cancellation);
    }

    /// <summary>Add to a column of the matching rows; the number matched.</summary>
    public Task<int> IncrementAsync(string column, long by = 1, IReadOnlyDictionary<string, object?>? also = null, CancellationToken cancellation = default)
    {
        var values = new Dictionary<string, object?>(StringComparer.Ordinal)
        {
            [column] = new Raw($"{Db.Quote(column)} + ?", by),
        };
        foreach (var (k, v) in also ?? new Dictionary<string, object?>())
        {
            values[k] = v;
        }
        return UpdateAsync(values, cancellation);
    }

    /// <summary>Delete the matching rows; the number deleted.</summary>
    public Task<int> DeleteAsync(CancellationToken cancellation = default)
    {
        var bindings = new List<object?>();
        var sql = $"delete from {Db.Quote(_table)}" + WhereSql(bindings);
        return Db.ExecuteAsync(sql, bindings, cancellation);
    }
}
