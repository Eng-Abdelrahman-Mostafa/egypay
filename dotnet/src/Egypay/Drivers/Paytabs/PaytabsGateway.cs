using System.Globalization;
using System.Text;
using System.Text.Json.Nodes;
using Egypay.Gateway;
using Egypay.Signature;

namespace Egypay.Drivers;

/// <summary>
/// PayTabs (Egypt region): the hosted payment page, transaction query, refund, void and capture
/// through follow-up transactions, signed IPNs and signed returns.
/// </summary>
/// <remarks>
/// Credentials: <c>server_key</c>. Options: <c>profile_id</c>, <c>base_url</c> (other regions have
/// their own hosts). PayTabs has no separate sandbox host: test profiles are created in the dashboard.
/// </remarks>
public sealed class PaytabsGateway : GatewayBase
{
    /// <summary>The IPN signature header.</summary>
    public const string SignatureHeader = "signature";

    private const string Host = "https://secure-egypt.paytabs.com";

    public PaytabsGateway()
        : base("paytabs")
    {
    }

    /// <summary>
    /// The string a return POST is signed over: every non-empty field but <c>signature</c>, sorted by
    /// key, encoded like PHP's <c>http_build_query</c>.
    /// </summary>
    public static string ReturnString(IReadOnlyDictionary<string, string> fields)
    {
        var parts = new List<string>();
        foreach (var key in SortedKeys(fields.Keys))
        {
            var value = fields[key];
            if (key == "signature" || value.Length == 0)
            {
                continue;
            }
            parts.Add(Digests.PhpUrlEncode(key) + "=" + Digests.PhpUrlEncode(value));
        }
        return string.Join('&', parts);
    }

    /// <summary>A <c>payment_result.response_status</c> for a transaction type, normalised.</summary>
    public static PaymentStatus StatusOf(string responseStatus, string tranType)
    {
        var kind = tranType.ToLowerInvariant();
        switch (responseStatus.ToUpperInvariant())
        {
            case "A":
                return kind switch
                {
                    "refund" => PaymentStatus.Refunded,
                    "void" or "release" => PaymentStatus.Voided,
                    "auth" => PaymentStatus.Authorized,
                    // A `register` only saves the card: never a payment.
                    "register" => PaymentStatus.Pending,
                    _ => PaymentStatus.Paid,
                };
            case "H":
            case "P":
                return PaymentStatus.Pending;
            case "V":
                return PaymentStatus.Voided;
            case "X":
                return PaymentStatus.Expired;
            case "C":
                return PaymentStatus.Cancelled;
        }
        return PaymentStatus.Failed;
    }

    public override ConfigKeys ConfigKeys { get; } = new(["server_key"], ["profile_id", "base_url"], ["server_key", "profile_id"]);

    public override Capabilities Capabilities { get; } = new()
    {
        Operations =
        [
            Operation.Checkout, Operation.Inquire, Operation.Refund, Operation.Void, Operation.Capture,
            Operation.Webhook, Operation.Return,
        ],
        Methods = [MethodKind.Card, MethodKind.Meeza, MethodKind.Bnpl, MethodKind.Kiosk, MethodKind.ApplePay],
        SignatureCoversOutcome = true,
        SignedTimestamp = false,
        PartialRefunds = true,
        Currencies = CurrencyFacts.Of(),
    };

    private static string Base(DriverConfig config) => config.BaseUrl(Host, Host);

    private static string TextOr(JsonNode? value, string path, string fallback) => Json.Text(value, path) ?? fallback;

