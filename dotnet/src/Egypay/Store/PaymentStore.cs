using System.Text.Json.Nodes;
using Egypay.Db;
using Egypay.Gateway;

namespace Egypay.Store;

/// <summary>Column values to write.</summary>
public sealed class Values : Dictionary<string, object?>
{
    public Values()
        : base(StringComparer.Ordinal)
    {
    }
}

/// <summary>
/// egypay's persistence: the payment tables' rows and the operations the payment service runs on
/// them. Every method runs its queries on the database ctx carries (<see cref="Ctx.Database"/>);
/// inside <see cref="TransactionAsync{T}"/> they join the transaction. Every timestamp is taken
/// from <see cref="Ctx.Now"/>, so a test clock moves the whole store.
/// </summary>
public static class PaymentStore
{
    public const string Transactions = "payment_transactions";
    public const string Events = "payment_transaction_events";
    public const string Refunds = "payment_refunds";
    public const string Receipts = "payment_webhook_receipts";
    public const string Outbox = "payment_outbox";
    public const string Intents = "payment_intents";
    public const string SavedCards = "payment_saved_cards";
    public const string Payouts = "payment_payouts";

    /// <summary>The database ctx carries.</summary>
    public static Database DbOf(Ctx ctx) => ctx.Database ?? throw Errors.Framework("egypay has no database connection");

    /// <summary>Whether ctx runs inside a database transaction (provider calls are refused there).</summary>
    public static bool InTransaction(Ctx ctx) => ctx.Database?.InTransaction ?? TransactionContext.InTransaction;

    /// <summary>
    /// Run fn in a transaction on ctx's database; queries made in fn join it. A transaction the
    /// database cancels runs again from the start; nested, fn runs once as a savepoint.
    /// </summary>
    public static Task<T> TransactionAsync<T>(Ctx ctx, Func<Task<T>> fn) => DbOf(ctx).TransactionAsync(fn, ctx.Cancellation);

    /// <summary>Run fn in a transaction on ctx's database.</summary>
    public static Task TransactionAsync(Ctx ctx, Func<Task> fn) => DbOf(ctx).TransactionAsync(fn, ctx.Cancellation);

    private static Query Table(Ctx ctx, string table) => DbOf(ctx).Table(table);

    // -----------------------------------------------------------------------------------------
    // Transactions

    private static Money? MoneyOf(Row row, string minor, string currency)
    {
        if (row[minor] is null || row[currency] is null)
        {
            return null;
        }
        try
        {
            return new Money(row.Long(minor), Currencies.Parse(row.Text(currency)));
        }
        catch (EgypayException)
        {
            return null;
        }
    }

    private static PaymentMethod? StoredMethod(object? value)
    {
        var decoded = StoredJson.Decode(value);
        if (decoded is null)
        {
            return null;
        }
        try
        {
            return PaymentMethod.Parse(decoded);
        }
        catch (FormatException)
        {
            return null;
        }
    }

    private static CheckoutAction? StoredAction(object? value)
    {
        var decoded = StoredJson.Decode(value);
        if (decoded is null)
        {
            return null;
        }
        try
        {
            return CheckoutAction.FromJson(decoded);
        }
        catch (Exception error) when (error is FormatException or EgypayException or InvalidOperationException)
        {
            return null;
        }
    }

