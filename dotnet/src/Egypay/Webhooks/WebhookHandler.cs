using System.Text.Json.Nodes;
using Egypay.Events;
using Egypay.Gateway;
using Egypay.Payments;
using Egypay.Store;
using Egypay.Tenancy;

namespace Egypay.Webhooks;

/// <summary>What happened to a webhook.</summary>
public static class WebhookOutcomeKind
{
    public const string Processed = "processed";
    public const string AmountMismatch = "amount_mismatch";
    public const string Queued = "queued";
    public const string Duplicate = "duplicate";
    public const string Ignored = "ignored";
    public const string Rejected = "rejected";
    public const string Failed = "failed";
}

/// <summary>
/// What happened to a webhook: its kind (<see cref="WebhookOutcomeKind"/>), the payment's
/// reference (processed, amount mismatch) or a reason (ignored, rejected, failed).
/// </summary>
public sealed record WebhookOutcome(string Kind, string Reference = "", string Reason = "");

/// <summary>The HTTP answer to a webhook and what happened to it.</summary>
public sealed record WebhookResponse(int Status, string ContentType, string Body, WebhookOutcome Outcome);

/// <summary>The queued processing of a stored webhook receipt.</summary>
public sealed record ProcessWebhook(long ReceiptId, string TenantId)
{
    /// <summary>The job as JSON.</summary>
    public JsonObject ToJson() => new() { ["receipt_id"] = ReceiptId, ["tenant_id"] = TenantId };

    /// <summary>The job from its JSON.</summary>
    public static ProcessWebhook FromJson(JsonNode? value) =>
        new(Json.ToLong(value?["receipt_id"]) ?? throw Errors.InvalidRequest("a webhook job needs receipt_id"), Json.AsString(value?["tenant_id"]) ?? "");

    /// <summary>Process the receipt with manager.</summary>
    public async Task RunAsync(EgypayManager manager, Ctx? ctx = null) =>
        await manager.Payments().Scope(Owners.ScopeOf(TenantId)).ProcessReceiptAsync(ReceiptId, Owners.WithTenant(ctx ?? Ctx.Background, TenantId));
}

/// <summary>
/// Queues webhook processing (EGYPAY_WEBHOOK_QUEUE); the worker runs
/// <see cref="ProcessWebhook.RunAsync"/>.
/// </summary>
public interface IJobDispatcher
{
    Task DispatchWebhookAsync(Ctx ctx, ProcessWebhook job, string queue);
}

/// <summary>Webhooks: verified, stored once (payment_webhook_receipts), then applied or queued.</summary>
public static class WebhookHandler
{
    /// <summary>A webhook receipt claimed this long ago by a worker that never finished is claimed again.</summary>
    public const long ReceiptStaleSeconds = 300;

    private static Dictionary<string, object?> Attrs(params (string Key, object? Value)[] pairs) =>
        pairs.ToDictionary(p => p.Key, p => p.Value, StringComparer.Ordinal);

    private static string RejectReason(Exception error) => error switch
    {
        EgypayException { Code: ErrorCode.UnknownDriver } => "unknown payment driver",
        EgypayException { Code: ErrorCode.NotConfigured } => "payment driver not configured",
        EgypayException { Code: ErrorCode.MissingSignature } => "missing signature",
        EgypayException { Code: ErrorCode.InvalidSignature } => "invalid signature",
        EgypayException { Code: ErrorCode.StaleCallback } => "stale callback",
        _ => error.Message,
    };

    private static async Task<WebhookResponse> RejectAsync(PaymentService p, Ctx ctx, string provider, string owner, Exception error)
    {
        var status = error is EgypayException ee ? ee.WebhookStatus : 500;
        var reason = RejectReason(error);
        var e = p.Manager;
        e.Log.Warn("egypay webhook rejected", Attrs(("provider", provider), ("tenant", owner), ("status", status), ("reason", reason)));
        await e.DispatchLoggedAsync(Owners.WithTenant(ctx, owner), new WebhookRejected(provider, owner, reason, status));
        return new WebhookResponse(status, "application/json", Json.Encode(new JsonObject { ["error"] = reason }),
            new WebhookOutcome(WebhookOutcomeKind.Rejected, Reason: reason));
    }

