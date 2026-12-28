using System.Globalization;
using System.Numerics;
using System.Text.Json;
using System.Text.Json.Nodes;
using Egypay.Gateway;
using Egypay.Signature;

namespace Egypay.Drivers;

/// <summary>
/// Fawaterak: <c>invoiceInitPay</c> (cards, wallets, Fawry, Meeza, Aman, Masary), invoice lookup and
/// <c>hashKey</c> webhooks.
/// </summary>
/// <remarks>
/// Credentials: <c>api_key</c> (also the "vendor key" webhooks are signed with). Options:
/// <c>base_url</c>, <c>method_ids</c> (which Fawaterak <c>payment_method_id</c> serves each method).
///
/// The webhook <c>hashKey</c> covers the invoice id, key and payment method but not the status or
/// the amount, so the webhook pipeline settles only from <c>getInvoiceData</c>. Fawaterak has no
/// public refund or void API.
/// </remarks>
public sealed class FawaterakGateway : GatewayBase
{
    private const string DefaultMethodIds = "card=2,fawry=3,meeza=4,wallet=4";

    public FawaterakGateway()
        : base("fawaterak")
    {
    }

    private static string Base(DriverConfig config) => config.BaseUrl("https://staging.fawaterk.com", "https://app.fawaterk.com");

    /// <summary>The string a paid webhook's <c>hashKey</c> is computed over.</summary>
    public static string PaidHashString(string invoiceId, string invoiceKey, string paymentMethod) =>
        "InvoiceId=" + invoiceId + "&InvoiceKey=" + invoiceKey + "&PaymentMethod=" + paymentMethod;

    /// <summary>The string a cancellation/expiry webhook's <c>hashKey</c> is computed over.</summary>
    public static string ExpiryHashString(string referenceId, string paymentMethod) =>
        "referenceId=" + referenceId + "&PaymentMethod=" + paymentMethod;

    /// <summary>An id as a JSON integer when it is one, else as a string.</summary>
    private static JsonValue IdValue(string id)
    {
        var digits = id.Length > 0 && (id[0] == '+' || id[0] == '-') ? id[1..] : id;
        if (digits.Length > 0 && digits.All(char.IsAsciiDigit))
        {
            var n = BigInteger.Parse(id, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture);
            if (n >= long.MinValue && n <= long.MaxValue)
            {
                // `+2` or `02` is no JSON number: send the integer it denotes.
                return Json.IsIntegerText(id) && (digits.Length == 1 || digits[0] != '0') ? Json.Number(id) : Json.Number((long)n);
            }
        }
        return JsonValue.Create(id);
    }

    /// <summary>The Fawaterak <c>payment_method_id</c> for a method; invalid_request when <c>method_ids</c> has none.</summary>
    public static JsonValue MethodId(DriverConfig config, PaymentMethod method)
    {
        if (method.Type == MethodKind.Other)
        {
            return IdValue(method.Value ?? "");
        }
        var key = method.Type switch
        {
            MethodKind.Card => "card",
            MethodKind.FawryReference => "fawry",
            MethodKind.Meeza => "meeza",
            MethodKind.Wallet => "wallet",
            MethodKind.Kiosk => method.Network switch
            {
                "aman" => "aman",
                "masary" => "masary",
                _ => "kiosk",
            },
            MethodKind.Bnpl => "valu",
            MethodKind.BankInstallments => "installments",
            // apple_pay, instapay, paypal, google_pay and link share their kind's name.
            _ => method.Type,
        };
        foreach (var entry in config.GetOr("method_ids", DefaultMethodIds).Split(','))
        {
            var eq = entry.IndexOf('=', StringComparison.Ordinal);
            if (eq == -1)
            {
                continue;
            }
            if (entry[..eq].Trim().Equals(key, StringComparison.OrdinalIgnoreCase))
            {
                return IdValue(entry[(eq + 1)..].Trim());
            }
        }
        throw Errors.InvalidRequest($"no Fawaterak payment_method_id is configured for {method} (set `{key}=<id>` in method_ids)");
    }

