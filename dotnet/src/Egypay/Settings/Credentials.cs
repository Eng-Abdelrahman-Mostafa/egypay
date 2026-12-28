using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using Egypay.Gateway;

namespace Egypay.Settings;

/// <summary>One stored setting: its JSON value (the decoded <c>payload</c> column) and, for a central value, whether tenants can't override it.</summary>
/// <param name="Value">The decoded JSON payload (C# null for JSON null).</param>
/// <param name="Locked">The <c>locked</c> column.</param>
public sealed record SettingValue(JsonNode? Value, bool Locked = false);

/// <summary>A source of per-owner setting values (normally the spatie/laravel-settings table).</summary>
public interface ISettingsProvider
{
    /// <summary>
    /// The values of group stored for owner (<see cref="Scope.CentralOwner"/> for central), by
    /// property name; properties it has nothing for are left out. A failed read is an error: a
    /// value that can't be read is never replaced by a default.
    /// </summary>
    ValueTask<IReadOnlyDictionary<string, SettingValue>> LoadAsync(Ctx ctx, string owner, string group);
}

/// <summary>Providers built from code.</summary>
public static class SettingsProvider
{
    /// <summary>A provider that reads rows through a delegate.</summary>
    public static ISettingsProvider From(Func<Ctx, string, string, ValueTask<IReadOnlyDictionary<string, SettingValue>>> load) =>
        new DelegateProvider(load);

    private sealed class DelegateProvider(Func<Ctx, string, string, ValueTask<IReadOnlyDictionary<string, SettingValue>>> load) : ISettingsProvider
    {
        public ValueTask<IReadOnlyDictionary<string, SettingValue>> LoadAsync(Ctx ctx, string owner, string group) => load(ctx, owner, group);
    }
}

/// <summary>Setting values held in memory (tests, or values built in code).</summary>
public sealed class MemorySettingsProvider : ISettingsProvider
{
    private readonly Dictionary<(string Owner, string Group), Dictionary<string, SettingValue>> _rows = [];

    /// <summary>Store property name of group for owner.</summary>
    public MemorySettingsProvider Set(string owner, string group, string name, SettingValue value)
    {
        if (!_rows.TryGetValue((owner, group), out var values))
        {
            values = new Dictionary<string, SettingValue>(StringComparer.Ordinal);
            _rows[(owner, group)] = values;
        }
        values[name] = value;
        return this;
    }

    /// <summary>A copy of the values stored for owner and group.</summary>
    public ValueTask<IReadOnlyDictionary<string, SettingValue>> LoadAsync(Ctx ctx, string owner, string group)
    {
        IReadOnlyDictionary<string, SettingValue> copy = _rows.TryGetValue((owner, group), out var values)
            ? new Dictionary<string, SettingValue>(values, StringComparer.Ordinal)
            : new Dictionary<string, SettingValue>(StringComparer.Ordinal);
        return ValueTask.FromResult(copy);
    }
}

/// <summary>How a settings property is read.</summary>
public enum CredentialKind
{
    /// <summary>A driver option, plain text.</summary>
    Option,

    /// <summary>A driver secret stored in plain text.</summary>
    Secret,

    /// <summary>A driver secret stored with Crypt::encrypt or Crypt::encryptString; a value that doesn't decrypt is an error.</summary>
    Encrypted,

    /// <summary>A driver secret decrypted when it is a Crypt envelope and used as is otherwise.</summary>
    MaybeEncrypted,
}

/// <summary>One mapped property: the settings property, the driver key it fills and how it is read.</summary>
public sealed record CredentialField(string Property, string Key, CredentialKind Kind);

/// <summary>
/// How one settings group maps to a driver's config: which property fills which credential or
/// option, which are encrypted, and which properties hold the mode and whether the gateway is
/// enabled. No group or property name is hard-coded.
/// </summary>
public sealed class CredentialMap(string group)
{
    private readonly List<CredentialField> _fields = [];

    /// <summary>The settings group.</summary>
    public string Group { get; } = group;

    /// <summary>The mapped fields, in order.</summary>
    public IReadOnlyList<CredentialField> Fields => _fields;

    /// <summary>The property holding the mode ("" for none).</summary>
    public string ModeProperty { get; private set; } = "";

    /// <summary>The property holding whether the gateway is enabled ("" for none).</summary>
    public string EnabledProperty { get; private set; } = "";

    /// <summary>The driver behind this config ("" for the base config's).</summary>
    public string DriverName { get; private set; } = "";

    private CredentialMap Push(string key, string property, CredentialKind kind)
    {
        _fields.Add(new CredentialField(property, key, kind));
        return this;
    }

    /// <summary>Read driver option key from property (plain text).</summary>
    public CredentialMap Field(string key, string property) => Push(key, property, CredentialKind.Option);

    /// <summary>Read driver secret key from property, stored in plain text.</summary>
    public CredentialMap Secret(string key, string property) => Push(key, property, CredentialKind.Secret);

