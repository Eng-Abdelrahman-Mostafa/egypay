using System.Text.Json.Nodes;
using System.Text.Json.Serialization;
using Egypay.Db;
using Egypay.Gateway;
using Egypay.Payments;
using Egypay.Store;

namespace Egypay.Payouts;

// Payouts: sending money out (a seller's earnings, a refund to a wallet).
//
// IPayoutGateway is the driver interface; FakePayouts is the only built-in driver. No Egyptian
// gateway publishes a payout API whose request and callback signatures can be verified against
// official code, so egypay ships no real payout driver yet: implement the interface for your
// provider and register it with EgypayManager.ExtendPayouts.
//
// PayoutService stores every payout (payment_payouts) under an idempotency key before calling the
// provider, so a retried request never pays twice, and keeps the destination encrypted with the
// application key.

/// <summary>A payout's state at the provider.</summary>
public enum PayoutStatus
{
    /// <summary>Accepted, not finished.</summary>
    Pending,

    /// <summary>The money arrived.</summary>
    Succeeded,

    /// <summary>Refused or reversed.</summary>
    Failed,
}

/// <summary>Payout status wire names.</summary>
public static class PayoutStatuses
{
    /// <summary>The stored name (pending, succeeded, failed).</summary>
    public static string Wire(this PayoutStatus status) => status switch
    {
        PayoutStatus.Succeeded => "succeeded",
        PayoutStatus.Failed => "failed",
        _ => "pending",
    };

    /// <summary>A stored status (anything unknown is pending).</summary>
    public static PayoutStatus Parse(string? value) => value switch
    {
        "succeeded" => PayoutStatus.Succeeded,
        "failed" => PayoutStatus.Failed,
        _ => PayoutStatus.Pending,
    };

    /// <summary>The destination's last four characters after an ellipsis.</summary>
    public static string DestinationHint(string destination)
    {
        var runes = destination.EnumerateRunes().ToList();
        return "…" + string.Concat(runes.Skip(Math.Max(runes.Count - 4, 0)).Select(r => r.ToString()));
    }
}

/// <summary>Where a payout goes.</summary>
public sealed class PayoutRequest(Money amount, string method, string destination, string idempotencyKey)
{
    public Money Amount { get; } = amount;

    /// <summary>wallet, bank, card, instapay, … (the driver decides what it accepts).</summary>
    public string Method { get; set; } = method;

    /// <summary>The recipient's account: wallet number, IBAN, card token. Stored encrypted.</summary>
    public string Destination { get; set; } = destination;

    /// <summary>The same key returns the first payout.</summary>
    public string IdempotencyKey { get; set; } = idempotencyKey;

    public string? RecipientName { get; set; }

    /// <summary>Driver-specific fields (bank code, …).</summary>
    public JsonObject Options { get; set; } = [];

    /// <summary>Set the recipient's name.</summary>
    public PayoutRequest WithRecipientName(string name)
    {
        RecipientName = name;
        return this;
    }

    /// <summary>A copy (the options deep-copied).</summary>
    public PayoutRequest Clone() => new(Amount, Method, Destination, IdempotencyKey)
    {
        RecipientName = RecipientName,
        Options = (JsonObject)Options.DeepClone(),
    };

    /// <summary>The request with its destination masked.</summary>
    public override string ToString() =>
        $"PayoutRequest{{amount: {Amount}, method: {Method}, destination: {PayoutStatuses.DestinationHint(Destination)}, idempotency_key: {IdempotencyKey}}}";
}

/// <summary>What a payout driver reports.</summary>
public sealed record PayoutResult(PayoutStatus Status, string? ProviderReference, JsonNode? Raw);

/// <summary>A payout provider.</summary>
public interface IPayoutGateway
{
    /// <summary>The driver name.</summary>
    string Name { get; }

    /// <summary>
    /// Send money; reference is egypay's unique reference for this payout (send it as the
    /// provider's merchant transfer id so a retry is recognised).
    /// </summary>
    Task<PayoutResult> SendAsync(Ctx ctx, DriverConfig config, string reference, PayoutRequest request);