    /// <summary>A payment_transactions row as a payment.</summary>
    public static PaymentTransaction PaymentOf(Row row)
    {
        string currency;
        try
        {
            currency = Currencies.Parse(row.Text("currency"));
        }
        catch (EgypayException error)
        {
            throw Errors.Framework(error.Message, error);
        }
        var status = Statuses.TryParse(row.Text("status")) ?? throw Errors.Framework($"unknown stored payment status `{row.Text("status")}`");
        var paid = row.LongOrNull("paid_minor");
        return new PaymentTransaction
        {
            Id = row.Long("id"),
            TenantId = row.Text("tenant_id"),
            Provider = row.Text("provider"),
            Driver = row.Text("driver"),
            Reference = row.Text("reference"),
            ProviderReference = row.TextOrNull("provider_reference"),
            TransactionId = row.TextOrNull("transaction_id"),
            IdempotencyKey = row.TextOrNull("idempotency_key"),
            Amount = new Money(row.Long("amount_minor"), currency),
            Refunded = new Money(row.Long("refunded_minor"), currency),
            Status = status,
            RawStatus = row.TextOrNull("raw_status"),
            Method = StoredMethod(row["method"]),
            Description = row.TextOrNull("description"),
            Action = StoredAction(row["action"]),
            Customer = StoredJson.Decode(row["customer"]),
            Metadata = StoredJson.Decode(row["metadata"]) as JsonObject ?? [],
            RawRequest = StoredJson.Decode(row["raw_request"]),
            RawResponse = StoredJson.Decode(row["raw_response"]),
            LastError = row.TextOrNull("last_error"),
            AuthorizedAt = row.Date("authorized_at"),
            PaidAt = row.Date("paid_at"),
            FailedAt = row.Date("failed_at"),
            RefundedAt = row.Date("refunded_at"),
            VoidedAt = row.Date("voided_at"),
            ExpiredAt = row.Date("expired_at"),
            CancelledAt = row.Date("cancelled_at"),
            CreatedAt = row.Date("created_at"),
            UpdatedAt = row.Date("updated_at"),
            IntentId = row.LongOrNull("intent_id"),
            Collector = row.Text("collector"),
            BeneficiaryId = row.Text("beneficiary_id"),
            MirrorOf = row.TextOrNull("mirror_of"),
            NeedsReview = row.Bool("needs_review"),
            ReviewReason = row.TextOrNull("review_reason"),
            Paid = paid is { } p ? new Money(p, currency) : null,
            BaseAmount = MoneyOf(row, "base_amount_minor", "base_currency"),
            FxQuoteId = row.LongOrNull("fx_quote_id"),
            RoutingRule = row.TextOrNull("routing_rule"),
            Settled = MoneyOf(row, "settled_minor", "settled_currency"),
            PayerCountry = row.TextOrNull("payer_country"),
            CustomerPaid = MoneyOf(row, "customer_paid_minor", "customer_paid_currency"),
            CompletionRequestedAt = row.Date("completion_requested_at"),
            Fingerprint = row.TextOrNull("fingerprint"),
        };
    }

    /// <summary>Reserve a pending row; null when the reference or idempotency key is already taken.</summary>
    public static async Task<long?> InsertTransactionAsync(Ctx ctx, NewTransaction n)
    {
        var db = DbOf(ctx);
        var at = ctx.Now();
        var values = new Values
        {
            ["tenant_id"] = n.TenantId,
            ["provider"] = n.Provider,
            ["driver"] = n.Driver,
            ["reference"] = n.Reference,
            ["idempotency_key"] = n.IdempotencyKey,
            ["fingerprint"] = n.Fingerprint,
            ["amount_minor"] = n.Amount.Minor,
            ["refunded_minor"] = 0L,
            ["currency"] = n.Amount.Currency,
            ["status"] = PaymentStatus.Pending.Wire(),
            ["method"] = n.Method is null ? null : StoredJson.Text(n.Method.ToJson()),
            ["description"] = n.Description,
            ["customer"] = StoredJson.Text(n.Customer),
            ["metadata"] = StoredJson.Text(n.Metadata ?? []),
            ["intent_id"] = n.IntentId,
            ["collector"] = "",
            ["beneficiary_id"] = n.BeneficiaryId,
            ["needs_review"] = false,
            ["created_at"] = at,
            ["updated_at"] = at,
        };
        if (n.BaseAmount is { } baseAmount)
        {
            values["base_amount_minor"] = baseAmount.Minor;
            values["base_currency"] = baseAmount.Currency;
        }
        if (n.FxQuoteId is { } quote)
        {
            values["fx_quote_id"] = quote;
        }
        if (n.RoutingRule is { } rule)
        {
            values["routing_rule"] = rule;
        }
        var inserted = await db.InsertOrIgnoreAsync(Transactions, values, ctx.Cancellation);
        if (inserted == 0)
        {
            return null;
        }
        var row = await db.Table(Transactions).Where("tenant_id", n.TenantId).Where("reference", n.Reference).Select("id").FirstAsync(ctx.Cancellation);
        return row?.Long("id");
    }

    private static async Task<PaymentTransaction?> FirstAsync(Ctx ctx, Query q)
    {
        var row = await q.FirstAsync(ctx.Cancellation);
        return row is null ? null : PaymentOf(row);
    }

