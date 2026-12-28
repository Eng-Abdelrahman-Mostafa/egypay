using System.Globalization;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using Egypay.Gateway;
using Egypay.Signature;

namespace Egypay.Drivers;

/// <summary>
/// FawryPay: reference codes paid at Fawry outlets (<c>PayAtFawry</c>), wallet request-to-pay
/// (<c>MWALLET</c>), valU, the hosted checkout for cards and everything else, status v2, refunds,
/// cancelling unpaid references and the V2 server notification.
/// </summary>
/// <remarks>
/// Credentials: <c>secure_key</c>. Options: <c>merchant_code</c>, <c>base_url</c> (the server
/// APIs), <c>checkout_base_url</c> (the hosted checkout; defaults to <c>base_url</c> when that is
/// set), <c>charge_path</c>, <c>checkout_init_path</c>. Fawry signs with plain SHA-256 over the
/// concatenated fields followed by the secure key.
/// </remarks>
public sealed class FawryGateway : GatewayBase
{
    public FawryGateway()
        : base("fawry")
    {
    }

    private static string Base(DriverConfig config) => config.BaseUrl("https://atfawry.fawrystaging.com", "https://www.atfawry.com");

    /// <summary>The hosted checkout's host (production is <c>https://atfawry.com</c>, no <c>www</c>).</summary>
    private static string CheckoutBase(DriverConfig config)
    {
        if (config.Get("checkout_base_url") is { } u)
        {
            return u.TrimEnd('/');
        }
        return config.BaseUrl("https://atfawry.fawrystaging.com", "https://atfawry.com");
    }

    private static string Sign(IEnumerable<string> parts, string secureKey) => Digests.Sha256Hex(string.Concat(parts) + secureKey);

    /// <summary>A Fawry order status (any letter case) as a payment status.</summary>
    public static PaymentStatus StatusOf(string raw) => FawryText.AsciiUpper(raw) switch
    {
        "PAID" or "DELIVERED" => PaymentStatus.Paid,
        "CANCELED" or "CANCELLED" => PaymentStatus.Cancelled,
        "REFUNDED" => PaymentStatus.Refunded,
        "PARTIAL_REFUNDED" or "PARTIALLY_REFUNDED" => PaymentStatus.PartiallyRefunded,
        "EXPIRED" => PaymentStatus.Expired,
        "FAILED" => PaymentStatus.Failed,
        _ => PaymentStatus.Pending,
    };

    /// <summary>A decimal amount as Fawry signs it: exactly two digits after the point.</summary>
    private static string TwoDp(JsonNode? value, bool found)
    {
        if (!found)
        {
            return "";
        }
        try
        {
            return Currencies.FromJsonMajor(value, "EGP").Decimal;
        }
        catch (EgypayException)
        {
            return "";
        }
    }

    private static bool Field(JsonNode? payload, string key, out JsonNode? value)
    {
        value = null;
        return payload is JsonObject o && o.TryGetPropertyValue(key, out value);
    }

    private static string TextOr(JsonNode? value, string path) => Json.Text(value, path) ?? "";

    /// <summary>The string a V2 server notification is signed over (without the secure key).</summary>
    public static string NotificationString(JsonNode? payload)
    {
        var paymentFound = Field(payload, "paymentAmount", out var payment);
        var orderFound = Field(payload, "orderAmount", out var order);
        return TextOr(payload, "/fawryRefNumber")
            + TextOr(payload, "/merchantRefNumber")
            + TwoDp(payment, paymentFound)
            + TwoDp(order, orderFound)
            + TextOr(payload, "/orderStatus")
            + TextOr(payload, "/paymentMethod")
            + TextOr(payload, "/paymentRefrenceNumber");
    }

    private static PaymentMethod MethodOf(string raw)
    {
        var upper = FawryText.AsciiUpper(raw);
        return upper switch
        {
            "PAYATFAWRY" => PaymentMethod.Simple(MethodKind.FawryReference),
            "CARD" => PaymentMethod.Card,
            "MWALLET" => PaymentMethod.Wallet("any"),
            "VALU" => PaymentMethod.Bnpl("valu"),
            _ => PaymentMethod.Other(FawryText.AsciiLower(upper)),
        };
    }