    /// <summary>Ask the provider for a payout's state.</summary>
    Task<PayoutResult> StatusAsync(Ctx ctx, DriverConfig config, string reference, string? providerReference);
}

/// <summary>A payout <see cref="FakePayouts"/> sent.</summary>
public sealed record SentPayout(string Reference, PayoutRequest Request);

/// <summary>An in-memory payout driver for tests.</summary>
public sealed class FakePayouts : IPayoutGateway
{
    private readonly Lock _lock = new();
    private readonly List<SentPayout> _sent = [];
    private readonly Dictionary<string, PayoutStatus> _statuses = new(StringComparer.Ordinal);
    private Exception? _failNext;

    public string Name => "fake";

    /// <summary>Make the next call fail with error.</summary>
    public void FailNext(Exception error)
    {
        lock (_lock)
        {
            _failNext = error;
        }
    }

    /// <summary>Make status checks (and sends) of reference report status.</summary>
    public void SetStatus(string reference, PayoutStatus status)
    {
        lock (_lock)
        {
            _statuses[reference] = status;
        }
    }

    /// <summary>The payouts sent.</summary>
    public IReadOnlyList<SentPayout> Sent()
    {
        lock (_lock)
        {
            return [.. _sent];
        }
    }

    private void Take()
    {
        Exception? error;
        lock (_lock)
        {
            error = _failNext;
            _failNext = null;
        }
        if (error is not null)
        {
            throw error;
        }
    }

    private PayoutStatus StatusOf(string reference)
    {
        lock (_lock)
        {
            return _statuses.TryGetValue(reference, out var s) ? s : PayoutStatus.Pending;
        }
    }

    public Task<PayoutResult> SendAsync(Ctx ctx, DriverConfig config, string reference, PayoutRequest request)
    {
        Take();
        lock (_lock)
        {
            _sent.Add(new SentPayout(reference, request.Clone()));
        }
        var status = StatusOf(reference);
        return Task.FromResult(new PayoutResult(status, "fake_payout_" + reference, new JsonObject { ["status"] = status.Wire() }));
    }

    public Task<PayoutResult> StatusAsync(Ctx ctx, DriverConfig config, string reference, string? providerReference)
    {
        Take();
        return Task.FromResult(new PayoutResult(StatusOf(reference), null, null));
    }

    /// <summary>The built-in payout drivers.</summary>
    internal static IEnumerable<IPayoutGateway> BuiltIn() => [new FakePayouts()];
}

/// <summary>A stored payout (a payment_payouts row). The destination is never serialized or printed.</summary>
public sealed class Payout
{
    public long Id { get; init; }

    /// <summary>The owner ('' for central).</summary>
    public string TenantId { get; init; } = "";

    /// <summary>The gateway config name.</summary>
    public string Provider { get; init; } = "";

    /// <summary>egypay's reference (po_…).</summary>
    public string Reference { get; init; } = "";

    public string IdempotencyKey { get; init; } = "";
    public long AmountMinor { get; init; }
    public string Currency { get; init; } = "";
    public string Method { get; init; } = "";

    /// <summary>The destination, encrypted (not serialized).</summary>
    [JsonIgnore]
    public string Destination { get; init; } = "";

    /// <summary>A masked destination for display (…1234).</summary>
    public string? DestinationHint { get; init; }

    /// <summary>pending, succeeded or failed.</summary>
    public string Status { get; init; } = "";

    public string? ProviderReference { get; init; }

    /// <summary>The provider's answer.</summary>
    public string? Raw { get; init; }

    public string? LastError { get; init; }
    public DateTimeOffset? CompletedAt { get; init; }
    public DateTimeOffset? CreatedAt { get; init; }
    public DateTimeOffset? UpdatedAt { get; init; }

    /// <summary>The payout's amount.</summary>
    public Money Amount => new(AmountMinor, Currencies.Parse(Currency));

    /// <summary>The payout's status.</summary>
    public PayoutStatus PayoutStatus => PayoutStatuses.Parse(Status);

