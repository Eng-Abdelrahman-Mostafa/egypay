using System.Text.Json.Nodes;
using Egypay.Gateway;
using Egypay.Outbox;
using Egypay.Store;
using Egypay.Tenancy;
using Egypay.Webhooks;

namespace Egypay.Payments;

/// <summary>
/// Stores payments and keeps them in step with the providers: checkouts, inquiries, refunds,
/// voids, captures, cancellations, manual marks, reconciliation, webhooks and the outbox. It works
/// on one scope's records (the current owner by default).
/// </summary>
public sealed partial class PaymentService(EgypayManager manager, Scope? scope = null)
{
    /// <summary>The manager.</summary>
    public EgypayManager Manager { get; } = manager;

    /// <summary>The service's scope.</summary>
    public Scope CurrentScope { get; } = scope ?? Gateway.Scope.Current;

    /// <summary>The service on another scope's records.</summary>
    public PaymentService Scope(Scope other) => new(Manager, other);

    /// <summary>The owner the service's scope stands for in ctx.</summary>
    public string Owner(Ctx? ctx = null) => Owners.OwnerOf(ctx ?? Ctx.Background, CurrentScope);

    /// <summary>ctx bound to the database owner's records live in, running as owner.</summary>
    public Ctx In(Ctx ctx, string owner) => Owners.WithTenant(Manager.Storage(ctx, owner), owner);

    private static bool Ambiguous(Exception error) => error is EgypayException { IsAmbiguous: true };

    private static Dictionary<string, object?> Attrs(params (string Key, object? Value)[] pairs) =>
        pairs.ToDictionary(p => p.Key, p => p.Value, StringComparer.Ordinal);

    private string Url(string kind, string provider, string owner)
    {
        var config = Manager.Config;
        var url = config.AppUrl.TrimEnd('/') + "/" + config.Prefix + "/" + kind + "/" + provider;
        return owner == Owners.Central ? url : url + "/" + owner;
    }

    /// <summary>The webhook URL of a gateway for the service's owner.</summary>
    public string WebhookUrl(string provider, Ctx? ctx = null) => Url("webhooks", provider, Owner(ctx));

    /// <summary>The return URL of a gateway for the service's owner.</summary>
    public string ReturnUrl(string provider, Ctx? ctx = null) => Url("return", provider, Owner(ctx));

    /// <summary>A gateway with owner's credentials (and owner's egypay settings).</summary>
    public async Task<Driver> DriverForAsync(string owner, string name, Ctx? ctx = null)
    {
        ctx ??= Ctx.Background;
        var driver = await Manager.DriverForAsync(owner, name, ctx);
        return await Manager.WithOwnerSettingsAsync(ctx, owner, driver);
    }

    /// <summary>
    /// Start a payment on provider ('' for the default gateway): reserve the row, call the
    /// provider outside any transaction and store the outcome.
    /// </summary>
    public async Task<StartedPayment> CheckoutAsync(string provider, CheckoutRequest request, Ctx? ctx = null)
    {
        ctx ??= Ctx.Background;
        var owner = Owner(ctx);
        if (provider.Length == 0)
        {
            provider = await Manager.DefaultDriverNameAsync(Owners.WithTenant(ctx, owner));
        }
        return await StartAttemptAsync(ctx, owner, provider, request, null, null, null);
    }

