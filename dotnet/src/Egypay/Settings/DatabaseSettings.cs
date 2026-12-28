using System.Text.Json.Nodes;
using System.Text.RegularExpressions;
using Egypay.Db;
using Egypay.Gateway;
using Egypay.Tenancy;

namespace Egypay.Settings;

/// <summary>Where <see cref="DatabaseSettings"/> keeps a tenant's rows.</summary>
public enum TenantRows
{
    /// <summary>
    /// <see cref="TenantDatabase"/> when the settings were given tenant databases that return a
    /// database for the tenant, <see cref="CentralTable"/> otherwise.
    /// </summary>
    Auto,

    /// <summary>The <c>settings</c> table of the tenant's own database, under the plain group name (stancl/tenancy + spatie/laravel-settings).</summary>
    TenantDatabase,

    /// <summary>The central table, under the group name made from the tenant template (<c>tenant:{tenant}:{group}</c> by default).</summary>
    CentralTable,
}

/// <summary>
/// Setting values in a spatie/laravel-settings table: one row per property (<c>group</c>,
/// <c>name</c>, <c>locked</c>, <c>payload</c>), <c>payload</c> holding the JSON-encoded value as
/// spatie writes it.
/// </summary>
/// <remarks>
/// Central values are the rows of the group in the central database. A tenant's values are, per
/// <see cref="TenantRows"/>, the rows of the group in its own database or the rows of group
/// <c>tenant:&lt;id&gt;:&lt;group&gt;</c> in the central table. A row's <c>locked</c> makes a central
/// value final for tenants. An application migrated from PHP keeps using its table; a new one can
/// create it with <see cref="Migrations.EgypayMigrations.SettingsTable"/>.
/// </remarks>
public sealed partial class DatabaseSettings : ISettingsProvider
{
    private string _table = "settings";
    private Database? _connection;
    private ITenantDatabases? _tenants;
    private TenantRows _tenantRows = TenantRows.Auto;
    private string _tenantGroup = "tenant:{tenant}:{group}";

    [GeneratedRegex("^[A-Za-z0-9_.]+$")]
    private static partial Regex TableName();

    /// <summary>Read another table (letters, digits, <c>_</c> and <c>.</c>); throws on an invalid name.</summary>
    public DatabaseSettings Table(string table)
    {
        if (!TableName().IsMatch(table))
        {
            throw new ArgumentException("invalid settings table name `" + table + "`", nameof(table));
        }
        _table = table;
        return this;
    }

    /// <summary>Read central rows (and central-table tenant rows) on connection instead of the caller's.</summary>
    public DatabaseSettings Connection(Database connection)
    {
        _connection = connection;
        return this;
    }

    /// <summary>
    /// Each tenant's own database (database-per-tenant isolation); with <see cref="TenantRows.Auto"/>
    /// a tenant it returns a database for keeps its rows there.
    /// </summary>
    public DatabaseSettings TenantDatabases(ITenantDatabases tenants)
    {
        _tenants = tenants;
        return this;
    }

    /// <summary>Where tenants' rows are.</summary>
    public DatabaseSettings TenantRowsIn(TenantRows rows)
    {
        _tenantRows = rows;
        return this;
    }

    /// <summary>
    /// The group name of a tenant's rows in the central table; <c>{tenant}</c> and <c>{group}</c>
    /// are replaced. Default <c>tenant:{tenant}:{group}</c>.
    /// </summary>
    public DatabaseSettings TenantGroup(string template)
    {
        _tenantGroup = template;
        return this;
    }

    /// <summary>The connection holding owner's rows of group and their group name there.</summary>
    private (Database Db, string Group) Place(Ctx ctx, string owner, string group)
    {
        Database Central() => _connection ?? ctx.Database ?? throw Errors.Config("the settings table needs a database connection");
        if (owner == Scope.CentralOwner)
        {
            return (Central(), group);
        }
        if (_tenantRows != TenantRows.CentralTable && _tenants?.TenantDatabase(ctx, owner) is { } own)
        {
            return (own, group);
        }
        if (_tenantRows == TenantRows.TenantDatabase)
        {
            throw Errors.NotFound("the database of tenant `" + owner + "`");
        }
        var name = _tenantGroup.Replace("{tenant}", owner, StringComparison.Ordinal).Replace("{group}", group, StringComparison.Ordinal);
        return (Central(), name);
    }

    private static string JsonParam(Database db) => db.Engine == Engine.Sqlite ? "?" : "CAST(? AS JSON)";

    private static string PayloadText(Database db) => db.Engine == Engine.MySql ? "CAST(payload AS CHAR)" : "CAST(payload AS TEXT)";

