using System.Globalization;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using Egypay.Gateway;
using Egypay.Signature;

namespace Egypay.Drivers;

/// <summary>
/// Paymob: the Intention API (<c>paymob</c>) and the legacy Accept API (<c>paymob_legacy</c>).
/// Webhooks are signed with HMAC-SHA512 over the transaction's documented fields; returns are
/// signed the same way over the query. This class holds what both drivers share.
/// </summary>
public static class Paymob
{
    internal const string DefaultBase = "https://accept.paymob.com";

    /// <summary>The fields Paymob signs, in order.</summary>
    public static readonly IReadOnlyList<string> HmacFields =
    [
        "amount_cents", "created_at", "currency", "error_occured", "has_parent_transaction", "id",
        "integration_id", "is_3d_secure", "is_auth", "is_capture", "is_refunded",
        "is_standalone_payment", "is_voided", "order.id", "owner", "pending", "source_data.pan",
        "source_data.sub_type", "source_data.type", "success",
    ];

    private static readonly HashSet<string> BooleanFields = new(StringComparer.Ordinal)
    {
        "error_occured", "has_parent_transaction", "is_3d_secure", "is_auth", "is_capture", "is_refunded",
        "is_standalone_payment", "is_voided", "pending", "success",
    };

    private static readonly string[] TokenFields = ["card_subtype", "created_at", "email", "id", "masked_pan", "merchant_id", "order_id", "token"];

    internal static string Base(DriverConfig config) => config.BaseUrl(DefaultBase, DefaultBase);

    private static string Ptr(string field) => "/" + field.Replace('.', '/');

    /// <summary>The string a transaction callback's HMAC is computed over.</summary>
    public static string TransactionHmacString(JsonNode? obj)
    {
        var sb = new StringBuilder();
        foreach (var field in HmacFields)
        {
            var found = Json.TryPointer(obj, Ptr(field), out var value);
            if (BooleanFields.Contains(field))
            {
                sb.Append(found && Json.IsTrue(value) ? "true" : "false");
                continue;
            }
            if (found)
            {
                sb.Append(Json.ValueText(value));
            }
        }
        return sb.ToString();
    }

    /// <summary>The string a browser return's HMAC is computed over.</summary>
    public static string ReturnHmacString(IReadOnlyDictionary<string, string> query)
    {
        var sb = new StringBuilder();
        foreach (var field in HmacFields)
        {
            if (field == "order.id")
            {
                sb.Append(query.TryGetValue("order", out var o) ? o : query.TryGetValue("order_id", out var oi) ? oi : "");
                continue;
            }
            sb.Append(query.TryGetValue(field, out var v) ? v : "");
        }
        return sb.ToString();
    }

    private static string HmacOf(DriverConfig config, string message) => Digests.HmacSha512Hex(config.Secret("hmac_secret"), message);

    /// <summary>
    /// A boolean flag, read with the signer's rule (<see cref="TransactionHmacString"/>): only JSON
    /// <c>true</c> is true. A string "true" signs as <c>false</c>, so it must read as <c>false</c>
    /// too, or a signature over a declined transaction would verify a body that claims success.
    /// </summary>
    private static bool Flag(JsonNode? value, string path)
    {
        return Json.TryPointer(value, path, out var v) && Json.IsTrue(v);
    }

    private static long? Integer(JsonNode? value, string path)
    {
        if (!Json.TryPointer(value, path, out var v))
        {
            return null;
        }
        string? text = Json.Kind(v) switch
        {
            JsonValueKind.Number => Json.NumberSource(v),
            JsonValueKind.String => Json.AsString(v),
            _ => null,
        };
        if (text is null || !PaymobText.IsSignedInteger(text, allowPlus: Json.Kind(v) == JsonValueKind.String))
        {
            return null;
        }
        return long.TryParse(text, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var n) ? n : null;
    }

