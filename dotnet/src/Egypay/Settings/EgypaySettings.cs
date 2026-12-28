using System.Text.Json;
using System.Text.Json.Nodes;
using Egypay.Gateway;
using Egypay.Routing;

namespace Egypay.Settings;

/// <summary>
/// egypay's own settings group for one owner, layered over the configuration: the default
/// gateway, the routing order, the mode and per-gateway options.
/// </summary>
public sealed class EgypaySettings
{
    /// <summary>egypay's own settings group: default, route, mode and gateways.</summary>
    public const string Group = "egypay";

    /// <summary>Settings of owner (no values applied yet).</summary>
    public EgypaySettings(string owner, string defaultGateway, List<string> route, Mode mode, Dictionary<string, Dictionary<string, string>> gateways)
    {
        Owner = owner;
        DefaultGateway = defaultGateway;
        Route = route;
        Mode = mode;
        Gateways = gateways;
    }

    /// <summary>The owner these settings belong to.</summary>
    public string Owner { get; }

    /// <summary>The gateway a call without one uses.</summary>
    public string DefaultGateway { get; set; }

    /// <summary>The routing order (empty: the default gateway alone).</summary>
    public List<string> Route { get; set; }

    /// <summary>The mode.</summary>
    public Mode Mode { get; set; }

    /// <summary>Per-gateway options (enabled, methods, …) as strings, merged over the configuration's.</summary>
    public Dictionary<string, Dictionary<string, string>> Gateways { get; }

    /// <summary>The routing order: <see cref="Route"/>, else the default gateway alone.</summary>
    public Route RouteOrder() => Route.Count == 0 ? Routing.Route.Of(DefaultGateway) : Routing.Route.Of([.. Route]);

    /// <summary>Apply the owner's per-gateway options to a resolved driver config (availability and display only).</summary>
    public void Apply(DriverConfig config)
    {
        if (!Gateways.TryGetValue(config.Name, out var options))
        {
            return;
        }
        foreach (var (key, value) in options)
        {
            if (ConfigWords.CommonOptions.Contains(key))
            {
                config.Option(key, value);
            }
        }
    }

    /// <summary>
    /// The values of group for owner merged over every provider: central values first, then (for
    /// a tenant) the tenant's values except keys a central value locked.
    /// </summary>
    public static async Task<Dictionary<string, JsonNode?>> ResolveAsync(Ctx ctx, IReadOnlyList<ISettingsProvider> providers, string owner, string group)
    {
        var merged = new Dictionary<string, JsonNode?>(StringComparer.Ordinal);
        var locked = new HashSet<string>(StringComparer.Ordinal);
        foreach (var provider in providers)
        {
            foreach (var (name, value) in await provider.LoadAsync(ctx, Scope.CentralOwner, group))
            {
                if (value.Locked)
                {
                    locked.Add(name);
                }
                merged[name] = value.Value;
            }
        }
        if (owner != Scope.CentralOwner)
        {
            foreach (var provider in providers)
            {
                foreach (var (name, value) in await provider.LoadAsync(ctx, owner, group))
                {
                    if (!locked.Contains(name))
                    {
                        merged[name] = value.Value;
                    }
                }
            }
        }
        return merged;
    }

    /// <summary>Every provider's own stored value of one setting for owner (not merged, no central fallback), in provider order.</summary>
    public static async Task<List<SettingValue>> SettingValuesAsync(Ctx ctx, IReadOnlyList<ISettingsProvider> providers, string owner, string group, string name)
    {
        var values = new List<SettingValue>();
        foreach (var provider in providers)
        {
            if ((await provider.LoadAsync(ctx, owner, group)).TryGetValue(name, out var value))
            {
                values.Add(value);
            }
        }
        return values;
    }

    /// <summary>An owner's settings from merged values over the configuration.</summary>
    public static EgypaySettings FromMap(string owner, EgypayConfig config, IReadOnlyDictionary<string, JsonNode?> merged)
    {
        var gateways = new Dictionary<string, Dictionary<string, string>>(StringComparer.Ordinal);
        foreach (var (name, driver) in config.Drivers)
        {
            gateways[name] = new Dictionary<string, string>(driver.Options, StringComparer.Ordinal);
        }
        var settings = new EgypaySettings(owner, config.Default, [.. config.Routing.Route], config.Mode, gateways);
        if (Json.AsString(merged.GetValueOrDefault("default")) is { } defaultGateway)
        {
            settings.DefaultGateway = defaultGateway;
        }
        var route = merged.GetValueOrDefault("route");
        switch (route)
        {
            case null:
                break; // the configuration's
            case JsonArray items:
                settings.Route = [.. items.Select(Json.AsString).OfType<string>()];
                break;
            case JsonValue when Json.AsString(route) is { } text:
                settings.Route = ConfigWords.List(text);
                break;
            default:
                throw Errors.Config("setting `egypay.route` must be a list");
        }
        if (Json.AsString(merged.GetValueOrDefault("mode")) is { } mode)
        {
            settings.Mode = ConfigWords.ParseMode(mode);
        }
        switch (merged.GetValueOrDefault("gateways"))
        {
            case null:
                break; // the configuration's
            case JsonObject configured:
                foreach (var (gateway, options) in configured)
                {
                    if (options is not JsonObject entries)
                    {
                        throw Errors.Config($"setting `egypay.gateways.{gateway}` must be an object");
                    }
                    if (!settings.Gateways.TryGetValue(gateway, out var entry))
                    {
                        settings.Gateways[gateway] = entry = new Dictionary<string, string>(StringComparer.Ordinal);
                    }
                    foreach (var (key, value) in entries)
                    {
                        if (Scalar(value) is { } text)
                        {
                            entry[key] = text;
                        }
                    }
                }
                break;
            default:
                throw Errors.Config("setting `egypay.gateways` must be an object");
        }
        return settings;
    }

    private static string? Scalar(JsonNode? value) => Json.Kind(value) switch
    {
        JsonValueKind.String => Json.AsString(value),
        JsonValueKind.Number => Json.NumberSource(value),
        JsonValueKind.True => "true",
        JsonValueKind.False => "false",
        JsonValueKind.Array => string.Join(",", value!.AsArray().Select(Scalar).OfType<string>()),
        _ => null,
    };
}
