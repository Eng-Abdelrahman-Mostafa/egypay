using System.Text.Json.Nodes;
using Egypay.Db;
using Egypay.Gateway;

namespace Egypay.Tenancy;

/// <summary>A tenant a resolver knows, with its egypay data (<c>{"default": …, "drivers": {name: {…}}}</c>; null: none).</summary>
public sealed record TenantRecord(string Id, JsonObject? Data);

/// <summary>
/// What egypay needs from a tenancy implementation: each tenant's egypay data and every tenant's
/// id. egypay depends on no tenancy package.
/// </summary>
public interface ITenantResolver
{
    /// <summary>Tenant id, or null when there is no such tenant.</summary>
    Task<TenantRecord?> TenantAsync(Ctx ctx, string id);

    /// <summary>Every tenant's id (for commands that run per tenant).</summary>
    Task<IReadOnlyList<string>> TenantsAsync(Ctx ctx);
}

/// <summary>
/// Implemented by a tenant resolver whose tenants keep their data in databases of their own
/// (database-per-tenant isolation). With storage <c>scoped</c> a tenant's payment rows are read
/// and written on the database it returns; with storage <c>central</c> every owner's rows stay in
/// the central database. egypay calls it on every query: return the same instance each time.
/// </summary>
public interface ITenantDatabases
{
    /// <summary>Tenant id's own database, or null when it shares the central one.</summary>
    Database? TenantDatabase(Ctx ctx, string id);
}

/// <summary>An in-memory tenant resolver: tenant id → its egypay data.</summary>
public sealed class StaticTenants : ITenantResolver
{
    private readonly Dictionary<string, JsonObject?> _data;

    public StaticTenants(IReadOnlyDictionary<string, JsonObject?>? data = null) =>
        _data = data is null ? new(StringComparer.Ordinal) : new(data, StringComparer.Ordinal);

    public Task<TenantRecord?> TenantAsync(Ctx ctx, string id) =>
        Task.FromResult(_data.TryGetValue(id, out var d) ? new TenantRecord(id, d) : null);

    public Task<IReadOnlyList<string>> TenantsAsync(Ctx ctx) => Task.FromResult<IReadOnlyList<string>>([.. _data.Keys]);
}

/// <summary>Owners and the tenant a call runs as.</summary>
public static class Owners
{
    /// <summary>The owner key of central rows.</summary>
    public const string Central = Scope.CentralOwner;

    /// <summary>ctx running as tenant id ('' leaves every tenant: central).</summary>
    public static Ctx WithTenant(Ctx ctx, string id) => ctx with { Tenant = id };

    /// <summary>The tenant ctx runs as (null outside a tenant).</summary>
    public static string? CurrentTenant(Ctx ctx) => ctx.Tenant is { Length: > 0 } t ? t : null;

    /// <summary>The owner ctx runs as.</summary>
    public static string CurrentOwner(Ctx ctx) => CurrentTenant(ctx) ?? Central;

    /// <summary>The owner a scope stands for in ctx.</summary>
    public static string OwnerOf(Ctx ctx, Scope scope) => scope.Kind switch
    {
        ScopeKind.Central => Central,
        ScopeKind.Tenant => scope.Tenant,
        _ => CurrentOwner(ctx),
    };

    /// <summary>The scope of an owner key.</summary>
    public static Scope ScopeOf(string owner) => owner == Central ? Scope.Central : Scope.ForTenant(owner);
}

/// <summary>Resolves one owner's config of a gateway.</summary>
public interface ICredentialsResolver
{
    Task<DriverConfig> ResolveAsync(Ctx ctx, string owner, string name, EgypayConfig config);
}

/// <summary>Resolves every owner to the configured gateway (one merchant account).</summary>
public sealed class ConfigCredentials : ICredentialsResolver
{
    public Task<DriverConfig> ResolveAsync(Ctx ctx, string owner, string name, EgypayConfig config) =>
        Task.FromResult(config.DriverConfigOf(name));
}

/// <summary>
/// Reads each tenant's own merchant accounts from its egypay data (the central config outside a
/// tenant). A tenant without settings for a gateway has the gateway unconfigured: it never
/// silently uses the central account. Set fallback when tenants share the central account.
/// </summary>
public sealed class TenantCredentials(ITenantResolver? tenants, bool fallback = false) : ICredentialsResolver
{
    public ITenantResolver? Tenants { get; } = tenants;

    public bool Fallback { get; } = fallback;

    public async Task<DriverConfig> ResolveAsync(Ctx ctx, string owner, string name, EgypayConfig config)
    {
        if (owner == Owners.Central || Tenants is null)
        {
            return config.DriverConfigOf(name);
        }
        TenantRecord? found;
        try
        {
            found = await Tenants.TenantAsync(ctx, owner);
        }
        catch (Exception error) when (error is not EgypayException)
        {
            throw Errors.Framework(error.Message, error);
        }
        if (found is null)
        {
            throw Errors.NotFound($"tenant `{owner}`");
        }
        JsonObject? settings = found.Data?["drivers"] is JsonObject drivers && drivers[name] is JsonObject entry ? entry : null;
        var central = config.DriverConfigOf(name);
        DriverConfig Bare() => new DriverConfig(central.Driver).Named(name).WithMode(config.Mode);
        if (settings is null)
        {
            return Fallback ? central : Bare();
        }
        return MergeSettings(Fallback ? central : Bare(), settings);
    }

    /// <summary>
    /// Merge a tenant's settings for one gateway onto a config: "driver" and "mode" are
    /// recognised, the keys the driver declares as secrets become credentials, everything else an option.
    /// </summary>
    public static DriverConfig MergeSettings(DriverConfig config, JsonObject settings)
    {
        if (Json.AsString(settings["driver"]) is { Length: > 0 } driver)
        {
            config.Driver = driver;
        }
        var keys = EgypayConfig.KeysOf(config.Driver);
        foreach (var (key, value) in settings)
        {
            if (value is null)
            {
                continue;
            }
            var text = Json.Kind(value) switch
            {
                System.Text.Json.JsonValueKind.String => Json.AsString(value)!,
                System.Text.Json.JsonValueKind.True => "true",
                System.Text.Json.JsonValueKind.False => "false",
                System.Text.Json.JsonValueKind.Number => Json.NumberSource(value) ?? value.ToJsonString(),
                _ => throw Errors.Config($"tenant setting `{key}` must be a scalar"),
            };
            if (key == "driver")
            {
                continue;
            }
            if (key == "mode")
            {
                config.Mode = ConfigWords.ParseMode(text);
            }
            else if (keys.Secrets.Contains(key))
            {
                config.Credential(key, text);
            }
            else
            {
                config.Option(key, text);
            }
        }
        return config;
    }
}

/// <summary>A function as a credentials resolver.</summary>
public sealed class CredentialsFunc(Func<Ctx, string, string, EgypayConfig, Task<DriverConfig>> resolve) : ICredentialsResolver
{
    public Task<DriverConfig> ResolveAsync(Ctx ctx, string owner, string name, EgypayConfig config) => resolve(ctx, owner, name, config);
}
