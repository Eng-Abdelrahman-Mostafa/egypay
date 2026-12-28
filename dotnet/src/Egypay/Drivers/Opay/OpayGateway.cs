using System.Globalization;
using System.Text.Json;
using System.Text.Json.Nodes;
using Egypay.Gateway;
using Egypay.Signature;

namespace Egypay.Drivers;

/// <summary>OPay Egypt: the cashier (hosted checkout), payment status, refunds and signed callbacks.</summary>
/// <remarks>
/// Credentials: <c>secret_key</c> (signs status/refund calls and callbacks). Options:
/// <c>public_key</c>, <c>merchant_id</c>, <c>base_url</c> (<c>https://sandboxapi.opaycheckout.com</c> /
/// <c>https://api.opaycheckout.com</c>), <c>refund_path</c>, <c>country</c> (<c>EG</c>).
/// </remarks>
public sealed class OpayGateway : GatewayBase
{
    public OpayGateway()
        : base("opay")
    {
    }

    private static string Base(DriverConfig config) =>
        config.BaseUrl("https://sandboxapi.opaycheckout.com", "https://api.opaycheckout.com");

    private static string Country(DriverConfig config) => config.GetOr("country", "EG");

    private static bool RefundedFlag(JsonNode? payload)
    {
        var v = Json.At(payload, "/refunded");
        return Json.Kind(v) switch
        {
            JsonValueKind.True => true,
            JsonValueKind.String => Json.AsString(v) is "true" or "t",
            _ => false,
        };
    }

    /// <summary>The string a callback is signed over.</summary>
    public static string CallbackString(JsonNode? payload)
    {
        string Field(string key) => Json.TryPointer(payload, "/" + key, out var f) ? Json.ValueText(f) : "";
        var refunded = RefundedFlag(payload) ? "t" : "f";
        return $"{{Amount:\"{Field("amount")}\",Currency:\"{Field("currency")}\",Reference:\"{Field("reference")}\"," +
            $"Refunded:{refunded},Status:\"{Field("status")}\",Timestamp:\"{Field("timestamp")}\"," +
            $"Token:\"{Field("token")}\",TransactionID:\"{Field("transactionId")}\"}}";
    }

    /// <summary>An OPay status, normalised.</summary>
    public static PaymentStatus StatusOf(string raw) => raw.ToUpperInvariant() switch
    {
        "SUCCESS" => PaymentStatus.Paid,
        "FAIL" or "FAILED" => PaymentStatus.Failed,
        "CLOSE" or "CLOSED" => PaymentStatus.Expired,
        "CANCEL" or "CANCELLED" => PaymentStatus.Cancelled,
        _ => PaymentStatus.Pending,
    };

    private static string? PayMethod(PaymentMethod method) => method.Type switch
    {
        MethodKind.Card or MethodKind.Meeza => "BankCard",
        MethodKind.FawryReference or MethodKind.Kiosk => "ReferenceCode",
        MethodKind.Bnpl => method.Provider switch
        {
            "valu" => "VALU",
            "shahry" => "Shahry",
            _ => null,
        },
        MethodKind.Wallet => method.Provider == "vodafone_cash" ? "VodafoneCash" : "MWALLET",
        MethodKind.BankInstallments => "BankInstallment",
        _ => null,
    };

    private static PaymentMethod MethodOf(string instrument) => instrument.ToUpperInvariant() switch
    {
        "BANKCARD" or "CARD" => PaymentMethod.Card,
        "REFERENCECODE" => PaymentMethod.Kiosk("any"),
        "VALU" => PaymentMethod.Bnpl("valu"),
        "SHAHRY" => PaymentMethod.Bnpl("shahry"),
        "VODAFONECASH" => PaymentMethod.Wallet("vodafone_cash"),
        "MWALLET" or "BALANCEPAYMENT" => PaymentMethod.Wallet("any"),
        "BANKINSTALLMENT" => PaymentMethod.Simple(MethodKind.BankInstallments),
        _ => PaymentMethod.Other(instrument.ToUpperInvariant().ToLowerInvariant()),
    };

