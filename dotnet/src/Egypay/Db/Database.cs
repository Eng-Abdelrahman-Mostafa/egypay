using System.Data;
using System.Data.Common;
using System.Globalization;
using System.Runtime.CompilerServices;
using System.Text;
using Egypay.Gateway;
using Microsoft.Data.Sqlite;
using MySqlConnector;
using Npgsql;

namespace Egypay.Db;

/// <summary>The database engines egypay supports.</summary>
public enum Engine
{
    /// <summary>SQLite (Microsoft.Data.Sqlite).</summary>
    Sqlite,

    /// <summary>MySQL 8 (MySqlConnector).</summary>
    MySql,

    /// <summary>PostgreSQL (Npgsql).</summary>
    Postgres,
}

/// <summary>Why the database refused a statement, when it is one egypay treats specially.</summary>
public enum Failure
{
    /// <summary>Not one of the special failures.</summary>
    None,

    /// <summary>A deadlock or serialization failure.</summary>
    Deadlock,

    /// <summary>A lock wait timed out (SQLite: busy or locked).</summary>
    LockTimeout,

    /// <summary>The connection was lost.</summary>
    LostConnection,
}

/// <summary>A raw SQL fragment, written into a statement as is (with its own bindings).</summary>
public sealed record Raw(string Sql, params object?[] Bindings);

/// <summary>
/// A database egypay stores its tables in: SQLite, MySQL or PostgreSQL through ADO.NET. Queries
/// made inside <see cref="TransactionAsync{T}"/> join the transaction across awaits; timestamps are
/// stored as UTC wall-clock values and booleans as the engine's own.
/// </summary>
public sealed class Database : IAsyncDisposable
{
    /// <summary>How many times a transaction runs when the database cancels it (deadlock, lock timeout, busy).</summary>
    public const int Attempts = 8;

    private static long _retries;
    private static readonly ConditionalWeakTable<DbTransaction, List<Func<Task>>> BoundHooks = new();
    private readonly DbDataSource _source;
    private readonly bool _ownsSource;
    private long _savepoints;

    /// <summary>A database on a data source of engine.</summary>
    public Database(Engine engine, DbDataSource source, bool ownsSource = true)
    {
        Engine = engine;
        _source = source;
        _ownsSource = ownsSource;
    }

    /// <summary>The engine.</summary>
    public Engine Engine { get; }

    /// <summary>The connection string (with its password).</summary>
    public string ConnectionString => _source.ConnectionString;

    /// <summary>
    /// How many times, in this process, a transaction ran again because the database cancelled it.
    /// </summary>
    public static long TransactionRetries => Interlocked.Read(ref _retries);

    /// <summary>A SQLite database file (created when missing).</summary>
    public static Database Sqlite(string path)
    {
        var builder = new SqliteConnectionStringBuilder
        {
            DataSource = path,
            Mode = SqliteOpenMode.ReadWriteCreate,
            Pooling = true,
            DefaultTimeout = 30,
        };
        return new Database(Engine.Sqlite, SqliteFactory.Instance.CreateDataSource(builder.ConnectionString));
    }

    /// <summary>A MySQL database from an ADO.NET connection string.</summary>
    public static Database MySql(string connectionString)
    {
        var builder = new MySqlConnectionStringBuilder(connectionString)
        {
            AllowUserVariables = true,
            ConvertZeroDateTime = true,
        };
        return new Database(Engine.MySql, new MySqlDataSource(builder.ConnectionString));
    }

    /// <summary>A PostgreSQL database from an ADO.NET connection string.</summary>
    public static Database Postgres(string connectionString) =>
        new(Engine.Postgres, NpgsqlDataSource.Create(connectionString));

    /// <summary>
    /// A database from a URL: <c>sqlite:path</c> (or a bare file path), <c>mysql://user:pass@host:port/db</c>,
    /// <c>postgres://user:pass@host:port/db</c> (<c>postgresql://</c> too); or an ADO.NET connection
    /// string when <paramref name="engine"/> is given.
    /// </summary>
    public static Database Open(string url, Engine? engine = null)
    {
        if (engine is { } e && !url.Contains("://", StringComparison.Ordinal) && !url.StartsWith("sqlite:", StringComparison.Ordinal))
        {
            return e switch
            {
                Engine.Sqlite => url.Contains('=', StringComparison.Ordinal)
                    ? new Database(Engine.Sqlite, SqliteFactory.Instance.CreateDataSource(url))
                    : Sqlite(url),
                Engine.MySql => MySql(url),
                _ => Postgres(url),
            };
        }
        return DatabaseUrl.Parse(url) switch
        {
            (Engine.Sqlite, var cs) => Sqlite(cs),
            (Engine.MySql, var cs) => MySql(cs),
            (_, var cs) => Postgres(cs),
        };
    }

