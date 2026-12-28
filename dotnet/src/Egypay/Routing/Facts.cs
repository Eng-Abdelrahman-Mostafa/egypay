using System.Text.Json;
using System.Text.Json.Nodes;
using Egypay.Fx;
using Egypay.Gateway;

namespace Egypay.Routing;

/// <summary>A minimum and/or maximum in one currency (minor units as decimal strings).</summary>
public sealed record Limit(string? MinMinor, string? MaxMinor)
{
    /// <summary>A limit (null: no bound).</summary>
    public static Limit Of(long? min, long? max) => new(min is null ? null : Ascii.Text(min.Value), max is null ? null : Ascii.Text(max.Value));

    /// <summary>The minimum, when set and well-formed.</summary>
    public long? Min => MinMinor is null ? null : Ascii.ParseInt64(MinMinor);

    /// <summary>The maximum, when set and well-formed.</summary>
    public long? Max => MaxMinor is null ? null : Ascii.ParseInt64(MaxMinor);

    /// <summary>The stricter of two limits.</summary>
    public Limit Stricter(Limit other)
    {
        static long? Pick(long? a, long? b, bool larger)
        {
            if (a is not null && b is not null)
            {
                return (a > b) == larger ? a : b;
            }
            return a ?? b;
        }
        return Of(Pick(Min, other.Min, true), Pick(Max, other.Max, false));
    }

    public JsonObject ToJson() => new() { ["min_minor"] = MinMinor, ["max_minor"] = MaxMinor };
}

/// <summary>What evaluation knows about one gateway of the owner.</summary>
public sealed class GatewayFact
{
    /// <summary>The driver behind the config name.</summary>
    public string Driver { get; set; } = "";

    /// <summary>The owner has every required credential.</summary>
    public bool Configured { get; set; }

    /// <summary>Option enabled (default true).</summary>
    public bool Enabled { get; set; } = true;

    /// <summary>The circuit breaker is open.</summary>
    public bool CircuitOpen { get; set; }

    /// <summary>The method kinds it offers (the driver's, narrowed by option methods); empty = unknown.</summary>
    public List<string> Methods { get; set; } = [];

    /// <summary>The presentment currencies it takes; null = any.</summary>
    public List<string>? Currencies { get; set; }

    /// <summary>Methods available only in some currencies.</summary>
    public Dictionary<string, List<string>> MethodCurrencies { get; set; } = new(StringComparer.Ordinal);

    /// <summary>Per-currency limits (<c>{"USD": {"min_minor": "50"}}</c>).</summary>
    public Dictionary<string, Limit> Limits { get; set; } = new(StringComparer.Ordinal);

    /// <summary>The per-currency step (<c>{"KWD": "10"}</c>).</summary>
    public Dictionary<string, string> Granularity { get; set; } = new(StringComparer.Ordinal);

    /// <summary>The currency it settles in by default, when it has one.</summary>
    public string? DefaultCurrency { get; set; }

    /// <summary>The display name.</summary>
    public string? Label { get; set; }

    /// <summary>Whether the gateway takes currency.</summary>
    public bool Takes(string currency) => Currencies is null || Currencies.Any(c => Ascii.EqualFold(c, currency));

    /// <summary>The step amounts in currency must be a multiple of.</summary>
    public long Step(string currency) =>
        Granularity.TryGetValue(currency, out var text) && Ascii.ParseInt64(text) is { } step && step > 0 ? step : 1;

