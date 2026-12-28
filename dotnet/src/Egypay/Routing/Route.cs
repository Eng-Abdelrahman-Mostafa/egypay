namespace Egypay.Routing;

/// <summary>
/// The gateways a routed checkout tries, primary first.
/// </summary>
/// <remarks>
/// Failover: a routed checkout tries the candidates in order. After a failure it moves on only when
/// the failure proves the provider holds no payment (unavailable, never sent, explicitly refused).
/// A timeout, a server error, an unreadable answer or a connection that broke after sending stops
/// routing: paying twice is worse than not paying.
/// </remarks>
/// <example><c>Route.Of("paymob").Then("kashier").Then("fawry").Gateways</c> is paymob, kashier, fawry.</example>
public sealed class Route
{
    private readonly IReadOnlyList<string> _list;

    private Route(IReadOnlyList<string> list) => _list = list;

    /// <summary>An empty route.</summary>
    public static Route Empty { get; } = new([]);

    /// <summary>A route through gateways, in order (duplicates and empty names dropped).</summary>
    public static Route Of(params string[] gateways)
    {
        var r = Empty;
        foreach (var g in gateways)
        {
            r = r.Then(g);
        }
        return r;
    }

    /// <summary>Adds a fallback (ignored when empty or already on the route).</summary>
    public Route Then(string gateway) =>
        gateway.Length == 0 || _list.Contains(gateway, StringComparer.Ordinal) ? this : new Route([.. _list, gateway]);

    /// <summary>The gateways, primary first.</summary>
    public IReadOnlyList<string> Gateways => [.. _list];

    /// <summary>Whether the route names no gateway.</summary>
    public bool IsEmpty => _list.Count == 0;
}

/// <summary>An attempt that failed without reaching the provider, so routing moved on.</summary>
/// <param name="Gateway">The gateway.</param>
/// <param name="Reason">Why it was skipped (unavailable, refused, unreachable).</param>
/// <param name="Reference">The attempt's reference, when an attempt was stored.</param>
public sealed record SkippedGateway(string Gateway, string Reason, string? Reference);