    private static (string Code, string Message) ErrorFields(JsonNode? body) =>
        (Json.FirstText(body, "/code") ?? "", Json.FirstText(body, "/message") ?? "");

    private static ProviderResponse EnsureOk(ProviderHttp http, ProviderResponse response)
    {
        http.Ensure(response, ErrorFields);
        var code = Json.Text(response.Body, "/code");
        if (code is not null && code != "00000")
        {
            throw http.ProviderError(response, ErrorFields);
        }
        return response;
    }

    /// <summary>A base-10 signed 64-bit integer (Go's strconv.ParseInt).</summary>
    private static long? ParseI64(string s)
    {
        var digits = s.Length > 0 && (s[0] == '+' || s[0] == '-') ? s[1..] : s;
        if (digits.Length == 0 || !digits.All(char.IsAsciiDigit))
        {
            return null;
        }
        return long.TryParse(s, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var n) ? n : null;
    }

    private static string ParseCurrencyOr(string? code, string fallback)
    {
        if (code is null)
        {
            return fallback;
        }
        try
        {
            return Currencies.Parse(code);
        }
        catch (EgypayException)
        {
            return fallback;
        }
    }

    private static Money? AmountOf(JsonNode? value)
    {
        if (!Json.TryPointer(value, "/total", out var v))
        {
            return null;
        }
        long? total = Json.Kind(v) switch
        {
            JsonValueKind.Number => ParseI64(Json.NumberSource(v)!),
            JsonValueKind.String => ParseI64(Json.AsString(v)!),
            _ => null,
        };
        if (total is not { } minor)
        {
            return null;
        }
        return new Money(minor, ParseCurrencyOr(Json.Text(value, "/currency"), "EGP"));
    }

    /// <summary>
    /// The value with every object's keys in alphabetical order, at every depth, and numbers written
    /// the way the reference implementation prints them. OPay signs the request JSON "sorted
    /// according to the alphabetical order of the request keys".
    /// </summary>
    public static JsonNode? Sorted(JsonNode? value) => value switch
    {
        null => null,
        JsonArray array => Json.Array(array.Select(Sorted)),
        JsonObject obj => Normalised(obj),
        JsonValue v when v.GetValueKind() == JsonValueKind.Number => Json.Number(Json.NumberText(Json.NumberSource(v)!)),
        _ => value.DeepClone(),
    };

    private static JsonObject Normalised(JsonObject obj)
    {
        var output = new JsonObject();
        foreach (var (k, v) in obj)
        {
            output[k] = Sorted(v);
        }
        return output;
    }

    /// <summary>The compact JSON text of <see cref="Sorted"/>: the exact text OPay signs.</summary>
    public static string SortedJson(JsonNode? value) => Json.Encode(Sorted(value));

    private static async Task<(ProviderHttp Http, ProviderResponse Response)> SignedPostAsync(
        Ctx ctx, DriverConfig config, string path, JsonObject body, bool readOnly)
    {
        var secret = config.Secret("secret_key");
        var merchant = config.Require("merchant_id");
        var raw = SortedJson(body);
        var sig = Digests.HmacSha512Hex(secret, raw);
        var http = new ProviderHttp(config);
        var response = await http.PostRawJsonAsync(
            ctx,
            Base(config) + path,
            [new Header("Authorization", "Bearer " + sig), new Header("MerchantId", merchant)],
            raw,
            readOnly);
        return (http, response);
    }

    public override ConfigKeys ConfigKeys { get; } = new(
        ["secret_key"],
        ["public_key", "merchant_id", "base_url", "refund_path", "country"],
        ["secret_key", "public_key", "merchant_id"]);