    /// <summary>The payment of owner tenantId with reference (null when there is none).</summary>
    public static Task<PaymentTransaction?> FindAsync(Ctx ctx, string tenantId, string reference) =>
        FirstAsync(ctx, Table(ctx, Transactions).Where("tenant_id", tenantId).Where("reference", reference));

    /// <summary>The payment with id (null when there is none).</summary>
    public static Task<PaymentTransaction?> FindIdAsync(Ctx ctx, long id) => FirstAsync(ctx, Table(ctx, Transactions).Where("id", id));

    /// <summary>Read the payment with id under a row lock (call it inside a transaction).</summary>
    public static async Task<PaymentTransaction> LockAsync(Ctx ctx, long id) =>
        await FirstAsync(ctx, Table(ctx, Transactions).Where("id", id).ForUpdate()) ?? throw Errors.NotFound($"payment transaction #{id}");

    /// <summary>The payment of owner tenantId with an idempotency key.</summary>
    public static Task<PaymentTransaction?> FindByIdempotencyKeyAsync(Ctx ctx, string tenantId, string key) =>
        FirstAsync(ctx, Table(ctx, Transactions).Where("tenant_id", tenantId).Where("idempotency_key", key));

    /// <summary>
    /// The payment a provider names: by reference, then the provider's payment id, then its
    /// transaction id, among owner tenantId's own payments on provider.
    /// </summary>
    public static async Task<PaymentTransaction?> FindForProviderAsync(
        Ctx ctx, string tenantId, string provider, string? reference, string? providerReference, string? transactionId)
    {
        (string Column, string? Value)[] tries = [("reference", reference), ("provider_reference", providerReference), ("transaction_id", transactionId)];
        foreach (var (column, value) in tries)
        {
            if (string.IsNullOrEmpty(value))
            {
                continue;
            }
            var found = await FirstAsync(ctx, Table(ctx, Transactions)
                .Where("tenant_id", tenantId).Where("provider", provider).Where("collector", "").Where(column, value));
            if (found is not null)
            {
                return found;
            }
        }
        return null;
    }

    /// <summary>Update the payment only while its status is still from; false when another writer moved it first.</summary>
    public static async Task<bool> UpdateIfStatusAsync(Ctx ctx, long id, PaymentStatus from, Values values)
    {
        values["updated_at"] = ctx.Now();
        var n = await Table(ctx, Transactions).Where("id", id).Where("status", from.Wire()).UpdateAsync(values, ctx.Cancellation);
        return n == 1;
    }

    /// <summary>Claim the right to ask the provider to complete an open payment (once per staleSeconds).</summary>
    public static async Task<bool> ClaimCompletionAsync(Ctx ctx, long id, long staleSeconds)
    {
        var at = ctx.Now();
        var stale = at.AddSeconds(-staleSeconds);
        var n = await Table(ctx, Transactions)
            .Where("id", id)
            .WhereIn("status", PaymentStatus.Pending.Wire(), PaymentStatus.RequiresAction.Wire())
            .Where(q => q.WhereNull("completion_requested_at").OrWhere("completion_requested_at", "<", stale))
            .UpdateAsync(new Values { ["completion_requested_at"] = at, ["updated_at"] = at }, ctx.Cancellation);
        return n == 1;
    }

    /// <summary>Update the payment (and its updated_at).</summary>
    public static async Task UpdateAsync(Ctx ctx, long id, Values? values = null)
    {
        values ??= [];
        values["updated_at"] = ctx.Now();
        await Table(ctx, Transactions).Where("id", id).UpdateAsync(values, ctx.Cancellation);
    }

    /// <summary>Remove the payment and its history.</summary>
    public static async Task RemoveAsync(Ctx ctx, long id)
    {
        await Table(ctx, Events).Where("payment_transaction_id", id).DeleteAsync(ctx.Cancellation);
        await Table(ctx, Transactions).Where("id", id).DeleteAsync(ctx.Cancellation);
    }

    /// <summary>Remove the payment that holds an idempotency key.</summary>
    public static async Task RemoveByIdempotencyKeyAsync(Ctx ctx, string tenantId, string key)
    {
        if (await FindByIdempotencyKeyAsync(ctx, tenantId, key) is { } p)
        {
            await RemoveAsync(ctx, p.Id);
        }
    }

    /// <summary>Move the payment's updated_at to now.</summary>
    public static Task TouchAsync(Ctx ctx, long id) => UpdateAsync(ctx, id);

