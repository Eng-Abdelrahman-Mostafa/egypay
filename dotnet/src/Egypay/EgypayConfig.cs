using Egypay.Drivers;
using Egypay.Gateway;

namespace Egypay;

/// <summary>How webhooks are processed.</summary>
public sealed class WebhookConfig
{
    /// <summary>Process verified webhooks on the queue instead of during the request.</summary>
    public bool Queue { get; set; }

    /// <summary>The queue webhook jobs run on.</summary>
    public string QueueName { get; set; } = "default";

    /// <summary>The replay window in seconds for signed timestamps (0: each driver's own).</summary>
    public long Tolerance { get; set; }

    public WebhookConfig Clone() => (WebhookConfig)MemberwiseClone();
}

/// <summary>Where the return route sends the payer.</summary>
public sealed class ReturnConfig
{
    public string SuccessUrl { get; set; } = "/";
    public string FailureUrl { get; set; } = "/";
    public string PendingUrl { get; set; } = "/";

    public ReturnConfig Clone() => (ReturnConfig)MemberwiseClone();
}

/// <summary>
/// The routed checkout's settings that the core reads. The routing slice adds the rules, FX and
/// admin settings in its own part of this partial class and reads them in
/// <see cref="EgypayConfig.ReadRoutingEnv"/>.
/// </summary>
public sealed partial class RoutingConfig
{
    /// <summary>The routed checkout's gateway order (primary first).</summary>
    public List<string> Route { get; set; } = [];

    /// <summary>How many outages in a row open a gateway's circuit.</summary>
    public long CircuitThreshold { get; set; } = 5;

    /// <summary>How long (seconds) an open circuit stays open.</summary>
    public long CircuitCooldown { get; set; } = 60;

    public RoutingConfig Clone()
    {
        var copy = (RoutingConfig)MemberwiseClone();
        copy.Route = [.. Route];
        CloneMore(copy);
        return copy;
    }

    /// <summary>Copies what the routing slice's part of the class holds.</summary>
    partial void CloneMore(RoutingConfig copy);
}

/// <summary>egypay's configuration: <see cref="Defaults"/> holds the defaults and <see cref="FromEnv"/> reads the environment.</summary>
public sealed partial class EgypayConfig
{
    /// <summary>The gateway used when a call names none.</summary>
    public string Default { get; set; } = "paymob";

    /// <summary>The default mode of every gateway.</summary>
    public Mode Mode { get; set; } = Mode.Sandbox;

    /// <summary>Where the routes are mounted (without slashes).</summary>
    public string Prefix { get; set; } = "egypay";

    /// <summary>Mount the webhook, callback and return routes.</summary>
    public bool Routes { get; set; } = true;

    /// <summary>Mount GET /{prefix}/transactions/{reference}.</summary>
    public bool StatusRoute { get; set; }

    /// <summary>The base of the webhook and return URLs sent to providers.</summary>
    public string AppUrl { get; set; } = "http://localhost";

    public WebhookConfig Webhook { get; set; } = new();

    public ReturnConfig Returns { get; set; } = new();

    /// <summary>The provider call timeout in seconds.</summary>
    public long HttpTimeout { get; set; } = 30;

    /// <summary>How many minutes a payment stays open before reconciliation inquires it.</summary>
    public long ReconcileAfter { get; set; } = 15;

    /// <summary>How old (days) a payment reconciliation still inquires.</summary>
    public long ReconcileMaxAgeDays { get; set; } = 14;

    /// <summary>Where the tables live (central or scoped).</summary>
    public StorageMode Storage { get; set; } = StorageMode.Central;

    public RoutingConfig Routing { get; set; } = new();

    /// <summary>The gateways the single callback URL tries (empty: every configured one).</summary>
    public List<string> CallbackGateways { get; set; } = [];

    /// <summary>The gateways' configs by name.</summary>
    public Dictionary<string, DriverConfig> Drivers { get; set; } = new(StringComparer.Ordinal);

    /// <summary>The configuration without any environment.</summary>
    public static EgypayConfig Defaults() => new();

    /// <summary>The process environment (unset and empty variables are absent).</summary>
    public static string? OsEnv(string key) => Environment.GetEnvironmentVariable(key) is { Length: > 0 } v ? v : null;

    /// <summary>Variables from a map (for tests and embedding); empty values are absent.</summary>
    public static Func<string, string?> MapEnv(IReadOnlyDictionary<string, string> vars) =>
        key => vars.TryGetValue(key, out var v) && v.Length > 0 ? v : null;

    private static bool? EnvBool(Func<string, string?> env, string key) => env(key)?.Trim().ToLowerInvariant() switch
    {
        null => null,
        "1" or "true" or "yes" or "on" => true,
        "0" or "false" or "no" or "off" => false,
        _ => null,
    };

    private static long? EnvUint(Func<string, string?> env, string key)
    {
        var t = env(key)?.Trim();
        if (t is null || t.Length == 0 || !t.All(char.IsAsciiDigit))
        {
            return null;
        }
        return long.TryParse(t, System.Globalization.NumberStyles.None, System.Globalization.CultureInfo.InvariantCulture, out var n) ? n : null;
    }

    /// <summary>The config keys a driver reads (none for a driver whose port is not finished).</summary>
    internal static ConfigKeys KeysOf(string driver)
    {
        try
        {
            return DriverRegistry.ConfigKeysOf(driver);
        }
        catch (NotImplementedException)
        {
            return new ConfigKeys([], [], []);
        }
    }