    /// <summary>Reads a gateway fact (enabled defaults to true, the rest to empty).</summary>
    public static GatewayFact FromJson(JsonNode? value)
    {
        var f = new GatewayFact();
        if (value is null)
        {
            return f;
        }
        if (value is not JsonObject o)
        {
            throw new RulesDecodeException("a gateway fact must be an object");
        }
        f.Driver = Facts.DecodeString(o["driver"], "driver") ?? "";
        f.Configured = Facts.DecodeBool(o["configured"], "configured", false);
        f.Enabled = Facts.DecodeBool(o["enabled"], "enabled", true);
        f.CircuitOpen = Facts.DecodeBool(o["circuit_open"], "circuit_open", false);
        f.Methods = Facts.DecodeStrings(o["methods"], "methods") ?? [];
        f.Currencies = Facts.DecodeStrings(o["currencies"], "currencies");
        f.MethodCurrencies = Facts.DecodeMap(o["method_currencies"], "method_currencies", (x, w) => Facts.DecodeStrings(x, w) ?? []);
        f.Limits = Facts.DecodeMap(o["limits"], "limits", (x, w) =>
        {
            if (x is null)
            {
                return new Limit(null, null);
            }
            if (x is not JsonObject lo)
            {
                throw new RulesDecodeException($"{w} must be an object");
            }
            return new Limit(Facts.DecodeString(lo["min_minor"], $"{w}.min_minor"), Facts.DecodeString(lo["max_minor"], $"{w}.max_minor"));
        });
        f.Granularity = Facts.DecodeMap(o["granularity"], "granularity", (x, w) => Facts.DecodeString(x, w) ?? "");
        f.DefaultCurrency = Facts.DecodeString(o["default_currency"], "default_currency");
        f.Label = Facts.DecodeString(o["label"], "label");
        return f;
    }
}

/// <summary>The FX inputs of an evaluation.</summary>
public sealed record FxFacts
{
    public Rounding Rounding { get; init; } = Rounding.HalfUp;

    /// <summary>The configured markup in basis points (a rule's wins).</summary>
    public uint MarkupBps { get; init; }

    /// <summary>The JSON form (markup_bps as a string).</summary>
    public JsonObject ToJson() => new() { ["rounding"] = Rounding.Wire(), ["markup_bps"] = MarkupBps.ToString(System.Globalization.CultureInfo.InvariantCulture) };

    /// <summary>Reads FX facts: rounding (default half_up) and markup_bps (a string or a number).</summary>
    public static FxFacts FromJson(JsonNode? value)
    {
        var o = new FxFacts();
        if (value is null)
        {
            return o;
        }
        if (value is not JsonObject m)
        {
            throw new RulesDecodeException("fx must be an object");
        }
        var rounding = m["rounding"];
        if (rounding is not null)
        {
            o = o with { Rounding = Roundings.FromWire(Json.AsString(rounding)) ?? throw new RulesDecodeException($"unknown rounding mode `{Json.ValueText(rounding)}`") };
        }
        var markup = m["markup_bps"];
        if (Json.AsString(markup) is { } ms)
        {
            o = o with { MarkupBps = RuleAction.ParseU32(ms) ?? throw new RulesDecodeException($"markup_bps: `{ms}` is not a u32") };
        }
        else if (Json.NumberSource(markup) is { } mn)
        {
            o = o with { MarkupBps = (uint)(Ascii.ParseUint(mn, 32) ?? throw new RulesDecodeException("markup_bps: not a u32")) };
        }
        else if (markup is not null)
        {
            throw new RulesDecodeException("markup_bps: expected an integer string");
        }
        return o;
    }
}

/// <summary>
/// Everything evaluation needs to know at the moment it runs: the owner's gateways, the rates
/// (for a stored intent: its locked quotes), FX settings, the settings route and the country →
/// currency table.
/// </summary>
public sealed class GatewayFacts
{
    private static readonly Lazy<Dictionary<string, string>> Builtin = new(() =>
    {
        var table = Json.Decode(EmbeddedData.Read("data/country-currency.json")) as JsonObject ?? [];
        var o = new Dictionary<string, string>(StringComparer.Ordinal);
        foreach (var (k, v) in table)
        {
            if (Json.AsString(v) is { } s)
            {
                o[k] = s;
            }
        }
        return o;
    });

    /// <summary>By config name.</summary>
    public Dictionary<string, GatewayFact> Gateways { get; set; } = new(StringComparer.Ordinal);

    public List<ExchangeRate> Rates { get; set; } = [];

    public FxFacts Fx { get; set; } = new();

