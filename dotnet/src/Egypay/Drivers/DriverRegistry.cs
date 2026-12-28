using System.Collections.Concurrent;
using Egypay.Gateway;

namespace Egypay.Drivers;

/// <summary>The built-in drivers and the custom ones an application registers.</summary>
public static class DriverRegistry
{
    private static readonly ConcurrentDictionary<string, Func<IGateway>> Registry = new(StringComparer.Ordinal)
    {
        ["paymob"] = () => new PaymobGateway(),
        ["paymob_legacy"] = () => new PaymobLegacyGateway(),
        ["fawry"] = () => new FawryGateway(),
        ["kashier"] = () => new KashierGateway(),
        ["geidea"] = () => new GeideaGateway(),
        ["paysky"] = () => new PayskyGateway(),
        ["opay"] = () => new OpayGateway(),
        ["fawaterak"] = () => new FawaterakGateway(),
        ["paytabs"] = () => new PaytabsGateway(),
        ["xpay"] = () => new XpayGateway(),
        ["myfatoorah"] = () => new MyfatoorahGateway(),
        ["stripe"] = () => new StripeGateway(),
        ["paypal"] = () => new PaypalGateway(),
        ["fake"] = () => new FakeGateway(),
    };

    private static readonly List<string> Names =
    [
        "paymob", "paymob_legacy", "fawry", "kashier", "geidea", "paysky", "opay", "fawaterak",
        "paytabs", "xpay", "myfatoorah", "stripe", "paypal", "fake",
    ];

    /// <summary>The registered driver names, in the order they are listed.</summary>
    public static IReadOnlyList<string> DriverNames
    {
        get
        {
            lock (Names)
            {
                return [.. Names];
            }
        }
    }

    /// <summary>Register a custom driver (or replace a built-in one).</summary>
    public static void Register(string name, Func<IGateway> build)
    {
        Registry[name] = build;
        lock (Names)
        {
            if (!Names.Contains(name))
            {
                Names.Add(name);
            }
        }
    }

    /// <summary>Every registered driver, in order.</summary>
    public static IReadOnlyList<IGateway> BuiltIn() =>
        DriverNames.Select(n => Registry.TryGetValue(n, out var build) ? build() : null).OfType<IGateway>().ToList();

    /// <summary>A new instance of a driver by name, or null.</summary>
    public static IGateway? Lookup(string name) => Registry.TryGetValue(name, out var build) ? build() : null;

    /// <summary>The config keys a driver reads.</summary>
    public static ConfigKeys ConfigKeysOf(string name) => Lookup(name)?.ConfigKeys ?? new ConfigKeys([], [], []);
}

/// <summary>A driver whose port is in progress: every call throws <see cref="NotImplementedException"/>.</summary>
public abstract class NotPortedGateway(string name) : GatewayBase(name)
{
    public override ConfigKeys ConfigKeys => throw new NotImplementedException($"driver {Name} is not ported yet");

    public override Capabilities Capabilities => throw new NotImplementedException($"driver {Name} is not ported yet");

    public override Task<Checkout> CheckoutAsync(Ctx ctx, DriverConfig config, CheckoutRequest request) =>
        throw new NotImplementedException($"driver {Name} is not ported yet");

    public override Task<Inquiry> InquireAsync(Ctx ctx, DriverConfig config, PaymentRef payment) =>
        throw new NotImplementedException($"driver {Name} is not ported yet");

    public override Task<WebhookEvent> ParseWebhookAsync(Ctx ctx, DriverConfig config, IncomingRequest request) =>
        throw new NotImplementedException($"driver {Name} is not ported yet");
}