    /// <summary>A transaction's status and raw status.</summary>
    public static (PaymentStatus Status, string Raw) TransactionStatus(JsonNode? obj)
    {
        var amount = Integer(obj, "/amount_cents") ?? 0;
        var refunded = Integer(obj, "/refunded_amount_cents") ?? 0;
        if (Flag(obj, "/is_voided"))
        {
            return (PaymentStatus.Voided, "voided");
        }
        if (Flag(obj, "/is_refunded"))
        {
            if (refunded > 0 && refunded < amount)
            {
                return (PaymentStatus.PartiallyRefunded, "partially_refunded");
            }
            return (PaymentStatus.Refunded, "refunded");
        }
        if (Flag(obj, "/success"))
        {
            if (Flag(obj, "/is_auth") && !Flag(obj, "/is_capture"))
            {
                return (PaymentStatus.Authorized, "authorized");
            }
            return (PaymentStatus.Paid, "success");
        }
        if (Flag(obj, "/pending"))
        {
            return (PaymentStatus.Pending, "pending");
        }
        return (PaymentStatus.Failed, "failed");
    }

    private static PaymentMethod? MethodOf(JsonNode? obj)
    {
        var raw = Json.Text(obj, "/source_data/type");
        if (raw is null)
        {
            return null;
        }
        var kind = PaymobText.AsciiLower(raw);
        var sub = PaymobText.AsciiLower(Json.Text(obj, "/source_data/sub_type") ?? "");
        return kind switch
        {
            "card" => PaymentMethod.Card,
            "wallet" => sub.Contains("vodafone", StringComparison.Ordinal) ? PaymentMethod.Wallet("vodafone_cash") : PaymentMethod.Wallet("any"),
            "aggregator" or "cash_collection" or "kiosk" => PaymentMethod.Kiosk("any"),
            "valu" => PaymentMethod.Bnpl("valu"),
            "apple_pay" or "applepay" => PaymentMethod.Simple(MethodKind.ApplePay),
            _ => PaymentMethod.Other(kind),
        };
    }

    private static Money? MoneyOf(JsonNode? obj)
    {
        var minor = Integer(obj, "/amount_cents");
        if (minor is null)
        {
            return null;
        }
        var currency = "EGP";
        if (Json.Text(obj, "/currency") is { } code)
        {
            try
            {
                currency = Currencies.Parse(code);
            }
            catch (EgypayException)
            {
                // keep EGP
            }
        }
        return new Money(minor.Value, currency);
    }

    internal static (string Code, string Message) ErrorFields(JsonNode? body)
    {
        var message = Json.FirstText(body, "/message", "/detail", "/data/message") ?? "";
        if (message.Length == 0 && body is JsonObject)
        {
            var t = Json.Encode(body);
            if (t.Length > 2)
            {
                message = t;
            }
        }
        var code = Json.FirstText(body, "/code", "/error_code") ?? "";
        return (code, message);
    }