    /// <summary>The 0.2 route (egypay.route setting, EGYPAY_ROUTE, else the default gateway).</summary>
    public List<string> SettingsRoute { get; set; } = [];

    /// <summary>Country → currency (empty: the built-in table).</summary>
    public Dictionary<string, string> CountryCurrency { get; set; } = new(StringComparer.Ordinal);

    /// <summary>The built-in country → currency table (spec/data/country-currency.json).</summary>
    public static IReadOnlyDictionary<string, string> BuiltinCountryCurrency => Builtin.Value;

    /// <summary>The currency of country.</summary>
    public string? LocalCurrency(string country) =>
        CountryCurrency.TryGetValue(country, out var c) ? c : Builtin.Value.GetValueOrDefault(country);

    /// <summary>Reads gateway facts (absent fields are empty).</summary>
    public static GatewayFacts FromJson(JsonNode? value)
    {
        var f = new GatewayFacts();
        if (value is null)
        {
            return f;
        }
        if (value is not JsonObject o)
        {
            throw new RulesDecodeException("facts must be an object");
        }
        f.Gateways = Facts.DecodeMap(o["gateways"], "gateways", (x, _) => GatewayFact.FromJson(x));
        var rates = o["rates"];
        if (rates is not null)
        {
            if (rates is not JsonArray a)
            {
                throw new RulesDecodeException("rates must be an array");
            }
            f.Rates = a.Select(Facts.RateFromJson).ToList();
        }
        if (o.ContainsKey("fx"))
        {
            f.Fx = FxFacts.FromJson(o["fx"]);
        }
        f.SettingsRoute = Facts.DecodeStrings(o["settings_route"], "settings_route") ?? [];
        f.CountryCurrency = Facts.DecodeMap(o["country_currency"], "country_currency", (x, w) => Facts.DecodeString(x, w) ?? "");
        return f;
    }
}

/// <summary>The lenient decoders of facts and stored plans.</summary>
internal static class Facts
{
    public static List<string>? DecodeStrings(JsonNode? v, string what)
    {
        if (v is null)
        {
            return null;
        }
        if (v is not JsonArray a || a.Any(s => Json.AsString(s) is null))
        {
            throw new RulesDecodeException($"{what} must be an array of strings");
        }
        return a.Select(s => Json.AsString(s)!).ToList();
    }

    public static string? DecodeString(JsonNode? v, string what) =>
        v is null ? null : Json.AsString(v) ?? throw new RulesDecodeException($"{what} must be a string");

    public static bool DecodeBool(JsonNode? v, string what, bool def) => Json.Kind(v) switch
    {
        JsonValueKind.Null => def,
        JsonValueKind.True => true,
        JsonValueKind.False => false,
        _ => throw new RulesDecodeException($"{what} must be a boolean"),
    };

    public static Dictionary<string, T> DecodeMap<T>(JsonNode? v, string what, Func<JsonNode?, string, T> item)
    {
        var o = new Dictionary<string, T>(StringComparer.Ordinal);
        if (v is null)
        {
            return o;
        }
        if (v is not JsonObject m)
        {
            throw new RulesDecodeException($"{what} must be an object");
        }
        foreach (var (k, x) in m)
        {
            o[k] = item(x, $"{what}.{k}");
        }
        return o;
    }

    /// <summary>Reads a rate (<c>{"from", "to", "rate", "per", "on", "provider"}</c>).</summary>
    public static ExchangeRate RateFromJson(JsonNode? value)
    {
        if (value is not JsonObject o)
        {
            throw new RulesDecodeException("a rate must be an object");
        }
        string Currency(string key) => Currencies.Parse(DecodeString(o[key], key) ?? "");
        return new ExchangeRate
        {
            From = Currency("from"),
            To = Currency("to"),
            Rate = DecodeString(o["rate"], "rate") ?? "",
            Per = DecodeString(o["per"], "per") ?? "",
            On = DecodeString(o["on"], "on"),
            Provider = DecodeString(o["provider"], "provider") ?? "",
        };
    }
}