    /// <summary>Mark the payment for a person to look at.</summary>
    public static Task FlagReviewAsync(Ctx ctx, long id, string reason) =>
        UpdateAsync(ctx, id, new Values { ["needs_review"] = true, ["review_reason"] = reason });

    /// <summary>Open payments last touched before before and created after notBefore (oldest first).</summary>
    public static async Task<List<PaymentTransaction>> StaleOpenAsync(Ctx ctx, DateTimeOffset before, DateTimeOffset notBefore, int limit, string? tenantId)
    {
        var q = Table(ctx, Transactions)
            .WhereIn("status", PaymentStatus.Pending.Wire(), PaymentStatus.RequiresAction.Wire())
            .Where("updated_at", "<", before)
            .Where("created_at", ">", notBefore)
            .Where("collector", "");
        if (tenantId is not null)
        {
            q.Where("tenant_id", tenantId);
        }
        var rows = await q.OrderBy("updated_at").OrderBy("id").Limit(limit).GetAsync(ctx.Cancellation);
        return rows.Select(PaymentOf).ToList();
    }

    // -----------------------------------------------------------------------------------------
    // History

    private static TransactionEvent EventOf(Row row) => new()
    {
        Id = row.Long("id"),
        TenantId = row.Text("tenant_id"),
        PaymentTransactionId = row.Long("payment_transaction_id"),
        FromStatus = row.TextOrNull("from_status"),
        ToStatus = row.Text("to_status"),
        Source = row.Text("source"),
        RawStatus = row.TextOrNull("raw_status"),
        Note = row.TextOrNull("note"),
        Payload = StoredJson.RawText(row["payload"]),
        CreatedAt = row.Date("created_at"),
    };

    /// <summary>Append a history row; its id.</summary>
    public static async Task<long> RecordEventAsync(
        Ctx ctx, long id, PaymentStatus? from, PaymentStatus to, string source, string? rawStatus, string? note, JsonNode? payload)
    {
        var db = DbOf(ctx);
        var owner = await db.Table(Transactions).Where("id", id).Select("tenant_id").FirstAsync(ctx.Cancellation);
        return await db.InsertGetIdAsync(Events, new Values
        {
            ["tenant_id"] = owner?.Text("tenant_id") ?? "",
            ["payment_transaction_id"] = id,
            ["from_status"] = from?.Wire(),
            ["to_status"] = to.Wire(),
            ["source"] = source,
            ["raw_status"] = rawStatus,
            ["note"] = note,
            ["payload"] = StoredJson.Text(payload),
            ["created_at"] = ctx.Now(),
        }, ctx.Cancellation);
    }

    /// <summary>A payment's history, oldest first.</summary>
    public static async Task<List<TransactionEvent>> HistoryAsync(Ctx ctx, long id) =>
        (await Table(ctx, Events).Where("payment_transaction_id", id).OrderBy("id").GetAsync(ctx.Cancellation)).Select(EventOf).ToList();

    // -----------------------------------------------------------------------------------------
    // Refunds

    private static PaymentRefund RefundOf(Row row) => new()
    {
        Id = row.Long("id"),
        PaymentTransactionId = row.Long("payment_transaction_id"),
        TenantId = row.Text("tenant_id"),
        RefundReference = row.Text("refund_reference"),
        IdempotencyKey = row.TextOrNull("idempotency_key"),
        AmountMinor = row.Long("amount_minor"),
        Currency = row.Text("currency"),
        Status = row.Text("status"),
        Reason = row.TextOrNull("reason"),
        ProviderId = row.TextOrNull("provider_id"),
        Raw = StoredJson.RawText(row["raw"]),
        LastError = row.TextOrNull("last_error"),
        CreatedAt = row.Date("created_at"),
        UpdatedAt = row.Date("updated_at"),
        BaseAmountMinor = row.LongOrNull("base_amount_minor"),
    };