    /// <summary>
    /// The checkout of an attempt. intentId (null: a plain checkout) and routed (the routing
    /// columns of a rules-routed attempt) are filled by the intents slice; savedCard charges a
    /// saved card instead of starting a checkout.
    /// </summary>
    public async Task<StartedPayment> StartAttemptAsync(
        Ctx ctx, string owner, string provider, CheckoutRequest request, long? intentId, CardToken? savedCard, object? routed)
    {
        request.Validate();
        var beneficiary = "";
        if (request.OnBehalfOf is { } behalf)
        {
            if (owner != Owners.Central || behalf.Length == 0)
            {
                throw Errors.InvalidRequest("only the central application collects on behalf of a tenant");
            }
            if (Manager.Tenancy is { } tenants)
            {
                TenantRecord? found;
                try
                {
                    found = await tenants.TenantAsync(ctx, behalf);
                }
                catch (Exception error) when (error is not EgypayException)
                {
                    throw Errors.Framework(error.Message, error);
                }
                if (found is null)
                {
                    throw Errors.NotFound($"tenant `{behalf}`");
                }
            }
            beneficiary = behalf;
        }
        var driver = await DriverForAsync(owner, provider, ctx);
        var kinds = request.Methods.Select(m => m.Type).ToList();
        // A rules-routed attempt was checked against per-currency limits by the decision.
        driver.CheckAvailability(request.Amount, kinds, routed is null);
        if (!await driver.CircuitClosedAsync(ctx))
        {
            throw Errors.CircuitOpen(provider);
        }
        var tenant = owner;
        var print = Fingerprints.Of(provider, request);
        var sctx = In(ctx, owner);

        if (intentId is null && request.IdempotencyKey is { } key)
        {
            if (await PaymentStore.FindByIdempotencyKeyAsync(sctx, tenant, key) is { } existing)
            {
                if (Replay(existing, print, key) is { } started)
                {
                    return started;
                }
                await PaymentStore.RemoveByIdempotencyKeyAsync(sctx, tenant, key);
            }
        }

        request.WebhookUrl ??= Url("webhooks", provider, owner);
        request.ReturnUrl ??= Url("return", provider, owner);
        // A provider that keeps customers (Stripe) reuses the one it made for this customer.
        await Manager.Hooks.WithProviderCustomerAsync(sctx, tenant, provider, request);
        var metadata = (JsonObject)request.Metadata.DeepClone();
        var save = request.Options["save_card"];
        if (Json.IsTrue(save) || Json.AsString(save) == "true")
        {
            metadata["egypay_save_card"] = true;
        }
        var newTransaction = new NewTransaction
        {
            TenantId = tenant,
            Provider = provider,
            Driver = driver.Config.Driver,
            Reference = request.Reference,
            IdempotencyKey = request.IdempotencyKey,
            Fingerprint = print,
            Amount = request.Amount,
            Method = request.PrimaryMethod,
            Description = request.Description,
            Customer = request.Customer.ToJson(),
            Metadata = metadata,
            BeneficiaryId = beneficiary,
        };
        Manager.Hooks.FillRouted(routed, newTransaction, intentId);
        var inserted = await PaymentStore.InsertTransactionAsync(sctx, newTransaction);
        if (inserted is not { } id)
        {
            // Lost a race on the idempotency key, or the reference is taken.
            if (request.IdempotencyKey is { } raceKey && await PaymentStore.FindByIdempotencyKeyAsync(sctx, tenant, raceKey) is { } existing)
            {
                if (Replay(existing, print, raceKey) is { } started)
                {
                    return started;
                }
            }
            throw Errors.InvalidRequest($"payment reference `{request.Reference}` is already used");
        }

        Checkout checkout;
        try
        {
            checkout = savedCard is not null ? await driver.ChargeSavedAsync(ctx, request, savedCard) : await driver.CheckoutAsync(ctx, request);
        }
        catch (Exception error)
        {
            try
            {
                await RecordFailedStartAsync(sctx, id, error);
            }
            catch (Exception recordError)
            {
                Manager.Log.Error("egypay could not record a failed checkout", Attrs(("reference", request.Reference), ("error", recordError.Message)));
            }
            throw;
        }

        var created = checkout.Status;
        var settled = created is PaymentStatus.Paid or PaymentStatus.Authorized;
        var rows = new OutboxRows();
        await PaymentStore.TransactionAsync(sctx, async () =>
        {
            rows = new OutboxRows();
            await PaymentStore.UpdateAsync(sctx, id, new Values
            {
                ["provider_reference"] = checkout.ProviderReference,
                ["action"] = StoredJson.Text(checkout.Action.ToJson()),
                ["raw_request"] = StoredJson.Text(checkout.RawRequest),
                ["raw_response"] = StoredJson.Text(checkout.RawResponse),
            });
            // A webhook may already have moved the payment on: only a payment still pending takes
            // the creation status.
            if (created == PaymentStatus.RequiresAction)
            {
                await PaymentStore.UpdateIfStatusAsync(sctx, id, PaymentStatus.Pending, new Values { ["status"] = created.Wire() });
            }
            var to = settled ? PaymentStatus.Pending : created;
            var history = await PaymentStore.RecordEventAsync(sctx, id, null, to, Sources.Checkout, null, null, null);
            if (await PaymentStore.FindIdAsync(sctx, id) is { } stored)
            {
                await rows.MirrorAsync(sctx, stored, history);
            }
        });
        await OutboxDelivery.DeliverAsync(this, ctx, owner, rows);
        PaymentTransaction? payment;
        if (settled)
        {
            // A charge that settled on creation (a saved card): the same checks and events as a webhook.
            var u = new Update(created, Sources.Checkout)
            {
                Policy = driver.Config.AmountPolicy,
                Amount = checkout.Amount,
                ProviderReference = checkout.ProviderReference,
            };
            payment = (await ApplyAsync(ctx, owner, id, u)).Payment;
        }
        else
        {
            payment = await PaymentStore.FindIdAsync(sctx, id);
        }
        if (payment is null)
        {
            throw Errors.NotFound($"payment `{request.Reference}`");
        }
        Manager.Log.Info("egypay checkout stored", Attrs(("provider", provider), ("reference", payment.Reference), ("status", payment.Status.Wire())));
        return new StartedPayment(payment, checkout, false, intentId);
    }

