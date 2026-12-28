using System.Globalization;
using System.Text;
using System.Text.Json.Nodes;

namespace Egypay.Gateway;

/// <summary>What a provider documents about currencies.</summary>
public sealed class CurrencyFacts
{
    /// <summary>Currencies it takes (null: not stated).</summary>
    public IReadOnlyList<string>? Currencies { get; init; }

    /// <summary>Documented minimum charge per currency, in minor units.</summary>
    public IReadOnlyDictionary<string, long> Minimums { get; init; } = new Dictionary<string, long>();

    /// <summary>Amounts must be a multiple of the step (minor units).</summary>
    public IReadOnlyDictionary<string, long> Granularity { get; init; } = new Dictionary<string, long>();

    /// <summary>Methods restricted to some currencies.</summary>
    public IReadOnlyDictionary<string, IReadOnlyList<string>> MethodCurrencies { get; init; } = new Dictionary<string, IReadOnlyList<string>>();

    /// <summary>Currency facts listing these currencies (none: not stated).</summary>
    public static CurrencyFacts Of(params string[] currencies) => new() { Currencies = currencies.Length == 0 ? null : currencies };

    /// <summary>The vector form (minimums and steps as decimal text, keys sorted).</summary>
    public JsonObject ToJson()
    {
        static JsonObject Sorted(IReadOnlyDictionary<string, long> m)
        {
            var o = new JsonObject();
            foreach (var (k, v) in m.OrderBy(p => p.Key, Json.Utf8Comparer.Instance))
            {
                o[k] = v.ToString(CultureInfo.InvariantCulture);
            }
            return o;
        }
        var methodCurrencies = new JsonObject();
        foreach (var (k, v) in MethodCurrencies.OrderBy(p => p.Key, Json.Utf8Comparer.Instance))
        {
            methodCurrencies[k] = Json.StringArray(v);
        }
        return new JsonObject
        {
            ["currencies"] = Currencies is null ? null : Json.StringArray(Currencies),
            ["minimums"] = Sorted(Minimums),
            ["granularity"] = Sorted(Granularity),
            ["method_currencies"] = methodCurrencies,
        };
    }
}

/// <summary>What a driver can do.</summary>
public sealed class Capabilities
{
    /// <summary>Operations with a provider API (see <see cref="Operation"/>).</summary>
    public required IReadOnlyList<string> Operations { get; init; }

    /// <summary>Methods the provider offers (kinds).</summary>
    public required IReadOnlyList<string> Methods { get; init; }

    /// <summary>The webhook signature covers status and amount; when false an inquiry decides (R22).</summary>
    public bool SignatureCoversOutcome { get; init; }

    /// <summary>Webhooks carry a signed timestamp checked against the tolerance.</summary>
    public bool SignedTimestamp { get; init; }

    public bool PartialRefunds { get; init; }

    public CurrencyFacts Currencies { get; init; } = CurrencyFacts.Of();

    public bool Supports(string operation) => Operations.Contains(operation);

    public JsonObject ToJson() => new()
    {
        ["operations"] = Json.StringArray(Operations),
        ["methods"] = Json.StringArray(Methods),
        ["signature_covers_outcome"] = SignatureCoversOutcome,
        ["signed_timestamp"] = SignedTimestamp,
        ["partial_refunds"] = PartialRefunds,
        ["currencies"] = Currencies.ToJson(),
    };
}

/// <summary>An existing payment, for inquiries, refunds and voids.</summary>
public sealed record PaymentRef
{
    public required string Reference { get; init; }
    public string? ProviderReference { get; init; }
    public string? TransactionId { get; init; }
    public Money Amount { get; init; }

    /// <summary>The customer the card should be saved for, when the payment asked.</summary>
    public string? SaveCardFor { get; init; }

    /// <summary>The provider's payment id, or invalid_request.</summary>
    public string RequireProviderReference(string driver) =>
        ProviderReference ?? throw Errors.InvalidRequest($"`{driver}` needs the provider's payment id for `{Reference}`");

    /// <summary>The provider's transaction id, or invalid_request.</summary>
    public string RequireTransactionId(string driver) =>
        TransactionId ?? throw Errors.InvalidRequest($"`{driver}` needs the provider's transaction id for `{Reference}`; inquire the payment first");
}