    /// <inheritdoc/>
    public async ValueTask DisposeAsync()
    {
        if (_ownsSource)
        {
            await _source.DisposeAsync();
        }
        ClearPool();
    }

    /// <summary>Drop this database's pooled connections (before deleting a SQLite file or dropping a database).</summary>
    public void ClearPool()
    {
        switch (Engine)
        {
            case Engine.Sqlite:
                SqliteConnection.ClearAllPools();
                break;
            case Engine.MySql:
                MySqlConnection.ClearAllPools();
                break;
            case Engine.Postgres:
                NpgsqlConnection.ClearAllPools();
                break;
        }
    }

    // ---------------------------------------------------------------------------------------
    // Connections and transactions

    private TransactionFrame? Frame()
    {
        for (var frame = TransactionContext.Current; frame is not null; frame = frame.Parent)
        {
            if (ReferenceEquals(frame.Database, this))
            {
                return frame;
            }
        }
        return null;
    }

    /// <summary>Whether code runs inside a transaction on this database.</summary>
    public bool InTransaction => Frame() is not null;

    /// <summary>A new open connection from the pool.</summary>
    public async Task<DbConnection> OpenConnectionAsync(CancellationToken cancellation = default)
    {
        var connection = await _source.OpenConnectionAsync(cancellation);
        if (Engine == Engine.Sqlite)
        {
            await using var command = connection.CreateCommand();
            command.CommandText = "PRAGMA busy_timeout = 30000";
            await command.ExecuteNonQueryAsync(cancellation);
        }
        return connection;
    }

    /// <summary>
    /// Run <paramref name="fn"/> in a transaction; queries made in it join it. A transaction the
    /// database cancels (deadlock, lock timeout, busy) runs again from the start, up to
    /// <see cref="Attempts"/> times; nested, fn runs once as a savepoint and only the outermost
    /// transaction runs again. Callbacks registered with <see cref="AfterCommitAsync"/> run after the
    /// outermost commit, outside any transaction.
    /// </summary>
    public async Task<T> TransactionAsync<T>(Func<Task<T>> fn, CancellationToken cancellation = default)
    {
        var outer = Frame();
        if (outer is not null)
        {
            var transaction = (DbTransaction)outer.Transaction;
            var name = "egypay_sp_" + Interlocked.Increment(ref _savepoints).ToString(CultureInfo.InvariantCulture);
            await ExecuteOnAsync(transaction, "SAVEPOINT " + name, [], cancellation);
            T result;
            try
            {
                result = await TransactionContext.RunAsync(
                    new TransactionFrame
                    {
                        Transaction = transaction,
                        Database = this,
                        Foreign = outer.Foreign,
                        AfterCommit = outer.AfterCommit,
                        Parent = TransactionContext.Current,
                    },
                    fn);
            }
            catch (Exception error)
            {
                try
                {
                    await ExecuteOnAsync(transaction, "ROLLBACK TO SAVEPOINT " + name, [], CancellationToken.None);
                }
                catch (DbException)
                {
                    // The transaction is already aborted; the outermost one rolls back.
                }
                throw Wrap(error);
            }
            await ExecuteOnAsync(transaction, "RELEASE SAVEPOINT " + name, [], cancellation);
            return result;
        }

        for (var attempt = 1; ; attempt++)
        {
            var hooks = new List<Func<Task>>();
            T result;
            try
            {
                await using var connection = await OpenConnectionAsync(cancellation);
                await using var transaction = await connection.BeginTransactionAsync(cancellation);
                try
                {
                    result = await TransactionContext.RunAsync(
                        new TransactionFrame
                        {
                            Transaction = transaction,
                            Database = this,
                            Foreign = false,
                            AfterCommit = hooks,
                            Parent = TransactionContext.Current,
                        },
                        fn);
                    await transaction.CommitAsync(cancellation);
                }
                catch
                {
                    try
                    {
                        await transaction.RollbackAsync(CancellationToken.None);
                    }
                    catch (Exception)
                    {
                        // The connection is gone or the transaction already ended.
                    }
                    throw;
                }
            }
            catch (Exception error)
            {
                if (attempt < Attempts && Retryable(error) && !cancellation.IsCancellationRequested)
                {
                    Interlocked.Increment(ref _retries);
                    await Task.Delay(5 * attempt + Random.Shared.Next(7), CancellationToken.None);
                    continue;
                }
                throw Wrap(error);
            }
            await RunHooksAsync(hooks);
            return result;
        }
    }