    private async Task RecordFailedStartAsync(Ctx sctx, long id, Exception cause)
    {
        var message = cause.Message;
        var unknown = Ambiguous(cause);
        await PaymentStore.TransactionAsync(sctx, async () =>
        {
            if (unknown)
            {
                await PaymentStore.UpdateAsync(sctx, id, new Values { ["last_error"] = message });
                await PaymentStore.RecordEventAsync(sctx, id, PaymentStatus.Pending, PaymentStatus.Pending, Sources.Checkout, null,
                    "outcome unknown, left for reconciliation: " + message, null);
                return;
            }
            await PaymentStore.UpdateAsync(sctx, id, new Values
            {
                ["status"] = PaymentStatus.Failed.Wire(),
                ["failed_at"] = sctx.Now(),
                ["last_error"] = message,
            });
            await PaymentStore.RecordEventAsync(sctx, id, PaymentStatus.Pending, PaymentStatus.Failed, Sources.Checkout, null, message, null);
        });
    }

    /// <summary>
    /// Answer a checkout whose idempotency key was used before: the earlier checkout (same
    /// request), null to start again (the earlier one failed before reaching the provider), or an error.
    /// </summary>
    private static StartedPayment? Replay(PaymentTransaction existing, string print, string key)
    {
        if (existing.Fingerprint is null || existing.Fingerprint != print)
        {
            throw Errors.IdempotencyConflict(key);
        }
        if (existing.Action is not { } action)
        {
            if (existing.Status == PaymentStatus.Failed)
            {
                return null;
            }
            var status = existing.LastError is not null ? "awaiting the provider's confirmation" : "being created";
            throw Errors.InvalidState(existing.Reference, status, "checked out again");
        }
        return StartedPayment.From(existing, action, true);
    }

    /// <summary>The payment with reference (null when there is none).</summary>
    public Task<PaymentTransaction?> FindAsync(string reference, Ctx? ctx = null)
    {
        ctx ??= Ctx.Background;
        var owner = Owner(ctx);
        return PaymentStore.FindAsync(In(ctx, owner), owner, reference);
    }

    /// <summary>The payment with reference (<c>not_found</c> when there is none).</summary>
    public async Task<PaymentTransaction> FindOrFailAsync(string reference, Ctx? ctx = null) =>
        await FindAsync(reference, ctx) ?? throw Errors.NotFound($"payment `{reference}`");

