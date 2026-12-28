using System.Globalization;
using System.Numerics;
using System.Text.Json;
using System.Text.Json.Nodes;
using Egypay.Gateway;
using Egypay.Signature;

namespace Egypay.Drivers;

/// <summary>Kashier's signatures, status maps and answer readers (see <see cref="KashierGateway"/>).</summary>
public static class Kashier
{
    /// <summary>The webhook signature header.</summary>
    public const string SignatureHeader = "x-kashier-signature";

    /// <summary>The redirect parameters Kashier signs, in order.</summary>
    public static readonly IReadOnlyList<string> RedirectFields =
    [
        "paymentStatus", "cardDataToken", "maskedCard", "merchantOrderId", "orderId", "cardBrand",
        "orderReference", "transactionId", "amount", "currency",
    ];

    /// <summary>
    /// The webhook fields that must be in <c>signatureKeys</c>: everything used to locate and settle
    /// the payment. A webhook that doesn't sign them is rejected.
    /// </summary>
    public static readonly IReadOnlyList<string> SignedWebhookKeys = ["amount", "currency", "kashierOrderId", "merchantOrderId", "status"];

    /// <summary>The latest representable instant, 9999-12-31T23:59:59Z, in Unix seconds.</summary>
    internal const long MaxUnix = 253402300799;

    internal static string Api(DriverConfig config) => config.BaseUrl("https://test-api.kashier.io", "https://api.kashier.io");

    internal static string Fep(DriverConfig config)
    {
        var u = config.Get("fep_url") ?? (config.Mode == Mode.Live ? "https://fep.kashier.io" : "https://test-fep.kashier.io");
        return u.TrimEnd('/');
    }

    /// <summary>
    /// The order hash Kashier's hosted page and Direct API check:
    /// <c>hex(HMAC_SHA256(api_key, "/?payment={mid}.{order}.{amount}.{currency}"))</c>, with
    /// <c>.{customer_reference}</c> appended when the payment saves or uses a card token.
    /// </summary>
    public static string OrderHash(string apiKey, string merchantId, string order, string amount, string currency, string? customerReference)
    {
        var path = $"/?payment={merchantId}.{order}.{amount}.{currency}";
        if (customerReference is not null)
        {
            path += "." + customerReference;
        }
        return Digests.HmacSha256Hex(apiKey, path);
    }

    /// <summary>
    /// The <c>Kashier-Hash</c> of the saved-card (tokenization) API:
    /// <c>hex(HMAC_SHA256(api_key, "/?tokenization={mid}.{customer_reference}"))</c>.
    /// </summary>
    public static string TokenizationHash(string apiKey, string merchantId, string customerReference) =>
        Digests.HmacSha256Hex(apiKey, "/?tokenization=" + merchantId + "." + customerReference);

    /// <summary>
    /// Whether value is a Kashier order id (a UUID) rather than a payment session id: a saved-card
    /// charge has no session, and its provider reference is the order id.
    /// </summary>
    public static bool IsOrderId(string value)
    {
        var parts = value.Split('-');
        if (parts.Length != 5)
        {
            return false;
        }
        int[] lengths = [8, 4, 4, 4, 12];
        for (var i = 0; i < 5; i++)
        {
            if (parts[i].Length != lengths[i] || !parts[i].All(char.IsAsciiHexDigit))
            {
                return false;
            }
        }
        return true;
    }

    internal static List<string> StringKeys(JsonNode? data)
    {
        Json.TryPointer(data, "/signatureKeys", out var v);
        return v is JsonArray a ? a.Select(Json.AsString).OfType<string>().ToList() : [];
    }

    /// <summary>
    /// The string a webhook is signed over: <c>data.signatureKeys</c> sorted,
    /// <c>key=rfc3986(value)</c> joined with <c>&amp;</c>.
    /// </summary>
    public static string WebhookSignatureString(JsonNode? data)
    {
        var keys = StringKeys(data).OrderBy(k => k, Json.Utf8Comparer.Instance);
        var obj = data as JsonObject;
        return string.Join('&', keys.Select(key =>
        {
            var value = obj is not null && obj.TryGetPropertyValue(key, out var v) ? SignedText(v) : "";
            return key + "=" + Digests.Rfc3986(value);
        }));
    }

