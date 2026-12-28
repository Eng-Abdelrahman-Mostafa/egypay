namespace Egypay.Gateway;

/// <summary>
/// Per-call context: the transport provider calls go through, the clock, the provider call
/// timeout, cancellation and the database egypay's tables live in for this call. Every member is
/// optional; <see cref="Background"/> is the production default.
/// </summary>
public sealed record Ctx
{
    /// <summary>The production default: the default transport and the system clock.</summary>
    public static readonly Ctx Background = new();

    private static Func<DateTimeOffset?>? _appClock;

    /// <summary>The HTTP transport provider calls go through (default: <see cref="HttpClientTransport"/>).</summary>
    public ITransport? Transport { get; init; }

    /// <summary>The clock (default: the application clock, else the system clock).</summary>
    public TimeProvider? Clock { get; init; }

    /// <summary>The provider call timeout (default 30 seconds).</summary>
    public TimeSpan? HttpTimeout { get; init; }

    /// <summary>Skip the waits between retries of read-only calls (tests).</summary>
    public bool NoRetryWaits { get; init; }

    /// <summary>Cancels provider calls and queries.</summary>
    public CancellationToken Cancellation { get; init; }

    /// <summary>The database egypay's queries run on for this call (the owner's, under tenancy).</summary>
    public Egypay.Db.Database? Database { get; init; }

    /// <summary>The tenant this call runs as (null or empty: central).</summary>
    public string? Tenant { get; init; }

    /// <summary>Install an application clock (frozen time in tests) consulted when a ctx has none.</summary>
    public static void SetAppClock(Func<DateTimeOffset?>? read) => _appClock = read;

    public Ctx WithTransport(ITransport transport) => this with { Transport = transport };

    public Ctx WithClock(TimeProvider clock) => this with { Clock = clock };

    /// <summary>This context with the clock frozen at an instant.</summary>
    public Ctx WithTime(DateTimeOffset at) => this with { Clock = new FrozenClock(at) };

    public Ctx WithCancellation(CancellationToken token) => this with { Cancellation = token };

    /// <summary>This context bound to a database.</summary>
    public Ctx WithDatabase(Egypay.Db.Database database) => this with { Database = database };

    /// <summary>This context running as a tenant (empty: central).</summary>
    public Ctx WithTenant(string tenant) => this with { Tenant = tenant };

    public Ctx WithHttpTimeout(TimeSpan timeout) => this with { HttpTimeout = timeout };

    public Ctx WithoutRetryWaits() => this with { NoRetryWaits = true };

    /// <summary>The current time for this call (UTC).</summary>
    public DateTimeOffset Now()
    {
        if (Clock is not null)
        {
            return Clock.GetUtcNow();
        }
        if (_appClock?.Invoke() is { } t)
        {
            return t.ToUniversalTime();
        }
        return DateTimeOffset.UtcNow;
    }

    /// <summary>The current time in Unix seconds.</summary>
    public long UnixNow() => Now().ToUnixTimeSeconds();

    private sealed class FrozenClock(DateTimeOffset at) : TimeProvider
    {
        public override DateTimeOffset GetUtcNow() => at.ToUniversalTime();
    }
}
