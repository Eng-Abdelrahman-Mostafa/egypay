using System.Text.Json.Nodes;
using Egypay.Db;
using Egypay.Gateway;

namespace Egypay.Store;

/// <summary>
/// What is to be paid, before a gateway is chosen (a payment_intents row). Every gateway attempt
/// is a payment transaction with this intent's id.
/// </summary>
public sealed record PaymentIntent
{
    public long Id { get; init; }
    public string TenantId { get; init; } = "";

    /// <summary>The intent's reference (pi_…, unguessable).</summary>
    public string Reference { get; init; } = "";
    public string? IdempotencyKey { get; init; }
    public Money Amount { get; init; }

    /// <summary><c>open</c>, <c>paid</c> or <c>cancelled</c>.</summary>
    public string Status { get; init; } = "";
    public string? Description { get; init; }
    public JsonNode? Customer { get; init; }
    public JsonNode? Items { get; init; }
    public JsonObject Metadata { get; init; } = [];

    /// <summary>The tenant a central intent collects for ('' otherwise).</summary>
    public string BeneficiaryId { get; init; } = "";
    public long? PaidTransactionId { get; init; }
    public DateTimeOffset? PaidAt { get; init; }
    public DateTimeOffset? CreatedAt { get; init; }
    public DateTimeOffset? UpdatedAt { get; init; }

    /// <summary>The hash of the routing rules its decision was taken with (null: no rules).</summary>
    public string? RulesHash { get; init; }

    /// <summary>The resolved customer country.</summary>
    public string? Country { get; init; }

    /// <summary>The checkout request every attempt starts from (JSON).</summary>
    public string Template { get; init; } = "";

    /// <summary>The stored routing plan (JSON), null until rules decided it.</summary>
    public string? RoutingDecision { get; init; }

    /// <summary>The redacted routing context (JSON).</summary>
    public string? Context { get; init; }
    public string? Fingerprint { get; init; }

    /// <summary>Whether more attempts may start (not paid, not cancelled).</summary>
    public bool IsOpen => Status == "open";

    /// <summary>The JSON a frontend reads.</summary>
    public JsonObject Frontend() => new()
    {
        ["reference"] = Reference,
        ["status"] = Status,
        ["amount"] = Amount.Decimal,
        ["amount_minor"] = Amount.Minor,
        ["currency"] = Amount.Currency,
    };
}

/// <summary>An exchange rate locked for an intent (a payment_fx_quotes row).</summary>
public sealed record Quote
{
    public long Id { get; init; }
    public string TenantId { get; init; } = "";
    public string Reference { get; init; } = "";
    public long IntentId { get; init; }
    public long Generation { get; init; }
    public long BaseMinor { get; init; }
    public string BaseCurrency { get; init; } = "";
    public string PresentmentCurrency { get; init; } = "";
    public string Rate { get; init; } = "";
    public string Per { get; init; } = "";
    public string? RateDate { get; init; }
    public string RateProvider { get; init; } = "";
    public string Rounding { get; init; } = "";
    public long MarkupBps { get; init; }
    public DateTimeOffset ExpiresAt { get; init; }
}

/// <summary>A new intent row.</summary>
public sealed class NewIntent
{
    public required string TenantId { get; init; }
    public required string Reference { get; init; }
    public string? IdempotencyKey { get; init; }
    public required string Fingerprint { get; init; }
    public required Money Amount { get; init; }
    public string? Description { get; init; }
    public JsonNode? Customer { get; init; }
    public JsonNode? Items { get; init; }
    public JsonObject? Metadata { get; init; }
    public JsonNode? Template { get; init; }
    public string BeneficiaryId { get; init; } = "";
}

/// <summary>Payment intents, their attempts, and the exchange rates locked for them.</summary>
public static class IntentStore
{
    /// <summary>The table of exchange rates locked for intents.</summary>
    public const string Quotes = "payment_fx_quotes";

    /// <summary>The table of routing rules, one row per rule.</summary>
    public const string RoutingRules = "payment_routing_rules";

    private static Query Table(Ctx ctx, string table) => PaymentStore.DbOf(ctx).Table(table);