    /// <summary>A payment's status history, oldest first.</summary>
    public async Task<List<TransactionEvent>> HistoryAsync(string reference, Ctx? ctx = null)
    {
        ctx ??= Ctx.Background;
        var payment = await FindOrFailAsync(reference, ctx);
        return await PaymentStore.HistoryAsync(In(ctx, payment.TenantId), payment.Id);
    }

    /// <summary>A payment's refunds, oldest first.</summary>
    public async Task<List<PaymentRefund>> RefundsAsync(string reference, Ctx? ctx = null)
    {
        ctx ??= Ctx.Background;
        var payment = await FindOrFailAsync(reference, ctx);
        return await PaymentStore.RefundsOfAsync(In(ctx, payment.TenantId), payment.Id);
    }

    /// <summary>A payment's outbox entries, oldest first.</summary>
    public async Task<List<OutboxEntry>> OutboxAsync(string reference, Ctx? ctx = null)
    {
        ctx ??= Ctx.Background;
        var payment = await FindOrFailAsync(reference, ctx);
        return await PaymentStore.OutboxForAsync(In(ctx, payment.TenantId), payment.Id);
    }

    /// <summary>Inquire the provider and apply what it reports.</summary>
    public async Task<PaymentTransaction?> SyncAsync(string reference, Ctx? ctx = null)
    {
        ctx ??= Ctx.Background;
        var payment = await FindOrFailAsync(reference, ctx);
        return (await SyncPaymentAsync(ctx, payment)).Payment;
    }

    /// <summary>Store the provider's ids a verified webhook named, when the payment lacks them.</summary>
    public async Task<PaymentTransaction> RememberIdsAsync(Ctx ctx, PaymentTransaction payment, string? providerReference, string? transactionId)
    {
        var values = new Values();
        if (payment.ProviderReference is null && !string.IsNullOrEmpty(providerReference))
        {
            values["provider_reference"] = providerReference;
        }
        if (payment.TransactionId is null && !string.IsNullOrEmpty(transactionId))
        {
            values["transaction_id"] = transactionId;
        }
        if (values.Count == 0)
        {
            return payment;
        }
        var sctx = In(ctx, payment.TenantId);
        await PaymentStore.UpdateAsync(sctx, payment.Id, values);
        return await PaymentStore.FindIdAsync(sctx, payment.Id) ?? throw Errors.NotFound($"payment #{payment.Id}");
    }

    /// <summary>Inquire a stored payment and apply the answer.</summary>
    public async Task<Applied> SyncPaymentAsync(Ctx ctx, PaymentTransaction payment)
    {
        if (payment.IsMirror)
        {
            throw Errors.InvalidState(payment.Reference, "a mirror", "inquired (it follows the collecting payment)");
        }
        var owner = payment.TenantId;
        var driver = await DriverForAsync(owner, payment.Provider, ctx);
        var inquiry = await driver.InquireAsync(ctx, payment.Ref());
        if (inquiry.Completion is not null && inquiry.Status is PaymentStatus.Pending or PaymentStatus.RequiresAction &&
            await CompleteOnceAsync(ctx, owner, payment, driver) is { } completed)
        {
            inquiry = completed;
        }
        var u = Update.FromInquiry(inquiry);
        u.Policy = driver.Config.AmountPolicy;
        return await ApplyAsync(ctx, owner, payment.Id, u);
    }

    /// <summary>
    /// Ask the provider to complete a payment that needs it, once (claimed under the row, so
    /// parallel inquiries don't complete twice).
    /// </summary>
    private async Task<Inquiry?> CompleteOnceAsync(Ctx ctx, string owner, PaymentTransaction payment, Driver driver)
    {
        const long staleSeconds = 120;
        var sctx = In(ctx, owner);
        var claimed = false;
        await PaymentStore.TransactionAsync(sctx, async () =>
        {
            claimed = false;
            if (!await Manager.Hooks.IntentAllowsCompletionAsync(sctx, payment))
            {
                return;
            }
            claimed = await PaymentStore.ClaimCompletionAsync(sctx, payment.Id, staleSeconds);
        });
        if (!claimed)
        {
            return null;
        }
        try
        {
            return await driver.CompleteAsync(ctx, payment.Ref());
        }
        catch (Exception error)
        {
            if (!Ambiguous(error))
            {
                // The provider certainly did nothing: the next sync may try again.
                await PaymentStore.UpdateAsync(sctx, payment.Id, new Values { ["completion_requested_at"] = null });
            }
            throw;
        }
    }

