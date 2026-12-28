using System.Collections;
using System.Diagnostics;
using System.Text.Json.Nodes;
using Egypay.Gateway;
using Egypay.Tenancy;

namespace Egypay.Settings;

/// <summary>
/// Setting values from environment variables: <c>EGYPAY__CURRENCY=SAR</c> for the central
/// application, <c>EGYPAY__TENANT_7__CURRENCY=SAR</c> for tenant 7 (group uppercased, double
/// underscores, the setting name lowercased). A value that parses as JSON is used as JSON,
/// anything else as a string. <c>EGYPAY__LOCKED__MODE</c> sets a locked central value.
/// </summary>
public sealed class EnvSettings : ISettingsProvider
{
    private readonly List<KeyValuePair<string, string>>? _vars;

    /// <summary>Settings read from the process environment on every lookup.</summary>
    public EnvSettings()
    {
    }

    /// <summary>Settings read from vars instead of the process environment (tests, dotenv maps).</summary>
    public EnvSettings(IEnumerable<KeyValuePair<string, string>> vars) => _vars = [.. vars];

    private IEnumerable<KeyValuePair<string, string>> Environment()
    {
        if (_vars is not null)
        {
            return _vars;
        }
        var list = new List<KeyValuePair<string, string>>();
        foreach (DictionaryEntry entry in System.Environment.GetEnvironmentVariables())
        {
            if (entry.Key is string key && entry.Value is string value)
            {
                list.Add(new(key, value));
            }
        }
        return list;
    }

    private static JsonNode? Value(string raw) => Json.TryDecode(raw, out var value) ? value : JsonValue.Create(raw);

    /// <inheritdoc/>
    public ValueTask<IReadOnlyDictionary<string, SettingValue>> LoadAsync(Ctx ctx, string owner, string group)
    {
        var prefix = group.ToUpperInvariant() + "__";
        var values = new Dictionary<string, SettingValue>(StringComparer.Ordinal);
        foreach (var (key, raw) in Environment())
        {
            if (!key.StartsWith(prefix, StringComparison.Ordinal))
            {
                continue;
            }
            var rest = key[prefix.Length..];
            if (owner == Scope.CentralOwner)
            {
                if (rest.StartsWith("LOCKED__", StringComparison.Ordinal))
                {
                    values[rest[8..].ToLowerInvariant()] = new SettingValue(Value(raw), true);
                }
                else if (!rest.StartsWith("TENANT_", StringComparison.Ordinal))
                {
                    values.TryAdd(rest.ToLowerInvariant(), new SettingValue(Value(raw)));
                }
                continue;
            }
            var tenantPrefix = "TENANT_" + owner.ToUpperInvariant() + "__";
            if (rest.StartsWith(tenantPrefix, StringComparison.Ordinal))
            {
                values[rest[tenantPrefix.Length..].ToLowerInvariant()] = new SettingValue(Value(raw));
            }
        }
        return ValueTask.FromResult<IReadOnlyDictionary<string, SettingValue>>(values);
    }
}

/// <summary>
/// A tenant's values from its own record: the egypay data the tenant resolver returns for it.
/// Central lookups, and groups other than egypay's, get nothing. It is the provider an
/// application gets when tenancy is on and it registers none.
/// </summary>
public sealed class TenantDataSettings(EgypayManager egypay) : ISettingsProvider
{
    /// <summary>The manager whose tenant resolver is read.</summary>
    public EgypayManager Egypay { get; } = egypay;

    /// <inheritdoc/>
    public async ValueTask<IReadOnlyDictionary<string, SettingValue>> LoadAsync(Ctx ctx, string owner, string group)
    {
        var values = new Dictionary<string, SettingValue>(StringComparer.Ordinal);
        if (owner == Scope.CentralOwner || group != EgypaySettings.Group || Egypay.Tenancy is not { } tenants)
        {
            return values;
        }
        TenantRecord? found;
        try
        {
            found = await tenants.TenantAsync(ctx, owner);
        }
        catch (Exception error) when (error is not EgypayException)
        {
            throw Errors.Framework(error.Message, error);
        }
        if (found?.Data is { } data)
        {
            foreach (var (name, value) in data)
            {
                values[name] = new SettingValue(Json.Clone(value));
            }
        }
        return values;
    }
}

/// <summary>A provider's answers cached per owner and group for a TTL (60 seconds unless set).</summary>
public sealed class CachedSettings(ISettingsProvider inner) : ISettingsProvider
{
    private readonly object _lock = new();
    private readonly Dictionary<(string Owner, string Group), (long At, IReadOnlyDictionary<string, SettingValue> Values)> _entries = [];
    private TimeSpan _ttl = TimeSpan.FromSeconds(60);

    /// <summary>The provider whose answers are cached.</summary>
    public ISettingsProvider Inner { get; } = inner;

    /// <summary>How long an answer is reused.</summary>
    public CachedSettings Ttl(TimeSpan ttl)
    {
        _ttl = ttl;
        return this;
    }

    /// <summary>Drop every cached answer (call after changing stored values).</summary>
    public void ForgetAll()
    {
        lock (_lock)
        {
            _entries.Clear();
        }
    }

    /// <summary>Drop the cached answers of owner.</summary>
    public void Forget(string owner)
    {
        lock (_lock)
        {
            foreach (var key in _entries.Keys.Where(k => k.Owner == owner).ToList())
            {
                _entries.Remove(key);
            }
        }
    }

    private static Dictionary<string, SettingValue> Copy(IReadOnlyDictionary<string, SettingValue> values) =>
        values.ToDictionary(p => p.Key, p => p.Value with { Value = Json.Clone(p.Value.Value) }, StringComparer.Ordinal);

    /// <inheritdoc/>
    public async ValueTask<IReadOnlyDictionary<string, SettingValue>> LoadAsync(Ctx ctx, string owner, string group)
    {
        var key = (owner, group);
        lock (_lock)
        {
            if (_entries.TryGetValue(key, out var entry) && Stopwatch.GetElapsedTime(entry.At) < _ttl)
            {
                return Copy(entry.Values);
            }
        }
        var values = await Inner.LoadAsync(ctx, owner, group);
        lock (_lock)
        {
            _entries[key] = (Stopwatch.GetTimestamp(), Copy(values));
        }
        return values;
    }
}