    private static (string Code, string Message) ErrorFields(JsonNode? body)
    {
        var message = Json.FirstText(body, "/message", "/data/message");
        if (message is null)
        {
            message = "";
            if (Json.TryPointer(body, "/message", out var found))
            {
                message = Json.Encode(found);
            }
        }
        var code = Json.FirstText(body, "/status") ?? "";
        return (code, message);
    }

    private static ProviderResponse EnsureOk(ProviderHttp http, ProviderResponse response)
    {
        response = http.Ensure(response, ErrorFields);
        var status = Json.Text(response.Body, "/status");
        if (status is not null && status != "success")
        {
            throw http.ProviderError(response, ErrorFields);
        }
        return response;
    }

    private static List<Header> Bearer(DriverConfig config) => [new Header("Authorization", "Bearer " + config.Secret("api_key"))];

    private static PaymentMethod MethodOf(string name)
    {
        var lower = name.ToLowerInvariant();
        bool Has(string s) => lower.Contains(s, StringComparison.Ordinal);
        if (Has("fawry"))
        {
            return PaymentMethod.Simple(MethodKind.FawryReference);
        }
        if (Has("meeza"))
        {
            return PaymentMethod.Simple(MethodKind.Meeza);
        }
        if (Has("aman"))
        {
            return PaymentMethod.Kiosk("aman");
        }
        if (Has("masary"))
        {
            return PaymentMethod.Kiosk("masary");
        }
        if (Has("wallet") || Has("vodafone"))
        {
            return PaymentMethod.Wallet("any");
        }
        if (Has("card") || Has("visa") || Has("master"))
        {
            return PaymentMethod.Card;
        }
        if (Has("valu"))
        {
            return PaymentMethod.Bnpl("valu");
        }
        return PaymentMethod.Other(lower);
    }

    public override ConfigKeys ConfigKeys { get; } = new(["api_key"], ["base_url", "method_ids"], ["api_key"]);

    public override Capabilities Capabilities { get; } = new()
    {
        Operations = [Operation.Checkout, Operation.Inquire, Operation.Webhook],
        Methods = ["card", "wallet", "fawry_reference", "meeza", "kiosk", "bnpl"],
        SignatureCoversOutcome = false,
        SignedTimestamp = false,
        PartialRefunds = false,
        Currencies = CurrencyFacts.Of(),
    };