    private static (string Code, string Message) ErrorFields(JsonNode? body) => (
        Json.FirstText(body, "/statusCode", "/code") ?? "",
        Json.FirstText(body, "/statusDescription", "/description", "/message") ?? "");

    private static string Language(string language) => language == "ar" ? "ar-eg" : "en-gb";

    private static JsonArray ChargeItems(IReadOnlyList<Item> items)
    {
        var output = new JsonArray();
        foreach (var item in items)
        {
            output.Add(new JsonObject
            {
                ["itemId"] = item.Id,
                ["description"] = item.Description ?? item.Name,
                ["price"] = item.UnitPrice.Decimal,
                ["quantity"] = item.Quantity,
            });
        }
        return output;
    }

    /// <summary>
    /// The hosted-checkout signature string (without the secure key): merchant code, reference,
    /// customer profile id, return URL, then <c>itemId + quantity + price</c> for each item sorted by id.
    /// </summary>
    public static string CheckoutString(string merchantCode, string reference, string profile, string returnUrl, IReadOnlyList<Item> items)
    {
        var sb = new StringBuilder(merchantCode + reference + profile + returnUrl);
        foreach (var item in items.OrderBy(i => i.Id, Json.Utf8Comparer.Instance))
        {
            sb.Append(item.Id).Append(item.Quantity.ToString(CultureInfo.InvariantCulture)).Append(item.UnitPrice.Decimal);
        }
        return sb.ToString();
    }

    private static (string Key, string Merchant) Credentials(DriverConfig config)
    {
        var key = config.Secret("secure_key");
        var merchant = config.Require("merchant_code");
        return (key, merchant);
    }

    private static Money? MajorOf(JsonNode? body, string key, string currency)
    {
        if (!Field(body, key, out var value))
        {
            return null;
        }
        try
        {
            return Currencies.FromJsonMajor(value, currency);
        }
        catch (EgypayException)
        {
            return null;
        }
    }

    private static string FawryReference(PaymentRef payment, string message) =>
        payment.TransactionId ?? payment.ProviderReference ?? throw Errors.InvalidRequest(message);

    private static OperationStatus Succeeded(JsonNode? body)
    {
        var code = Json.Text(body, "/statusCode");
        return code is not null && code != "200" ? OperationStatus.Failed : OperationStatus.Succeeded;
    }

    /// <summary>The payment-id query parameter of a checkout link.</summary>
    private static string? PaymentIdOf(string link)
    {
        var hash = link.IndexOf('#', StringComparison.Ordinal);
        var withoutFragment = hash == -1 ? link : link[..hash];
        var q = withoutFragment.IndexOf('?', StringComparison.Ordinal);
        if (q == -1)
        {
            return null;
        }
        foreach (var p in Form.Parse(withoutFragment[(q + 1)..]))
        {
            if (p.Name == "payment-id")
            {
                return p.Value;
            }
        }
        return null;
    }

    public override ConfigKeys ConfigKeys => new(
        ["secure_key"],
        ["merchant_code", "base_url", "checkout_base_url", "charge_path", "checkout_init_path"],
        ["secure_key", "merchant_code"]);

    public override Capabilities Capabilities => new()
    {
        Operations = [Operation.Checkout, Operation.Inquire, Operation.Refund, Operation.Cancel, Operation.Webhook],
        Methods = [MethodKind.FawryReference, MethodKind.Card, MethodKind.Wallet, MethodKind.Bnpl],
        SignatureCoversOutcome = true,
        SignedTimestamp = false,
        PartialRefunds = true,
        Currencies = CurrencyFacts.Of(),
    };