    /// <summary>The integration ids for the requested methods (<c>card=123,wallet=456</c> or bare ids).</summary>
    public static List<JsonNode> IntegrationIds(DriverConfig config, IReadOnlyList<PaymentMethod> methods)
    {
        var raw = config.Require("integration_ids");
        var bare = new List<string>();
        var byKind = new List<(string Kind, string Id)>();
        foreach (var part in raw.Split(','))
        {
            var entry = part.Trim();
            if (entry.Length == 0)
            {
                continue;
            }
            var eq = entry.IndexOf('=', StringComparison.Ordinal);
            if (eq != -1)
            {
                byKind.Add((PaymobText.AsciiLower(entry[..eq].Trim()), entry[(eq + 1)..].Trim()));
            }
            else
            {
                bare.Add(entry);
            }
        }
        var ids = new List<string>();
        if (methods.Count == 0)
        {
            ids = bare.Count == 0 ? byKind.Select(p => p.Id).ToList() : bare;
        }
        else
        {
            foreach (var method in methods)
            {
                if (method.Type == MethodKind.Other)
                {
                    ids.Add(method.Value ?? "");
                    continue;
                }
                string[] keys = method.Type switch
                {
                    MethodKind.Card => ["card"],
                    MethodKind.Meeza => ["meeza", "card"],
                    MethodKind.Wallet => ["wallet"],
                    MethodKind.Kiosk or MethodKind.FawryReference => ["kiosk"],
                    MethodKind.BankInstallments => ["installments"],
                    MethodKind.ApplePay => ["apple_pay"],
                    MethodKind.InstaPay => ["instapay"],
                    MethodKind.Bnpl => [method.Provider ?? ""],
                    _ => [],
                };
                var found = byKind.FirstOrDefault(p => keys.Contains(p.Kind)).Id ?? "";
                if (found.Length == 0)
                {
                    throw Errors.InvalidRequest(
                        $"no Paymob integration id is configured for {method} (set `{(keys.Length > 0 ? keys[0] : "")}=<id>` in integration_ids)");
                }
                ids.Add(found);
            }
        }
        if (ids.Count == 0)
        {
            throw Errors.NotConfigured(config.Name, "integration_ids");
        }
        return ids.Select(id => PaymobText.IsSignedInteger(id, allowPlus: true)
            && long.TryParse(id, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var n)
                ? (JsonNode)(id.StartsWith('+') ? Json.Number(n) : Json.Number(id))
                : JsonValue.Create(id)).ToList();
    }

    private static string OrNa(string? value) => string.IsNullOrEmpty(value) ? "NA" : value;

    internal static JsonObject BillingData(CheckoutRequest request)
    {
        var c = request.Customer;
        return new JsonObject
        {
            ["first_name"] = c.FirstNameOrNa,
            ["last_name"] = c.LastNameOrNa,
            ["email"] = OrNa(c.Email),
            ["phone_number"] = OrNa(c.Phone),
            ["street"] = OrNa(c.Street),
            ["building"] = "NA",
            ["floor"] = "NA",
            ["apartment"] = "NA",
            ["city"] = OrNa(c.City),
            ["country"] = c.Country ?? "EG",
            ["state"] = "NA",
        };
    }

    internal static JsonArray Items(IReadOnlyList<Item> list, bool legacy)
    {
        var output = new JsonArray();
        foreach (var item in list)
        {
            var value = new JsonObject
            {
                ["name"] = PaymobText.Truncate(item.Name, 50),
                ["description"] = item.Description ?? PaymobText.Truncate(item.Name, 255),
                ["quantity"] = item.Quantity,
            };
            value[legacy ? "amount_cents" : "amount"] = item.UnitPrice.Minor;
            output.Add(value);
        }
        return output;
    }

    internal static Header[] TokenHeader(DriverConfig config) => [new("Authorization", "Token " + config.Secret("secret_key"))];

    internal static async Task<string> AuthTokenAsync(Ctx ctx, ProviderHttp http, DriverConfig config)
    {
        var apiKey = config.Secret("api_key");
        var response = http.Ensure(
            await http.PostJsonReadOnlyAsync(ctx, Base(config) + "/api/auth/tokens", [], new JsonObject { ["api_key"] = apiKey }),
            ErrorFields);
        return Json.Text(response.Body, "/token") ?? throw Errors.Decode(config.Name, "the auth response has no token");
    }

    private static bool IsDigits(string s) => s.Length > 0 && s.All(char.IsAsciiDigit);

    internal static async Task<Inquiry> InquireOrderAsync(Ctx ctx, DriverConfig config, PaymentRef payment)
    {
        var http = new ProviderHttp(config);
        var token = await AuthTokenAsync(ctx, http, config);
        var body = new JsonObject { ["auth_token"] = token, ["merchant_order_id"] = payment.Reference };
        if (payment.ProviderReference is { } pr && IsDigits(pr))
        {
            body["order_id"] = pr;
        }
        var response = await http.PostJsonReadOnlyAsync(
            ctx,
            Base(config) + "/api/ecommerce/orders/transaction_inquiry",
            [new Header("Authorization", "Bearer " + token)],
            body);
        if (response.Status == 404)
        {
            return new Inquiry
            {
                Status = PaymentStatus.Pending,
                RawStatus = "not_found",
                Reference = payment.Reference,
                Raw = http.Redact(response.Body),
            };
        }
        response = http.Ensure(response, ErrorFields);
        return InquiryFromTransaction(http, response.Body, payment);
    }