    public override async Task<Checkout> CheckoutAsync(Ctx ctx, DriverConfig config, CheckoutRequest request)
    {
        var headers = Bearer(config);
        var method = request.PrimaryMethod ?? PaymentMethod.Card;
        var paymentMethodId = MethodId(config, method);
        var customer = request.Customer;
        // The total is sent as the JSON number the decimal parses to ("100.00" is written 100.0).
        var cartTotal = Json.Number(Json.NumberText(request.Amount.Decimal));
        var redirection = new JsonObject();
        if (request.ReturnUrl is not null)
        {
            foreach (var key in new[] { "successUrl", "failUrl", "pendingUrl" })
            {
                redirection[key] = request.ReturnUrl;
            }
        }
        if (request.WebhookUrl is not null)
        {
            redirection["webhookUrl"] = request.WebhookUrl;
        }
        var cartItems = Json.Array(request.ItemsOrTotal().Select(item => (JsonNode?)new JsonObject
        {
            ["name"] = item.Name,
            ["price"] = item.UnitPrice.Decimal,
            ["quantity"] = item.Quantity.ToString(CultureInfo.InvariantCulture),
        }));
        var body = new JsonObject
        {
            ["payment_method_id"] = paymentMethodId,
            ["cartTotal"] = cartTotal,
            ["currency"] = request.Amount.Currency,
            ["customer"] = new JsonObject
            {
                ["first_name"] = customer.FirstNameOrNa,
                ["last_name"] = customer.LastNameOrNa,
                ["email"] = customer.Email,
                ["phone"] = customer.Phone,
                ["address"] = customer.Street ?? "NA",
            },
            ["redirectionUrls"] = redirection,
            ["cartItems"] = cartItems,
            ["payLoad"] = new JsonObject { ["reference"] = request.Reference },
        };
        if (method.Type == MethodKind.Wallet)
        {
            body["mobileWalletNumber"] = request.OptionString("wallet_phone") ?? customer.Phone;
        }
        var http = new ProviderHttp(config);
        var response = EnsureOk(http, await http.PostJsonAsync(ctx, Base(config) + "/api/v2/invoiceInitPay", headers, body));
        var data = Json.At(response.Body, "/data");
        var invoice = Json.Text(data, "/invoice_id") ?? throw Errors.Decode(config.Name, "the response has no invoice_id");
        var payment = Json.At(data, "/payment_data");
        CheckoutAction? Code(string path, string network, string qr)
        {
            var c = Json.Text(payment, path);
            if (c is null)
            {
                return null;
            }
            var qrCode = qr.Length > 0 ? Json.Text(payment, qr) : null;
            return new CheckoutAction.ReferenceCode(c, network, Json.Text(payment, "/expireDate"), qrCode);
        }
        CheckoutAction? action = Json.Text(payment, "/redirectTo") is { } url
            ? new CheckoutAction.Redirect(url)
            : Code("/fawryCode", "fawry", "")
                ?? Code("/meezaReference", "meeza", "/meezaQrCode")
                ?? Code("/amanCode", "aman", "")
                ?? Code("/masaryCode", "masary", "");
        if (action is null)
        {
            throw Errors.Decode(config.Name, "payment_data has no redirect URL or payment code");
        }
        return new Checkout
        {
            Provider = config.Name,
            Reference = request.Reference,
            ProviderReference = invoice,
            Status = PaymentStatus.Pending,
            Action = action,
            Amount = request.Amount,
            RawRequest = http.Redact(body),
            RawResponse = http.Redact(response.Body),
        };
    }

    public override async Task<Inquiry> InquireAsync(Ctx ctx, DriverConfig config, PaymentRef payment)
    {
        var invoice = payment.RequireProviderReference(config.Name);
        var headers = Bearer(config);
        var http = new ProviderHttp(config);
        var response = EnsureOk(http, await http.GetAsync(ctx, Base(config) + "/api/v2/getInvoiceData/" + invoice, headers));
        var data = Json.At(response.Body, "/data");
        var paid = false;
        if (Json.TryPointer(data, "/paid", out var v))
        {
            switch (Json.Kind(v))
            {
                case JsonValueKind.Number:
                    paid = Json.ToBigInteger(v) is { } n && n == BigInteger.One;
                    break;
                case JsonValueKind.True:
                    paid = true;
                    break;
                case JsonValueKind.String:
                    var s = Json.AsString(v)!;
                    paid = s == "1" || s.Equals("true", StringComparison.OrdinalIgnoreCase);
                    break;
            }
        }
        var rawStatus = Json.Text(data, "/status_text") ?? (paid ? "paid" : "unpaid");
        var status = PaymentStatus.Pending;
        if (paid)
        {
            status = PaymentStatus.Paid;
        }
        else
        {
            status = rawStatus.ToLowerInvariant() switch
            {
                "expired" => PaymentStatus.Expired,
                "canceled" or "cancelled" => PaymentStatus.Cancelled,
                "failed" => PaymentStatus.Failed,
                "refunded" => PaymentStatus.Refunded,
                _ => PaymentStatus.Pending,
            };
        }
        var currency = payment.Amount.Currency;
        if (Json.Text(data, "/currency") is { } code)
        {
            try
            {
                currency = Currencies.Parse(code);
            }
            catch (EgypayException)
            {
                // keep the payment's currency
            }
        }
        Money? amount = null;
        if (Json.TryPointer(data, "/total", out var total))
        {
            try
            {
                amount = Currencies.FromJsonMajor(total, currency);
            }
            catch (EgypayException)
            {
                // no amount
            }
        }
        return new Inquiry
        {
            Status = status,
            RawStatus = rawStatus,
            Reference = payment.Reference,
            ProviderReference = invoice,
            TransactionId = Json.FirstText(data, "/referenceNumber", "/invoice_transaction_id"),
            Amount = amount,
            Method = Json.Text(data, "/payment_method") is { } name ? MethodOf(name) : null,
            Raw = http.Redact(response.Body),
        };
    }