    /// <summary>
    /// Verify a webhook for provider, store it once and apply it. The signature is checked
    /// before anything is looked up or stored.
    /// </summary>
    public static async Task<WebhookResponse> HandleAsync(PaymentService p, Ctx ctx, string provider, IncomingRequest request)
    {
        var owner = p.Owner(ctx);
        (WebhookAck Ack, WebhookEvent Event) verified;
        try
        {
            verified = await VerifyAsync(p, ctx, owner, provider, request);
        }
        catch (Exception error)
        {
            return await RejectAsync(p, ctx, provider, owner, error);
        }
        return await ReceiveAsync(p, ctx, owner, provider, "route", verified.Ack, verified.Event);
    }

    /// <summary>
    /// Accept a webhook on the shared callback URL: the one gateway whose signature verifies it
    /// (of EGYPAY_CALLBACK_GATEWAYS, or every configured gateway) takes it.
    /// </summary>
    public static async Task<WebhookResponse> HandleAnyAsync(PaymentService p, Ctx ctx, IncomingRequest request)
    {
        var owner = p.Owner(ctx);
        var config = p.Manager.Config;
        var candidates = config.CallbackGateways.Count > 0 ? config.CallbackGateways : config.DriverNames();
        var found = new List<(string Name, WebhookAck Ack, WebhookEvent Event)>();
        foreach (var name in candidates)
        {
            // The header pre-filter only skips work; acceptance still needs a verified signature.
            bool claims;
            try
            {
                var driver = await p.DriverForAsync(owner, name, ctx);
                claims = driver.ClaimsWebhook(request);
            }
            catch (Exception)
            {
                continue;
            }
            if (!claims)
            {
                continue;
            }
            try
            {
                var (ack, e) = await VerifyAsync(p, ctx, owner, name, request);
                found.Add((name, ack, e));
            }
            catch (Exception)
            {
                // not this gateway's
            }
        }
        if (found.Count != 1)
        {
            var driver = found.Count > 1 ? "several gateways (ambiguous)" : "no gateway";
            return await RejectAsync(p, ctx, "", owner, Errors.InvalidSignature(driver));
        }
        return await ReceiveAsync(p, ctx, owner, found[0].Name, "callback", found[0].Ack, found[0].Event);
    }

    private static async Task<(WebhookAck, WebhookEvent)> VerifyAsync(PaymentService p, Ctx ctx, string owner, string provider, IncomingRequest request)
    {
        var driver = await p.DriverForAsync(owner, provider, ctx);
        var e = await driver.VerifyWebhookAsync(ctx, request);
        var tolerance = driver.WebhookTolerance(p.Manager.Config.Webhook.Tolerance);
        if (tolerance > 0 && e.SignedAt is { } signedAt && Math.Abs(ctx.UnixNow() - signedAt) > tolerance)
        {
            throw Errors.StaleCallback(driver.Config.Driver);
        }
        return (driver.WebhookAck, e);
    }