    /// <summary>
    /// A value as Kashier's Node servers write it into the signed string: whole numbers without a
    /// fraction (<c>100.0</c> is <c>100</c>), everything else as <see cref="Json.ValueText"/>.
    /// </summary>
    private static string SignedText(JsonNode? value)
    {
        if (Json.Kind(value) == JsonValueKind.Number)
        {
            var t = Json.NumberSource(value)!;
            var isInt = Json.IsIntegerText(t)
                && BigInteger.TryParse(t, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var big)
                && big >= long.MinValue && big <= ulong.MaxValue;
            if (!isInt && double.TryParse(t, NumberStyles.Float, CultureInfo.InvariantCulture, out var f)
                && double.IsFinite(f) && f == Math.Truncate(f) && Math.Abs(f) < 1e15)
            {
                return ((long)Math.Truncate(f)).ToString(CultureInfo.InvariantCulture);
            }
        }
        return Json.ValueText(value);
    }

    internal static Header[] Headers(DriverConfig config)
    {
        var secret = config.Secret("secret_key");
        var apiKey = config.Secret("api_key");
        return [new("Authorization", secret), new("api-key", apiKey)];
    }

    internal static string? AllowedMethods(IReadOnlyList<PaymentMethod> methods)
    {
        var output = new List<string>();
        foreach (var method in methods)
        {
            string value;
            switch (method.Type)
            {
                case MethodKind.Card:
                case MethodKind.Meeza:
                    value = "card";
                    break;
                case MethodKind.Wallet:
                    value = "wallet";
                    break;
                case MethodKind.BankInstallments:
                    value = "bank_installments";
                    break;
                case MethodKind.Bnpl:
                    value = method.Provider == "valu" ? "bnpl[valu]" : "bnpl";
                    break;
                case MethodKind.ApplePay:
                    value = "apple_pay";
                    break;
                case MethodKind.InstaPay:
                    value = "instapay";
                    break;
                case MethodKind.Other:
                    value = method.Value ?? "";
                    break;
                default:
                    continue;
            }
            if (!output.Contains(value))
            {
                output.Add(value);
            }
        }
        return output.Count == 0 ? null : string.Join(',', output);
    }

    /// <summary>A Kashier session or transaction status as a payment status.</summary>
    public static PaymentStatus StatusOf(string raw) => KashierText.AsciiUpper(raw) switch
    {
        "PAID" or "SUCCESS" or "SUCCESSFUL" or "CAPTURED" => PaymentStatus.Paid,
        "AUTHORIZED" => PaymentStatus.Authorized,
        "REFUNDED" => PaymentStatus.Refunded,
        "PARTIALLY_REFUNDED" => PaymentStatus.PartiallyRefunded,
        "VOIDED" or "REVERSED" => PaymentStatus.Voided,
        "FAILED" or "FAILURE" or "REJECTED" => PaymentStatus.Failed,
        "EXPIRED" or "ABANDONED" => PaymentStatus.Expired,
        "CANCELLED" or "CANCELED" => PaymentStatus.Cancelled,
        _ => PaymentStatus.Pending,
    };

    internal static PaymentMethod? MethodOf(JsonNode? data)
    {
        var raw = Json.Text(data, "/method");
        if (raw is null)
        {
            return null;
        }
        var method = KashierText.AsciiLower(raw);
        return method switch
        {
            "card" => PaymentMethod.Card,
            "wallet" => PaymentMethod.Wallet("any"),
            "bank_installments" or "installments" => PaymentMethod.Simple(MethodKind.BankInstallments),
            "valu" => PaymentMethod.Bnpl("valu"),
            "bnpl" => PaymentMethod.Bnpl("any"),
            _ => PaymentMethod.Other(method),
        };
    }