    /// <summary>Apply an update under the payment's row lock and deliver the events it produced.</summary>
    public async Task<Applied> ApplyAsync(Ctx ctx, string owner, long id, Update u)
    {
        var sctx = In(ctx, owner);
        Applied result = new(null, false, false);
        var rows = new OutboxRows();
        await PaymentStore.TransactionAsync(sctx, async () =>
        {
            (result, rows) = await StatusMachine.ApplyLockedAsync(sctx, id, u, Manager.Hooks);
            await Manager.Hooks.KeepCardAsync(this, sctx, u, result);
        });
        await OutboxDelivery.DeliverAsync(this, ctx, owner, rows);
        return result;
    }

    /// <summary>
    /// Refund (part of) a payment. The amount is reserved under the payment's row before the
    /// provider is called, so parallel refunds never exceed it; a refund reference already used
    /// returns that refund.
    /// </summary>
    public async Task<PaymentRefund> RefundAsync(string reference, RefundRequest request, Ctx? ctx = null)
    {
        ctx ??= Ctx.Background;
        var payment = await FindOrFailAsync(reference, ctx);
        var owner = payment.TenantId;
        if (payment.IsMirror)
        {
            throw Errors.InvalidState(payment.Reference, "a mirror", "refunded here (refund the collecting payment)");
        }
        if (request.Amount.Minor <= 0)
        {
            throw Errors.InvalidRequest("a refund amount must be positive");
        }
        if (request.Amount.Currency != payment.Amount.Currency)
        {
            throw Errors.InvalidRequest($"a {payment.Amount.Currency} payment cannot be refunded in {request.Amount.Currency}");
        }
        if (request.RefundReference.Length == 0)
        {
            request = request with { RefundReference = References.NewRefund() };
        }
        var sctx = In(ctx, owner);
        if (await PaymentStore.FindRefundAsync(sctx, payment.TenantId, request.RefundReference) is { } existing)
        {
            if (existing.PaymentTransactionId != payment.Id || existing.AmountMinor != request.Amount.Minor)
            {
                throw Errors.IdempotencyConflict(request.RefundReference);
            }
            return existing;
        }
        var driver = await DriverForAsync(owner, payment.Provider, ctx);
        var caps = driver.Capabilities;
        if (!caps.Supports("refund"))
        {
            throw Errors.Unsupported(driver.Config.Driver, "refund");
        }
        var refundReference = request.RefundReference;
        PaymentRefund? reserved = null;
        await PaymentStore.TransactionAsync(sctx, async () =>
        {
            var current = await PaymentStore.LockAsync(sctx, payment.Id);
            if (current.Status is not PaymentStatus.Paid and not PaymentStatus.PartiallyRefunded)
            {
                throw Errors.InvalidState(current.Reference, current.Status.Wire(), "refunded");
            }
            var inFlight = (await PaymentStore.RefundsOfAsync(sctx, current.Id)).Where(r => r.Status == "pending").Sum(r => r.AmountMinor);
            var refundable = current.Amount.Minor - current.Refunded.Minor - inFlight;
            if (request.Amount.Minor > refundable)
            {
                throw Errors.RefundExceedsPaid(request.Amount.Decimal, new Money(Math.Max(refundable, 0), current.Amount.Currency).Decimal);
            }
            if (!caps.PartialRefunds && request.Amount.Minor != refundable)
            {
                throw Errors.InvalidRequest($"`{current.Provider}` only refunds the full remaining amount");
            }
            reserved = await PaymentStore.InsertRefundAsync(sctx, current, refundReference, refundReference, request.Amount, request.Reason)
                ?? throw Errors.IdempotencyConflict(refundReference);
        });
        var held = reserved ?? throw Errors.IdempotencyConflict(refundReference);
        OperationResult result;
        try
        {
            result = await driver.RefundAsync(ctx, payment.Ref(), request);
        }
        catch (Exception error)
        {
            // A timeout or an unreadable answer may hide a refund the provider made: the
            // reservation stays pending until CompleteRefundAsync settles it, so a retry can't
            // refund twice. A clear refusal releases it.
            await PaymentStore.UpdateRefundAsync(sctx, held.Id, new Values
            {
                ["status"] = Ambiguous(error) ? "pending" : "failed",
                ["last_error"] = error.Message,
            });
            throw;
        }
        return await FinishRefundAsync(ctx, owner, held, result.Status, result.ProviderId, result.Raw);
    }