    private static PaymentMethod? MethodOf(JsonNode? info)
    {
        var raw = Json.FirstText(info, "/payment_method", "/card_scheme");
        if (raw is null)
        {
            return null;
        }
        var method = raw.ToLowerInvariant();
        bool Has(string part) => method.Contains(part, StringComparison.Ordinal);
        if (Has("meeza"))
        {
            return PaymentMethod.Simple(MethodKind.Meeza);
        }
        if (Has("valu"))
        {
            return PaymentMethod.Bnpl("valu");
        }
        if (Has("aman"))
        {
            return PaymentMethod.Kiosk("aman");
        }
        if (Has("apple"))
        {
            return PaymentMethod.Simple(MethodKind.ApplePay);
        }
        if (Has("wallet"))
        {
            return PaymentMethod.Wallet("any");
        }
        if (new[] { "visa", "mastercard", "card", "mada", "amex" }.Any(Has))
        {
            return PaymentMethod.Card;
        }
        return PaymentMethod.Other(method);
    }

    private static List<string> PaymentMethods(IEnumerable<PaymentMethod> methods)
    {
        var output = new List<string>();
        foreach (var method in methods)
        {
            switch (method.Type)
            {
                case MethodKind.Card:
                    output.Add("creditcard");
                    break;
                case MethodKind.Meeza:
                    output.Add("meezaqr");
                    break;
                case MethodKind.Bnpl:
                    output.Add("valu");
                    break;
                case MethodKind.Kiosk:
                    output.Add("aman");
                    break;
                case MethodKind.ApplePay:
                    output.Add("applepay");
                    break;
                case MethodKind.Other:
                    output.Add(method.Value ?? "");
                    break;
            }
        }
        return output;
    }

    private static Money? MoneyOf(JsonNode? body)
    {
        var currency = "EGP";
        if (Json.FirstText(body, "/cart_currency", "/tran_currency") is { } code)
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
        string key;
        if (Json.Has(body, "cart_amount"))
        {
            key = "cart_amount";
        }
        else if (Json.Has(body, "tran_total"))
        {
            key = "tran_total";
        }
        else
        {
            return null;
        }
        try
        {
            return Currencies.FromJsonMajor(Json.Get(body, key), currency);
        }
        catch (EgypayException)
        {
            return null;
        }
    }

    private static (string Code, string Message) ErrorFields(JsonNode? body) =>
        (Json.FirstText(body, "/code", "/payment_result/response_code") ?? "",
         Json.FirstText(body, "/message", "/payment_result/response_message") ?? "");

    private static List<Header> Auth(DriverConfig config) => [new Header("Authorization", config.Secret("server_key"))];

    private static JsonNode Profile(DriverConfig config)
    {
        var id = config.Require("profile_id");
        var digits = id.StartsWith('+') || id.StartsWith('-') ? id[1..] : id;
        if (digits.Length > 0 && digits.All(char.IsAsciiDigit)
            && long.TryParse(id, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var n))
        {
            return Json.Number(n);
        }
        return JsonValue.Create(id);
    }

    private static JsonValue DecimalNumber(Money amount) => Json.Number(Json.NumberText(amount.Decimal));

    private async Task<OperationResult> FollowUpAsync(
        Ctx ctx, DriverConfig config, PaymentRef payment, string tranType, Money amount, string? reason, string cartId)
    {
        var tranRef = payment.TransactionId ?? payment.ProviderReference
            ?? throw Errors.InvalidRequest($"a PayTabs {tranType} needs the original tran_ref");
        var body = new JsonObject
        {
            ["profile_id"] = Profile(config),
            ["tran_type"] = tranType,
            ["tran_class"] = "ecom",
            ["cart_id"] = cartId,
            ["cart_currency"] = amount.Currency,
            ["cart_amount"] = DecimalNumber(amount),
            ["cart_description"] = reason ?? tranType,
            ["tran_ref"] = tranRef,
        };
        var headers = Auth(config);
        var http = new ProviderHttp(config);
        var response = http.Ensure(await http.PostJsonAsync(ctx, Base(config) + "/payment/request", headers, body), ErrorFields);
        var status = TextOr(response.Body, "/payment_result/response_status", "") switch
        {
            "A" => OperationStatus.Succeeded,
            "H" or "P" => OperationStatus.Pending,
            _ => OperationStatus.Failed,
        };
        return new OperationResult
        {
            Status = status,
            ProviderId = Json.Text(response.Body, "/tran_ref"),
            Amount = amount,
            Raw = http.Redact(response.Body),
        };
    }

