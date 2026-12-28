using System.Globalization;
using Egypay.Db;

namespace Egypay.Testing;

/// <summary>A fresh, throwaway database and the cleanup that drops it.</summary>
public sealed class FreshDatabase : IAsyncDisposable
{
    private readonly Func<Task> _cleanup;
    private bool _disposed;

    internal FreshDatabase(Database db, string name, Func<Task> cleanup)
    {
        Db = db;
        Name = name;
        _cleanup = cleanup;
    }

    /// <summary>The database.</summary>
    public Database Db { get; }

    /// <summary>The database's name (the SQLite file's base name).</summary>
    public string Name { get; }

    /// <inheritdoc/>
    public async ValueTask DisposeAsync()
    {
        if (_disposed)
        {
            return;
        }
        _disposed = true;
        await _cleanup();
    }
}

/// <summary>
/// Fresh, throwaway databases for tests: SQLite always, MySQL and PostgreSQL when
/// <c>EGYPAY_TEST_MYSQL_URL</c> / <c>EGYPAY_TEST_POSTGRES_URL</c> name a server (a URL whose
/// database part is replaced by a new database per call).
/// </summary>
public static class TestDatabases
{
    private static long _next;

    /// <summary>The engines, in the order tests run them.</summary>
    public static IReadOnlyList<Engine> All { get; } = [Engine.Sqlite, Engine.MySql, Engine.Postgres];

    /// <summary>The engine's name as the spec writes it.</summary>
    public static string Name(Engine engine) => engine switch
    {
        Engine.Sqlite => "sqlite",
        Engine.MySql => "mysql",
        _ => "postgres",
    };

    /// <summary>An engine from its spec name.</summary>
    public static Engine Parse(string name) => name switch
    {
        "sqlite" => Engine.Sqlite,
        "mysql" => Engine.MySql,
        "postgres" or "pgsql" or "postgresql" => Engine.Postgres,
        _ => throw new ArgumentException($"unknown engine `{name}`", nameof(name)),
    };

    /// <summary>The server URL of an engine: '' for SQLite, null when the engine is not configured in this run.</summary>
    public static string? Server(Engine engine) => engine switch
    {
        Engine.Sqlite => "",
        Engine.MySql => NonEmpty(Environment.GetEnvironmentVariable("EGYPAY_TEST_MYSQL_URL")),
        _ => NonEmpty(Environment.GetEnvironmentVariable("EGYPAY_TEST_POSTGRES_URL")),
    };

    /// <summary>The engines configured in this run.</summary>
    public static IReadOnlyList<Engine> Configured() => [.. All.Where(e => Server(e) is not null)];

    private static string? NonEmpty(string? s) => string.IsNullOrEmpty(s) ? null : s;

    /// <summary>A new empty database on engine; dispose it to drop it.</summary>
    public static async Task<FreshDatabase> FreshAsync(Engine engine)
    {
        var url = Server(engine) ?? throw new InvalidOperationException($"{Name(engine)} is not configured");
        var n = Interlocked.Increment(ref _next);
        var name = string.Create(CultureInfo.InvariantCulture, $"egypay_dotnet_{Environment.ProcessId}_{n}");
        if (engine == Engine.Sqlite)
        {
            var dir = Directory.CreateTempSubdirectory("egypay-db-").FullName;
            var lite = Database.Sqlite(Path.Combine(dir, name + ".sqlite"));
            await lite.ExecuteAsync("PRAGMA journal_mode = WAL");
            return new FreshDatabase(lite, name, async () =>
            {
                await lite.DisposeAsync();
                try
                {
                    Directory.Delete(dir, true);
                }
                catch (IOException)
                {
                    // A file still open; the temp directory is cleaned up eventually.
                }
            });
        }
        var admin = Database.Open(url);
        try
        {
            await admin.ExecuteAsync("CREATE DATABASE " + name);
        }
        catch
        {
            await admin.DisposeAsync();
            throw;
        }
        var db = Database.Open(DatabaseUrl.WithDatabase(url, name));
        return new FreshDatabase(db, name, async () =>
        {
            await db.DisposeAsync();
            try
            {
                await admin.ExecuteAsync("DROP DATABASE " + name);
            }
            finally
            {
                await admin.DisposeAsync();
            }
        });
    }
}