/// <summary>A step the merchant takes before a payer-approved payment is paid.</summary>
public static class Completion
{
    public const string Capture = "capture";
}

/// <summary>A card (or other instrument) a provider saved for later charges.</summary>
public sealed record CardToken
{
    /// <summary>The provider's token; a secret, stored encrypted.</summary>
    public required string Token { get; init; }
    public string? LastFour { get; init; }
    public string? Brand { get; init; }
    public int? ExpiryMonth { get; init; }
    public int? ExpiryYear { get; init; }

    /// <summary>The provider customer the instrument belongs to.</summary>
    public string? ProviderCustomer { get; init; }

    /// <summary><c>card</c>, or another instrument kind (<c>paypal</c>).</summary>
    public string Kind { get; init; } = "card";

    public JsonObject ToJson() => new()
    {
        ["token"] = Token,
        ["last_four"] = LastFour,
        ["brand"] = Brand,
        ["expiry_month"] = ExpiryMonth,
        ["expiry_year"] = ExpiryYear,
        ["provider_customer"] = ProviderCustomer,
        ["kind"] = Kind,
    };
}

/// <summary>The provider's view of a payment.</summary>
public sealed record Inquiry
{
    public required PaymentStatus Status { get; init; }
    public required string RawStatus { get; init; }
    public string? Reference { get; init; }
    public string? ProviderReference { get; init; }
    public string? TransactionId { get; init; }
    public Money? Amount { get; init; }
    public Money? Refunded { get; init; }
    public PaymentMethod? Method { get; init; }
    public CardToken? Card { get; init; }

    /// <summary>A step the merchant takes before the payment is paid (<see cref="Gateway.Completion"/>).</summary>
    public string? Completion { get; init; }
    public string? PayerCountry { get; init; }

    /// <summary>What the merchant receives in the settlement currency, when reported.</summary>
    public Money? Settled { get; init; }

    /// <summary>What the customer paid in their own currency (informational).</summary>
    public Money? CustomerPaid { get; init; }

    /// <summary>The provider's response, redacted.</summary>
    public JsonNode? Raw { get; init; }

    public JsonObject ToJson() => new()
    {
        ["status"] = Status.Wire(),
        ["raw_status"] = RawStatus,
        ["reference"] = Reference,
        ["provider_reference"] = ProviderReference,
        ["transaction_id"] = TransactionId,
        ["amount"] = Amount?.ToJson(),
        ["refunded"] = Refunded?.ToJson(),
        ["method"] = Method?.ToJson(),
        ["card"] = Card?.ToJson(),
        ["completion"] = Completion,
        ["payer_country"] = PayerCountry,
        ["settled"] = Settled?.ToJson(),
        ["customer_paid"] = CustomerPaid?.ToJson(),
    };
}

/// <summary>A refund (or void, or capture) request.</summary>
public sealed record RefundRequest
{
    public required Money Amount { get; init; }
    public string? Reason { get; init; }

    /// <summary>The refund's idempotency key, unique per payment.</summary>
    public string RefundReference { get; init; } = References.NewRefund();
}

/// <summary>What the provider said about a refund, void or capture.</summary>
public enum OperationStatus
{
    Succeeded,
    Pending,
    Failed,
}

/// <summary>The result of a refund, void, capture or cancel.</summary>
public sealed record OperationResult
{
    public required OperationStatus Status { get; init; }
    public string? ProviderId { get; init; }
    public required Money Amount { get; init; }
    public JsonNode? Raw { get; init; }

    public static string Wire(OperationStatus s) => s switch
    {
        OperationStatus.Succeeded => "succeeded",
        OperationStatus.Pending => "pending",
        _ => "failed",
    };

    public JsonObject ToJson() => new()
    {
        ["status"] = Wire(Status),
        ["provider_id"] = ProviderId,
        ["amount"] = Amount.ToJson(),
    };
}

/// <summary>
/// An HTTP request a provider sent: method, lower-cased headers, query pairs in order and the raw
/// body bytes (signatures are computed over those exact bytes).
/// </summary>
public sealed class IncomingRequest
{
    public IncomingRequest(string method = "POST", byte[]? body = null)
    {
        Method = method;
        Body = body ?? [];
    }