    /// <summary>Reserve a pending refund; null when the refund reference is already taken.</summary>
    public static async Task<PaymentRefund?> InsertRefundAsync(Ctx ctx, PaymentTransaction p, string refundReference, string? idempotencyKey, Money amount, string? reason)
    {
        var at = ctx.Now();
        var inserted = await DbOf(ctx).InsertOrIgnoreAsync(Refunds, new Values
        {
            ["payment_transaction_id"] = p.Id,
            ["tenant_id"] = p.TenantId,
            ["refund_reference"] = refundReference,
            ["idempotency_key"] = idempotencyKey,
            ["amount_minor"] = amount.Minor,
            ["currency"] = amount.Currency,
            ["status"] = "pending",
            ["reason"] = reason,
            ["created_at"] = at,
            ["updated_at"] = at,
        }, ctx.Cancellation);
        return inserted == 0 ? null : await FindRefundAsync(ctx, p.TenantId, refundReference);
    }

    /// <summary>Owner tenantId's refund with a refund reference (null when there is none).</summary>
    public static async Task<PaymentRefund?> FindRefundAsync(Ctx ctx, string tenantId, string refundReference)
    {
        var row = await Table(ctx, Refunds).Where("tenant_id", tenantId).Where("refund_reference", refundReference).FirstAsync(ctx.Cancellation);
        return row is null ? null : RefundOf(row);
    }

    /// <summary>A payment's refunds, oldest first.</summary>
    public static async Task<List<PaymentRefund>> RefundsOfAsync(Ctx ctx, long paymentId) =>
        (await Table(ctx, Refunds).Where("payment_transaction_id", paymentId).OrderBy("id").GetAsync(ctx.Cancellation)).Select(RefundOf).ToList();

    /// <summary>Update a refund (and its updated_at).</summary>
    public static async Task UpdateRefundAsync(Ctx ctx, long id, Values values)
    {
        values["updated_at"] = ctx.Now();
        await Table(ctx, Refunds).Where("id", id).UpdateAsync(values, ctx.Cancellation);
    }

    // -----------------------------------------------------------------------------------------
    // Webhook receipts

    private static WebhookReceipt ReceiptOf(Row row) => new()
    {
        Id = row.Long("id"),
        TenantId = row.Text("tenant_id"),
        Provider = row.Text("provider"),
        EventKey = row.Text("event_key"),
        Status = row.Text("status"),
        Reference = row.TextOrNull("reference"),
        Attempts = row.Long("attempts"),
        Event = StoredJson.RawText(row["event"]) ?? "",
        LastError = row.TextOrNull("last_error"),
        ProcessedAt = row.Date("processed_at"),
        CreatedAt = row.Date("created_at"),
        UpdatedAt = row.Date("updated_at"),
        ClaimedAt = row.Date("claimed_at"),
        Format = row.TextOrNull("format"),
    };

    /// <summary>An event key as stored (at most 191 characters).</summary>
    public static string EventKey(string key)
    {
        var runes = key.EnumerateRunes().ToList();
        return runes.Count > 191 ? string.Concat(runes.Take(191).Select(r => r.ToString())) : key;
    }

    /// <summary>Store a verified event; false when its event key was received before.</summary>
    public static async Task<bool> InsertReceiptAsync(Ctx ctx, string tenantId, string provider, WebhookEvent e, string format)
    {
        var at = ctx.Now();
        var inserted = await DbOf(ctx).InsertOrIgnoreAsync(Receipts, new Values
        {
            ["tenant_id"] = tenantId,
            ["provider"] = provider,
            ["event_key"] = EventKey(e.EventKey),
            ["status"] = "received",
            ["reference"] = e.Reference,
            ["attempts"] = 0L,
            ["event"] = StoredJson.WebhookEventText(e),
            ["format"] = format,
            ["created_at"] = at,
            ["updated_at"] = at,
        }, ctx.Cancellation);
        return inserted > 0;
    }

    private static async Task<WebhookReceipt?> FirstReceiptAsync(Ctx ctx, Query q)
    {
        var row = await q.FirstAsync(ctx.Cancellation);
        return row is null ? null : ReceiptOf(row);
    }

    /// <summary>The receipt of an event key.</summary>
    public static Task<WebhookReceipt?> FindReceiptAsync(Ctx ctx, string tenantId, string provider, string key) =>
        FirstReceiptAsync(ctx, Table(ctx, Receipts).Where("tenant_id", tenantId).Where("provider", provider).Where("event_key", EventKey(key)));

    /// <summary>The receipt with id.</summary>
    public static Task<WebhookReceipt?> FindReceiptIdAsync(Ctx ctx, long id) => FirstReceiptAsync(ctx, Table(ctx, Receipts).Where("id", id));