    internal static (string Code, string Message) ErrorFields(JsonNode? body) => (
        Json.FirstText(body, "/status", "/error/code", "/response/code") ?? "",
        Json.FirstText(body, "/message", "/error/message", "/response/message", "/messages/en") ?? "");

    internal static Money? AmountOf(JsonNode? value, string path, string? currency)
    {
        var cur = "EGP";
        if (currency is not null)
        {
            try
            {
                cur = Currencies.Parse(currency);
            }
            catch (EgypayException)
            {
                // keep EGP
            }
        }
        if (!Json.TryPointer(value, path, out var found))
        {
            return null;
        }
        try
        {
            return Currencies.FromJsonMajor(found, cur);
        }
        catch (EgypayException)
        {
            return null;
        }
    }

    private static OperationStatus? OperationOf(string value) => KashierText.AsciiUpper(value) switch
    {
        "SUCCESS" => OperationStatus.Succeeded,
        "PENDING" or "REFUND_PENDING" or "INITIATED" => OperationStatus.Pending,
        "FAILURE" or "FAILED" or "DECLINED" or "ERROR" or "REJECTED" => OperationStatus.Failed,
        _ => null,
    };

    /// <summary>
    /// The outcome of a refund, void or capture answer: <c>response.result</c> when present, else
    /// <c>response.status</c>, else the top-level <c>status</c>.
    /// </summary>
    public static OperationStatus OperationStatusOf(JsonNode? body)
    {
        if (Json.Text(body, "/response/result") is { } result)
        {
            return OperationOf(result) ?? OperationStatus.Failed;
        }
        if (Json.Text(body, "/response/status") is { } status && OperationOf(status) is { } outcome)
        {
            return outcome;
        }
        if (Json.Text(body, "/status") is { } top && OperationOf(top) is { } topOutcome)
        {
            return topOutcome;
        }
        return OperationStatus.Failed;
    }

    /// <summary>The customer reference a saved card lives under: the customer's own id.</summary>
    internal static string CustomerReference(CheckoutRequest request)
    {
        var id = request.Customer.Id;
        return string.IsNullOrEmpty(id) ? throw Errors.InvalidRequest("a Kashier saved card needs the customer's id") : id;
    }

    /// <summary>A Kashier order status (the reconciliation vocabulary) as a payment status.</summary>
    private static PaymentStatus OrderStatusOf(string raw)
    {
        var upper = KashierText.AsciiUpper(raw);
        return upper switch
        {
            "CAPTURED" => PaymentStatus.Paid,
            "INITIATED" or "PENDING" or "AUTHENTICATION_INITIATED" => PaymentStatus.Pending,
            _ => StatusOf(upper),
        };
    }

    internal static string? Composite(string? order, string? transaction) =>
        order is not null && transaction is not null ? order + ":" + transaction : order;

    /// <summary>The inquiry a transaction record (the transactions API) answers.</summary>
    internal static Inquiry TransactionInquiry(JsonNode? record, PaymentRef payment)
    {
        var rawStatus = Json.FirstText(record, "/lastStatus", "/status") ?? "UNKNOWN";
        PaymentStatus status;
        if (KashierText.AsciiLower(rawStatus) == "approved")
        {
            status = PaymentStatus.Paid;
        }
        else if (KashierText.AsciiLower(rawStatus) == "rejected")
        {
            status = PaymentStatus.Failed;
        }
        else
        {
            status = OrderStatusOf(rawStatus);
        }
        var order = Json.FirstText(record, "/id", "/order/orderId");
        var currency = Json.Text(record, "/currency");
        Money? amount = null;
        foreach (var path in new[] { "/totalCapturedAmount", "/totalAuthorizedAmount", "/amount" })
        {
            if (AmountOf(record, path, currency) is { Minor: > 0 } m)
            {
                amount = m;
                break;
            }
        }
        var refunded = AmountOf(record, "/totalRefundedAmount", currency);
        return new Inquiry
        {
            Status = status,
            RawStatus = rawStatus,
            Reference = payment.Reference,
            ProviderReference = order,
            TransactionId = Composite(order, Json.Text(record, "/transactionId")),
            Amount = amount,
            Refunded = refunded is { Minor: > 0 } ? refunded : null,
            Method = MethodOf(record),
            Raw = Redact.Value(record, []),
        };
    }