    /// <summary>Settle a refund whose outcome was unknown (the provider confirmed it later).</summary>
    public async Task<PaymentRefund> CompleteRefundAsync(string refundReference, OperationStatus status, string? providerId = null, Ctx? ctx = null)
    {
        ctx ??= Ctx.Background;
        var owner = Owner(ctx);
        var refund = await PaymentStore.FindRefundAsync(In(ctx, owner), owner, refundReference) ?? throw Errors.NotFound($"refund `{refundReference}`");
        return await FinishRefundAsync(ctx, owner, refund, status, providerId, null);
    }

    private async Task<PaymentRefund> FinishRefundAsync(Ctx ctx, string owner, PaymentRefund refund, OperationStatus status, string? providerId, JsonNode? raw)
    {
        var sctx = In(ctx, owner);
        PaymentRefund? stored = null;
        var rows = new OutboxRows();
        await PaymentStore.TransactionAsync(sctx, async () =>
        {
            rows = new OutboxRows();
            var current = await PaymentStore.LockAsync(sctx, refund.PaymentTransactionId);
            stored = await PaymentStore.FindRefundAsync(sctx, refund.TenantId, refund.RefundReference)
                ?? throw Errors.NotFound($"refund `{refund.RefundReference}`");
            if (stored.Status != "pending")
            {
                return;
            }
            var values = new Values();
            if (providerId is not null)
            {
                values["provider_id"] = providerId;
            }
            if (raw is not null)
            {
                values["raw"] = StoredJson.Text(raw);
            }
            switch (status)
            {
                case OperationStatus.Pending:
                    if (values.Count > 0)
                    {
                        await PaymentStore.UpdateRefundAsync(sctx, stored.Id, values);
                    }
                    break;
                case OperationStatus.Failed:
                    values["status"] = "failed";
                    await PaymentStore.UpdateRefundAsync(sctx, stored.Id, values);
                    break;
                case OperationStatus.Succeeded:
                    {
                        values["status"] = "succeeded";
                        await PaymentStore.UpdateRefundAsync(sctx, stored.Id, values);
                        // The refunded total is the larger of what the provider last reported and the
                        // refunds egypay recorded as succeeded; never their sum.
                        var recorded = (await PaymentStore.RefundsOfAsync(sctx, current.Id)).Where(r => r.Status == "succeeded").Sum(r => r.AmountMinor);
                        var refunded = Math.Min(Math.Max(current.Refunded.Minor, recorded), current.Amount.Minor);
                        var next = StatusMachine.RefundStatus(refunded, current.Amount.Minor);
                        var moves = current.Status.CanTransitionTo(next);
                        var change = new Values { ["refunded_minor"] = refunded, ["refunded_at"] = sctx.Now() };
                        if (moves)
                        {
                            change["status"] = next.Wire();
                        }
                        await PaymentStore.UpdateAsync(sctx, current.Id, change);
                        var to = moves ? next : current.Status;
                        var amount = stored.Amount;
                        var note = $"refund {stored.RefundReference} of {amount.Decimal}";
                        var history = await PaymentStore.RecordEventAsync(sctx, current.Id, current.Status, to, Sources.Refund, null, note, raw?.DeepClone());
                        var payment = await PaymentStore.FindIdAsync(sctx, current.Id) ?? throw Errors.NotFound($"payment #{current.Id}");
                        await rows.StatusChangedAsync(sctx, payment, current.Status, Sources.Refund, amount, stored.RefundReference, history);
                        break;
                    }
            }
            stored = await PaymentStore.FindRefundAsync(sctx, refund.TenantId, refund.RefundReference)
                ?? throw Errors.NotFound($"refund `{refund.RefundReference}`");
        });
        await OutboxDelivery.DeliverAsync(this, ctx, owner, rows);
        var done = stored ?? throw Errors.NotFound($"refund `{refund.RefundReference}`");
        if (done.Status == "failed")
        {
            var provider = "";
            try
            {
                provider = (await PaymentStore.FindIdAsync(sctx, done.PaymentTransactionId))?.Provider ?? "";
            }
            catch (Exception)
            {
                // the error names no provider
            }
            throw Errors.Provider(provider, 0, "", $"refund `{done.RefundReference}` failed");
        }
        return done;
    }