    /// <summary>
    /// Receipts to process again: failed or never processed, or stuck in processing, last touched
    /// before before, with fewer than maxAttempts attempts.
    /// </summary>
    public static async Task<List<WebhookReceipt>> RetryableReceiptsAsync(Ctx ctx, string tenantId, DateTimeOffset before, int limit, long maxAttempts)
    {
        var rows = await Table(ctx, Receipts)
            .Where("tenant_id", tenantId)
            .Where(q => q.WhereIn("status", "failed", "received").OrWhere(q2 => q2.Where("status", "processing").Where("claimed_at", "<", before)))
            .Where("updated_at", "<", before)
            .Where("attempts", "<", maxAttempts)
            .OrderBy("id")
            .Limit(limit)
            .GetAsync(ctx.Cancellation);
        return rows.Select(ReceiptOf).ToList();
    }

    /// <summary>Claim a receipt for processing; false when another worker holds it.</summary>
    public static async Task<bool> ClaimReceiptAsync(Ctx ctx, long id, long staleSeconds)
    {
        var at = ctx.Now();
        var stale = at.AddSeconds(-staleSeconds);
        var n = await Table(ctx, Receipts)
            .Where("id", id)
            .Where(q => q.WhereIn("status", "received", "failed").OrWhere(q2 => q2.Where("status", "processing").Where("claimed_at", "<", stale)))
            .UpdateAsync(new Values { ["status"] = "processing", ["claimed_at"] = at, ["updated_at"] = at }, ctx.Cancellation);
        return n == 1;
    }

    /// <summary>Record how processing a receipt ended, and count the attempt.</summary>
    public static async Task MarkReceiptAsync(Ctx ctx, long id, string status, string? reference, string? lastError)
    {
        var at = ctx.Now();
        var values = new Values { ["status"] = status, ["last_error"] = lastError, ["updated_at"] = at };
        if (reference is not null)
        {
            values["reference"] = reference;
        }
        if (status is "processed" or "ignored")
        {
            values["processed_at"] = at;
        }
        await Table(ctx, Receipts).Where("id", id).UpdateAsync(values, ctx.Cancellation);
        await Table(ctx, Receipts).Where("id", id).IncrementAsync("attempts", 1, cancellation: ctx.Cancellation);
    }

    // -----------------------------------------------------------------------------------------
    // Outbox

    private static OutboxEntry OutboxOf(Row row) => new()
    {
        Id = row.Long("id"),
        TenantId = row.Text("tenant_id"),
        PaymentTransactionId = row.Long("payment_transaction_id"),
        Kind = row.Text("kind"),
        DedupeKey = row.Text("dedupe_key"),
        Payload = StoredJson.RawText(row["payload"]) ?? "",
        Status = row.Text("status"),
        Attempts = row.Long("attempts"),
        LastError = row.TextOrNull("last_error"),
        ClaimedAt = row.Date("claimed_at"),
        DeliveredAt = row.Date("delivered_at"),
        CreatedAt = row.Date("created_at"),
        UpdatedAt = row.Date("updated_at"),
    };

    /// <summary>Queue an event; null when the dedupe key was queued before.</summary>
    public static async Task<long?> InsertOutboxAsync(Ctx ctx, string tenantId, long paymentId, string kind, string dedupeKey, JsonNode payload)
    {
        var db = DbOf(ctx);
        var at = ctx.Now();
        var inserted = await db.InsertOrIgnoreAsync(Outbox, new Values
        {
            ["tenant_id"] = tenantId,
            ["payment_transaction_id"] = paymentId,
            ["kind"] = kind,
            ["dedupe_key"] = dedupeKey,
            ["payload"] = Json.Encode(payload),
            ["status"] = "pending",
            ["attempts"] = 0L,
            ["created_at"] = at,
            ["updated_at"] = at,
        }, ctx.Cancellation);
        if (inserted == 0)
        {
            return null;
        }
        var row = await db.Table(Outbox).Where("tenant_id", tenantId).Where("dedupe_key", dedupeKey).Select("id").FirstAsync(ctx.Cancellation);
        return row?.Long("id");
    }

    private static async Task<OutboxEntry?> FirstOutboxAsync(Ctx ctx, long id)
    {
        var row = await Table(ctx, Outbox).Where("id", id).FirstAsync(ctx.Cancellation);
        return row is null ? null : OutboxOf(row);
    }