    public override async Task<Checkout> CheckoutAsync(Ctx ctx, DriverConfig config, CheckoutRequest request)
    {
        var headers = Auth(config);
        var profileId = Profile(config);
        var tranType = request.OptionString("capture") == "manual" ? "auth" : "sale";
        var customer = request.Customer;
        var body = new JsonObject
        {
            ["profile_id"] = profileId,
            ["tran_type"] = tranType,
            ["tran_class"] = "ecom",
            ["cart_id"] = request.Reference,
            ["cart_description"] = request.DescriptionOr(request.Reference),
            ["cart_currency"] = request.Amount.Currency,
            ["cart_amount"] = DecimalNumber(request.Amount),
            ["paypage_lang"] = request.Language,
            ["hide_shipping"] = true,
            ["customer_details"] = new JsonObject
            {
                ["name"] = customer.FullName,
                ["email"] = customer.Email,
                ["phone"] = customer.Phone,
                ["street1"] = customer.Street ?? "NA",
                ["city"] = customer.City ?? "Cairo",
                ["state"] = "C",
                ["country"] = customer.Country ?? "EG",
            },
        };
        if (request.WebhookUrl is not null)
        {
            body["callback"] = request.WebhookUrl;
        }
        if (request.ReturnUrl is not null)
        {
            body["return"] = request.ReturnUrl;
        }
        var methods = PaymentMethods(request.Methods);
        if (methods.Count > 0)
        {
            body["payment_methods"] = Json.StringArray(methods);
        }
        var http = new ProviderHttp(config);
        var response = http.Ensure(await http.PostJsonAsync(ctx, Base(config) + "/payment/request", headers, body), ErrorFields);
        var url = Json.Text(response.Body, "/redirect_url") ?? throw Errors.Decode(config.Name, "the response has no redirect_url");
        return new Checkout
        {
            Provider = config.Name,
            Reference = request.Reference,
            ProviderReference = Json.Text(response.Body, "/tran_ref"),
            Status = PaymentStatus.Pending,
            Action = new CheckoutAction.Redirect(url),
            Amount = request.Amount,
            RawRequest = http.Redact(body),
            RawResponse = http.Redact(response.Body),
        };
    }

    public override async Task<Inquiry> InquireAsync(Ctx ctx, DriverConfig config, PaymentRef payment)
    {
        var body = new JsonObject { ["profile_id"] = Profile(config) };
        if (payment.ProviderReference is not null)
        {
            body["tran_ref"] = payment.ProviderReference;
        }
        else
        {
            body["cart_id"] = payment.Reference;
        }
        var headers = Auth(config);
        var http = new ProviderHttp(config);
        var response = http.Ensure(await http.PostJsonReadOnlyAsync(ctx, Base(config) + "/payment/query", headers, body), ErrorFields);
        // A cart_id query answers with a list; take the latest transaction.
        var transaction = response.Body;
        if (transaction is JsonArray list)
        {
            transaction = list.Count > 0 ? list[^1] : null;
        }
        var responseStatus = TextOr(transaction, "/payment_result/response_status", "");
        var tranType = TextOr(transaction, "/tran_type", "sale");
        var status = responseStatus.Length > 0 ? StatusOf(responseStatus, tranType) : PaymentStatus.Pending;
        return new Inquiry
        {
            Status = status,
            RawStatus = tranType + ":" + responseStatus,
            Reference = Json.Text(transaction, "/cart_id") ?? payment.Reference,
            ProviderReference = Json.Text(transaction, "/tran_ref"),
            TransactionId = Json.Text(transaction, "/tran_ref"),
            Amount = MoneyOf(transaction),
            Method = Json.Has(transaction, "payment_info") ? MethodOf(Json.Get(transaction, "payment_info")) : null,
            Raw = http.Redact(response.Body),
        };
    }