    private async Task<PaymentTransaction> OperateAsync(
        Ctx ctx, string reference, string operation, PaymentStatus[] allowed, PaymentStatus target, string source,
        Func<Driver, PaymentTransaction, Task<OperationResult>> call)
    {
        var payment = await FindOrFailAsync(reference, ctx);
        var verb = operation switch
        {
            "void" => "voided",
            "capture" => "captured",
            _ => "cancelled",
        };
        if (!allowed.Contains(payment.Status) || payment.IsMirror)
        {
            throw Errors.InvalidState(payment.Reference, payment.IsMirror ? "a mirror" : payment.Status.Wire(), verb);
        }
        var owner = payment.TenantId;
        var driver = await DriverForAsync(owner, payment.Provider, ctx);
        var result = await call(driver, payment);
        switch (result.Status)
        {
            case OperationStatus.Succeeded:
                var applied = await ApplyAsync(ctx, owner, payment.Id, new Update(target, source) { Payload = result.Raw?.DeepClone() });
                return applied.Payment ?? throw Errors.NotFound($"payment `{reference}`");
            case OperationStatus.Pending:
                return payment;
            default:
                throw Errors.Provider(driver.Config.Driver, 0, "", $"the provider did not accept the {operation} request");
        }
    }

    /// <summary>Void an authorized or paid payment.</summary>
    public Task<PaymentTransaction> VoidAsync(string reference, Ctx? ctx = null)
    {
        ctx ??= Ctx.Background;
        return OperateAsync(ctx, reference, "void", [PaymentStatus.Authorized, PaymentStatus.Paid], PaymentStatus.Voided, Sources.Void,
            (d, payment) => d.VoidAsync(ctx, payment.Ref()));
    }

    /// <summary>Capture an authorized payment (amount null: all of it).</summary>
    public Task<PaymentTransaction> CaptureAsync(string reference, Money? amount = null, Ctx? ctx = null)
    {
        ctx ??= Ctx.Background;
        return OperateAsync(ctx, reference, "capture", [PaymentStatus.Authorized], PaymentStatus.Paid, Sources.Capture,
            (d, payment) => d.CaptureAsync(ctx, payment.Ref(), amount ?? payment.Amount));
    }

    /// <summary>Cancel an open payment.</summary>
    public Task<PaymentTransaction> CancelAsync(string reference, Ctx? ctx = null)
    {
        ctx ??= Ctx.Background;
        return OperateAsync(ctx, reference, "cancel", [PaymentStatus.Pending, PaymentStatus.RequiresAction], PaymentStatus.Cancelled, Sources.Cancel,
            (d, payment) => d.CancelAsync(ctx, payment.Ref()));
    }

