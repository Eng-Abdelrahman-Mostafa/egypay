using System.Text.Json.Nodes;
using Egypay.Events;
using Egypay.Gateway;
using Egypay.Payments;
using Egypay.Store;
using Egypay.Tenancy;

namespace Egypay.Outbox;

/// <summary>The outbox rows a transaction wrote, to deliver once it committed.</summary>
public sealed class OutboxRows
{
    public List<long> Ids { get; } = [];

    public async Task WriteAsync(Ctx ctx, PaymentTransaction payment, string kind, string dedupeKey, JsonObject payload)
    {
        if (await PaymentStore.InsertOutboxAsync(ctx, payment.TenantId, payment.Id, kind, dedupeKey, payload) is { } id)
        {
            Ids.Add(id);
        }
    }

    public async Task StatusChangedAsync(Ctx ctx, PaymentTransaction payment, PaymentStatus from, string source, Money? refunded, string? refundReference, long history)
    {
        await WriteAsync(ctx, payment, "status_changed", $"change:{history}", new JsonObject
        {
            ["from"] = from.Wire(),
            ["to"] = payment.Status.Wire(),
            ["source"] = source,
            ["refunded_minor"] = refunded?.Minor,
            ["refund_reference"] = refundReference,
        });
        await MirrorAsync(ctx, payment, history);
    }

    public async Task MirrorAsync(Ctx ctx, PaymentTransaction payment, long history)
    {
        if (payment.BeneficiaryId.Length == 0 || payment.IsMirror)
        {
            return;
        }
        await WriteAsync(ctx, payment, "mirror", $"mirror:{history}", new JsonObject { ["beneficiary_id"] = payment.BeneficiaryId });
    }

    public Task MismatchAsync(Ctx ctx, PaymentTransaction payment, Update u, long history) =>
        WriteAsync(ctx, payment, "amount_mismatch", $"mismatch:{history}", new JsonObject
        {
            ["received_minor"] = u.Amount?.Minor,
            ["received_currency"] = u.Amount?.Currency,
            ["reported_status"] = u.Status.Wire(),
            ["source"] = u.Source,
        });

    public Task ReviewAsync(Ctx ctx, PaymentTransaction payment, string reason, long history) =>
        WriteAsync(ctx, payment, "needs_review", $"review:{history}", new JsonObject { ["reason"] = reason });
}

/// <summary>
/// The transactional outbox: events are written in the transaction that changed the payment and
/// delivered once it committed; a failed delivery is retried by <see cref="DeliverOutboxAsync"/>.
/// </summary>
public static class OutboxDelivery
{
    /// <summary>An outbox row claimed this long ago by a worker that never finished is claimed again.</summary>
    public const long StaleSeconds = 300;

    /// <summary>An outbox row that failed this many deliveries stops being retried.</summary>
    public const long MaxAttempts = 25;

    private static Dictionary<string, object?> Attrs(params (string Key, object? Value)[] pairs) =>
        pairs.ToDictionary(p => p.Key, p => p.Value, StringComparer.Ordinal);

    /// <summary>
    /// Deliver the rows a committed transaction wrote; a failed delivery stays pending. Inside a
    /// caller's transaction the rows are delivered once it commits (and never when it rolls back,
    /// which removes them).
    /// </summary>
    public static async Task DeliverAsync(PaymentService p, Ctx ctx, string owner, OutboxRows rows)
    {
        if (rows.Ids.Count == 0)
        {
            return;
        }
        var sctx = p.In(ctx, owner);
        if (PaymentStore.InTransaction(sctx))
        {
            try
            {
                await PaymentStore.DbOf(sctx).AfterCommitAsync(() => DeliverNowAsync(p, ctx, owner, rows));
            }
            catch (Exception error)
            {
                p.Manager.Log.Error("egypay could not defer an outbox delivery", Attrs(("owner", owner), ("error", error.Message)));
            }
            return;
        }
        await DeliverNowAsync(p, ctx, owner, rows);
    }

    private static async Task DeliverNowAsync(PaymentService p, Ctx ctx, string owner, OutboxRows rows)
    {
        foreach (var id in rows.Ids)
        {
            try
            {
                await DeliverOneAsync(p, ctx, owner, id);
            }
            catch (Exception error)
            {
                p.Manager.Log.Error("egypay could not deliver an outbox row", Attrs(("owner", owner), ("outbox", id), ("error", error.Message)));
            }
        }
    }

    private static async Task<bool> DeliverOneAsync(PaymentService p, Ctx ctx, string owner, long id)
    {
        var sctx = p.In(ctx, owner);
        var entry = await PaymentStore.ClaimOutboxAsync(sctx, id, StaleSeconds);
        if (entry is null)
        {
            return false;
        }
        Exception? deliveryError = null;
        try
        {
            await DispatchEntryAsync(p, ctx, entry);
        }
        catch (Exception error)
        {
            deliveryError = error;
        }
        await PaymentStore.FinishOutboxAsync(sctx, id, deliveryError?.Message, MaxAttempts);
        if (deliveryError is not null)
        {
            p.Manager.Log.Warn("egypay outbox delivery failed; it will be retried",
                Attrs(("outbox", id), ("kind", entry.Kind), ("error", deliveryError.Message)));
        }
        return deliveryError is null;
    }