    public override Task<OperationResult> RefundAsync(Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request) =>
        FollowUpAsync(ctx, config, payment, "refund", request.Amount, request.Reason, request.RefundReference);

    public override Task<OperationResult> VoidAsync(Ctx ctx, DriverConfig config, PaymentRef payment) =>
        FollowUpAsync(ctx, config, payment, "void", payment.Amount, null, payment.Reference);

    public override Task<OperationResult> CaptureAsync(Ctx ctx, DriverConfig config, PaymentRef payment, Money amount) =>
        FollowUpAsync(ctx, config, payment, "capture", amount, null, payment.Reference);

    public override Task<WebhookEvent> ParseWebhookAsync(Ctx ctx, DriverConfig config, IncomingRequest request)
    {
        var key = config.Secret("server_key");
        var received = request.Header(SignatureHeader) ?? throw Errors.MissingSignature(config.Name);
        if (!Digests.HexEq(Digests.HmacSha256Hex(Encoding.UTF8.GetBytes(key), request.Body), received))
        {
            throw Errors.InvalidSignature(config.Name);
        }
        var body = request.Json(config.Name);
        // PayTabs' SDK checks that the IPN belongs to the configured profile before trusting it.
        if (config.Get("profile_id") is { } expected && Json.Text(body, "/profile_id") is { } got && expected.Trim() != got.Trim())
        {
            throw Errors.InvalidSignature(config.Name);
        }
        var responseStatus = TextOr(body, "/payment_result/response_status", "");
        var tranType = TextOr(body, "/tran_type", "sale");
        var status = StatusOf(responseStatus, tranType);
        var tranRef = TextOr(body, "/tran_ref", "");
        var succeeded = responseStatus.ToUpperInvariant() == "A";
        var kind = WebhookKind.Payment;
        // A declined refund or void says nothing new about the payment.
        switch (tranType.ToLowerInvariant())
        {
            case "refund":
                kind = WebhookKind.Refund;
                if (!succeeded)
                {
                    status = PaymentStatus.Paid;
                }
                break;
            case "void":
            case "release":
                kind = WebhookKind.Void;
                if (!succeeded)
                {
                    status = PaymentStatus.Paid;
                }
                break;
        }
        var previous = Json.Text(body, "/previous_tran_ref");
        return Task.FromResult(new WebhookEvent
        {
            Provider = config.Name,
            Status = status,
            RawStatus = tranType + ":" + responseStatus,
            EventKey = tranRef + ":" + responseStatus,
            Kind = kind,
            Reference = Json.Text(body, "/cart_id"),
            ProviderReference = previous is not null && kind != WebhookKind.Payment ? previous : tranRef,
            TransactionId = tranRef,
            Amount = MoneyOf(body),
            Method = Json.Has(body, "payment_info") ? MethodOf(Json.Get(body, "payment_info")) : null,
            Raw = Redact.Value(body, config.SecretValues()),
        });
    }

    public override Task<ReturnOutcome> VerifyReturnAsync(Ctx ctx, DriverConfig config, IncomingRequest request)
    {
        var key = config.Secret("server_key");
        var fields = request.Fields();
        if (!fields.TryGetValue("signature", out var received))
        {
            throw Errors.MissingSignature(config.Name);
        }
        if (!Digests.HexEq(Digests.HmacSha256Hex(key, ReturnString(fields)), received))
        {
            throw Errors.InvalidSignature(config.Name);
        }
        return Task.FromResult(new ReturnOutcome
        {
            Verified = true,
            Reference = fields.TryGetValue("cartId", out var cart) ? cart : null,
            ProviderReference = fields.TryGetValue("tranRef", out var tran) ? tran : null,
        });
    }
}