    private static int? ParseUintBits(string s, int max)
    {
        if (s.Length == 0 || !s.All(char.IsAsciiDigit))
        {
            return null;
        }
        var n = BigInteger.Parse(s, CultureInfo.InvariantCulture);
        return n <= max ? (int)n : null;
    }

    /// <summary>
    /// The saved card token names in a Retrieve-tokens answer for customer, with the brand from the
    /// payment's transaction record; null when the customer's list doesn't hold it.
    /// </summary>
    public static CardToken? SavedCardOf(JsonNode? body, string token, string customer, JsonNode? record)
    {
        Json.TryPointer(body, "/response/paymentMethods", out var methods);
        if (methods is not JsonArray list)
        {
            return null;
        }
        JsonNode? saved = null;
        var found = false;
        foreach (var method in list)
        {
            var cardToken = Json.Text(method, "/card/cardToken");
            if (cardToken is null || cardToken != token)
            {
                continue;
            }
            var owner = Json.Text(method, "/customer/reference");
            if (owner is not null && owner != customer)
            {
                continue;
            }
            saved = method;
            found = true;
            break;
        }
        if (!found)
        {
            return null;
        }
        var number = Json.FirstText(saved, "/card/number") ?? Json.Text(record, "/sourceOfFunds/cardInfo/maskedCard") ?? "";
        var digits = new string(number.Where(char.IsAsciiDigit).ToArray());
        int? month = Json.Text(saved, "/card/expiry/month") is { } ms ? ParseUintBits(ms, 255) : null;
        int? year = Json.Text(saved, "/card/expiry/year") is { } ys ? ParseUintBits(ys, 65535) : null;
        return new CardToken
        {
            Token = token,
            LastFour = digits.Length >= 4 ? digits[^4..] : null,
            Brand = Json.Text(record, "/sourceOfFunds/cardInfo/cardBrand"),
            ExpiryMonth = month,
            ExpiryYear = year is { } y ? (y < 100 ? y + 2000 : y) : null,
        };
    }

    /// <summary>An RFC 3339 UTC time with the fraction's trailing zeros dropped.</summary>
    internal static string Rfc3339(long ms)
    {
        var text = DateTimeOffset.FromUnixTimeMilliseconds(ms).UtcDateTime.ToString("yyyy-MM-dd'T'HH:mm:ss.fff", CultureInfo.InvariantCulture);
        var fraction = text[(text.LastIndexOf('.') + 1)..].TrimEnd('0');
        return text[..text.LastIndexOf('.')] + (fraction.Length == 0 ? "" : "." + fraction) + "Z";
    }

    internal static JsonObject WithReference(CheckoutRequest request)
    {
        var output = new JsonObject();
        foreach (var (k, v) in request.Metadata)
        {
            output[k] = v?.DeepClone();
        }
        output["reference"] = request.Reference;
        return output;
    }
}

/// <summary>ASCII-only case folding, as Kashier compares.</summary>
internal static class KashierText
{
    public static string AsciiLower(string s) => string.Create(s.Length, s, static (span, src) =>
    {
        for (var i = 0; i < src.Length; i++)
        {
            span[i] = char.IsAsciiLetterUpper(src[i]) ? (char)(src[i] | 0x20) : src[i];
        }
    });

    public static string AsciiUpper(string s) => string.Create(s.Length, s, static (span, src) =>
    {
        for (var i = 0; i < src.Length; i++)
        {
            span[i] = char.IsAsciiLetterLower(src[i]) ? (char)(src[i] & ~0x20) : src[i];
        }
    });

    /// <summary>The first n code points.</summary>
    public static string Truncate(string s, int n)
    {
        var sb = new System.Text.StringBuilder();
        var count = 0;
        foreach (var rune in s.EnumerateRunes())
        {
            if (count++ == n)
            {
                break;
            }
            sb.Append(rune.ToString());
        }
        return sb.ToString();
    }
}