    /// <summary>The payout as JSON (no destination).</summary>
    public JsonObject ToJson()
    {
        static string? At(DateTimeOffset? d) => d is { } v ? PaymentTransaction.Rfc3339Nano(v) : null;
        return new JsonObject
        {
            ["id"] = Id,
            ["tenant_id"] = TenantId,
            ["provider"] = Provider,
            ["reference"] = Reference,
            ["idempotency_key"] = IdempotencyKey,
            ["amount_minor"] = AmountMinor,
            ["currency"] = Currency,
            ["method"] = Method,
            ["destination_hint"] = DestinationHint,
            ["status"] = Status,
            ["provider_reference"] = ProviderReference,
            ["raw"] = Raw,
            ["last_error"] = LastError,
            ["completed_at"] = At(CompletedAt),
            ["created_at"] = At(CreatedAt),
            ["updated_at"] = At(UpdatedAt),
        };
    }

    public override string ToString() => $"Payout{{reference: {Reference}, status: {Status}, destination: [redacted]}}";

    internal static Payout Of(Row row) => new()
    {
        Id = row.Long("id"),
        TenantId = row.Text("tenant_id"),
        Provider = row.Text("provider"),
        Reference = row.Text("reference"),
        IdempotencyKey = row.Text("idempotency_key"),
        AmountMinor = row.Long("amount_minor"),
        Currency = row.Text("currency"),
        Method = row.Text("method"),
        Destination = row.Text("destination"),
        DestinationHint = row.TextOrNull("destination_hint"),
        Status = row.Text("status"),
        ProviderReference = row.TextOrNull("provider_reference"),
        Raw = row.TextOrNull("raw"),
        LastError = row.TextOrNull("last_error"),
        CompletedAt = row.Date("completed_at"),
        CreatedAt = row.Date("created_at"),
        UpdatedAt = row.Date("updated_at"),
    };
}

/// <summary>Stored, idempotent payouts for one scope.</summary>
public sealed class PayoutService(PaymentService payments)
{
    /// <summary>The payment service whose scope the payouts live in.</summary>
    public PaymentService Payments { get; } = payments;

    private async Task<Payout?> FindByAsync(Ctx ctx, string owner, string column, string value)
    {
        var sctx = Payments.In(ctx, owner);
        var row = await PaymentStore.DbOf(sctx).Table(PaymentStore.Payouts).Where("tenant_id", owner).Where(column, value).FirstAsync(sctx.Cancellation);
        return row is null ? null : Payout.Of(row);
    }

    /// <summary>The payout with an egypay reference (null when there is none).</summary>
    public Task<Payout?> FindAsync(string reference, Ctx? ctx = null)
    {
        ctx ??= Ctx.Background;
        return FindByAsync(ctx, Payments.Owner(ctx), "reference", reference);
    }

    private async Task<Payout> FindOrFailAsync(Ctx ctx, string reference) =>
        await FindAsync(reference, ctx) ?? throw Errors.NotFound("payout `" + reference + "`");