    private static string? PayloadText(JsonObject payload, string key) =>
        Json.Kind(payload[key]) == System.Text.Json.JsonValueKind.String ? Json.AsString(payload[key]) : null;

    private static long? PayloadInt(JsonObject payload, string key) =>
        Json.Kind(payload[key]) == System.Text.Json.JsonValueKind.Number ? Json.ToLong(payload[key]) : null;

    private static PaymentStatus StatusOr(string? text, PaymentStatus fallback) => Statuses.TryParse(text) ?? fallback;

    private static async Task DispatchEntryAsync(PaymentService p, Ctx ctx, OutboxEntry entry)
    {
        var owner = entry.TenantId;
        var sctx = p.In(ctx, owner);
        var payload = entry.DecodedPayload();
        var payment = await PaymentStore.FindIdAsync(sctx, entry.PaymentTransactionId)
            ?? throw Errors.NotFound($"payment #{entry.PaymentTransactionId}");
        var events = new PendingEvents();
        switch (entry.Kind)
        {
            case "status_changed":
                {
                    var from = StatusOr(PayloadText(payload, "from"), payment.Status);
                    // The event describes this change, even if the payment moved on since.
                    payment = payment with { Status = StatusOr(PayloadText(payload, "to"), payment.Status) };
                    var source = Sources.Parse(PayloadText(payload, "source")) ?? Sources.Manual;
                    Money? refunded = PayloadInt(payload, "refunded_minor") is { } minor ? new Money(minor, payment.Amount.Currency) : null;
                    PaymentRefund? refund = null;
                    if (PayloadText(payload, "refund_reference") is { } reference)
                    {
                        refund = await PaymentStore.FindRefundAsync(sctx, entry.TenantId, reference);
                    }
                    events.StatusChanged(payment, from, source, refunded, refund);
                    break;
                }
            case "amount_mismatch":
                {
                    Money? received = null;
                    if (PayloadInt(payload, "received_minor") is { } minor && PayloadText(payload, "received_currency") is { } code)
                    {
                        received = new Money(minor, Currencies.Parse(code));
                    }
                    var reported = StatusOr(PayloadText(payload, "reported_status"), PaymentStatus.Pending);
                    var source = Sources.Parse(PayloadText(payload, "source")) ?? Sources.Webhook;
                    events.Push(new AmountMismatch(payment, payment.Amount, received, reported, source));
                    break;
                }
            case "needs_review":
                events.Push(new PaymentNeedsReview(payment, PayloadText(payload, "reason") ?? ""));
                break;
            case "mirror":
                await SyncMirrorAsync(p, ctx, payment);
                return;
            default:
                p.Manager.Log.Warn("egypay skipped an unknown outbox row", Attrs(("kind", entry.Kind)));
                return;
        }
        var e = p.Manager;
        var error = PendingEvents.ListenerError(await events.DispatchAsync(
            Owners.WithTenant(ctx, owner),
            (c, ev) => e.DispatchAsync(ev, c),
            err => e.Log.Error("an egypay event listener failed", Attrs(("error", err.Message)))));
        if (error is not null)
        {
            throw error;
        }
    }

    /// <summary>
    /// Copy a payment the central application collected on a tenant's behalf into the tenant's
    /// records (the tenant sees it, and its events, as its own).
    /// </summary>
    private static async Task SyncMirrorAsync(PaymentService p, Ctx ctx, PaymentTransaction central)
    {
        if (central.BeneficiaryId.Length == 0)
        {
            return;
        }
        var tenant = central.BeneficiaryId;
        var tctx = p.In(ctx, tenant);
        var mirror = await PaymentStore.FindMirrorAsync(tctx, tenant, central.Reference);
        if (mirror is null)
        {
            await PaymentStore.InsertMirrorAsync(tctx, tenant, central);
            mirror = await PaymentStore.FindMirrorAsync(tctx, tenant, central.Reference)
                ?? throw Errors.NotFound("mirror of `" + central.Reference + "`");
        }
        var u = new Update(central.Status, Sources.Mirror)
        {
            Refunded = central.Refunded,
            TransactionId = central.TransactionId,
            ProviderReference = central.ProviderReference,
            Method = central.Method,
            Note = "collected by the central application as " + central.Reference,
        };
        await p.ApplyAsync(ctx, tenant, mirror.Id, u);
    }

    /// <summary>
    /// Deliver the service owner's events whose delivery failed (rows last touched more than
    /// olderThan ago, at most limit); how many rows it tried and delivered.
    /// </summary>
    public static async Task<RetryReport> DeliverOutboxAsync(PaymentService p, Ctx ctx, TimeSpan olderThan, int limit)
    {
        var owner = p.Owner(ctx);
        var before = ctx.Now() - olderThan;
        var rows = await PaymentStore.PendingOutboxAsync(p.In(ctx, owner), owner, before, limit);
        var delivered = 0;
        foreach (var row in rows)
        {
            try
            {
                if (await DeliverOneAsync(p, ctx, owner, row.Id))
                {
                    delivered++;
                }
            }
            catch (Exception)
            {
                // counted as not delivered
            }
        }
        return new RetryReport(rows.Count, delivered);
    }
}
