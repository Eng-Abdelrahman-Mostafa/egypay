using System.Globalization;
using System.Text.Json.Nodes;
using Egypay.Gateway;

namespace Egypay.Store;

/// <summary>Where a status change came from.</summary>
public static class Sources
{
    public const string Checkout = "checkout";
    public const string Webhook = "webhook";
    public const string Inquiry = "inquiry";
    public const string Refund = "refund";
    public const string Void = "void";
    public const string Capture = "capture";
    public const string Cancel = "cancel";
    public const string Manual = "manual";
    public const string Mirror = "mirror";

    public static readonly IReadOnlyList<string> All = [Checkout, Webhook, Inquiry, Refund, Void, Capture, Cancel, Manual, Mirror];

    /// <summary>A source name, or null when it is not one.</summary>
    public static string? Parse(string? value) => value is not null && All.Contains(value) ? value : null;
}

/// <summary>A stored payment (a payment_transactions row).</summary>
public sealed record PaymentTransaction
{
    public long Id { get; init; }
    public string TenantId { get; init; } = "";
    public string Provider { get; init; } = "";
    public string Driver { get; init; } = "";
    public string Reference { get; init; } = "";
    public string? ProviderReference { get; init; }
    public string? TransactionId { get; init; }
    public string? IdempotencyKey { get; init; }
    public Money Amount { get; init; }
    public Money Refunded { get; init; }
    public PaymentStatus Status { get; init; }
    public string? RawStatus { get; init; }
    public PaymentMethod? Method { get; init; }
    public string? Description { get; init; }
    public CheckoutAction? Action { get; init; }
    public JsonNode? Customer { get; init; }
    public JsonObject Metadata { get; init; } = [];
    public JsonNode? RawRequest { get; init; }
    public JsonNode? RawResponse { get; init; }
    public string? LastError { get; init; }
    public DateTimeOffset? AuthorizedAt { get; init; }
    public DateTimeOffset? PaidAt { get; init; }
    public DateTimeOffset? FailedAt { get; init; }
    public DateTimeOffset? RefundedAt { get; init; }
    public DateTimeOffset? VoidedAt { get; init; }
    public DateTimeOffset? ExpiredAt { get; init; }
    public DateTimeOffset? CancelledAt { get; init; }
    public DateTimeOffset? CreatedAt { get; init; }
    public DateTimeOffset? UpdatedAt { get; init; }
    public long? IntentId { get; init; }

    /// <summary>'' for an own payment, <c>central</c> for a mirror of a centrally collected one.</summary>
    public string Collector { get; init; } = "";

    /// <summary>The tenant a central payment was collected for ('' for none).</summary>
    public string BeneficiaryId { get; init; } = "";
    public string? MirrorOf { get; init; }
    public bool NeedsReview { get; init; }
    public string? ReviewReason { get; init; }
    public Money? Paid { get; init; }
    public Money? BaseAmount { get; init; }
    public long? FxQuoteId { get; init; }
    public string? RoutingRule { get; init; }
    public Money? Settled { get; init; }
    public string? PayerCountry { get; init; }
    public Money? CustomerPaid { get; init; }
    public DateTimeOffset? CompletionRequestedAt { get; init; }
    public string? Fingerprint { get; init; }

    /// <summary>Whether the row mirrors a payment the central application collected.</summary>
    public bool IsMirror => Collector.Length > 0;

    /// <summary>The row's owner ('' for central).</summary>
    public string Owner => TenantId;

    /// <summary>What can still be refunded (amount minus refunded, never negative).</summary>
    public Money Refundable => new(Math.Max(Amount.Minor - Refunded.Minor, 0), Amount.Currency);

    /// <summary>What a driver needs to act on the payment.</summary>
    public PaymentRef Ref()
    {
        string? saveFor = null;
        if (Json.IsTrue(Metadata["egypay_save_card"]) && Customer is JsonObject customer && Json.AsString(customer["id"]) is { Length: > 0 } id)
        {
            saveFor = id;
        }
        return new PaymentRef
        {
            Reference = Reference,
            ProviderReference = ProviderReference,
            TransactionId = TransactionId,
            Amount = Amount,
            SaveCardFor = saveFor,
        };
    }

    /// <summary>The payment as a frontend may see it.</summary>
    public JsonObject Frontend() => new()
    {
        ["reference"] = Reference,
        ["provider"] = Provider,
        ["status"] = Status.Wire(),
        ["amount"] = Amount.Decimal,
        ["amount_minor"] = Amount.Minor,
        ["refunded_minor"] = Refunded.Minor,
        ["currency"] = Amount.Currency,
        ["link"] = Action?.Link,
        ["action"] = Action?.ToJson(),
        ["paid_at"] = PaidAt is { } at ? Rfc3339Nano(at) : null,
        ["needs_review"] = NeedsReview,
    };