    /// <summary>
    /// Send a payout through provider. The same idempotency key returns the first payout without
    /// calling the provider again (a different amount, currency or destination is
    /// idempotency_conflict). A provider error that leaves the outcome unknown keeps the payout
    /// pending for sync (and is thrown); a clear refusal marks it failed.
    /// </summary>
    public async Task<Payout> SendAsync(string provider, PayoutRequest request, Ctx? ctx = null)
    {
        ctx ??= Ctx.Background;
        if (request.Amount.Minor <= 0)
        {
            throw Errors.InvalidRequest("a payout must be positive");
        }
        if (request.IdempotencyKey.Length == 0 || request.Destination.Length == 0)
        {
            throw Errors.InvalidRequest("a payout needs a destination and an idempotency key");
        }
        var p = Payments;
        var owner = p.Owner(ctx);
        var driver = await p.DriverForAsync(owner, provider, ctx);
        var config = driver.Config;
        var g = p.Manager.PayoutGateway(config.Driver);
        var crypt = p.Manager.Encrypter();

        Payout Conflict(Payout existing)
        {
            string? same;
            try
            {
                same = crypt.DecryptString(existing.Destination);
            }
            catch (Exception)
            {
                same = null;
            }
            if (existing.AmountMinor != request.Amount.Minor || existing.Currency != request.Amount.Currency || same is null || same != request.Destination)
            {
                throw Errors.IdempotencyConflict(request.IdempotencyKey);
            }
            return existing;
        }

        if (await FindByAsync(ctx, owner, "idempotency_key", request.IdempotencyKey) is { } existing)
        {
            return Conflict(existing);
        }

        // As every provider call: refused inside a database transaction, before anything is
        // stored, so a refused send leaves no payout behind.
        driver.Outside();
        var reference = "po_" + References.RandomToken(24);
        string destination;
        try
        {
            destination = crypt.EncryptString(request.Destination);
        }
        catch (Exception error) when (error is not EgypayException)
        {
            throw Errors.Config($"cannot encrypt a payout destination: {error.Message}");
        }
        var sctx = p.In(ctx, owner);
        var at = sctx.Now();
        var inserted = await PaymentStore.DbOf(sctx).InsertOrIgnoreAsync(PaymentStore.Payouts, new Values
        {
            ["tenant_id"] = owner,
            ["provider"] = provider,
            ["reference"] = reference,
            ["idempotency_key"] = request.IdempotencyKey,
            ["amount_minor"] = request.Amount.Minor,
            ["currency"] = request.Amount.Currency,
            ["method"] = request.Method,
            ["destination"] = destination,
            ["destination_hint"] = PayoutStatuses.DestinationHint(request.Destination),
            ["status"] = PayoutStatus.Pending.Wire(),
            ["created_at"] = at,
            ["updated_at"] = at,
        }, sctx.Cancellation);
        if (inserted == 0)
        {
            // Lost a race on the idempotency key.
            var raced = await FindByAsync(ctx, owner, "idempotency_key", request.IdempotencyKey) ?? throw Errors.IdempotencyConflict(request.IdempotencyKey);
            return Conflict(raced);
        }

        PayoutResult result;
        try
        {
            result = await g.SendAsync(ctx, config, reference, request);
        }
        catch (Exception error)
        {
            var values = new Values { ["last_error"] = error.Message };
            if (error is not EgypayException { IsAmbiguous: true })
            {
                values["status"] = PayoutStatus.Failed.Wire();
            }
            await UpdateAsync(ctx, owner, reference, values, false);
            throw;
        }
        await UpdateAsync(ctx, owner, reference, new Values
        {
            ["status"] = result.Status.Wire(),
            ["provider_reference"] = result.ProviderReference,
            ["raw"] = StoredJson.Text(result.Raw),
        }, result.Status != PayoutStatus.Pending);
        return await FindOrFailAsync(ctx, reference);
    }

    /// <summary>Change a payout that is still pending (a finished payout never changes again).</summary>
    private async Task UpdateAsync(Ctx ctx, string owner, string reference, Values values, bool finished)
    {
        var sctx = Payments.In(ctx, owner);
        var at = sctx.Now();
        if (finished)
        {
            values["completed_at"] = at;
        }
        values["updated_at"] = at;
        await PaymentStore.DbOf(sctx).Table(PaymentStore.Payouts)
            .Where("tenant_id", owner)
            .Where("reference", reference)
            .Where("status", PayoutStatus.Pending.Wire())
            .UpdateAsync(values, sctx.Cancellation);
    }

    /// <summary>Ask the provider for a pending payout's state and record it (a finished payout never changes again).</summary>
    public async Task<Payout> SyncAsync(string reference, Ctx? ctx = null)
    {
        ctx ??= Ctx.Background;
        var payout = await FindOrFailAsync(ctx, reference);
        if (payout.PayoutStatus != PayoutStatus.Pending)
        {
            return payout;
        }
        var p = Payments;
        var owner = p.Owner(ctx);
        var driver = await p.DriverForAsync(owner, payout.Provider, ctx);
        var g = p.Manager.PayoutGateway(driver.Config.Driver);
        driver.Outside();
        var result = await g.StatusAsync(ctx, driver.Config, payout.Reference, payout.ProviderReference);
        await UpdateAsync(ctx, owner, reference, new Values
        {
            ["status"] = result.Status.Wire(),
            ["raw"] = StoredJson.Text(result.Raw),
        }, result.Status != PayoutStatus.Pending);
        return await FindOrFailAsync(ctx, reference);
    }
}