    private static PaymentIntent IntentOf(Row row) => new()
    {
        Id = row.Long("id"),
        TenantId = row.Text("tenant_id"),
        Reference = row.Text("reference"),
        IdempotencyKey = row.TextOrNull("idempotency_key"),
        Amount = new Money(row.Long("amount_minor"), Currencies.Parse(row.Text("currency"))),
        Status = row.Text("status"),
        Description = row.TextOrNull("description"),
        Customer = StoredJson.Decode(row["customer"]),
        Items = StoredJson.Decode(row["items"]),
        Metadata = StoredJson.Decode(row["metadata"]) as JsonObject ?? [],
        BeneficiaryId = row.Text("beneficiary_id"),
        PaidTransactionId = row.LongOrNull("paid_transaction_id"),
        PaidAt = row.Date("paid_at"),
        CreatedAt = row.Date("created_at"),
        UpdatedAt = row.Date("updated_at"),
        RulesHash = row.TextOrNull("rules_hash"),
        Country = row.TextOrNull("country"),
        Template = row.TextOrNull("options") ?? "",
        RoutingDecision = row.TextOrNull("routing_decision"),
        Context = row.TextOrNull("context"),
        Fingerprint = row.TextOrNull("fingerprint"),
    };

    private static async Task<PaymentIntent?> FirstIntentAsync(Ctx ctx, Query q)
    {
        var row = await q.FirstAsync(ctx.Cancellation);
        return row is null ? null : IntentOf(row);
    }

    /// <summary>Insert an open intent; null when the reference or idempotency key is taken.</summary>
    public static async Task<PaymentIntent?> InsertIntentAsync(Ctx ctx, NewIntent n)
    {
        var at = ctx.Now();
        var inserted = await PaymentStore.DbOf(ctx).InsertOrIgnoreAsync(PaymentStore.Intents, new Values
        {
            ["tenant_id"] = n.TenantId,
            ["reference"] = n.Reference,
            ["idempotency_key"] = n.IdempotencyKey,
            ["fingerprint"] = n.Fingerprint,
            ["amount_minor"] = n.Amount.Minor,
            ["currency"] = n.Amount.Currency,
            ["status"] = "open",
            ["description"] = n.Description,
            ["customer"] = StoredJson.Text(n.Customer),
            ["items"] = StoredJson.Text(n.Items),
            ["metadata"] = StoredJson.Text(n.Metadata ?? []),
            ["options"] = StoredJson.Text(n.Template),
            ["beneficiary_id"] = n.BeneficiaryId,
            ["created_at"] = at,
            ["updated_at"] = at,
        }, ctx.Cancellation);
        return inserted == 0 ? null : await FindIntentAsync(ctx, n.TenantId, n.Reference);
    }

    /// <summary>The intent of owner tenantId with reference (null when there is none).</summary>
    public static Task<PaymentIntent?> FindIntentAsync(Ctx ctx, string tenantId, string reference) =>
        FirstIntentAsync(ctx, Table(ctx, PaymentStore.Intents).Where("tenant_id", tenantId).Where("reference", reference));

    /// <summary>The intent with id (null when there is none).</summary>
    public static Task<PaymentIntent?> FindIntentIdAsync(Ctx ctx, long id) =>
        FirstIntentAsync(ctx, Table(ctx, PaymentStore.Intents).Where("id", id));

    /// <summary>The intent of owner tenantId with an idempotency key.</summary>
    public static Task<PaymentIntent?> FindIntentByKeyAsync(Ctx ctx, string tenantId, string key) =>
        FirstIntentAsync(ctx, Table(ctx, PaymentStore.Intents).Where("tenant_id", tenantId).Where("idempotency_key", key));

    /// <summary>Read the intent with id under a row lock (call it inside a transaction).</summary>
    public static async Task<PaymentIntent> LockIntentAsync(Ctx ctx, long id) =>
        await FirstIntentAsync(ctx, Table(ctx, PaymentStore.Intents).Where("id", id).ForUpdate())
        ?? throw Errors.NotFound($"payment intent #{id}");

    /// <summary>
    /// Record transactionId as the attempt that paid intent id, unless another attempt already did
    /// (a conditional update, so concurrent attempts can't both win); whether this one won.
    /// </summary>
    public static async Task<bool> ClaimIntentPaidAsync(Ctx ctx, long id, long transactionId)
    {
        var at = ctx.Now();
        var n = await Table(ctx, PaymentStore.Intents).Where("id", id).WhereNull("paid_transaction_id").UpdateAsync(new Values
        {
            ["status"] = "paid",
            ["paid_transaction_id"] = transactionId,
            ["paid_at"] = at,
            ["updated_at"] = at,
        }, ctx.Cancellation);
        return n > 0;
    }

    /// <summary>Update the intent (and its updated_at).</summary>
    public static async Task UpdateIntentAsync(Ctx ctx, long id, Values? values = null)
    {
        values ??= [];
        values["updated_at"] = ctx.Now();
        await Table(ctx, PaymentStore.Intents).Where("id", id).UpdateAsync(values, ctx.Cancellation);
    }