    /// <summary>
    /// Read driver secret key from property, stored encrypted with Crypt::encrypt or
    /// Crypt::encryptString. A value that doesn't decrypt is an error, never used as is.
    /// </summary>
    public CredentialMap Encrypted(string key, string property) => Push(key, property, CredentialKind.Encrypted);

    /// <summary>
    /// Read driver secret key from property, decrypted when it is a Crypt envelope and used as is
    /// otherwise (while an application migrates its values to encryption).
    /// </summary>
    public CredentialMap MaybeEncrypted(string key, string property) => Push(key, property, CredentialKind.MaybeEncrypted);

    /// <summary>
    /// Read the mode from property: live/production/prod is live, test/sandbox/staging/testing is
    /// sandbox; anything else is an error (never live by accident).
    /// </summary>
    public CredentialMap ModeField(string property)
    {
        ModeProperty = property;
        return this;
    }

    /// <summary>
    /// Read whether the gateway is enabled from property (a falsy value disables new checkouts;
    /// webhooks of earlier payments are still verified).
    /// </summary>
    public CredentialMap EnabledField(string property)
    {
        EnabledProperty = property;
        return this;
    }

    /// <summary>Set the driver behind this config, when the config name isn't the driver's.</summary>
    public CredentialMap Driver(string driver)
    {
        DriverName = driver;
        return this;
    }
}

/// <summary>
/// Supplies the configured (environment) config of a gateway name: its driver, mode and the
/// common options that stay for a settings-backed owner.
/// </summary>
public interface IBaseConfigs
{
    /// <summary>The name's config (a copy the caller may change).</summary>
    DriverConfig Driver(string name);
}

/// <summary>
/// Base configs from a fixed set, by name; a name without one is a bare sandbox config using the
/// driver of the same name.
/// </summary>
public sealed class BaseConfigs(IReadOnlyDictionary<string, DriverConfig>? configs = null) : IBaseConfigs
{
    private readonly Dictionary<string, DriverConfig> _configs = configs is null
        ? new(StringComparer.Ordinal)
        : new(configs, StringComparer.Ordinal);

    /// <summary>The name's config (a copy).</summary>
    public DriverConfig Driver(string name) => _configs.TryGetValue(name, out var c) ? c.Clone() : new DriverConfig(name);
}

/// <summary>
/// Reads driver configs from settings groups, central and per tenant.
/// </summary>
/// <remarks>
/// Every owner is read on its own: a tenant gets only the rows stored for it, never the central
/// account's secrets, unless <see cref="InheritCentral"/> says so (a platform whose tenants all
/// sell through its account).
/// </remarks>
public sealed class Credentials(ISettingsProvider provider)
{
    private readonly Dictionary<string, CredentialMap> _maps = new(StringComparer.Ordinal);
    private Crypt? _crypt;
    private bool _inheritCentral;
    private bool _unmappedFromConfig = true;

    /// <summary>Read driver config name with m.</summary>
    public Credentials Map(string name, CredentialMap m)
    {
        _maps[name] = m;
        return this;
    }

    /// <summary>Decrypt with crypt instead of the application key (APP_KEY; values written by another application).</summary>
    public Credentials WithCrypt(Crypt crypt)
    {
        _crypt = crypt;
        return this;
    }

    /// <summary>Use the central rows for a tenant that has none for a driver. Off by default.</summary>
    public Credentials InheritCentral(bool inherit)
    {
        _inheritCentral = inherit;
        return this;
    }

    /// <summary>Whether drivers without a map fall back to the base config (default true); otherwise not configured.</summary>
    public Credentials UnmappedFromConfig(bool fallback)
    {
        _unmappedFromConfig = fallback;
        return this;
    }

    /// <summary>The map of config name, or null.</summary>
    public CredentialMap? MapOf(string name) => _maps.GetValueOrDefault(name);

