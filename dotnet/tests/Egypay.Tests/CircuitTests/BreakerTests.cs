using Egypay.Circuit;
using Egypay.Gateway;
using Xunit;

namespace Egypay.Tests.CircuitTests;

/// <summary>What the vectors don't pin: the breaker under concurrent use and with a cancelled context.</summary>
public sealed class BreakerTests
{
    private static readonly Ctx Frozen = Ctx.Background.WithTime(new DateTimeOffset(2026, 12, 18, 12, 0, 0, TimeSpan.Zero));

    [Fact]
    public async Task ConcurrentOutagesOpenTheCircuit()
    {
        var breaker = new Breaker(50, TimeSpan.FromHours(1));
        await Task.WhenAll(Enumerable.Range(0, 200).Select(_ => Task.Run(() => breaker.RecordAsync(Frozen, "", "paymob", Errors.TimedOut("paymob")))));
        Assert.False(await breaker.IsClosedAsync(Frozen, "", "paymob"));
        Assert.True(await breaker.IsClosedAsync(Frozen, "7", "paymob"));
    }

    [Fact]
    public async Task RecordingWorksAfterTheCallerCancelled()
    {
        using var cts = new CancellationTokenSource();
        await cts.CancelAsync();
        var ctx = Frozen.WithCancellation(cts.Token);
        var breaker = new Breaker(1, TimeSpan.FromHours(1));
        await breaker.RecordAsync(ctx, "", "paymob", Errors.TimedOut("paymob"));
        Assert.False(await breaker.IsClosedAsync(ctx, "", "paymob"));
    }
}
