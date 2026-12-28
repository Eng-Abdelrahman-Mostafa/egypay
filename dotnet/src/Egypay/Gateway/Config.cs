using System.Globalization;
using System.Text;
using System.Text.Json.Nodes;

namespace Egypay.Gateway;

/// <summary>Which provider environment a gateway talks to (R4).</summary>
public enum Mode
{
    Sandbox,
    Live,
}

/// <summary>Where each owner's rows live.</summary>
public enum StorageMode
{
    /// <summary>Every owner's rows in the central database, told apart by <c>tenant_id</c>.</summary>
    Central,

    /// <summary>Each owner's rows on its own connection (a database per tenant).</summary>
    Scoped,
}

/// <summary>How a webhook's paid amount is checked against the attempt (R23, R49).</summary>
public enum AmountPolicy
{
    Exact,
    AtLeast,
}

/// <summary>Parsing of the configuration words.</summary>
public static class ConfigWords
{
    public static string Wire(this Mode mode) => mode == Mode.Live ? "live" : "sandbox";

    public static string Wire(this StorageMode storage) => storage == StorageMode.Scoped ? "scoped" : "central";

    public static string Wire(this AmountPolicy policy) => policy == AmountPolicy.AtLeast ? "at_least" : "exact";

    /// <summary>Parse a mode: sandbox|test|staging or live|production|prod; otherwise <c>config</c>.</summary>
    public static Mode ParseMode(string value) =>
        TryParseMode(value) ?? throw Errors.Config($"`{value.Trim().ToLowerInvariant()}` is not a mode (sandbox or live)");

    /// <summary>Parse a mode, or null.</summary>
    public static Mode? TryParseMode(string value) => value.Trim().ToLowerInvariant() switch
    {
        "sandbox" or "test" or "staging" => Mode.Sandbox,
        "live" or "production" or "prod" => Mode.Live,
        _ => null,
    };

    /// <summary>Parse a storage word: central, or scoped|tenant.</summary>
    public static StorageMode? ParseStorage(string value) => value.Trim().ToLowerInvariant() switch
    {
        "central" => StorageMode.Central,
        "scoped" or "tenant" => StorageMode.Scoped,
        _ => null,
    };

    /// <summary>Parse an amount policy: exact, or at_least|at-least|covers.</summary>
    public static AmountPolicy? ParseAmountPolicy(string value) => value.Trim().ToLowerInvariant() switch
    {
        "exact" => AmountPolicy.Exact,
        "at_least" or "at-least" or "covers" => AmountPolicy.AtLeast,
        _ => null,
    };

    /// <summary>A gateway name's environment segment: upper-case letters and digits, anything else <c>_</c>.</summary>
    public static string EnvName(string name)
    {
        var sb = new StringBuilder(name.Length);
        foreach (var ch in name)
        {
            if (ch is >= 'a' and <= 'z')
            {
                sb.Append(char.ToUpperInvariant(ch));
            }
            else if (ch is (>= 'A' and <= 'Z') or (>= '0' and <= '9'))
            {
                sb.Append(ch);
            }
            else
            {
                sb.Append('_');
            }
        }
        return sb.ToString();
    }

    /// <summary>A comma-separated list, trimmed, blanks dropped.</summary>
    public static List<string> List(string value) =>
        value.Split(',').Select(p => p.Trim()).Where(p => p.Length > 0).ToList();

    /// <summary>Options every gateway reads besides its own.</summary>
    public static readonly IReadOnlyList<string> CommonOptions =
        ["enabled", "methods", "currencies", "min_minor", "max_minor", "amount_policy", "label", "logo"];
}

/// <summary>A credential value: never printed, logged or serialized.</summary>
public sealed class Secret
{
    /// <summary>What a secret prints as.</summary>
    public const string Redacted = "[redacted]";

    private readonly string _value;

    public Secret(string value) => _value = value;

    public string Expose() => _value;

    public bool IsEmpty => _value.Trim().Length == 0;

    public override string ToString() => Redacted;
}

/// <summary>The keys a driver reads (<c>EGYPAY_&lt;GATEWAY&gt;_&lt;KEY&gt;</c>).</summary>
public sealed record ConfigKeys(IReadOnlyList<string> Secrets, IReadOnlyList<string> Options, IReadOnlyList<string> Required)
{
    /// <summary>The required keys a config lacks.</summary>
    public IReadOnlyList<string> Missing(DriverConfig config)
    {
        var out_ = new List<string>();
        foreach (var key in Required)
        {
            if (Secrets.Contains(key))
            {
                if (config.SecretOrNull(key) is null)
                {
                    out_.Add(key);
                }
            }
            else if (config.Get(key) is null)
            {
                out_.Add(key);
            }
        }
        return out_;
    }
}

/// <summary>A gateway's resolved configuration: the driver, mode, credentials and options.</summary>
public sealed class DriverConfig
{
    public DriverConfig(string driver, string? name = null)
    {
        Driver = driver;
        Name = name ?? driver;
    }

    public string Name { get; set; }
    public string Driver { get; set; }
    public Mode Mode { get; set; } = Mode.Sandbox;
    public Dictionary<string, Secret> Credentials { get; private set; } = new(StringComparer.Ordinal);
    public Dictionary<string, string> Options { get; private set; } = new(StringComparer.Ordinal);

