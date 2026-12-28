using Egypay.Gateway;

namespace Egypay;

/// <summary>
/// An owner's egypay settings applied to a gateway's config (per-gateway availability options).
/// The settings providers slice implements it; without one configs are used as resolved.
/// </summary>
public interface IOwnerSettings
{
    /// <summary>The config with owner's settings applied (null: unchanged).</summary>
    Task<DriverConfig?> ApplyAsync(Ctx ctx, string owner, DriverConfig config);
}

/// <summary>Where egypay writes what it logs.</summary>
public interface IEgypayLogger
{
    void Debug(string message, IReadOnlyDictionary<string, object?>? attrs = null);

    void Info(string message, IReadOnlyDictionary<string, object?>? attrs = null);

    void Warn(string message, IReadOnlyDictionary<string, object?>? attrs = null);

    void Error(string message, IReadOnlyDictionary<string, object?>? attrs = null);
}

/// <summary>A logger that discards everything (the default).</summary>
public sealed class NoopLogger : IEgypayLogger
{
    public static readonly NoopLogger Instance = new();

    public void Debug(string message, IReadOnlyDictionary<string, object?>? attrs = null)
    {
    }

    public void Info(string message, IReadOnlyDictionary<string, object?>? attrs = null)
    {
    }

    public void Warn(string message, IReadOnlyDictionary<string, object?>? attrs = null)
    {
    }

    public void Error(string message, IReadOnlyDictionary<string, object?>? attrs = null)
    {
    }
}