    public override Capabilities Capabilities { get; } = new()
    {
        Operations = [Operation.Checkout, Operation.Inquire, Operation.Refund, Operation.Webhook],
        Methods = ["card", "wallet", "kiosk", "bnpl", "bank_installments"],
        SignatureCoversOutcome = true,
        SignedTimestamp = false,
        PartialRefunds = true,
        Currencies = CurrencyFacts.Of(),
    };

    public override async Task<Checkout> CheckoutAsync(Ctx ctx, DriverConfig config, CheckoutRequest request)
    {
        var publicKey = config.Require("public_key");
        var merchant = config.Require("merchant_id");
        var returnUrl = request.ReturnUrl ?? throw Errors.InvalidRequest("OPay needs a return URL");
        var webhookUrl = request.WebhookUrl ?? throw Errors.InvalidRequest("OPay needs a callback (webhook) URL");
        var items = request.ItemsOrTotal();
        var name = request.Reference;
        if (request.Description is not null)
        {
            name = request.Description;
        }
        else if (items.Count > 0)
        {
            name = items[0].Name;
        }
        var cancelUrl = request.OptionString("cancel_url") ?? returnUrl;
        long expireAt = 30;
        if (request.ExpiresIn is { } expiresIn)
        {
            expireAt = Math.Max((long)Math.Floor((expiresIn + 59) / 60.0), 1);
        }
        var products = Json.Array(items.Select(item => (JsonNode?)new JsonObject
        {
            ["productId"] = item.Id,
            ["name"] = item.Name,
            ["description"] = item.Description ?? item.Name,
            ["price"] = item.UnitPrice.Minor,
            ["quantity"] = item.Quantity,
        }));
        var body = new JsonObject
        {
            ["country"] = Country(config),
            ["reference"] = request.Reference,
            ["amount"] = new JsonObject { ["total"] = request.Amount.Minor, ["currency"] = request.Amount.Currency },
            ["returnUrl"] = returnUrl,
            ["callbackUrl"] = webhookUrl,
            ["cancelUrl"] = cancelUrl,
            ["expireAt"] = expireAt,
            ["product"] = new JsonObject { ["name"] = name, ["description"] = request.DescriptionOr(name) },
            ["productList"] = products,
            ["userInfo"] = new JsonObject
            {
                ["userEmail"] = request.Customer.Email,
                ["userId"] = request.Customer.Id ?? "",
                ["userMobile"] = request.Customer.Phone,
                ["userName"] = request.Customer.FullName,
            },
        };
        if (request.PrimaryMethod is { } method && PayMethod(method) is { } pm)
        {
            body["payMethod"] = pm;
        }
        var http = new ProviderHttp(config);
        var response = EnsureOk(
            http,
            await http.PostJsonAsync(
                ctx,
                Base(config) + "/api/v1/international/cashier/create",
                [new Header("Authorization", "Bearer " + publicKey), new Header("MerchantId", merchant)],
                body));
        var url = Json.Text(response.Body, "/data/cashierUrl") ?? throw Errors.Decode(config.Name, "the cashier response has no cashierUrl");
        return new Checkout
        {
            Provider = config.Name,
            Reference = request.Reference,
            ProviderReference = Json.Text(response.Body, "/data/orderNo"),
            Status = PaymentStatus.Pending,
            Action = new CheckoutAction.Redirect(url),
            Amount = request.Amount,
            RawRequest = http.Redact(body),
            RawResponse = http.Redact(response.Body),
        };
    }