    /// <summary>Claim an entry for delivery; null when another worker holds it or it is done.</summary>
    public static async Task<OutboxEntry?> ClaimOutboxAsync(Ctx ctx, long id, long staleSeconds)
    {
        var at = ctx.Now();
        var stale = at.AddSeconds(-staleSeconds);
        var n = await Table(ctx, Outbox)
            .Where("id", id)
            .Where(q => q.Where("status", "pending").OrWhere(q2 => q2.Where("status", "delivering").Where("claimed_at", "<", stale)))
            .UpdateAsync(new Values { ["status"] = "delivering", ["claimed_at"] = at, ["updated_at"] = at }, ctx.Cancellation);
        return n != 1 ? null : await FirstOutboxAsync(ctx, id);
    }

    /// <summary>Record a delivery: delivered, or back to pending with the error (failed after maxAttempts).</summary>
    public static async Task FinishOutboxAsync(Ctx ctx, long id, string? deliveryError, long maxAttempts)
    {
        var at = ctx.Now();
        var row = await FirstOutboxAsync(ctx, id);
        var attempts = row is null ? 1 : row.Attempts + 1;
        var values = deliveryError is null
            ? new Values { ["status"] = "delivered", ["delivered_at"] = at, ["last_error"] = null }
            : new Values { ["status"] = attempts >= maxAttempts ? "failed" : "pending", ["last_error"] = deliveryError };
        values["attempts"] = attempts;
        values["updated_at"] = at;
        await Table(ctx, Outbox).Where("id", id).UpdateAsync(values, ctx.Cancellation);
    }

    /// <summary>Undelivered entries last touched before before, oldest first.</summary>
    public static async Task<List<OutboxEntry>> PendingOutboxAsync(Ctx ctx, string? tenantId, DateTimeOffset before, int limit)
    {
        var q = Table(ctx, Outbox).WhereIn("status", "pending", "delivering").Where("updated_at", "<", before);
        if (tenantId is not null)
        {
            q.Where("tenant_id", tenantId);
        }
        return (await q.OrderBy("id").Limit(limit).GetAsync(ctx.Cancellation)).Select(OutboxOf).ToList();
    }

    /// <summary>A payment's outbox entries, oldest first.</summary>
    public static async Task<List<OutboxEntry>> OutboxForAsync(Ctx ctx, long paymentId) =>
        (await Table(ctx, Outbox).Where("payment_transaction_id", paymentId).OrderBy("id").GetAsync(ctx.Cancellation)).Select(OutboxOf).ToList();

    // -----------------------------------------------------------------------------------------
    // Mirrors

    /// <summary>Owner tenantId's mirror of a centrally collected payment.</summary>
    public static Task<PaymentTransaction?> FindMirrorAsync(Ctx ctx, string tenantId, string reference) =>
        FirstAsync(ctx, Table(ctx, Transactions).Where("tenant_id", tenantId).Where("reference", reference).Where("collector", "central"));

    /// <summary>Store owner tenantId's mirror of a central payment (once).</summary>
    public static async Task InsertMirrorAsync(Ctx ctx, string tenantId, PaymentTransaction central)
    {
        var at = ctx.Now();
        await DbOf(ctx).InsertOrIgnoreAsync(Transactions, new Values
        {
            ["tenant_id"] = tenantId,
            ["provider"] = central.Provider,
            ["driver"] = central.Driver,
            ["reference"] = central.Reference,
            ["provider_reference"] = central.ProviderReference,
            ["transaction_id"] = central.TransactionId,
            ["amount_minor"] = central.Amount.Minor,
            ["refunded_minor"] = 0L,
            ["currency"] = central.Amount.Currency,
            ["status"] = PaymentStatus.Pending.Wire(),
            ["method"] = central.Method is null ? null : StoredJson.Text(central.Method.ToJson()),
            ["description"] = central.Description,
            ["action"] = central.Action is null ? null : StoredJson.Text(central.Action.ToJson()),
            ["customer"] = StoredJson.Text(central.Customer),
            ["metadata"] = StoredJson.Text(central.Metadata),
            ["collector"] = "central",
            ["beneficiary_id"] = "",
            ["mirror_of"] = central.Reference,
            ["needs_review"] = false,
            ["created_at"] = at,
            ["updated_at"] = at,
        }, ctx.Cancellation);
    }
}
