using Egypay.Gateway;
using Egypay.Store;

namespace Egypay.Events;

/// <summary>
/// Receives egypay's events. <see cref="DispatchAsync"/> runs every listener for the event; a
/// thrown exception makes the outbox deliver the event again later. The ASP.NET Core package
/// implements it by resolving listeners from the service provider.
/// </summary>
public interface IEventDispatcher
{
    Task DispatchAsync(EgypayEvent egypayEvent, Ctx ctx);
}

/// <summary>A function as an event dispatcher.</summary>
public sealed class DispatcherFunc(Func<EgypayEvent, Ctx, Task> dispatch) : IEventDispatcher
{
    public Task DispatchAsync(EgypayEvent egypayEvent, Ctx ctx) => dispatch(egypayEvent, ctx);
}

/// <summary>Every event egypay dispatches.</summary>
public abstract record EgypayEvent
{
    /// <summary>The event's name (its class name).</summary>
    public string Name => GetType().Name;
}

/// <summary>A payment became paid.</summary>
public sealed record PaymentSucceeded(PaymentTransaction Payment) : EgypayEvent;

/// <summary>A payment was authorized (to capture later).</summary>
public sealed record PaymentAuthorized(PaymentTransaction Payment) : EgypayEvent;

/// <summary>A payment failed.</summary>
public sealed record PaymentFailed(PaymentTransaction Payment) : EgypayEvent;

/// <summary>A payment expired unpaid.</summary>
public sealed record PaymentExpired(PaymentTransaction Payment) : EgypayEvent;

/// <summary>A payment was cancelled.</summary>
public sealed record PaymentCancelled(PaymentTransaction Payment) : EgypayEvent;

/// <summary>A payment was voided.</summary>
public sealed record PaymentVoided(PaymentTransaction Payment) : EgypayEvent;

/// <summary>
/// (Part of) a payment was refunded. Amount is what this change refunded (null when unknown);
/// Refund is egypay's refund row when the refund was made through egypay.
/// </summary>
public sealed record PaymentRefunded(PaymentTransaction Payment, Money? Amount, PaymentRefund? Refund) : EgypayEvent;

/// <summary>A payment moved from one status to another.</summary>
public sealed record PaymentStatusChanged(PaymentTransaction Payment, PaymentStatus From, PaymentStatus To, string Source) : EgypayEvent;

/// <summary>
/// The provider reported a settlement whose amount or currency differs from the payment's (or no
/// amount); the payment was not settled.
/// </summary>
public sealed record AmountMismatch(PaymentTransaction Payment, Money Expected, Money? Received, PaymentStatus ReportedStatus, string Source) : EgypayEvent;

/// <summary>A payment needs a person to look at it (paid twice, paid after failing…).</summary>
public sealed record PaymentNeedsReview(PaymentTransaction Payment, string Reason) : EgypayEvent;

/// <summary>The provider reported a dispute (chargeback) on a payment.</summary>
public sealed record PaymentDisputed(PaymentTransaction Payment, Dispute Dispute, Money? Amount) : EgypayEvent;

/// <summary>A verified webhook was stored (Duplicate when its event was received before).</summary>
public sealed record WebhookReceived(string Provider, string TenantId, WebhookEvent Event, bool Duplicate) : EgypayEvent;

/// <summary>A webhook was refused (bad or missing signature, stale, unknown driver…).</summary>
public sealed record WebhookRejected(string Provider, string TenantId, string Reason, int Status) : EgypayEvent;

/// <summary>Events collected during a transaction, to dispatch after it committed.</summary>
public sealed class PendingEvents
{
    public List<EgypayEvent> Events { get; } = [];

    public void Push(EgypayEvent e) => Events.Add(e);

    /// <summary>The events of a status change (and the change itself when the status moved).</summary>
    public void StatusChanged(PaymentTransaction payment, PaymentStatus from, string source, Money? refunded, PaymentRefund? refund)
    {
        switch (payment.Status)
        {
            case PaymentStatus.Paid:
                Events.Add(new PaymentSucceeded(payment));
                break;
            case PaymentStatus.Authorized:
                Events.Add(new PaymentAuthorized(payment));
                break;
            case PaymentStatus.Failed:
                Events.Add(new PaymentFailed(payment));
                break;
            case PaymentStatus.Expired:
                Events.Add(new PaymentExpired(payment));
                break;
            case PaymentStatus.Cancelled:
                Events.Add(new PaymentCancelled(payment));
                break;
            case PaymentStatus.Voided:
                Events.Add(new PaymentVoided(payment));
                break;
            case PaymentStatus.Refunded:
            case PaymentStatus.PartiallyRefunded:
                Events.Add(new PaymentRefunded(payment, refunded, refund));
                break;
        }
        if (from == payment.Status)
        {
            return;
        }
        Events.Add(new PaymentStatusChanged(payment, from, payment.Status, source));
    }

    /// <summary>Send every event; the first listener error (every event is tried).</summary>
    public async Task<Exception?> DispatchAsync(Ctx ctx, Func<Ctx, EgypayEvent, Task> dispatch, Action<Exception> log)
    {
        Exception? first = null;
        foreach (var e in Events)
        {
            try
            {
                await dispatch(ctx, e);
            }
            catch (Exception error)
            {
                log(error);
                first ??= error;
            }
        }
        return first;
    }

    /// <summary>A listener's error as an egypay error (egypay errors pass through).</summary>
    public static EgypayException? ListenerError(Exception? error) => error switch
    {
        null => null,
        EgypayException e => e,
        _ => Errors.Framework("an event listener failed: " + error.Message, error),
    };
}