    /// <summary>Run <paramref name="fn"/> in a transaction.</summary>
    public Task TransactionAsync(Func<Task> fn, CancellationToken cancellation = default) =>
        TransactionAsync(async () =>
        {
            await fn();
            return true;
        }, cancellation);

    /// <summary>
    /// Run <paramref name="fn"/> inside the application's transaction (on this database): egypay's
    /// queries join it and provider calls are refused inside it. Outbox deliveries and other
    /// after-commit work wait until the application calls <see cref="CommitAsync(DbTransaction, CancellationToken)"/>
    /// (or <see cref="RunAfterCommitAsync"/> after committing itself); they never run when it rolls back.
    /// </summary>
    public async Task<T> WithinTransactionAsync<T>(DbTransaction transaction, Func<Task<T>> fn)
    {
        var hooks = BoundHooks.GetOrCreateValue(transaction);
        return await TransactionContext.RunAsync(
            new TransactionFrame
            {
                Transaction = transaction,
                Database = this,
                Foreign = true,
                AfterCommit = hooks,
                Parent = TransactionContext.Current,
            },
            fn);
    }

    /// <summary>Commit an application transaction bound with <see cref="WithinTransactionAsync{T}"/>, then run its after-commit work.</summary>
    public async Task CommitAsync(DbTransaction transaction, CancellationToken cancellation = default)
    {
        await transaction.CommitAsync(cancellation);
        await RunAfterCommitAsync(transaction);
    }

    /// <summary>Run the after-commit work of an application transaction that has committed.</summary>
    public async Task RunAfterCommitAsync(DbTransaction transaction)
    {
        if (BoundHooks.TryGetValue(transaction, out var hooks))
        {
            BoundHooks.Remove(transaction);
            await RunHooksAsync(hooks);
        }
    }

    /// <summary>Run <paramref name="callback"/> after the current transaction on this database commits (now when there is none).</summary>
    public async Task AfterCommitAsync(Func<Task> callback)
    {
        var frame = Frame();
        if (frame is null)
        {
            await callback();
            return;
        }
        lock (frame.AfterCommit)
        {
            frame.AfterCommit.Add(callback);
        }
    }

    private static async Task RunHooksAsync(List<Func<Task>> hooks)
    {
        foreach (var hook in hooks.ToArray())
        {
            await TransactionContext.OutsideAsync(hook);
        }
    }

    // ---------------------------------------------------------------------------------------
    // Statements

    /// <summary>A query on table, joining the current transaction.</summary>
    public Query Table(string name) => new(this, name);

    /// <summary>An identifier quoted for the engine.</summary>
    public string Quote(string identifier) => Engine == Engine.MySql
        ? "`" + identifier.Replace("`", "``", StringComparison.Ordinal) + "`"
        : "\"" + identifier.Replace("\"", "\"\"", StringComparison.Ordinal) + "\"";

    /// <summary>Run a statement with <c>?</c> placeholders; the number of rows it changed.</summary>
    public Task<int> ExecuteAsync(string sql, params object?[] bindings) => ExecuteAsync(sql, bindings, CancellationToken.None);

    /// <summary>Run a statement with <c>?</c> placeholders; the number of rows it changed.</summary>
    public async Task<int> ExecuteAsync(string sql, IReadOnlyList<object?> bindings, CancellationToken cancellation)
    {
        try
        {
            return await WithCommandAsync(sql, bindings, c => c.ExecuteNonQueryAsync(cancellation), cancellation);
        }
        catch (Exception error) when (error is not EgypayException)
        {
            throw Wrap(error);
        }
    }

    /// <summary>The rows of a query with <c>?</c> placeholders.</summary>
    public Task<List<Row>> QueryAsync(string sql, params object?[] bindings) => QueryAsync(sql, bindings, CancellationToken.None);