    public string Method { get; set; }
    public Dictionary<string, string> Headers { get; } = new(StringComparer.Ordinal);
    public List<QueryPair> Query { get; set; } = [];
    public byte[] Body { get; set; }

    /// <summary>A POST with a body.</summary>
    public static IncomingRequest Post(byte[] body) => new("POST", body);

    /// <summary>A POST with a UTF-8 body.</summary>
    public static IncomingRequest Post(string body) => new("POST", Encoding.UTF8.GetBytes(body));

    /// <summary>A GET with a query string (<c>a=1&amp;b=2</c>).</summary>
    public static IncomingRequest Get(string query) => new("GET") { Query = Form.Parse(query.TrimStart('?')) };

    public IncomingRequest WithHeader(string name, string value)
    {
        Headers[name.ToLowerInvariant()] = value;
        return this;
    }

    public IncomingRequest WithQuery(string name, string value)
    {
        Query.Add(new QueryPair(name, value));
        return this;
    }

    public string? Header(string name) => Headers.TryGetValue(name.ToLowerInvariant(), out var v) ? v : null;

    /// <summary>The first query parameter with this name.</summary>
    public string? QueryValue(string name)
    {
        foreach (var p in Query)
        {
            if (p.Name == name)
            {
                return p.Value;
            }
        }
        return null;
    }

    /// <summary>The body as text.</summary>
    public string BodyText => Encoding.UTF8.GetString(Body);

    /// <summary>The body as JSON (decode error when it isn't).</summary>
    public JsonNode? Json(string driver)
    {
        try
        {
            return Gateway.Json.Decode(Body);
        }
        catch (Exception error) when (error is System.Text.Json.JsonException or ArgumentException)
        {
            throw Errors.Decode(driver, "the callback body is not JSON: " + error.Message);
        }
    }

    /// <summary>The body as a URL-encoded form, in order.</summary>
    public List<QueryPair> FormBody() => Form.Parse(BodyText);

    /// <summary>
    /// A callback's fields from a JSON object body (strings kept, other values as JSON text), else
    /// the form body (POST), else the query.
    /// </summary>
    public Dictionary<string, string> Fields()
    {
        var output = new Dictionary<string, string>(StringComparer.Ordinal);
        if (Gateway.Json.TryDecode(Body, out var v) && v is JsonObject o)
        {
            foreach (var (k, val) in o)
            {
                output[k] = Gateway.Json.ValueText(val);
            }
            return output;
        }
        var form = FormBody();
        if (form.Count > 0 && Method.Equals("POST", StringComparison.OrdinalIgnoreCase))
        {
            foreach (var p in form)
            {
                output[p.Name] = p.Value;
            }
            return output;
        }
        foreach (var p in Query)
        {
            output[p.Name] = p.Value;
        }
        return output;
    }
}

/// <summary>What a webhook reports.</summary>
public static class WebhookKind
{
    public const string Payment = "payment";
    public const string Refund = "refund";
    public const string Void = "void";
    public const string Dispute = "dispute";
}

/// <summary>A dispute, chargeback or reversal.</summary>
public sealed record Dispute(string Id, string State, string? Reason)
{
    public JsonObject ToJson() => new() { ["id"] = Id, ["state"] = State, ["reason"] = Reason };
}

/// <summary>A verified webhook, normalised.</summary>
public sealed record WebhookEvent
{
    public required string Provider { get; init; }

    /// <summary>See <see cref="WebhookKind"/>.</summary>
    public string Kind { get; init; } = WebhookKind.Payment;
    public string? Reference { get; init; }
    public string? ProviderReference { get; init; }
    public string? TransactionId { get; init; }
    public required PaymentStatus Status { get; init; }
    public required string RawStatus { get; init; }

    /// <summary>Amount reported (for a refund: the refunded amount).</summary>
    public Money? Amount { get; init; }
    public PaymentMethod? Method { get; init; }

    /// <summary>Unique to this event at this provider; replays share it.</summary>
    public required string EventKey { get; init; }