    private static Inquiry InquiryFromTransaction(ProviderHttp http, JsonNode? obj, PaymentRef payment)
    {
        var (status, raw) = TransactionStatus(obj);
        var amount = MoneyOf(obj);
        var refunded = Integer(obj, "/refunded_amount_cents");
        return new Inquiry
        {
            Status = status,
            RawStatus = raw,
            Reference = Json.FirstText(obj, "/order/merchant_order_id", "/merchant_order_id") ?? payment.Reference,
            ProviderReference = Json.FirstText(obj, "/order/id", "/order"),
            TransactionId = Json.Text(obj, "/id"),
            Amount = amount,
            Refunded = refunded is { } r ? new Money(r, amount?.Currency ?? "EGP") : null,
            Method = MethodOf(obj),
            Raw = http.Redact(obj),
        };
    }

    private static OperationResult OperationResultOf(ProviderHttp http, ProviderResponse response, Money amount)
    {
        var body = response.Body;
        var status = Flag(body, "/success") ? OperationStatus.Succeeded : Flag(body, "/pending") ? OperationStatus.Pending : OperationStatus.Failed;
        return new OperationResult { Status = status, ProviderId = Json.Text(body, "/id"), Amount = amount, Raw = http.Redact(body) };
    }

    internal static WebhookEvent ParseTransactionCallback(DriverConfig config, IncomingRequest request)
    {
        var received = request.QueryValue("hmac") ?? request.Header("hmac") ?? throw Errors.MissingSignature(config.Name);
        var payload = request.Json(config.Name);
        var kind = Json.Text(payload, "/type") ?? "TRANSACTION";
        if (!Json.TryPointer(payload, "/obj", out var obj))
        {
            throw Errors.Decode(config.Name, "the callback has no `obj`");
        }
        string message;
        if (PaymobText.AsciiUpper(kind) == "TOKEN")
        {
            var sb = new StringBuilder();
            foreach (var key in TokenFields)
            {
                if (Json.TryPointer(obj, "/" + key, out var f))
                {
                    sb.Append(Json.ValueText(f));
                }
            }
            message = sb.ToString();
        }
        else
        {
            message = TransactionHmacString(obj);
        }
        var expected = HmacOf(config, message);
        if (!Digests.HexEq(expected, received))
        {
            throw Errors.InvalidSignature(config.Name);
        }
        if (PaymobText.AsciiUpper(kind) != "TRANSACTION")
        {
            throw Errors.InvalidRequest($"Paymob `{kind}` callbacks are not payment events");
        }
        var (status, raw) = TransactionStatus(obj);
        var id = Json.Text(obj, "/id") ?? "";
        var eventKind = status switch
        {
            PaymentStatus.Refunded or PaymentStatus.PartiallyRefunded => WebhookKind.Refund,
            PaymentStatus.Voided => WebhookKind.Void,
            _ => WebhookKind.Payment,
        };
        var amount = MoneyOf(obj);
        if (eventKind == WebhookKind.Refund && Integer(obj, "/refunded_amount_cents") is { } minor && minor > 0)
        {
            amount = new Money(minor, amount?.Currency ?? "EGP");
        }
        return new WebhookEvent
        {
            Provider = config.Name,
            Kind = eventKind,
            Status = status,
            RawStatus = raw,
            EventKey = $"{id}:{status.Wire()}",
            ProviderReference = Json.Text(obj, "/order/id"),
            TransactionId = id,
            Amount = amount,
            Method = MethodOf(obj),
            Raw = Redact.Value(payload, config.SecretValues()),
        };
    }

