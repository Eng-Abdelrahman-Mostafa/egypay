namespace Egypay.Routing;

/// <summary>The routing admin API: validate, store and export rules, simulate decisions.</summary>
public static partial class RoutingAdmin
{
    private static int _registered;

    /// <summary>Register the routing admin routes and commands (once).</summary>
    internal static void EnsureRegistered()
    {
        if (Interlocked.Exchange(ref _registered, 1) == 1)
        {
            return;
        }
        Register();
    }

    static partial void Register();
}