    /// <summary>
    /// The config for gateway name of owner, read from its settings group. baseConfigs supplies
    /// the configured driver, mode and common options (none: a bare sandbox config named after the
    /// driver). A name without a map is the base config (or not_configured when
    /// <see cref="UnmappedFromConfig"/> is off).
    /// </summary>
    /// <remarks>Provider errors, a value that doesn't decrypt and an unknown mode are errors.</remarks>
    public async Task<DriverConfig> ReadAsync(Ctx ctx, string owner, string name, IBaseConfigs? baseConfigs = null)
    {
        baseConfigs ??= new BaseConfigs();
        if (!_maps.TryGetValue(name, out var m))
        {
            if (_unmappedFromConfig)
            {
                return baseConfigs.Driver(name);
            }
            throw Errors.NotConfigured(name, "a settings map");
        }
        var rows = await RowsAsync(ctx, owner, m);
        var defaults = baseConfigs.Driver(name);
        var driver = m.DriverName.Length > 0 ? m.DriverName : defaults.Driver;
        var config = new DriverConfig(driver).Named(name).WithMode(defaults.Mode);
        // Availability and display options from the base config stay; credentials don't leak from
        // the environment into a settings-backed owner.
        foreach (var (key, value) in defaults.Options)
        {
            if (ConfigWords.CommonOptions.Contains(key))
            {
                config.Options[key] = value;
            }
        }
        foreach (var f in m.Fields)
        {
            if (!rows.TryGetValue(f.Property, out var row))
            {
                continue;
            }
            var value = SettingText(row.Value);
            if (string.IsNullOrEmpty(value))
            {
                continue;
            }
            if (f.Kind == CredentialKind.Encrypted || (f.Kind == CredentialKind.MaybeEncrypted && LooksEncrypted(value)))
            {
                value = DecryptSetting(m.Group, f.Property, value);
            }
            if (f.Kind == CredentialKind.Option)
            {
                config.Option(f.Key, value);
            }
            else
            {
                config.Credential(f.Key, value);
            }
        }
        if (m.ModeProperty.Length > 0 && rows.TryGetValue(m.ModeProperty, out var modeRow) && SettingText(modeRow.Value) is { } mode)
        {
            config.Mode = ParseSettingsMode(mode, m.Group);
        }
        if (m.EnabledProperty.Length > 0 && rows.TryGetValue(m.EnabledProperty, out var enabledRow))
        {
            config.Option("enabled", Truthy(enabledRow.Value) ? "true" : "false");
        }
        return config;
    }

    private async Task<IReadOnlyDictionary<string, SettingValue>> RowsAsync(Ctx ctx, string owner, CredentialMap m)
    {
        var rows = await provider.LoadAsync(ctx, owner, m.Group);
        if (rows.Count == 0 && _inheritCentral && owner != Scope.CentralOwner)
        {
            return await provider.LoadAsync(ctx, Scope.CentralOwner, m.Group);
        }
        return rows;
    }

    private string DecryptSetting(string group, string property, string payload)
    {
        var crypt = _crypt ?? Crypt.FromEnv();
        string plain;
        try
        {
            plain = crypt.DecryptString(payload);
        }
        catch (EgypayException e)
        {
            throw Errors.Config($"settings `{group}.{property}`: {e.Detail}");
        }
        // Crypt::encrypt serializes the value first; Crypt::encryptString doesn't.
        JsonNode? value;
        try
        {
            value = Php.Unserialize(plain);
        }
        catch (EgypayException)
        {
            return plain;
        }
        return SettingText(value) ?? throw Errors.Config($"settings `{group}.{property}` decrypted to null");
    }

    /// <summary>Whether value looks like a Laravel Crypt envelope: base64 of a JSON object with iv, value and mac.</summary>
    public static bool LooksEncrypted(string value)
    {
        var data = SettingsJson.StrictBase64(SettingsJson.TrimSpace(value));
        if (data is null)
        {
            return false;
        }
        var envelope = Crypt.ReadObject(Encoding.UTF8.GetString(data));
        return envelope is not null && envelope.ContainsKey("iv") && envelope.ContainsKey("value") && envelope.ContainsKey("mac");
    }

    /// <summary>
    /// A stored value as text: null for JSON null; strings as they are, numbers and booleans as JSON
    /// writes them, arrays and objects as compact JSON (keys in order).
    /// </summary>
    public static string? SettingText(JsonNode? value)
    {
        switch (Json.Kind(value))
        {
            case JsonValueKind.Null:
                return null;
            case JsonValueKind.String:
                return value!.GetValue<string>();
            case JsonValueKind.True:
                return "true";
            case JsonValueKind.False:
                return "false";
            case JsonValueKind.Number:
                var n = SettingsJson.NumberOf(value)!.Value;
                return n.Invalid ? Json.NumberSource(value) : SettingsJson.NumberClassText(n);
        }
        try
        {
            return SettingsJson.JsonText(value);
        }
        catch (FormatException)
        {
            return Json.Encode(value);
        }
    }

    private static Mode ParseSettingsMode(string value, string group)
    {
        var v = SettingsJson.AsciiLower(SettingsJson.TrimSpace(value));
        return v switch
        {
            "live" or "production" or "prod" => Mode.Live,
            "test" or "sandbox" or "staging" or "testing" => Mode.Sandbox,
            _ => throw Errors.Config($"settings group `{group}`: unknown mode `{v}`"),
        };
    }

    private static bool Truthy(JsonNode? value)
    {
        switch (Json.Kind(value))
        {
            case JsonValueKind.True:
                return true;
            case JsonValueKind.String:
                return SettingsJson.AsciiLower(SettingsJson.TrimSpace(value!.GetValue<string>())) is not ("" or "0" or "false" or "no" or "off");
            case JsonValueKind.Number:
                var n = SettingsJson.NumberOf(value)!.Value;
                return n.IsInt && !n.Int.IsZero;
            default:
                return false;
        }
    }
}