    /// <summary>The signed timestamp (Unix seconds), when the provider signs one.</summary>
    public long? SignedAt { get; init; }
    public CardToken? Card { get; init; }
    public string? Completion { get; init; }
    public string? PayerCountry { get; init; }
    public Dispute? Dispute { get; init; }
    public JsonNode? Raw { get; init; }

    public JsonObject ToJson() => new()
    {
        ["provider"] = Provider,
        ["kind"] = Kind,
        ["reference"] = Reference,
        ["provider_reference"] = ProviderReference,
        ["transaction_id"] = TransactionId,
        ["status"] = Status.Wire(),
        ["raw_status"] = RawStatus,
        ["amount"] = Amount?.ToJson(),
        ["method"] = Method?.ToJson(),
        ["event_key"] = EventKey,
        ["signed_at"] = SignedAt,
        ["card"] = Card?.ToJson(),
        ["completion"] = Completion,
        ["payer_country"] = PayerCountry,
        ["dispute"] = Dispute?.ToJson(),
    };
}

/// <summary>A method the provider lists for an amount, with its customer charge.</summary>
public sealed record ProviderMethod
{
    public required PaymentMethod Method { get; init; }
    public required string Code { get; init; }
    public required string Label { get; init; }
    public required Money ServiceCharge { get; init; }
    public required Money Total { get; init; }
    public string? ImageUrl { get; init; }

    public JsonObject ToJson() => new()
    {
        ["method"] = Method.ToJson(),
        ["code"] = Code,
        ["label"] = Label,
        ["service_charge"] = ServiceCharge.ToJson(),
        ["total"] = Total.ToJson(),
        ["image_url"] = ImageUrl,
    };
}

/// <summary>A browser return after verification where the provider signs it.</summary>
public sealed record ReturnOutcome
{
    public string? Reference { get; init; }
    public string? ProviderReference { get; init; }

    /// <summary>The provider signed the return and the signature was valid.</summary>
    public bool Verified { get; init; }

    public JsonObject ToJson() => new()
    {
        ["reference"] = Reference,
        ["provider_reference"] = ProviderReference,
        ["verified"] = Verified,
    };
}

/// <summary>The HTTP response a provider expects after a webhook (R29).</summary>
public sealed record WebhookAck(int Status, string ContentType, string Body)
{
    public static readonly WebhookAck Default = new(200, "application/json", "{\"received\":true}");
}

/// <summary>
/// A payment provider (R1). Every operation exists on every driver; one the provider has no API
/// for throws unsupported (derive from <see cref="GatewayBase"/> for those defaults). Drivers are
/// stateless: the resolved config is passed to every call, so one driver serves every tenant.
/// </summary>
public interface IGateway
{
    string Name { get; }

    ConfigKeys ConfigKeys { get; }

    Capabilities Capabilities { get; }

    Task<Checkout> CheckoutAsync(Ctx ctx, DriverConfig config, CheckoutRequest request);

    Task<Inquiry> InquireAsync(Ctx ctx, DriverConfig config, PaymentRef payment);

    Task<OperationResult> RefundAsync(Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request);

    Task<OperationResult> VoidAsync(Ctx ctx, DriverConfig config, PaymentRef payment);

    Task<OperationResult> CaptureAsync(Ctx ctx, DriverConfig config, PaymentRef payment, Money amount);

    Task<OperationResult> CancelAsync(Ctx ctx, DriverConfig config, PaymentRef payment);

    Task<Checkout> ChargeSavedAsync(Ctx ctx, DriverConfig config, CheckoutRequest request, CardToken card);

    /// <summary>Complete a payer-approved payment (PayPal: capture the approved order).</summary>
    Task<Inquiry> CompleteAsync(Ctx ctx, DriverConfig config, PaymentRef payment);

    Task<IReadOnlyList<ProviderMethod>> ProviderMethodsAsync(Ctx ctx, DriverConfig config, Money amount);

    /// <summary>Verify a webhook over the raw request and normalise it; fails closed.</summary>
    Task<WebhookEvent> ParseWebhookAsync(Ctx ctx, DriverConfig config, IncomingRequest request);