    /// <summary>The rows of a query with <c>?</c> placeholders.</summary>
    public async Task<List<Row>> QueryAsync(string sql, IReadOnlyList<object?> bindings, CancellationToken cancellation)
    {
        try
        {
            return await WithCommandAsync(sql, bindings, async command =>
            {
                var rows = new List<Row>();
                await using var reader = await command.ExecuteReaderAsync(cancellation);
                while (await reader.ReadAsync(cancellation))
                {
                    var values = new Dictionary<string, object?>(reader.FieldCount, StringComparer.OrdinalIgnoreCase);
                    for (var i = 0; i < reader.FieldCount; i++)
                    {
                        values[reader.GetName(i)] = reader.IsDBNull(i) ? null : reader.GetValue(i);
                    }
                    rows.Add(new Row(values));
                }
                return rows;
            }, cancellation);
        }
        catch (Exception error) when (error is not EgypayException)
        {
            throw Wrap(error);
        }
    }

    /// <summary>Insert a row unless a unique index already holds it; the number of rows inserted.</summary>
    public async Task<int> InsertOrIgnoreAsync(string table, IReadOnlyDictionary<string, object?> values, CancellationToken cancellation = default)
    {
        var (columns, placeholders, bindings) = InsertParts(values);
        var sql = Engine == Engine.MySql
            ? $"insert ignore into {Quote(table)} ({columns}) values ({placeholders})"
            : $"insert into {Quote(table)} ({columns}) values ({placeholders}) on conflict do nothing";
        return await ExecuteAsync(sql, bindings, cancellation);
    }

    /// <summary>Insert a row; its id.</summary>
    public async Task<long> InsertGetIdAsync(string table, IReadOnlyDictionary<string, object?> values, CancellationToken cancellation = default)
    {
        var (columns, placeholders, bindings) = InsertParts(values);
        var sql = $"insert into {Quote(table)} ({columns}) values ({placeholders})";
        try
        {
            if (Engine == Engine.MySql)
            {
                return await WithCommandAsync(sql, bindings, async command =>
                {
                    await command.ExecuteNonQueryAsync(cancellation);
                    return ((MySqlCommand)command).LastInsertedId;
                }, cancellation);
            }
            return await WithCommandAsync(sql + " returning " + Quote("id"), bindings, async command =>
                Convert.ToInt64(await command.ExecuteScalarAsync(cancellation), CultureInfo.InvariantCulture), cancellation);
        }
        catch (Exception error) when (error is not EgypayException)
        {
            throw Wrap(error);
        }
    }

    /// <summary>Insert a row.</summary>
    public async Task InsertAsync(string table, IReadOnlyDictionary<string, object?> values, CancellationToken cancellation = default)
    {
        var (columns, placeholders, bindings) = InsertParts(values);
        await ExecuteAsync($"insert into {Quote(table)} ({columns}) values ({placeholders})", bindings, cancellation);
    }

    private (string Columns, string Placeholders, List<object?> Bindings) InsertParts(IReadOnlyDictionary<string, object?> values)
    {
        var columns = new List<string>();
        var placeholders = new List<string>();
        var bindings = new List<object?>();
        foreach (var (key, value) in values)
        {
            columns.Add(Quote(key));
            if (value is Raw raw)
            {
                placeholders.Add(raw.Sql);
                bindings.AddRange(raw.Bindings);
            }
            else
            {
                placeholders.Add("?");
                bindings.Add(value);
            }
        }
        return (string.Join(", ", columns), string.Join(", ", placeholders), bindings);
    }

    private async Task<T> WithCommandAsync<T>(string sql, IReadOnlyList<object?> bindings, Func<DbCommand, Task<T>> run, CancellationToken cancellation)
    {
        var frame = Frame();
        if (frame is not null)
        {
            var transaction = (DbTransaction)frame.Transaction;
            await using var command = Command(transaction.Connection!, transaction, sql, bindings);
            return await run(command);
        }
        await using var connection = await OpenConnectionAsync(cancellation);
        await using var standalone = Command(connection, null, sql, bindings);
        return await run(standalone);
    }

    private async Task ExecuteOnAsync(DbTransaction transaction, string sql, IReadOnlyList<object?> bindings, CancellationToken cancellation)
    {
        await using var command = Command(transaction.Connection!, transaction, sql, bindings);
        await command.ExecuteNonQueryAsync(cancellation);
    }