    internal static ReturnOutcome ParseReturn(DriverConfig config, IncomingRequest request)
    {
        var fields = request.Fields();
        if (!fields.TryGetValue("hmac", out var received))
        {
            throw Errors.MissingSignature(config.Name);
        }
        var expected = HmacOf(config, ReturnHmacString(fields));
        if (!Digests.HexEq(expected, received))
        {
            throw Errors.InvalidSignature(config.Name);
        }
        fields.TryGetValue("merchant_order_id", out var reference);
        return new ReturnOutcome
        {
            Verified = true,
            Reference = string.IsNullOrEmpty(reference) ? null : reference,
            ProviderReference = fields.TryGetValue("order", out var o) ? o : fields.TryGetValue("order_id", out var oi) ? oi : null,
        };
    }

    private static async Task<IReadOnlyList<Header>> OperationAuthAsync(Ctx ctx, ProviderHttp http, DriverConfig config, JsonObject body, bool authInBody)
    {
        if (!authInBody)
        {
            return TokenHeader(config);
        }
        body["auth_token"] = await AuthTokenAsync(ctx, http, config);
        return [];
    }

    internal static async Task<OperationResult> RefundTransactionAsync(
        Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request, bool authInBody)
    {
        var http = new ProviderHttp(config);
        var transaction = payment.RequireTransactionId(config.Name);
        var body = new JsonObject { ["transaction_id"] = transaction, ["amount_cents"] = request.Amount.Minor };
        var headers = await OperationAuthAsync(ctx, http, config, body, authInBody);
        var response = http.Ensure(
            await http.PostJsonAsync(ctx, Base(config) + "/api/acceptance/void_refund/refund", headers, body),
            ErrorFields);
        return OperationResultOf(http, response, request.Amount);
    }

    internal static async Task<OperationResult> VoidTransactionAsync(Ctx ctx, DriverConfig config, PaymentRef payment, bool authInBody)
    {
        var http = new ProviderHttp(config);
        var transaction = payment.RequireTransactionId(config.Name);
        var body = new JsonObject { ["transaction_id"] = transaction };
        var headers = await OperationAuthAsync(ctx, http, config, body, authInBody);
        var response = http.Ensure(
            await http.PostJsonAsync(ctx, Base(config) + "/api/acceptance/void_refund/void", headers, body),
            ErrorFields);
        return OperationResultOf(http, response, payment.Amount);
    }

    /// <summary>A completed task with the result, or a faulted one with the egypay error.</summary>
    internal static Task<T> Run<T>(Func<T> parse)
    {
        try
        {
            return Task.FromResult(parse());
        }
        catch (EgypayException error)
        {
            return Task.FromException<T>(error);
        }
    }

    internal static Capabilities CapabilitiesOf(bool legacy) => new()
    {
        Operations = [Operation.Checkout, Operation.Inquire, Operation.Refund, Operation.Void, Operation.Webhook, Operation.Return],
        Methods = legacy
            ? [MethodKind.Card, MethodKind.Wallet, MethodKind.Kiosk]
            : [MethodKind.Card, MethodKind.Wallet, MethodKind.Kiosk, MethodKind.Bnpl, MethodKind.BankInstallments, MethodKind.ApplePay, MethodKind.Meeza],
        SignatureCoversOutcome = true,
        SignedTimestamp = false,
        PartialRefunds = true,
        Currencies = CurrencyFacts.Of(),
    };
}

/// <summary>Text helpers of the Paymob drivers (ASCII-only case folding, as the provider compares).</summary>
internal static class PaymobText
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

    /// <summary>An optionally signed run of ASCII digits.</summary>
    public static bool IsSignedInteger(string s, bool allowPlus)
    {
        var span = s.AsSpan();
        if (span.Length > 0 && (span[0] == '-' || (allowPlus && span[0] == '+')))
        {
            span = span[1..];
        }
        if (span.Length == 0)
        {
            return false;
        }
        foreach (var c in span)
        {
            if (!char.IsAsciiDigit(c))
            {
                return false;
            }
        }
        return true;
    }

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