    /// <summary>
    /// The configuration read from env (default: the process environment). Every built-in driver
    /// plus those EGYPAY_DRIVERS lists gets a config read from EGYPAY_&lt;NAME&gt;_&lt;KEY&gt;.
    /// </summary>
    public static EgypayConfig FromEnv(Func<string, string?>? env = null)
    {
        env ??= OsEnv;
        var c = Defaults();
        if (env("EGYPAY_DEFAULT") is { } v)
        {
            c.Default = v.Trim();
        }
        if (env("EGYPAY_MODE") is { } mode && ConfigWords.TryParseMode(mode) is { } m)
        {
            c.Mode = m;
        }
        if (env("EGYPAY_PREFIX") is { } prefix)
        {
            c.Prefix = prefix.Trim('/');
        }
        if (EnvBool(env, "EGYPAY_ROUTES") is { } routes)
        {
            c.Routes = routes;
        }
        if (EnvBool(env, "EGYPAY_STATUS_ROUTE") is { } status)
        {
            c.StatusRoute = status;
        }
        if (env("APP_URL") is { } app)
        {
            c.AppUrl = app.TrimEnd('/');
        }
        if (EnvBool(env, "EGYPAY_WEBHOOK_QUEUE") is { } queue)
        {
            c.Webhook.Queue = queue;
        }
        if (env("EGYPAY_WEBHOOK_QUEUE_NAME") is { } queueName)
        {
            c.Webhook.QueueName = queueName;
        }
        if (EnvUint(env, "EGYPAY_WEBHOOK_TOLERANCE") is { } tolerance)
        {
            c.Webhook.Tolerance = tolerance;
        }
        if (env("EGYPAY_RETURN_SUCCESS_URL") is { } success)
        {
            c.Returns.SuccessUrl = success;
        }
        if (env("EGYPAY_RETURN_FAILURE_URL") is { } failure)
        {
            c.Returns.FailureUrl = failure;
        }
        if (env("EGYPAY_RETURN_PENDING_URL") is { } pending)
        {
            c.Returns.PendingUrl = pending;
        }
        if (EnvUint(env, "EGYPAY_HTTP_TIMEOUT") is { } timeout)
        {
            c.HttpTimeout = timeout;
        }
        if (env("EGYPAY_STORAGE") is { } storage && ConfigWords.ParseStorage(storage) is { } s)
        {
            c.Storage = s;
        }
        if (env("EGYPAY_ROUTE") is { } route)
        {
            c.Routing.Route = ConfigWords.List(route);
        }
        if (EnvUint(env, "EGYPAY_CIRCUIT_THRESHOLD") is { } threshold)
        {
            c.Routing.CircuitThreshold = threshold % (1L << 32);
        }
        if (EnvUint(env, "EGYPAY_CIRCUIT_COOLDOWN") is { } cooldown)
        {
            c.Routing.CircuitCooldown = cooldown;
        }
        ReadRoutingEnv(env, c.Routing);
        if (env("EGYPAY_CALLBACK_GATEWAYS") is { } callback)
        {
            c.CallbackGateways = ConfigWords.List(callback);
        }
        if (EnvUint(env, "EGYPAY_RECONCILE_AFTER") is { } after)
        {
            c.ReconcileAfter = after;
        }
        if (EnvUint(env, "EGYPAY_RECONCILE_MAX_AGE_DAYS") is { } maxAge)
        {
            c.ReconcileMaxAgeDays = maxAge;
        }
        var names = DriverRegistry.DriverNames.ToList();
        if (env("EGYPAY_DRIVERS") is { } extra)
        {
            names.AddRange(ConfigWords.List(extra));
        }
        foreach (var name in names)
        {
            var d = new DriverConfig(name).WithMode(c.Mode);
            d.ReadEnv(env, [], []);
            var keys = KeysOf(d.Driver);
            d.ReadEnv(env, keys.Secrets, keys.Options);
            d.ReadEnv(env, [], ConfigWords.CommonOptions);
            c.Drivers[name] = d;
        }
        return c;
    }

    /// <summary>Reads the routing slice's variables (rules, FX, admin routes); implemented in its part of the class.</summary>
    static partial void ReadRoutingEnv(Func<string, string?> env, RoutingConfig routing);

    /// <summary>A copy of the configuration (driver configs included).</summary>
    public EgypayConfig Clone()
    {
        var copy = (EgypayConfig)MemberwiseClone();
        copy.Webhook = Webhook.Clone();
        copy.Returns = Returns.Clone();
        copy.Routing = Routing.Clone();
        copy.CallbackGateways = [.. CallbackGateways];
        copy.Drivers = Drivers.ToDictionary(p => p.Key, p => p.Value.Clone(), StringComparer.Ordinal);
        return copy;
    }

    /// <summary>Add or replace a gateway's config.</summary>
    public EgypayConfig WithDriver(DriverConfig d)
    {
        Drivers[d.Name] = d;
        return this;
    }

    /// <summary>The config of gateway name (a copy), or a bare config using the driver of the same name.</summary>
    public DriverConfig DriverConfigOf(string name) =>
        Drivers.TryGetValue(name, out var d) ? d.Clone() : new DriverConfig(name).WithMode(Mode);

    /// <summary>The configured gateways' names, sorted.</summary>
    public List<string> DriverNames() => Drivers.Keys.Order(StringComparer.Ordinal).ToList();
}
