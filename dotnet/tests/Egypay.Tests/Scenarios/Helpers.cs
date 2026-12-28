using Egypay.Gateway;
using Egypay.Store;
using Egypay.Testing;
using Xunit;

namespace Egypay.Tests.Scenarios;

/// <summary>The scenario tests share databases and the process clock: they run one class at a time.</summary>
[CollectionDefinition(Name, DisableParallelization = true)]
public sealed class ScenarioCollection
{
    public const string Name = "scenarios";
}

/// <summary>Helpers shared by the scenario tests.</summary>
internal static class Helpers
{
    public static Money Egp(long minor) => new(minor, "EGP");

    public static async Task ExpectCodeAsync(Func<Task> task, string expected) =>
        Assert.Equal(expected, await EgypayTest.CodeAsync(task));

    public static RefundRequest RefundOf(long minor, string reference) =>
        reference.Length == 0 ? new RefundRequest { Amount = Egp(minor) } : new RefundRequest { Amount = Egp(minor), RefundReference = reference };

    /// <summary>A checked out payment settled by an inquiry that reports paid.</summary>
    public static async Task<PaymentTransaction> PaidPaymentAsync(Harness h, long minor)
    {
        var started = await h.CheckoutAsync(minor);
        h.Fake.SetStatus(started.Payment.Reference, PaymentStatus.Paid);
        var payment = await h.Payments().SyncAsync(started.Payment.Reference, h.Context);
        Assert.Equal(PaymentStatus.Paid, payment?.Status);
        return payment!;
    }

    public static Task<PaymentTransaction> FindAsync(Harness h, string reference) => h.Payments().FindOrFailAsync(reference, h.Context);

    public static Dictionary<string, string> MergeEnv(IReadOnlyDictionary<string, string> b, IReadOnlyDictionary<string, string> extra)
    {
        var merged = new Dictionary<string, string>(b, StringComparer.Ordinal);
        foreach (var (k, v) in extra)
        {
            merged[k] = v;
        }
        return merged;
    }

    /// <summary>The history rows that moved payment id to paid from another status.</summary>
    public static Task<long> PaidTransitionsAsync(Harness h, long id) =>
        h.Db.Table(PaymentStore.Events)
            .Where("payment_transaction_id", id)
            .Where("to_status", "paid")
            .Where(q => q.WhereNull("from_status").OrWhere("from_status", "!=", "paid"))
            .CountAsync();

    public static Task<long> StatusChangedRowsAsync(Harness h, long id) =>
        h.Db.Table(PaymentStore.Outbox).Where("payment_transaction_id", id).Where("kind", "status_changed").CountAsync();

    /// <summary>Run n tasks at once (each on the thread pool, so each takes its own connection) and wait for them.</summary>
    public static Task ParallelAsync(int n, Func<int, Task> task) =>
        Task.WhenAll(Enumerable.Range(0, n).Select(i => Task.Run(() => task(i))));
}