    /// <summary>The values of group stored for owner.</summary>
    public async ValueTask<IReadOnlyDictionary<string, SettingValue>> LoadAsync(Ctx ctx, string owner, string group)
    {
        var (db, name) = Place(ctx, owner, group);
        var rows = await db.QueryAsync(
            "SELECT name, " + PayloadText(db) + " AS payload, CASE WHEN locked THEN 1 ELSE 0 END AS locked FROM " + _table +
            " WHERE " + db.Quote("group") + " = ?",
            [name],
            ctx.Cancellation);
        var values = new Dictionary<string, SettingValue>(StringComparer.Ordinal);
        foreach (var row in rows)
        {
            var property = row.Text("name");
            JsonNode? value = null;
            if (row.TextOrNull("payload") is { } payload)
            {
                try
                {
                    value = Json.Decode(payload);
                }
                catch (System.Text.Json.JsonException e)
                {
                    throw Errors.Config($"settings row {name}.{property}: payload isn't JSON: {e.Message}");
                }
            }
            values[property] = new SettingValue(value, row.Long("locked") != 0);
        }
        return values;
    }

    /// <summary>Store group.name for owner (insert or replace), as an admin screen would.</summary>
    public async Task PutAsync(Ctx ctx, string owner, string group, string name, JsonNode? value, bool locked = false)
    {
        var (db, groupName) = Place(ctx, owner, group);
        var payload = Json.Encode(value);
        var column = db.Quote("group");
        var changed = await db.ExecuteAsync(
            "UPDATE " + _table + " SET payload = " + JsonParam(db) + ", locked = ?, updated_at = CURRENT_TIMESTAMP WHERE " + column + " = ? AND name = ?",
            [payload, locked, groupName, name],
            ctx.Cancellation);
        if (changed > 0)
        {
            return;
        }
        // MySQL counts changed rows only: an unchanged value updates nothing but exists.
        var found = await db.QueryAsync("SELECT 1 AS found FROM " + _table + " WHERE " + column + " = ? AND name = ?", [groupName, name], ctx.Cancellation);
        if (found.Count > 0)
        {
            return;
        }
        await db.ExecuteAsync(
            "INSERT INTO " + _table + " (" + column + ", name, locked, payload, created_at, updated_at) VALUES (?, ?, ?, " + JsonParam(db) +
            ", CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)",
            [groupName, name, locked, payload],
            ctx.Cancellation);
    }

    /// <summary>Delete group.name of owner.</summary>
    public async Task ForgetAsync(Ctx ctx, string owner, string group, string name)
    {
        var (db, groupName) = Place(ctx, owner, group);
        await db.ExecuteAsync("DELETE FROM " + _table + " WHERE " + db.Quote("group") + " = ? AND name = ?", [groupName, name], ctx.Cancellation);
    }
}

/// <summary>
/// Resolves each owner's gateway configs from settings groups (see <see cref="Settings.Credentials"/>);
/// the configuration supplies each gateway's driver, mode and common options.
/// </summary>
public sealed class SettingsCredentials(ISettingsProvider provider) : ICredentialsResolver
{
    /// <summary>The credential maps and reading rules.</summary>
    public Credentials Credentials { get; } = new(provider);

    /// <summary>Read driver config name with m.</summary>
    public SettingsCredentials Map(string name, CredentialMap m)
    {
        Credentials.Map(name, m);
        return this;
    }

    /// <summary>Decrypt with crypt instead of the application key (APP_KEY).</summary>
    public SettingsCredentials WithCrypt(Crypt crypt)
    {
        Credentials.WithCrypt(crypt);
        return this;
    }

    /// <summary>Use the central rows for a tenant that has none for a driver. Off by default.</summary>
    public SettingsCredentials InheritCentral(bool inherit)
    {
        Credentials.InheritCentral(inherit);
        return this;
    }

    /// <summary>Whether drivers without a map fall back to the configuration (default true); otherwise not configured.</summary>
    public SettingsCredentials UnmappedFromConfig(bool fallback)
    {
        Credentials.UnmappedFromConfig(fallback);
        return this;
    }

    /// <summary>Implements <see cref="ICredentialsResolver"/>.</summary>
    public Task<DriverConfig> ResolveAsync(Ctx ctx, string owner, string name, EgypayConfig config) =>
        Credentials.ReadAsync(ctx, owner, name, new ConfigBase(config));

    private sealed class ConfigBase(EgypayConfig config) : IBaseConfigs
    {
        public DriverConfig Driver(string name) => config.DriverConfigOf(name);
    }
}
