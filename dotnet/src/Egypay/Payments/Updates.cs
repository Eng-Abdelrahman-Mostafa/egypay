using System.Security.Cryptography;
using System.Text;
using System.Text.Json.Nodes;
using Egypay.Gateway;
using Egypay.Store;

namespace Egypay.Payments;

/// <summary>A checkout's outcome: the stored payment and what the frontend does next.</summary>
public sealed class StartedPayment(PaymentTransaction payment, Checkout checkout, bool replayed = false, long? intentId = null)
{
    public PaymentTransaction Payment { get; } = payment;

    public Checkout Checkout { get; } = checkout;

    /// <summary>True when an idempotency key returned an earlier checkout.</summary>
    public bool Replayed { get; } = replayed;

    /// <summary>The intent the payment is an attempt of (routed checkouts and the picker; set by that slice).</summary>
    public long? IntentId { get; } = intentId;

    /// <summary>The intent the payment is an attempt of (routed checkouts and the picker).</summary>
    public PaymentIntent? Intent { get; init; }

    /// <summary>The gateways a routed checkout passed over before this one, in order.</summary>
    public IReadOnlyList<Egypay.Routing.SkippedGateway> Skipped { get; init; } = [];

    /// <summary>What a frontend needs to continue the checkout.</summary>
    public JsonObject Frontend() => Checkout.Frontend();

    /// <summary>A started payment rebuilt from a stored one (an idempotent replay).</summary>
    public static StartedPayment From(PaymentTransaction payment, CheckoutAction action, bool replayed) => new(
        payment,
        new Checkout
        {
            Provider = payment.Provider,
            Reference = payment.Reference,
            ProviderReference = payment.ProviderReference,
            Status = payment.Status,
            Action = action,
            Amount = payment.Amount,
            RawRequest = payment.RawRequest?.DeepClone(),
            RawResponse = payment.RawResponse?.DeepClone(),
        },
        replayed);
}

/// <summary>A payment reconciliation could not inquire.</summary>
public sealed record ReconcileFailure(string Reference, string Error);

/// <summary>What a reconciliation did.</summary>
public sealed class ReconcileReport
{
    public int Checked { get; set; }

    public int Changed { get; set; }

    public List<ReconcileFailure> Failed { get; } = [];
}

/// <summary>How many rows a retry tried and how many it settled.</summary>
public readonly record struct RetryReport(int Tried, int Succeeded);

/// <summary>A reported status change, from a webhook, an inquiry, an operation or a person.</summary>
public sealed class Update
{
    public Update(PaymentStatus status, string source)
    {
        Status = status;
        Source = source;
    }

    public PaymentStatus Status { get; set; }
    public string? RawStatus { get; set; }
    public Money? Amount { get; set; }
    public Money? Refunded { get; set; }
    public string? ProviderReference { get; set; }
    public string? TransactionId { get; set; }
    public PaymentMethod? Method { get; set; }
    public JsonNode? Payload { get; set; }
    public string Source { get; set; }
    public string? Note { get; set; }
    public AmountPolicy Policy { get; set; } = AmountPolicy.Exact;
    public CardToken? Card { get; set; }
    public string? PayerCountry { get; set; }
    public Money? Settled { get; set; }
    public Money? CustomerPaid { get; set; }

    /// <summary>What an inquiry reports.</summary>
    public static Update FromInquiry(Inquiry inquiry) => new(inquiry.Status, Sources.Inquiry)
    {
        RawStatus = inquiry.RawStatus,
        Amount = inquiry.Amount,
        Refunded = inquiry.Refunded,
        ProviderReference = inquiry.ProviderReference,
        TransactionId = inquiry.TransactionId,
        Method = inquiry.Method,
        Payload = inquiry.Raw?.DeepClone(),
        Card = inquiry.Card,
        PayerCountry = inquiry.PayerCountry,
        Settled = inquiry.Settled,
        CustomerPaid = inquiry.CustomerPaid,
    };

    /// <summary>
    /// What a webhook reports. A refund or void event's amount is the refund's, not the
    /// payment's, so it is checked only for payment events.
    /// </summary>
    public static Update FromWebhook(WebhookEvent e)
    {
        var u = new Update(e.Status, Sources.Webhook)
        {
            RawStatus = e.RawStatus,
            ProviderReference = e.ProviderReference,
            TransactionId = e.TransactionId,
            Method = e.Method,
            Payload = e.Raw?.DeepClone(),
            PayerCountry = e.PayerCountry,
        };
        if (e.Kind == WebhookKind.Payment)
        {
            u.Amount = e.Amount;
            u.Card = e.Card;
        }
        return u;
    }
}

/// <summary>The outcome of applying an update.</summary>
public sealed record Applied(PaymentTransaction? Payment, bool Changed, bool Mismatch);

/// <summary>Checkout fingerprints.</summary>
public static class Fingerprints
{
    /// <summary>
    /// What a checkout asked for, so an idempotency key reused for a different payment is
    /// refused: sha256 of "provider|amount minor|currency|method kinds".
    /// </summary>
    public static string Of(string provider, CheckoutRequest request)
    {
        var kinds = string.Join(",", request.Methods.Select(m => m.Type));
        var text = $"{provider}|{request.Amount.Minor.ToString(System.Globalization.CultureInfo.InvariantCulture)}|{request.Amount.Currency}|{kinds}";
        return Convert.ToHexStringLower(SHA256.HashData(Encoding.UTF8.GetBytes(text)));
    }
}
