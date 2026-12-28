namespace Egypay.Db;

/// <summary>
/// One database transaction a piece of code runs in, tracked across awaits. egypay's own
/// transactions enter one, and an application binds its transaction, so that a provider call
/// made inside either is refused (R52) and outbox deliveries wait for the commit.
/// </summary>
public sealed class TransactionFrame
{
    /// <summary>The transaction handle (a <see cref="System.Data.Common.DbTransaction"/>).</summary>
    public required object Transaction { get; init; }

    /// <summary>The database the transaction belongs to.</summary>
    public required object Database { get; init; }

    /// <summary>True when the application owns the outermost transaction (egypay never commits it).</summary>
    public bool Foreign { get; init; }

    /// <summary>Callbacks to run after the outermost transaction commits (shared by nested frames).</summary>
    public required List<Func<Task>> AfterCommit { get; init; }

    /// <summary>The enclosing frame.</summary>
    public TransactionFrame? Parent { get; init; }
}

/// <summary>The transaction the current code runs in (an <see cref="AsyncLocal{T}"/>).</summary>
public static class TransactionContext
{
    private static readonly AsyncLocal<TransactionFrame?> Frame = new();

    /// <summary>The innermost transaction the current code runs in, if any.</summary>
    public static TransactionFrame? Current => Frame.Value;

    /// <summary>Whether the current code runs inside a database transaction (egypay's or a bound one).</summary>
    public static bool InTransaction => Frame.Value is not null;

    /// <summary>Run code inside a frame; the frame is restored when it returns.</summary>
    public static async Task<T> RunAsync<T>(TransactionFrame frame, Func<Task<T>> fn)
    {
        var saved = Frame.Value;
        Frame.Value = frame;
        try
        {
            return await fn().ConfigureAwait(false);
        }
        finally
        {
            Frame.Value = saved;
        }
    }

    /// <summary>Run code outside any transaction (event listeners, deliveries after a commit).</summary>
    public static async Task<T> OutsideAsync<T>(Func<Task<T>> fn)
    {
        var saved = Frame.Value;
        Frame.Value = null;
        try
        {
            return await fn().ConfigureAwait(false);
        }
        finally
        {
            Frame.Value = saved;
        }
    }

    /// <summary>Run code outside any transaction.</summary>
    public static Task OutsideAsync(Func<Task> fn) => OutsideAsync(async () =>
    {
        await fn().ConfigureAwait(false);
        return true;
    });
}