    /// <summary>
    /// Charges a reference code, wallet or valU payment through the server API, or opens the hosted
    /// checkout for everything else.
    /// </summary>
    public override async Task<Checkout> CheckoutAsync(Ctx ctx, DriverConfig config, CheckoutRequest request)
    {
        var (key, merchant) = Credentials(config);
        var profile = request.Customer.Id ?? "";
        var items = request.ItemsOrTotal();
        var http = new ProviderHttp(config);
        long? expiry = null;
        if (request.ExpiresIn is { } seconds)
        {
            expiry = unchecked(ctx.Now().ToUnixTimeMilliseconds() + (seconds * 1000));
        }

        var method = "";
        var primary = request.PrimaryMethod;
        if (primary is not null)
        {
            if (primary.Type == MethodKind.FawryReference)
            {
                method = "PAYATFAWRY";
            }
            else if (primary.Type == MethodKind.Wallet)
            {
                method = "MWALLET";
            }
            else if (primary.Type == MethodKind.Bnpl && primary.Provider == "valu")
            {
                method = "VALU";
            }
        }

        if (method.Length > 0)
        {
            var amount = request.Amount.Decimal;
            var extra = "";
            if (method == "MWALLET")
            {
                if (request.OptionString("wallet_phone") is { } phone)
                {
                    extra = phone;
                }
                else if (request.Customer.Phone.Length > 0)
                {
                    extra = request.Customer.Phone;
                }
                else
                {
                    throw Errors.InvalidRequest("a Fawry wallet payment needs the customer's phone");
                }
            }
            else if (method == "VALU")
            {
                extra = request.OptionString("valu_customer_code")
                    ?? throw Errors.InvalidRequest("a Fawry valU payment needs the `valu_customer_code` option");
            }
            var sig = Sign([merchant, request.Reference, profile, method, amount, extra], key);
            var body = new JsonObject
            {
                ["merchantCode"] = merchant,
                ["merchantRefNum"] = request.Reference,
                ["customerProfileId"] = profile,
                ["customerName"] = request.Customer.FullName,
                ["customerMobile"] = request.Customer.Phone,
                ["customerEmail"] = request.Customer.Email,
                ["paymentMethod"] = method,
                ["amount"] = amount,
                ["currencyCode"] = request.Amount.Currency,
                ["language"] = Language(request.Language),
                ["description"] = request.DescriptionOr(request.Reference),
                ["chargeItems"] = ChargeItems(items),
                ["signature"] = sig,
            };
            if (method == "MWALLET")
            {
                body["debitMobileWalletNo"] = extra;
            }
            else if (method == "VALU")
            {
                body["valuCustomerCode"] = extra;
            }
            if (expiry is { } e)
            {
                body["paymentExpiry"] = e;
            }
            if (request.WebhookUrl is { } webhook)
            {
                body["orderWebHookUrl"] = webhook;
            }
            var path = config.GetOr("charge_path", "/ECommerceWeb/Fawry/payments/charge");
            var response = http.Ensure(await http.PostJsonAsync(ctx, Base(config) + path, [], body), ErrorFields);
            var code = Json.Text(response.Body, "/statusCode");
            if (code is not null && code != "200")
            {
                throw http.ProviderError(response, ErrorFields);
            }
            var referenceNumber = Json.Text(response.Body, "/referenceNumber");
            CheckoutAction action;
            if (method == "PAYATFAWRY")
            {
                if (referenceNumber is null)
                {
                    throw Errors.Decode(config.Name, "the charge has no referenceNumber");
                }
                action = new CheckoutAction.ReferenceCode(
                    referenceNumber, "fawry", Json.FirstText(response.Body, "/expirationTime", "/paymentExpiry"), null);
            }
            else if (method == "MWALLET")
            {
                string? qr = null;
                if (Json.Text(response.Body, "/walletQr") is { } t)
                {
                    qr = t.StartsWith("data:", StringComparison.Ordinal) ? t : "data:image/png;base64," + t;
                }
                action = new CheckoutAction.AwaitApproval("wallet", qr);
            }
            else
            {
                action = new CheckoutAction.AwaitApproval("valu", null);
            }
            return new Checkout
            {
                Provider = config.Name,
                Reference = request.Reference,
                ProviderReference = referenceNumber,
                Status = method == "PAYATFAWRY" ? PaymentStatus.Pending : PaymentStatus.RequiresAction,
                Action = action,
                Amount = request.Amount,
                RawRequest = http.Redact(body),
                RawResponse = http.Redact(response.Body),
            };
        }

        // Hosted checkout: cards, and every method the merchant enabled.
        var returnUrl = request.ReturnUrl ?? throw Errors.InvalidRequest("the Fawry hosted checkout needs a return URL");
        var signature = Digests.Sha256Hex(CheckoutString(merchant, request.Reference, profile, returnUrl, items) + key);
        var hosted = new JsonObject
        {
            ["merchantCode"] = merchant,
            ["merchantRefNum"] = request.Reference,
            ["customerMobile"] = request.Customer.Phone,
            ["customerEmail"] = request.Customer.Email,
            ["customerName"] = request.Customer.FullName,
            ["customerProfileId"] = profile,
            ["language"] = Language(request.Language),
            ["chargeItems"] = ChargeItems(items),
            ["returnUrl"] = returnUrl,
            ["authCaptureModePayment"] = false,
            ["signature"] = signature,
        };
        if (primary is not null && (primary.Type == MethodKind.Card || primary.Type == MethodKind.Meeza))
        {
            hosted["paymentMethod"] = "CARD";
        }
        if (expiry is { } exp)
        {
            hosted["paymentExpiry"] = exp;
        }
        if (request.WebhookUrl is { } hook)
        {
            hosted["orderWebHookUrl"] = hook;
        }
        var initPath = config.GetOr("checkout_init_path", "/fawrypay-api/api/payments/init");
        var init = http.Ensure(await http.PostJsonAsync(ctx, CheckoutBase(config) + initPath, [], hosted), ErrorFields);
        var v = init.Body;
        var answer = Json.Kind(v) switch
        {
            JsonValueKind.String => Json.AsString(v)!.Trim().Trim('"'),
            JsonValueKind.Number => Json.NumberText(Json.NumberSource(v)!),
            _ => Json.FirstText(v, "/paymentId", "/payment-id", "/url") ?? "",
        };
        if (answer.Length == 0)
        {
            throw Errors.Decode(config.Name, "the checkout init response has no payment id");
        }
        string link;
        string? paymentId;
        if (answer.StartsWith("http", StringComparison.Ordinal))
        {
            link = answer;
            paymentId = PaymentIdOf(answer);
        }
        else
        {
            link = $"{CheckoutBase(config)}/atfawry/plugin/?payment-id={answer}&locale={request.Language}&mode=SEPARATED";
            paymentId = answer;
        }
        return new Checkout
        {
            Provider = config.Name,
            Reference = request.Reference,
            ProviderReference = paymentId,
            Status = PaymentStatus.Pending,
            Action = new CheckoutAction.Redirect(link),
            Amount = request.Amount,
            RawRequest = http.Redact(hosted),
            RawResponse = http.Redact(init.Body),
        };
    }