    /// <summary>
    /// Store a routing plan on intent id unless one is stored already (the first one wins), then
    /// read the intent back.
    /// </summary>
    public static async Task<PaymentIntent?> StorePlanAsync(Ctx ctx, long id, string plan, string rulesHash, string? country, string routingContext)
    {
        await Table(ctx, PaymentStore.Intents).Where("id", id).WhereNull("routing_decision").UpdateAsync(new Values
        {
            ["routing_decision"] = plan,
            ["rules_hash"] = rulesHash,
            ["country"] = country,
            ["context"] = routingContext,
            ["updated_at"] = ctx.Now(),
        }, ctx.Cancellation);
        return await FindIntentIdAsync(ctx, id);
    }

    /// <summary>The attempts of intent id, oldest first.</summary>
    public static async Task<List<PaymentTransaction>> IntentAttemptsAsync(Ctx ctx, long intentId)
    {
        var rows = await Table(ctx, PaymentStore.Transactions).Where("intent_id", intentId).OrderBy("id").GetAsync(ctx.Cancellation);
        return rows.Select(PaymentStore.PaymentOf).ToList();
    }

    private static Quote QuoteOf(Row row) => new()
    {
        Id = row.Long("id"),
        TenantId = row.Text("tenant_id"),
        Reference = row.Text("reference"),
        IntentId = row.Long("intent_id"),
        Generation = row.Long("generation"),
        BaseMinor = row.Long("base_minor"),
        BaseCurrency = row.Text("base_currency"),
        PresentmentCurrency = row.Text("presentment_currency"),
        Rate = row.Text("rate"),
        Per = row.Text("per"),
        RateDate = row.TextOrNull("rate_date"),
        RateProvider = row.Text("rate_provider"),
        Rounding = row.Text("rounding"),
        MarkupBps = row.Long("markup_bps"),
        ExpiresAt = row.Date("expires_at") ?? DateTimeOffset.UnixEpoch,
    };

    private static async Task<Quote?> FirstQuoteAsync(Ctx ctx, Query q)
    {
        var row = await q.FirstAsync(ctx.Cancellation);
        return row is null ? null : QuoteOf(row);
    }

    /// <summary>The newest quote of intent id into currency (null when there is none).</summary>
    public static Task<Quote?> LatestQuoteAsync(Ctx ctx, string tenantId, long intentId, string currency) =>
        FirstQuoteAsync(ctx, Table(ctx, Quotes)
            .Where("tenant_id", tenantId)
            .Where("intent_id", intentId)
            .Where("presentment_currency", currency)
            .OrderByDesc("generation"));

    /// <summary>
    /// Store a quote unless one of the same generation exists (a concurrent request's quote wins),
    /// then read the stored one back.
    /// </summary>
    public static async Task<Quote?> InsertQuoteAsync(Ctx ctx, Quote q)
    {
        var at = ctx.Now();
        await PaymentStore.DbOf(ctx).InsertOrIgnoreAsync(Quotes, new Values
        {
            ["tenant_id"] = q.TenantId,
            ["reference"] = q.Reference,
            ["intent_id"] = q.IntentId,
            ["generation"] = q.Generation,
            ["base_minor"] = q.BaseMinor,
            ["base_currency"] = q.BaseCurrency,
            ["presentment_currency"] = q.PresentmentCurrency,
            ["rate"] = q.Rate,
            ["per"] = q.Per,
            ["rate_date"] = q.RateDate,
            ["rate_provider"] = q.RateProvider,
            ["rounding"] = q.Rounding,
            ["markup_bps"] = q.MarkupBps,
            ["expires_at"] = q.ExpiresAt,
            ["created_at"] = at,
            ["updated_at"] = at,
        }, ctx.Cancellation);
        return await FirstQuoteAsync(ctx, Table(ctx, Quotes)
            .Where("tenant_id", q.TenantId)
            .Where("intent_id", q.IntentId)
            .Where("presentment_currency", q.PresentmentCurrency)
            .Where("generation", q.Generation));
    }

    /// <summary>Record the base-currency amount of a refund (once).</summary>
    public static async Task SetRefundBaseAsync(Ctx ctx, long id, long baseMinor) =>
        await Table(ctx, PaymentStore.Refunds).Where("id", id).WhereNull("base_amount_minor")
            .UpdateAsync(new Values { ["base_amount_minor"] = baseMinor }, ctx.Cancellation);
}