    public override async Task<Inquiry> InquireAsync(Ctx ctx, DriverConfig config, PaymentRef payment)
    {
        var body = new JsonObject { ["country"] = Country(config), ["reference"] = payment.Reference };
        var (http, raw) = await SignedPostAsync(ctx, config, "/api/v1/international/cashier/status", body, true);
        var response = EnsureOk(http, raw);
        var data = Json.At(response.Body, "/data");
        var rawStatus = Json.Text(data, "/status") ?? "UNKNOWN";
        return new Inquiry
        {
            Status = StatusOf(rawStatus),
            RawStatus = rawStatus,
            Reference = Json.Text(data, "/reference") ?? payment.Reference,
            ProviderReference = Json.Text(data, "/orderNo"),
            TransactionId = Json.Text(data, "/orderNo"),
            Amount = Json.TryPointer(data, "/amount", out var amount) ? AmountOf(amount) : null,
            Raw = http.Redact(response.Body),
        };
    }

    public override async Task<OperationResult> RefundAsync(Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request)
    {
        var body = new JsonObject
        {
            ["country"] = Country(config),
            ["reference"] = request.RefundReference,
            ["originalReference"] = payment.Reference,
            // The documented request has one amount, the refund's: OPay answers with it as
            // `refundAmount`.
            ["amount"] = new JsonObject { ["total"] = request.Amount.Minor, ["currency"] = request.Amount.Currency },
        };
        if (request.Reason is not null)
        {
            body["refundReason"] = request.Reason;
        }
        var path = config.GetOr("refund_path", "/api/v1/international/payment/refund/create");
        var (http, raw) = await SignedPostAsync(ctx, config, path, body, false);
        var response = EnsureOk(http, raw);
        var orderStatus = Json.Text(response.Body, "/data/orderStatus") ?? "";
        var status = orderStatus.ToUpperInvariant() switch
        {
            "SUCCESS" => OperationStatus.Succeeded,
            "FAIL" or "FAILED" or "CLOSE" => OperationStatus.Failed,
            _ => OperationStatus.Pending,
        };
        return new OperationResult
        {
            Status = status,
            ProviderId = Json.Text(response.Body, "/data/orderNo"),
            Amount = request.Amount,
            Raw = http.Redact(response.Body),
        };
    }

    public override Task<WebhookEvent> ParseWebhookAsync(Ctx ctx, DriverConfig config, IncomingRequest request)
    {
        var secret = config.Secret("secret_key");
        var body = request.Json(config.Name);
        var received = Json.Text(body, "/sha512") ?? throw Errors.MissingSignature(config.Name);
        if (!Json.TryPointer(body, "/payload", out var payload))
        {
            throw Errors.Decode(config.Name, "the callback has no `payload`");
        }
        var expected = Digests.HmacSha3512Hex(secret, CallbackString(payload));
        if (!Digests.HexEq(expected, received))
        {
            throw Errors.InvalidSignature(config.Name);
        }
        var rawStatus = Json.Text(payload, "/status") ?? "";
        // `refunded` is documented as a string ("true"/"false"); accept the boolean too, exactly as
        // CallbackString signs it.
        var refunded = RefundedFlag(payload);
        var status = StatusOf(rawStatus);
        if (refunded && rawStatus.Equals("success", StringComparison.OrdinalIgnoreCase))
        {
            status = PaymentStatus.Refunded;
        }
        var transaction = Json.Text(payload, "/transactionId") ?? "";
        var currency = ParseCurrencyOr(Json.Text(payload, "/currency"), "EGP");
        Money? amount = null;
        if (Json.Text(payload, "/amount") is { } amountText && ParseI64(amountText) is { } minor)
        {
            amount = new Money(minor, currency);
        }
        return Task.FromResult(new WebhookEvent
        {
            Provider = config.Name,
            Status = status,
            RawStatus = rawStatus,
            EventKey = $"{transaction}:{rawStatus}:{(refunded ? "refund" : "pay")}",
            Kind = refunded ? WebhookKind.Refund : WebhookKind.Payment,
            Reference = Json.Text(payload, "/reference"),
            TransactionId = transaction.Length == 0 ? null : transaction,
            Amount = amount,
            Method = Json.Text(payload, "/instrumentType") is { } instrument ? MethodOf(instrument) : null,
            Raw = Redact.Value(body, config.SecretValues()),
        });
    }
}