    /// <summary>Verify a webhook with I/O when the driver needs it (PayPal fetches its certificate); default: parse it.</summary>
    Task<WebhookEvent> VerifyWebhookAsync(Ctx ctx, DriverConfig config, IncomingRequest request, IKeyStore keys);

    /// <summary>A cheap pre-filter for the single callback URL; never a reason to accept.</summary>
    bool ClaimsWebhook(IncomingRequest request);

    /// <summary>The default maximum age in seconds of a signed timestamp (0: not checked).</summary>
    long WebhookTolerance { get; }

    Task<ReturnOutcome> VerifyReturnAsync(Ctx ctx, DriverConfig config, IncomingRequest request);

    WebhookAck WebhookAck { get; }
}

/// <summary>The defaults of the optional operations.</summary>
public abstract class GatewayBase : IGateway
{
    protected GatewayBase(string name) => Name = name;

    public string Name { get; }

    public abstract ConfigKeys ConfigKeys { get; }

    public abstract Capabilities Capabilities { get; }

    public abstract Task<Checkout> CheckoutAsync(Ctx ctx, DriverConfig config, CheckoutRequest request);

    public abstract Task<Inquiry> InquireAsync(Ctx ctx, DriverConfig config, PaymentRef payment);

    public abstract Task<WebhookEvent> ParseWebhookAsync(Ctx ctx, DriverConfig config, IncomingRequest request);

    public virtual Task<OperationResult> RefundAsync(Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request) =>
        Task.FromException<OperationResult>(Errors.Unsupported(Name, Operation.Refund));

    public virtual Task<OperationResult> VoidAsync(Ctx ctx, DriverConfig config, PaymentRef payment) =>
        Task.FromException<OperationResult>(Errors.Unsupported(Name, Operation.Void));

    public virtual Task<OperationResult> CaptureAsync(Ctx ctx, DriverConfig config, PaymentRef payment, Money amount) =>
        Task.FromException<OperationResult>(Errors.Unsupported(Name, Operation.Capture));

    public virtual Task<OperationResult> CancelAsync(Ctx ctx, DriverConfig config, PaymentRef payment) =>
        Task.FromException<OperationResult>(Errors.Unsupported(Name, Operation.Cancel));

    public virtual Task<Checkout> ChargeSavedAsync(Ctx ctx, DriverConfig config, CheckoutRequest request, CardToken card) =>
        Task.FromException<Checkout>(Errors.Unsupported(Name, Operation.ChargeSavedCard));

    public virtual Task<Inquiry> CompleteAsync(Ctx ctx, DriverConfig config, PaymentRef payment) =>
        Task.FromException<Inquiry>(Errors.Unsupported(Name, Operation.Complete));

    public virtual Task<IReadOnlyList<ProviderMethod>> ProviderMethodsAsync(Ctx ctx, DriverConfig config, Money amount) =>
        Task.FromResult<IReadOnlyList<ProviderMethod>>([]);

    public virtual Task<WebhookEvent> VerifyWebhookAsync(Ctx ctx, DriverConfig config, IncomingRequest request, IKeyStore keys) =>
        ParseWebhookAsync(ctx, config, request);

    public virtual bool ClaimsWebhook(IncomingRequest request) => true;

    public virtual long WebhookTolerance => 0;

    public virtual Task<ReturnOutcome> VerifyReturnAsync(Ctx ctx, DriverConfig config, IncomingRequest request) =>
        Task.FromResult(DefaultReturn(request));

    public virtual WebhookAck WebhookAck => WebhookAck.Default;

    /// <summary>Read reference, merchantOrderId, merchantRefNumber or merchant_order_id, unverified.</summary>
    public static ReturnOutcome DefaultReturn(IncomingRequest request)
    {
        var fields = request.Fields();
        foreach (var key in new[] { "reference", "merchantOrderId", "merchantRefNumber", "merchant_order_id" })
        {
            if (fields.TryGetValue(key, out var v))
            {
                return new ReturnOutcome { Reference = v.Length > 0 ? v : null };
            }
        }
        return new ReturnOutcome();
    }

    /// <summary>Sorted keys (UTF-8 byte order).</summary>
    public static List<string> SortedKeys(IEnumerable<string> keys) => keys.OrderBy(k => k, Json.Utf8Comparer.Instance).ToList();
}