    private DbCommand Command(DbConnection connection, DbTransaction? transaction, string sql, IReadOnlyList<object?> bindings)
    {
        var command = connection.CreateCommand();
        command.Transaction = transaction;
        var text = new StringBuilder(sql.Length + 16);
        var n = 0;
        var quote = '\0';
        foreach (var ch in sql)
        {
            if (quote != '\0')
            {
                if (ch == quote)
                {
                    quote = '\0';
                }
                text.Append(ch);
                continue;
            }
            if (ch is '\'' or '"' or '`')
            {
                quote = ch;
                text.Append(ch);
                continue;
            }
            if (ch == '?')
            {
                if (n >= bindings.Count)
                {
                    throw new InvalidOperationException("more placeholders than bindings in: " + sql);
                }
                var name = "@p" + n.ToString(CultureInfo.InvariantCulture);
                var parameter = command.CreateParameter();
                parameter.ParameterName = name;
                parameter.Value = Value(bindings[n]) ?? DBNull.Value;
                command.Parameters.Add(parameter);
                text.Append(name);
                n++;
                continue;
            }
            text.Append(ch);
        }
        if (n != bindings.Count)
        {
            throw new InvalidOperationException("fewer placeholders than bindings in: " + sql);
        }
        command.CommandText = text.ToString();
        command.CommandType = CommandType.Text;
        return command;
    }

    /// <summary>One value as the engine stores it (timestamps as UTC wall-clock values, booleans as the engine's).</summary>
    public object? Value(object? value) => value switch
    {
        null => null,
        DateTimeOffset at => TimestampValue(at),
        DateTime at => TimestampValue(new DateTimeOffset(DateTime.SpecifyKind(at, DateTimeKind.Utc))),
        bool b when Engine != Engine.Postgres => b ? 1L : 0L,
        int i => (long)i,
        _ => value,
    };

    private object TimestampValue(DateTimeOffset at)
    {
        var utc = at.UtcDateTime;
        var seconds = new DateTime(utc.Year, utc.Month, utc.Day, utc.Hour, utc.Minute, utc.Second, DateTimeKind.Unspecified);
        return Engine == Engine.Sqlite ? TimestampText(at) : seconds;
    }

    /// <summary>A UTC timestamp as stored: <c>YYYY-MM-DD HH:MM:SS</c>.</summary>
    public static string TimestampText(DateTimeOffset at) =>
        at.UtcDateTime.ToString("yyyy-MM-dd HH:mm:ss", CultureInfo.InvariantCulture);

    // ---------------------------------------------------------------------------------------
    // Failures

    /// <summary>The kind of failure an exception from a driver is.</summary>
    public static Failure FailureOf(Exception? error)
    {
        for (var e = error; e is not null; e = e.InnerException)
        {
            switch (e)
            {
                case PostgresException pg:
                    return pg.SqlState switch
                    {
                        "40P01" or "40001" => Failure.Deadlock,
                        "55P03" => Failure.LockTimeout,
                        "57P01" or "57P02" or "57P03" or "08006" or "08003" => Failure.LostConnection,
                        _ => Failure.None,
                    };
                case MySqlException my:
                    return my.Number switch
                    {
                        1213 => Failure.Deadlock,
                        1205 => Failure.LockTimeout,
                        2006 or 2013 => Failure.LostConnection,
                        _ => my.ErrorCode is MySqlErrorCode.UnableToConnectToHost ? Failure.LostConnection : Failure.None,
                    };
                case SqliteException lite:
                    return lite.SqliteErrorCode is 5 or 6 ? Failure.LockTimeout : Failure.None;
                case NpgsqlException { InnerException: IOException or System.Net.Sockets.SocketException }:
                    return Failure.LostConnection;
            }
        }
        return Failure.None;
    }

    /// <summary>Whether an exception is a unique-index violation.</summary>
    public static bool IsUniqueViolation(Exception? error)
    {
        for (var e = error; e is not null; e = e.InnerException)
        {
            switch (e)
            {
                case PostgresException pg:
                    return pg.SqlState == "23505";
                case MySqlException my:
                    return my.Number == 1062;
                case SqliteException lite:
                    return lite.SqliteErrorCode == 19 && lite.SqliteExtendedErrorCode is 2067 or 1555;
            }
        }
        return false;
    }

    /// <summary>A database error as an egypay <c>database</c> error (egypay errors pass through).</summary>
    public static EgypayException Wrap(Exception error)
    {
        if (error is EgypayException e)
        {
            return e;
        }
        var failure = FailureOf(error);
        return Errors.Database(error, failure != Failure.None);
    }

    private static bool Retryable(Exception error)
    {
        if (error is EgypayException e)
        {
            if (e.Code != ErrorCode.Database)
            {
                return false;
            }
            if (e.Retryable)
            {
                return true;
            }
            return FailureOf(e.InnerException) is Failure.Deadlock or Failure.LockTimeout;
        }
        return FailureOf(error) is Failure.Deadlock or Failure.LockTimeout;
    }
}