    public override Task<WebhookEvent> ParseWebhookAsync(Ctx ctx, DriverConfig config, IncomingRequest request)
    {
        var key = config.Secret("api_key");
        // Fawaterak posts JSON only to URLs containing `_json`; otherwise the same fields arrive as a
        // form.
        JsonObject? payload = null;
        if (Json.TryDecode(request.Body, out var decoded) && decoded is JsonObject o)
        {
            payload = o;
        }
        if (payload is null)
        {
            var form = request.FormBody();
            if (form.Count == 0)
            {
                throw Errors.MissingSignature(config.Name);
            }
            payload = [];
            foreach (var p in form)
            {
                payload[p.Name] = p.Value;
            }
        }
        var received = Json.Text(payload, "/hashKey") ?? throw Errors.MissingSignature(config.Name);
        if (Json.Text(payload, "/invoice_id") is { } invoice)
        {
            var invoiceKey = Json.Text(payload, "/invoice_key") ?? "";
            var method = Json.Text(payload, "/payment_method") ?? "";
            var expected = Digests.HmacSha256Hex(key, PaidHashString(invoice, invoiceKey, method));
            if (!Digests.HexEq(expected, received))
            {
                throw Errors.InvalidSignature(config.Name);
            }
            var rawStatus = Json.Text(payload, "/invoice_status") ?? "";
            var status = rawStatus.ToLowerInvariant() switch
            {
                "paid" => PaymentStatus.Paid,
                "expired" => PaymentStatus.Expired,
                "canceled" or "cancelled" or "unpaid" => PaymentStatus.Cancelled,
                "failed" => PaymentStatus.Failed,
                _ => PaymentStatus.Pending,
            };
            // Only signed fields locate the payment: the invoice id. The status is a hint the pipeline
            // confirms with getInvoiceData.
            return Task.FromResult(new WebhookEvent
            {
                Provider = config.Name,
                Status = status,
                RawStatus = rawStatus,
                EventKey = invoice + ":" + rawStatus,
                ProviderReference = invoice,
                TransactionId = Json.Text(payload, "/referenceNumber"),
                Method = MethodOf(method),
                Raw = Redact.Value(payload, config.SecretValues()),
            });
        }
        if (Json.Text(payload, "/referenceId") is { } referenceId)
        {
            var method = Json.FirstText(payload, "/paymentMethod", "/payment_method") ?? "";
            var expected = Digests.HmacSha256Hex(key, ExpiryHashString(referenceId, method));
            if (!Digests.HexEq(expected, received))
            {
                throw Errors.InvalidSignature(config.Name);
            }
            var rawStatus = Json.Text(payload, "/status") ?? "EXPIRED";
            var status = rawStatus.Equals("expired", StringComparison.OrdinalIgnoreCase) ? PaymentStatus.Expired : PaymentStatus.Cancelled;
            return Task.FromResult(new WebhookEvent
            {
                Provider = config.Name,
                Status = status,
                RawStatus = rawStatus,
                EventKey = referenceId + ":" + rawStatus,
                TransactionId = referenceId,
                Method = MethodOf(method),
                Raw = Redact.Value(payload, config.SecretValues()),
            });
        }
        // Refund notifications carry no signature at all: reject them.
        throw Errors.MissingSignature(config.Name);
    }
}