    /// <summary>Reads the payment with status v2.</summary>
    public override async Task<Inquiry> InquireAsync(Ctx ctx, DriverConfig config, PaymentRef payment)
    {
        var (key, merchant) = Credentials(config);
        var sig = Sign([merchant, payment.Reference], key);
        var http = new ProviderHttp(config);
        var response = http.Ensure(
            await http.GetAsync(ctx, Base(config) + "/ECommerceWeb/Fawry/payments/status/v2", [],
            [
                new QueryPair("merchantCode", merchant),
                new QueryPair("merchantRefNumber", payment.Reference),
                new QueryPair("signature", sig),
            ]),
            ErrorFields);
        var body = response.Body;
        var rawStatus = Json.Text(body, "/orderStatus") ?? "UNKNOWN";
        return new Inquiry
        {
            Status = StatusOf(rawStatus),
            RawStatus = rawStatus,
            Reference = Json.Text(body, "/merchantRefNumber") ?? payment.Reference,
            ProviderReference = Json.Text(body, "/fawryRefNumber"),
            TransactionId = Json.Text(body, "/fawryRefNumber"),
            Amount = MajorOf(body, "orderAmount", payment.Amount.Currency),
            Refunded = MajorOf(body, "refundedAmount", payment.Amount.Currency),
            Method = Json.Text(body, "/paymentMethod") is { } m ? MethodOf(m) : null,
            Raw = http.Redact(body),
        };
    }