    /// <summary>
    /// Move a payment to status by hand (a payment taken at a branch…), with a note in its
    /// history. Only forward moves are allowed.
    /// </summary>
    public async Task<PaymentTransaction> MarkAsync(string reference, PaymentStatus status, string note, Ctx? ctx = null)
    {
        ctx ??= Ctx.Background;
        var payment = await FindOrFailAsync(reference, ctx);
        if (payment.IsMirror)
        {
            throw Errors.InvalidState(payment.Reference, "a mirror", "marked here (mark the collecting payment)");
        }
        if (!payment.Status.CanTransitionTo(status))
        {
            throw Errors.InvalidState(payment.Reference, payment.Status.Wire(), "marked " + status.Wire());
        }
        var result = await ApplyAsync(ctx, payment.TenantId, payment.Id, new Update(status, Sources.Manual) { Note = note });
        return result.Payment ?? throw Errors.NotFound($"payment `{reference}`");
    }

    /// <summary>
    /// Inquire open payments untouched for olderThan (at most limit, oldest first, no older than
    /// the configured maximum age), then deliver events whose delivery failed earlier.
    /// </summary>
    public async Task<ReconcileReport> ReconcileAsync(TimeSpan olderThan, int limit, Ctx? ctx = null)
    {
        ctx ??= Ctx.Background;
        var owner = Owner(ctx);
        var sctx = In(ctx, owner);
        var at = sctx.Now();
        var before = at - olderThan;
        var maxAge = Math.Min(Manager.Config.ReconcileMaxAgeDays, 36_500);
        var notBefore = at - TimeSpan.FromDays(maxAge);
        var open = await PaymentStore.StaleOpenAsync(sctx, before, notBefore, limit, owner);
        var report = new ReconcileReport();
        foreach (var payment in open)
        {
            report.Checked++;
            Applied result;
            try
            {
                result = await SyncPaymentAsync(ctx, payment);
            }
            catch (Exception error)
            {
                await PaymentStore.TouchAsync(sctx, payment.Id);
                report.Failed.Add(new ReconcileFailure(payment.Reference, error.Message));
                continue;
            }
            if (result.Changed)
            {
                report.Changed++;
            }
            else
            {
                await PaymentStore.TouchAsync(sctx, payment.Id);
            }
        }
        // Events whose delivery failed earlier.
        await DeliverOutboxAsync(TimeSpan.FromMinutes(1), limit, ctx);
        return report;
    }

    // Webhooks.

    /// <summary>
    /// Verify a webhook for provider, store it once and apply it. The signature is checked
    /// before anything is looked up or stored.
    /// </summary>
    public Task<WebhookResponse> HandleWebhookAsync(string provider, IncomingRequest request, Ctx? ctx = null) =>
        WebhookHandler.HandleAsync(this, ctx ?? Ctx.Background, provider, request);

    /// <summary>
    /// Accept a webhook on the shared callback URL: the one gateway whose signature verifies it
    /// (of EGYPAY_CALLBACK_GATEWAYS, or every configured gateway) takes it.
    /// </summary>
    public Task<WebhookResponse> HandleAnyWebhookAsync(IncomingRequest request, Ctx? ctx = null) =>
        WebhookHandler.HandleAnyAsync(this, ctx ?? Ctx.Background, request);

    /// <summary>Process a stored webhook receipt (the queued job's work).</summary>
    public Task<WebhookOutcome> ProcessReceiptAsync(long id, Ctx? ctx = null) =>
        WebhookHandler.ProcessReceiptAsync(this, ctx ?? Ctx.Background, id);

    /// <summary>
    /// Process again the owner's receipts whose processing failed (last tried more than
    /// olderThan ago, at most limit, fewer than maxAttempts tries).
    /// </summary>
    public Task<RetryReport> RetryWebhooksAsync(TimeSpan olderThan, int limit, long maxAttempts, Ctx? ctx = null) =>
        WebhookHandler.RetryAsync(this, ctx ?? Ctx.Background, olderThan, limit, maxAttempts);

    // Outbox.

    /// <summary>
    /// Deliver the service owner's events whose delivery failed (rows last touched more than
    /// olderThan ago, at most limit).
    /// </summary>
    public Task<RetryReport> DeliverOutboxAsync(TimeSpan olderThan, int limit, Ctx? ctx = null) =>
        OutboxDelivery.DeliverOutboxAsync(this, ctx ?? Ctx.Background, olderThan, limit);
}