    /// <summary>RFC 3339 with the fraction trimmed (none when zero).</summary>
    public static string Rfc3339Nano(DateTimeOffset at)
    {
        var utc = at.UtcDateTime;
        var head = utc.ToString("yyyy-MM-dd'T'HH:mm:ss", CultureInfo.InvariantCulture);
        var fraction = utc.ToString("fffffff", CultureInfo.InvariantCulture).TrimEnd('0');
        return fraction.Length == 0 ? head + "Z" : head + "." + fraction + "Z";
    }
}

/// <summary>One row of a payment's history.</summary>
public sealed record TransactionEvent
{
    public long Id { get; init; }
    public string TenantId { get; init; } = "";
    public long PaymentTransactionId { get; init; }
    public string? FromStatus { get; init; }
    public string ToStatus { get; init; } = "";
    public string Source { get; init; } = "";
    public string? RawStatus { get; init; }
    public string? Note { get; init; }
    public string? Payload { get; init; }
    public DateTimeOffset? CreatedAt { get; init; }
}

/// <summary>A refund of a payment (a payment_refunds row).</summary>
public sealed record PaymentRefund
{
    public long Id { get; init; }
    public long PaymentTransactionId { get; init; }
    public string TenantId { get; init; } = "";
    public string RefundReference { get; init; } = "";
    public string? IdempotencyKey { get; init; }
    public long AmountMinor { get; init; }
    public string Currency { get; init; } = "";

    /// <summary><c>pending</c>, <c>succeeded</c> or <c>failed</c>.</summary>
    public string Status { get; init; } = "";
    public string? Reason { get; init; }
    public string? ProviderId { get; init; }
    public string? Raw { get; init; }
    public string? LastError { get; init; }
    public DateTimeOffset? CreatedAt { get; init; }
    public DateTimeOffset? UpdatedAt { get; init; }
    public long? BaseAmountMinor { get; init; }

    /// <summary>The refund's amount.</summary>
    public Money Amount => new(AmountMinor, Currencies.Parse(Currency));
}

/// <summary>A verified webhook egypay received (a payment_webhook_receipts row).</summary>
public sealed record WebhookReceipt
{
    public long Id { get; init; }
    public string TenantId { get; init; } = "";
    public string Provider { get; init; } = "";
    public string EventKey { get; init; } = "";

    /// <summary><c>received</c>, <c>processing</c>, <c>processed</c>, <c>ignored</c> or <c>failed</c>.</summary>
    public string Status { get; init; } = "";
    public string? Reference { get; init; }
    public long Attempts { get; init; }

    /// <summary>The stored event's JSON.</summary>
    public string Event { get; init; } = "";
    public string? LastError { get; init; }
    public DateTimeOffset? ProcessedAt { get; init; }
    public DateTimeOffset? CreatedAt { get; init; }
    public DateTimeOffset? UpdatedAt { get; init; }
    public DateTimeOffset? ClaimedAt { get; init; }
    public string? Format { get; init; }

    /// <summary>Decode the stored event.</summary>
    public WebhookEvent DecodeEvent()
    {
        JsonNode? value;
        try
        {
            value = Json.Decode(Event);
        }
        catch (Exception error) when (error is System.Text.Json.JsonException or ArgumentException)
        {
            throw Errors.Framework("stored webhook event: " + error.Message);
        }
        return StoredJson.WebhookEventFrom(value);
    }
}

/// <summary>An event waiting to be delivered after its transaction committed (a payment_outbox row).</summary>
public sealed record OutboxEntry
{
    public long Id { get; init; }
    public string TenantId { get; init; } = "";
    public long PaymentTransactionId { get; init; }
    public string Kind { get; init; } = "";
    public string DedupeKey { get; init; } = "";
    public string Payload { get; init; } = "";

    /// <summary><c>pending</c>, <c>delivering</c>, <c>delivered</c> or <c>failed</c>.</summary>
    public string Status { get; init; } = "";
    public long Attempts { get; init; }
    public string? LastError { get; init; }
    public DateTimeOffset? ClaimedAt { get; init; }
    public DateTimeOffset? DeliveredAt { get; init; }
    public DateTimeOffset? CreatedAt { get; init; }
    public DateTimeOffset? UpdatedAt { get; init; }

    /// <summary>The payload decoded (an empty object when it isn't one).</summary>
    public JsonObject DecodedPayload() => StoredJson.Decode(Payload) as JsonObject ?? [];
}

/// <summary>A payment row to reserve.</summary>
public sealed class NewTransaction
{
    public required string TenantId { get; init; }
    public required string Provider { get; init; }
    public required string Driver { get; init; }
    public required string Reference { get; init; }
    public string? IdempotencyKey { get; init; }
    public required string Fingerprint { get; init; }
    public required Money Amount { get; init; }
    public PaymentMethod? Method { get; init; }
    public string? Description { get; init; }
    public JsonNode? Customer { get; init; }
    public JsonObject? Metadata { get; init; }
    public long? IntentId { get; set; }
    public string BeneficiaryId { get; init; } = "";
    public Money? BaseAmount { get; set; }
    public long? FxQuoteId { get; set; }
    public string? RoutingRule { get; set; }
}
