using System.Data.Common;
using Egypay.Db;

namespace Egypay.Migrations;

/// <summary>Options of <see cref="Migrator.MigrateAsync"/>.</summary>
public sealed class MigrateOptions
{
    /// <summary>
    /// The tenant whose own database this is (database-per-tenant): rows written before tenant ids
    /// existed become the tenant's.
    /// </summary>
    public string? Tenant { get; init; }

    /// <summary>Called with each migration's name just before it runs.</summary>
    public Action<string>? Starting { get; init; }
}

/// <summary>
/// Runs migrations and records them in Laravel's <c>migrations</c> table (<c>id</c>, <c>migration</c>,
/// <c>batch</c>), so a database migrated by Laravel or another egypay port is recognised as up to date.
/// </summary>
public static class Migrator
{
    /// <summary>The table that records which migrations have run.</summary>
    public const string MigrationsTable = "migrations";

    /// <summary>The PostgreSQL advisory lock migrations hold: <c>laravel</c> in ASCII.</summary>
    private const string PgLock = "30506441374066028";

    private static string HasTableSql(Engine e) => e switch
    {
        Engine.Postgres => "select count(*) as n from information_schema.tables where table_schema = current_schema() and table_name = ? and table_type = 'BASE TABLE'",
        Engine.MySql => "select count(*) as n from information_schema.tables where table_schema = database() and table_name = ? and table_type = 'BASE TABLE'",
        _ => "select count(*) as n from sqlite_master where type = 'table' and name = ?",
    };

    /// <summary>Whether the database has a table.</summary>
    public static async Task<bool> HasTableAsync(Database db, string table)
    {
        var rows = await db.QueryAsync(HasTableSql(db.Engine), table);
        return rows.Count > 0 && rows[0].Long("n") > 0;
    }

    private static List<Migration> Sorted(IEnumerable<Migration> list)
    {
        var seen = new HashSet<string>(StringComparer.Ordinal);
        var items = list.ToList();
        foreach (var m in items)
        {
            if (m.Name.Length == 0)
            {
                throw new InvalidOperationException("a migration has no name");
            }
            if (!seen.Add(m.Name))
            {
                throw new InvalidOperationException($"two migrations are named `{m.Name}`");
            }
        }
        return [.. items.OrderBy(m => m.Name, StringComparer.Ordinal)];
    }

    private static async Task CreateTableAsync(Database db)
    {
        await db.TransactionAsync(async () =>
        {
            if (await HasTableAsync(db, MigrationsTable))
            {
                return;
            }
            var t = new Blueprint(db.Engine);
            t.Increments("id");
            t.String("migration");
            t.Integer("batch");
            foreach (var sql in t.CreateSql(MigrationsTable))
            {
                await db.ExecuteAsync(sql);
            }
        });
    }

    private static async Task<Dictionary<string, long>> RanAsync(Database db)
    {
        var rows = await db.Table(MigrationsTable).Select("migration", "batch").OrderBy("id").GetAsync();
        var output = new Dictionary<string, long>(StringComparer.Ordinal);
        foreach (var row in rows)
        {
            output[row.Text("migration")] = row.Long("batch");
        }
        return output;
    }

    private static async Task<Func<Task>> LockAsync(Database db)
    {
        if (db.Engine == Engine.Sqlite)
        {
            return () => Task.CompletedTask;
        }
        var connection = await db.OpenConnectionAsync();
        DbTransaction? holder = null;
        var release = "";
        try
        {
            holder = await connection.BeginTransactionAsync();
            await using var command = connection.CreateCommand();
            command.Transaction = holder;
            if (db.Engine == Engine.Postgres)
            {
                command.CommandText = $"select 1 from set_config('idle_in_transaction_session_timeout', '0', true), pg_advisory_xact_lock({PgLock})";
                await command.ExecuteNonQueryAsync();
            }
            else
            {
                const string name = "left(concat('laravel_migrations:', database()), 64)";
                command.CommandText = $"select get_lock({name}, 86400)";
                var acquired = Row.ToLong(await command.ExecuteScalarAsync());
                if (acquired != 1)
                {
                    throw new InvalidOperationException("another migrate held the migration lock for a day");
                }
                release = $"select release_lock({name})";
            }
        }
        catch
        {
            if (holder is not null)
            {
                await holder.DisposeAsync();
            }
            await connection.DisposeAsync();
            throw;
        }
        return async () =>
        {
            try
            {
                if (release.Length > 0)
                {
                    await using var command = connection.CreateCommand();
                    command.Transaction = holder;
                    command.CommandText = release;
                    await command.ExecuteNonQueryAsync();
                }
            }
            finally
            {
                try
                {
                    await holder.RollbackAsync();
                }
                catch (DbException)
                {
                    // Already ended.
                }
                await holder.DisposeAsync();
                await connection.DisposeAsync();
            }
        };
    }

    /// <summary>
    /// Runs every pending migration of list in ascending name order and returns how many ran. The
    /// migrations of one call share one batch number; each runs in a transaction that also records
    /// it (MySQL commits DDL implicitly, so a failing migration there can leave earlier statements
    /// applied). A failure stops the run, keeping the migrations before it.
    /// </summary>
    public static async Task<int> MigrateAsync(Database db, IEnumerable<Migration> list, MigrateOptions? options = null)
    {
        options ??= new MigrateOptions();
        var ordered = Sorted(list);
        var unlock = await LockAsync(db);
        try
        {
            await CreateTableAsync(db);
            var done = await RanAsync(db);
            long batch = 1;
            foreach (var b in done.Values)
            {
                batch = Math.Max(batch, b + 1);
            }
            var ctx = new MigrationContext(db, options.Tenant);
            var count = 0;
            foreach (var migration in ordered)
            {
                if (done.ContainsKey(migration.Name))
                {
                    continue;
                }
                options.Starting?.Invoke(migration.Name);
                var applied = false;
                try
                {
                    await db.TransactionAsync(async () =>
                    {
                        if (await db.Table(MigrationsTable).Where("migration", migration.Name).ExistsAsync())
                        {
                            return;
                        }
                        await migration.Run(ctx);
                        await db.InsertAsync(MigrationsTable, new Dictionary<string, object?> { ["migration"] = migration.Name, ["batch"] = batch });
                        applied = true;
                    });
                }
                catch (Exception error)
                {
                    throw new InvalidOperationException($"migration `{migration.Name}` failed: {error.InnerException?.Message ?? error.Message}", error);
                }
                if (applied)
                {
                    count++;
                }
            }
            return count;
        }
        finally
        {
            await unlock();
        }
    }

    /// <summary>The names of list's migrations the database hasn't run yet, in the order they would run.</summary>
    public static async Task<IReadOnlyList<string>> PendingAsync(Database db, IEnumerable<Migration> list)
    {
        var ordered = Sorted(list);
        var done = await HasTableAsync(db, MigrationsTable) ? await RanAsync(db) : [];
        return [.. ordered.Where(m => !done.ContainsKey(m.Name)).Select(m => m.Name)];
    }
}