    private static async Task<WebhookResponse> ReceiveAsync(
        PaymentService p, Ctx ctx, string owner, string provider, string format, WebhookAck ack, WebhookEvent e)
    {
        WebhookResponse Respond(WebhookOutcome o) => new(ack.Status, ack.ContentType, ack.Body, o);
        static WebhookResponse Failed(Exception error) =>
            new(500, "application/json", "{\"error\":\"processing failed\"}", new WebhookOutcome(WebhookOutcomeKind.Failed, Reason: error.Message));
        var manager = p.Manager;
        var tenant = owner;
        var sctx = p.In(ctx, owner);
        bool fresh;
        WebhookReceipt receipt;
        try
        {
            fresh = await PaymentStore.InsertReceiptAsync(sctx, tenant, provider, e, format);
            receipt = await PaymentStore.FindReceiptAsync(sctx, tenant, provider, e.EventKey) ?? throw Errors.NotFound("webhook receipt");
        }
        catch (Exception error)
        {
            manager.Log.Error("egypay could not store a webhook receipt", Attrs(("provider", provider), ("error", error.Message)));
            return Failed(error);
        }
        await manager.DispatchLoggedAsync(Owners.WithTenant(ctx, tenant), new WebhookReceived(provider, tenant, e, !fresh));

        if (!fresh && receipt.Status is "processed" or "ignored")
        {
            return Respond(new WebhookOutcome(WebhookOutcomeKind.Duplicate));
        }
        var config = manager.Config;
        if (config.Webhook.Queue && manager.Queue is { } queue)
        {
            // A repeat of an unprocessed event queues again: the job's claim lets one run.
            try
            {
                await queue.DispatchWebhookAsync(ctx, new ProcessWebhook(receipt.Id, tenant), config.Webhook.QueueName);
            }
            catch (Exception error)
            {
                return Failed(error);
            }
            return Respond(new WebhookOutcome(WebhookOutcomeKind.Queued));
        }
        try
        {
            return Respond(await ProcessAsync(p, ctx, receipt));
        }
        catch (Exception error)
        {
            return Failed(error);
        }
    }

    /// <summary>Process a stored webhook receipt (the queued job's work).</summary>
    public static async Task<WebhookOutcome> ProcessReceiptAsync(PaymentService p, Ctx ctx, long id)
    {
        var owner = p.Owner(ctx);
        var receipt = await PaymentStore.FindReceiptIdAsync(p.In(ctx, owner), id) ?? throw Errors.NotFound($"webhook receipt #{id}");
        if (receipt.Status is "processed" or "ignored")
        {
            return new WebhookOutcome(WebhookOutcomeKind.Duplicate);
        }
        return await ProcessAsync(p, ctx, receipt);
    }

    private static async Task<WebhookOutcome> ProcessAsync(PaymentService p, Ctx ctx, WebhookReceipt receipt)
    {
        var owner = receipt.TenantId;
        var sctx = p.In(ctx, owner);
        // Another delivery (or worker) is processing it, or already did.
        if (!await PaymentStore.ClaimReceiptAsync(sctx, receipt.Id, ReceiptStaleSeconds))
        {
            return new WebhookOutcome(WebhookOutcomeKind.Duplicate);
        }
        WebhookOutcome result;
        try
        {
            result = await ProcessInnerAsync(p, ctx, owner, receipt);
        }
        catch (Exception error)
        {
            p.Manager.Log.Error("egypay webhook processing failed",
                Attrs(("provider", receipt.Provider), ("receipt", receipt.Id), ("error", error.Message)));
            await PaymentStore.MarkReceiptAsync(sctx, receipt.Id, "failed", null, error.Message);
            throw;
        }
        switch (result.Kind)
        {
            case WebhookOutcomeKind.Processed:
                await PaymentStore.MarkReceiptAsync(sctx, receipt.Id, "processed", result.Reference, null);
                break;
            case WebhookOutcomeKind.AmountMismatch:
                await PaymentStore.MarkReceiptAsync(sctx, receipt.Id, "processed", result.Reference, "amount mismatch");
                break;
            case WebhookOutcomeKind.Ignored:
                await PaymentStore.MarkReceiptAsync(sctx, receipt.Id, "ignored", null, result.Reason);
                break;
        }
        return result;
    }