    public DriverConfig Clone()
    {
        var copy = new DriverConfig(Driver, Name) { Mode = Mode };
        copy.Credentials = new Dictionary<string, Secret>(Credentials, StringComparer.Ordinal);
        copy.Options = new Dictionary<string, string>(Options, StringComparer.Ordinal);
        return copy;
    }

    public DriverConfig Using(string driver)
    {
        Driver = driver;
        return this;
    }

    public DriverConfig Named(string name)
    {
        Name = name;
        return this;
    }

    public DriverConfig WithMode(Mode mode)
    {
        Mode = mode;
        return this;
    }

    public DriverConfig Credential(string key, string value)
    {
        Credentials[key] = new Secret(value);
        return this;
    }

    public DriverConfig Option(string key, string value)
    {
        Options[key] = value;
        return this;
    }

    /// <summary>A credential, or not_configured when missing or blank.</summary>
    public string Secret(string key) => SecretOrNull(key) ?? throw Errors.NotConfigured(Name, key);

    /// <summary>A credential, or null when missing or blank.</summary>
    public string? SecretOrNull(string key) =>
        Credentials.TryGetValue(key, out var s) && !s.IsEmpty ? s.Expose() : null;

    /// <summary>An option, or not_configured.</summary>
    public string Require(string key) => Get(key) ?? throw Errors.NotConfigured(Name, key);

    /// <summary>An option, trimmed; null when missing or blank.</summary>
    public string? Get(string key)
    {
        if (!Options.TryGetValue(key, out var v))
        {
            return null;
        }
        var t = v.Trim();
        return t.Length == 0 ? null : t;
    }

    public string GetOr(string key, string fallback) => Get(key) ?? fallback;

    /// <summary>The base URL: the <c>base_url</c> option, else the mode's, without a trailing slash.</summary>
    public string BaseUrl(string sandbox, string live) =>
        (Get("base_url") ?? (Mode == Mode.Live ? live : sandbox)).TrimEnd('/');

    public bool IsEnabled
    {
        get
        {
            var v = Get("enabled");
            return v is null || v.ToLowerInvariant() is not ("false" or "0" or "no" or "off");
        }
    }

    public IReadOnlyList<string>? Methods => Csv(Get("methods"));

    public IReadOnlyList<string>? Currencies => Csv(Get("currencies"))?.Select(c => c.ToUpperInvariant()).ToList();

    private long? IntOption(string key)
    {
        var v = Get(key);
        if (v is null)
        {
            return null;
        }
        var digits = v.StartsWith('+') || v.StartsWith('-') ? v[1..] : v;
        if (digits.Length == 0 || !digits.All(char.IsAsciiDigit))
        {
            return null;
        }
        return long.TryParse(v, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var n) ? n : null;
    }

    public long? MinMinor => IntOption("min_minor");

    public long? MaxMinor => IntOption("max_minor");

    public AmountPolicy AmountPolicy =>
        Get("amount_policy") is { } v ? ConfigWords.ParseAmountPolicy(v) ?? AmountPolicy.Exact : AmountPolicy.Exact;

    public string Label => GetOr("label", Name);

    public string Logo => GetOr("logo", Driver);

    /// <summary>Every non-empty credential value (to redact).</summary>
    public IReadOnlyList<string> SecretValues() =>
        Credentials.Values.Select(s => s.Expose()).Where(s => s.Length > 0).ToList();

    /// <summary>Read <c>EGYPAY_&lt;NAME&gt;_&lt;KEY&gt;</c> variables for these keys, the mode and the driver.</summary>
    public DriverConfig ReadEnv(Func<string, string?> env, IEnumerable<string> secrets, IEnumerable<string> options)
    {
        var prefix = "EGYPAY_" + ConfigWords.EnvName(Name) + "_";
        foreach (var key in secrets)
        {
            if (env(prefix + key.ToUpperInvariant()) is { } v)
            {
                Credential(key, v);
            }
        }
        foreach (var key in options)
        {
            if (env(prefix + key.ToUpperInvariant()) is { } v)
            {
                Option(key, v);
            }
        }
        if (env(prefix + "MODE") is { } mode && ConfigWords.TryParseMode(mode) is { } parsed)
        {
            Mode = parsed;
        }
        if (env(prefix + "DRIVER") is { } driver)
        {
            Driver = driver;
        }
        return this;
    }

    /// <summary>A JSON form with every secret redacted.</summary>
    public JsonObject ToJson()
    {
        var credentials = new JsonObject();
        foreach (var k in Credentials.Keys)
        {
            credentials[k] = Gateway.Secret.Redacted;
        }
        var options = new JsonObject();
        foreach (var (k, v) in Options)
        {
            options[k] = v;
        }
        return new JsonObject
        {
            ["name"] = Name,
            ["driver"] = Driver,
            ["mode"] = Mode.Wire(),
            ["credentials"] = credentials,
            ["options"] = options,
        };
    }

    public override string ToString() => Json.Encode(ToJson());

    private static List<string>? Csv(string? value)
    {
        if (value is null)
        {
            return null;
        }
        return value.Split(',').Select(p => p.Trim().ToLowerInvariant()).Where(p => p.Length > 0).ToList();
    }
}
