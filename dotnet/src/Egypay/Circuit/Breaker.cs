using System.Collections.Concurrent;
using Egypay.Gateway;

namespace Egypay.Circuit;

/// <summary>The consecutive outages of one (owner, gateway) and, while open, when the circuit half-opens.</summary>
public sealed record CircuitState
{
    /// <summary>The consecutive outages.</summary>
    public uint Failures { get; init; }

    /// <summary>When the circuit half-opens; null while closed.</summary>
    public DateTimeOffset? OpenUntil { get; init; }
}

/// <summary>
/// Where a breaker keeps its state, per owner ("" central, a tenant id) and gateway. A cache- or
/// database-backed store may do I/O.
/// </summary>
public interface ICircuitStore
{
    ValueTask<CircuitState?> GetAsync(string owner, string gateway);

    ValueTask PutAsync(string owner, string gateway, CircuitState state);

    ValueTask ForgetAsync(string owner, string gateway);

    ValueTask ClearAsync();
}

/// <summary>Circuit state in this process.</summary>
public sealed class MemoryCircuitStore : ICircuitStore
{
    private readonly ConcurrentDictionary<(string, string), CircuitState> _states = new();

    public ValueTask<CircuitState?> GetAsync(string owner, string gateway) =>
        ValueTask.FromResult(_states.TryGetValue((owner, gateway), out var s) ? s : null);

    public ValueTask PutAsync(string owner, string gateway, CircuitState state)
    {
        _states[(owner, gateway)] = state;
        return ValueTask.CompletedTask;
    }

    public ValueTask ForgetAsync(string owner, string gateway)
    {
        _states.TryRemove((owner, gateway), out _);
        return ValueTask.CompletedTask;
    }

    public ValueTask ClearAsync()
    {
        _states.Clear();
        return ValueTask.CompletedTask;
    }
}

/// <summary>
/// The per-(owner, gateway) circuit breaker: <c>threshold</c> consecutive outages (transport
/// failures and server errors, <see cref="EgypayException.IsOutage"/>) open the circuit for the
/// cooldown; while open the gateway is skipped without a request. After the cooldown one request is
/// let through (half open); a success closes the circuit, a failure opens it again. A refusal (bad
/// request, declined) says nothing about the gateway's health and resets the count.
/// </summary>
/// <remarks>
/// Safe for concurrent use: the operations on one (owner, gateway) run one at a time. The time
/// comes from <see cref="Ctx.Now"/>, so a test can freeze or move it. The zero threshold disables
/// the breaker.
/// </remarks>
public sealed class Breaker
{
    private readonly ICircuitStore _store;
    private readonly ConcurrentDictionary<(string, string), SemaphoreSlim> _locks = new();

    /// <summary>
    /// A breaker that opens after <paramref name="threshold"/> consecutive outages for
    /// <paramref name="cooldown"/>; threshold 0 disables it. The state lives in
    /// <paramref name="store"/> (default: this process).
    /// </summary>
    public Breaker(uint threshold, TimeSpan cooldown, ICircuitStore? store = null)
    {
        Threshold = threshold;
        Cooldown = cooldown;
        _store = store ?? new MemoryCircuitStore();
    }

    /// <summary>The number of consecutive outages that opens a circuit.</summary>
    public uint Threshold { get; }

    /// <summary>How long a circuit stays open.</summary>
    public TimeSpan Cooldown { get; }

    /// <summary>Called when a circuit opens, with the gateway and the owner ("" = central).</summary>
    public Action<string, string>? Opened { get; init; }

    private async Task<T> SerialAsync<T>(string owner, string gateway, Func<Task<T>> f)
    {
        // Not cancellable: recording an outcome must not fail because the caller gave up.
        var gate = _locks.GetOrAdd((owner, gateway), _ => new SemaphoreSlim(1, 1));
        await gate.WaitAsync(CancellationToken.None);
        try
        {
            return await f();
        }
        finally
        {
            gate.Release();
        }
    }

    /// <summary>
    /// Whether <paramref name="gateway"/> of <paramref name="owner"/> (a tenant id key, "" =
    /// central) may be called now. The first call after the cooldown half-opens the circuit: it is
    /// let through, and its recorded outcome decides.
    /// </summary>
    public async Task<bool> IsClosedAsync(Ctx ctx, string owner, string gateway)
    {
        if (Threshold == 0)
        {
            return true;
        }
        return await SerialAsync(owner, gateway, async () =>
        {
            var s = await _store.GetAsync(owner, gateway);
            if (s?.OpenUntil is not { } until)
            {
                return true;
            }
            if (ctx.Now() < until)
            {
                return false;
            }
            // Half open: let one request through; its outcome decides.
            await _store.PutAsync(owner, gateway, new CircuitState { Failures = Threshold - 1, OpenUntil = null });
            return true;
        });
    }

    /// <summary>Record the outcome of a call: null is a success.</summary>
    public async Task RecordAsync(Ctx ctx, string owner, string gateway, Exception? outcome)
    {
        if (Threshold == 0)
        {
            return;
        }
        await SerialAsync(owner, gateway, async () =>
        {
            if (outcome is null || !EgypayException.From(outcome).IsOutage)
            {
                // A success closes it; a refusal says nothing about the gateway's health.
                await _store.ForgetAsync(owner, gateway);
                return true;
            }
            var s = await _store.GetAsync(owner, gateway) ?? new CircuitState();
            var failures = s.Failures < uint.MaxValue ? s.Failures + 1 : s.Failures;
            var openUntil = s.OpenUntil;
            if (failures >= Threshold)
            {
                openUntil = ctx.Now() + Cooldown;
                Opened?.Invoke(gateway, owner);
            }
            await _store.PutAsync(owner, gateway, new CircuitState { Failures = failures, OpenUntil = openUntil });
            return true;
        });
    }

    /// <summary>Close every circuit (tests, an operator override).</summary>
    public async Task ResetAsync() => await _store.ClearAsync();
}