    private static async Task<WebhookOutcome> ProcessInnerAsync(PaymentService p, Ctx ctx, string owner, WebhookReceipt receipt)
    {
        var e = receipt.DecodeEvent();
        var sctx = p.In(ctx, owner);
        var payment = await PaymentStore.FindForProviderAsync(sctx, receipt.TenantId, receipt.Provider, e.Reference, e.ProviderReference, e.TransactionId);
        if (payment is null)
        {
            return new WebhookOutcome(WebhookOutcomeKind.Ignored, Reason: "no payment of this owner and provider matches the webhook");
        }
        if (e.Kind == WebhookKind.Dispute)
        {
            return await DisputeAsync(p, ctx, owner, payment, e);
        }
        var driver = await p.DriverForAsync(owner, receipt.Provider, ctx);
        var caps = driver.Capabilities;
        // A refund or void event carries the refund's amount, not the payment's totals: when the
        // provider can be asked, its inquiry settles the totals instead. An event that asks for
        // the merchant's completion call goes through the inquiry, which completes it once.
        var trustPayload = caps.SignatureCoversOutcome && e.Completion is null && (e.Kind == WebhookKind.Payment || !caps.Supports("inquire"));
        Applied result;
        if (trustPayload)
        {
            var u = Update.FromWebhook(e);
            u.Policy = driver.Config.AmountPolicy;
            result = await p.ApplyAsync(ctx, owner, payment.Id, u);
            // A paid payment that asked to save the card, on a webhook without a card: the
            // driver's inquiry is where it finds the card (best effort).
            await p.Manager.Hooks.LookUpCardAsync(p, ctx, owner, e, driver, result);
        }
        else
        {
            // The signature proves who sent it, not what happened: ask the provider, with the ids
            // the (verified) callback carries.
            payment = await p.RememberIdsAsync(ctx, payment, e.ProviderReference, e.TransactionId);
            result = await p.SyncPaymentAsync(ctx, payment);
        }
        var reference = result.Payment?.Reference ?? "";
        return new WebhookOutcome(result.Mismatch ? WebhookOutcomeKind.AmountMismatch : WebhookOutcomeKind.Processed, reference);
    }

    private static async Task<WebhookOutcome> DisputeAsync(PaymentService p, Ctx ctx, string owner, PaymentTransaction payment, WebhookEvent e)
    {
        if (e.Dispute is not { } d)
        {
            return new WebhookOutcome(WebhookOutcomeKind.Ignored, Reason: "a dispute event without a dispute");
        }
        var note = "dispute " + d.Id + " " + d.State;
        var sctx = p.In(ctx, owner);
        var status = payment.Status;
        await PaymentStore.TransactionAsync(sctx, async () =>
        {
            await PaymentStore.RecordEventAsync(sctx, payment.Id, status, status, Sources.Webhook, e.RawStatus, note, e.Raw?.DeepClone());
            await PaymentStore.FlagReviewAsync(sctx, payment.Id, "dispute: " + d.Id + " (" + d.State + ")");
        });
        PaymentTransaction? updated = null;
        try
        {
            updated = await PaymentStore.FindIdAsync(sctx, payment.Id);
        }
        catch (Exception)
        {
            // the payment as it was
        }
        await p.Manager.DispatchLoggedAsync(Owners.WithTenant(ctx, owner), new PaymentDisputed(updated ?? payment, d, e.Amount));
        return new WebhookOutcome(WebhookOutcomeKind.Processed, payment.Reference);
    }

    /// <summary>
    /// Process again the owner's receipts whose processing failed (last tried more than
    /// olderThan ago, at most limit, fewer than maxAttempts tries).
    /// </summary>
    public static async Task<RetryReport> RetryAsync(PaymentService p, Ctx ctx, TimeSpan olderThan, int limit, long maxAttempts)
    {
        var owner = p.Owner(ctx);
        var before = ctx.Now() - olderThan;
        var receipts = await PaymentStore.RetryableReceiptsAsync(p.In(ctx, owner), owner, before, limit, maxAttempts);
        var succeeded = 0;
        foreach (var receipt in receipts)
        {
            try
            {
                await ProcessAsync(p, ctx, receipt);
                succeeded++;
            }
            catch (Exception)
            {
                // counted as not succeeded
            }
        }
        return new RetryReport(receipts.Count, succeeded);
    }
}