    /// <summary>Refunds part or all of a paid reference.</summary>
    public override async Task<OperationResult> RefundAsync(Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request)
    {
        var (key, merchant) = Credentials(config);
        var referenceNumber = FawryReference(payment, "a Fawry refund needs the Fawry reference number");
        var amount = request.Amount.Decimal;
        var reason = request.Reason ?? "";
        var body = new JsonObject
        {
            ["merchantCode"] = merchant,
            ["referenceNumber"] = referenceNumber,
            ["refundAmount"] = amount,
            ["reason"] = reason,
            ["signature"] = Sign([merchant, referenceNumber, amount, reason], key),
        };
        var http = new ProviderHttp(config);
        var response = http.Ensure(
            await http.PostJsonAsync(ctx, Base(config) + "/ECommerceWeb/Fawry/payments/refund", [], body),
            ErrorFields);
        return new OperationResult { Status = Succeeded(response.Body), ProviderId = referenceNumber, Amount = request.Amount, Raw = http.Redact(response.Body) };
    }

    /// <summary>Cancels an unpaid reference.</summary>
    public override async Task<OperationResult> CancelAsync(Ctx ctx, DriverConfig config, PaymentRef payment)
    {
        var (key, merchant) = Credentials(config);
        var order = FawryReference(payment, "cancelling needs the Fawry reference number");
        const string lang = "ar-eg";
        var body = new JsonObject
        {
            ["merchantAccount"] = merchant,
            ["orderRefNo"] = order,
            ["lang"] = lang,
            ["signature"] = Sign([merchant, order, lang], key),
        };
        var http = new ProviderHttp(config);
        var response = http.Ensure(
            await http.PostJsonAsync(ctx, Base(config) + "/ECommerceWeb/api/orders/cancel-unpaid-order", [], body),
            ErrorFields);
        return new OperationResult { Status = Succeeded(response.Body), ProviderId = order, Amount = payment.Amount, Raw = http.Redact(response.Body) };
    }

    /// <summary>Verifies and reads a V2 server notification.</summary>
    public override Task<WebhookEvent> ParseWebhookAsync(Ctx ctx, DriverConfig config, IncomingRequest request)
    {
        try
        {
            return Task.FromResult(ParseWebhook(config, request));
        }
        catch (EgypayException error)
        {
            return Task.FromException<WebhookEvent>(error);
        }
    }

    private static WebhookEvent ParseWebhook(DriverConfig config, IncomingRequest request)
    {
        var key = config.Secret("secure_key");
        var payload = request.Json(config.Name);
        var received = Json.Text(payload, "/messageSignature") ?? throw Errors.MissingSignature(config.Name);
        var expected = Digests.Sha256Hex(NotificationString(payload) + key);
        if (!Digests.HexEq(expected, received))
        {
            throw Errors.InvalidSignature(config.Name);
        }
        var rawStatus = TextOr(payload, "/orderStatus");
        var status = StatusOf(rawStatus);
        var fawryRef = TextOr(payload, "/fawryRefNumber");
        var providerReference = fawryRef.Length == 0 ? null : fawryRef;
        return new WebhookEvent
        {
            Provider = config.Name,
            Status = status,
            RawStatus = rawStatus,
            EventKey = fawryRef + ":" + FawryText.AsciiUpper(rawStatus),
            Kind = status is PaymentStatus.Refunded or PaymentStatus.PartiallyRefunded ? WebhookKind.Refund : WebhookKind.Payment,
            Reference = Json.Text(payload, "/merchantRefNumber"),
            ProviderReference = providerReference,
            TransactionId = providerReference,
            Amount = MajorOf(payload, "orderAmount", "EGP"),
            Method = Json.Text(payload, "/paymentMethod") is { } m ? MethodOf(m) : null,
            Raw = Redact.Value(payload, config.SecretValues()),
        };
    }

    /// <summary>Reads a browser return (Fawry doesn't sign returns).</summary>
    public override Task<ReturnOutcome> VerifyReturnAsync(Ctx ctx, DriverConfig config, IncomingRequest request)
    {
        var fields = request.Fields();
        return Task.FromResult(new ReturnOutcome
        {
            Reference = fields.TryGetValue("merchantRefNumber", out var r) ? r : fields.TryGetValue("merchantRefNum", out var r2) ? r2 : null,
            ProviderReference = fields.TryGetValue("referenceNumber", out var p) ? p : null,
            Verified = false,
        });
    }
}

/// <summary>ASCII-only case folding, as Fawry compares.</summary>
internal static class FawryText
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
}
