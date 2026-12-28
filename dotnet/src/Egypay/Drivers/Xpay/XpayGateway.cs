using System.Globalization;
using System.Numerics;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using Egypay.Gateway;
using Egypay.Signature;

namespace Egypay.Drivers;

/// <summary>An <c>XPay-Signature</c> header's timestamp and <c>v1</c> signatures.</summary>
public sealed record XpaySignatureHeader(string Timestamp, IReadOnlyList<string> Signatures);

/// <summary>
/// XPay (xpay.app): hosted Checkout Sessions (cards, ValU, Fawry reference, Apple Pay), session
/// inquiry, refunds, cancelling an uncaptured payment, and <c>XPay-Signature</c> webhooks.
/// </summary>
/// <remarks>
/// Credentials: <c>secret_key</c> (sent as <c>Authorization: Bearer</c>) and <c>webhook_secret</c>
/// (the endpoint's signing secret). Options: <c>base_url</c>, <c>api_version</c> (the
/// <c>X-API-Version</c> header), <c>webhook_tolerance</c> (seconds a webhook's signed timestamp may
/// be off, <c>0</c> turns the check off). The signature covers the whole raw body and a timestamp,
/// so a verified <c>checkout.session.*</c> event settles the payment directly. Amounts are in minor units.
/// </remarks>
public sealed class XpayGateway : GatewayBase
{
    /// <summary>The webhook signature header: <c>t=&lt;unix seconds&gt;,v1=&lt;hex&gt;</c>.</summary>
    public const string SignatureHeader = "xpay-signature";

    /// <summary>The API version the driver is written against (sent as <c>X-API-Version</c>).</summary>
    public const string ApiVersion = "2026-12-10";

    /// <summary>The replay window XPay's webhook docs ask receivers to enforce, in seconds.</summary>
    public const long DefaultTolerance = 300;

    /// <summary>The query parameter added to the return URL (XPay fills in <c>{CHECKOUT_SESSION_ID}</c>).</summary>
    public const string ReturnSessionParam = "session_id";

    private const string Host = "https://api.xpay.app";

    public XpayGateway()
        : base("xpay")
    {
    }

    /// <summary>The bytes a webhook is signed over: <c>"{t}.{raw body}"</c>.</summary>
    public static byte[] SignedPayload(string timestamp, byte[] body) => [.. Encoding.UTF8.GetBytes(timestamp + "."), .. body];

    /// <summary>The <c>XPay-Signature</c> header for a body signed at a timestamp with a secret.</summary>
    public static string SignatureHeaderFor(string secret, long timestamp, byte[] body)
    {
        var t = timestamp.ToString(CultureInfo.InvariantCulture);
        return "t=" + t + ",v1=" + Digests.HmacSha256Hex(Encoding.UTF8.GetBytes(secret), SignedPayload(t, body));
    }

    /// <summary>
    /// An <c>XPay-Signature</c> header's timestamp and <c>v1</c> signatures (several during a secret
    /// rotation); null when either part is missing or the timestamp isn't digits.
    /// </summary>
    public static XpaySignatureHeader? ParseSignatureHeader(string header)
    {
        var timestamp = "";
        var found = false;
        var signatures = new List<string>();
        foreach (var part in header.Split(','))
        {
            var trimmed = part.Trim();
            var eq = trimmed.IndexOf('=', StringComparison.Ordinal);
            if (eq == -1)
            {
                continue;
            }
            var key = trimmed[..eq];
            var value = trimmed[(eq + 1)..];
            if (key == "t" && value.Length > 0 && value.All(char.IsAsciiDigit))
            {
                timestamp = value;
                found = true;
            }
            else if (key == "v1" && value.Length > 0)
            {
                signatures.Add(value.ToLowerInvariant());
            }
        }
        if (!found || signatures.Count == 0)
        {
            return null;
        }
        return new XpaySignatureHeader(timestamp, signatures);
    }

    /// <summary>The XPay <c>paymentMethodTypes</c> value of a method (invalid_request when XPay doesn't offer it).</summary>
    public static string MethodType(PaymentMethod method)
    {
        switch (method.Type)
        {
            case MethodKind.Card:
                return "card";
            case MethodKind.FawryReference:
                return "fawry";
            case MethodKind.Bnpl when method.Provider is "valu" or "any":
                return "valu";
            case MethodKind.ApplePay:
                return "apple_pay";
            case MethodKind.Other:
                return method.Value ?? "";
        }
        throw Errors.InvalidRequest($"XPay checkout sessions don't offer {method} (card, fawry, valu, apple_pay)");
    }

    /// <summary>
    /// A Checkout Session's status: <c>paymentStatus</c> says whether the money arrived, <c>status</c>
    /// whether the customer is done (<c>complete</c> + <c>unpaid</c> is a Fawry reference still to be paid).
    /// </summary>
    public static PaymentStatus SessionStatus(string status, string paymentStatus)
    {
        if (paymentStatus.ToLowerInvariant() == "paid")
        {
            return PaymentStatus.Paid;
        }
        if (status.ToLowerInvariant() == "expired")
        {
            return PaymentStatus.Expired;
        }
        return PaymentStatus.Pending;
    }

    public override ConfigKeys ConfigKeys { get; } =
        new(["secret_key", "webhook_secret"], ["base_url", "api_version", "webhook_tolerance"], ["secret_key", "webhook_secret"]);

    public override Capabilities Capabilities { get; } = new()
    {
        Operations = [Operation.Checkout, Operation.Inquire, Operation.Refund, Operation.Void, Operation.Webhook],
        Methods = [MethodKind.Card, MethodKind.FawryReference, MethodKind.Bnpl, MethodKind.ApplePay],
        SignatureCoversOutcome = true,
        SignedTimestamp = true,
        PartialRefunds = true,
        Currencies = CurrencyFacts.Of(),
    };

    private static string Base(DriverConfig config) => config.BaseUrl(Host, Host);

    private static List<Header> Headers(DriverConfig config)
    {
        var key = config.Secret("secret_key");
        return
        [
            new Header("Authorization", "Bearer " + key),
            new Header("X-API-Version", config.GetOr("api_version", ApiVersion)),
        ];
    }

    private static PaymentMethod MethodOf(string value)
    {
        var lower = value.ToLowerInvariant();
        return lower switch
        {
            "card" => PaymentMethod.Card,
            "fawry" => PaymentMethod.Simple(MethodKind.FawryReference),
            "valu" => PaymentMethod.Bnpl("valu"),
            "apple_pay" => PaymentMethod.Simple(MethodKind.ApplePay),
            _ => PaymentMethod.Other(lower),
        };
    }

    private static string TextOr(JsonNode? value, string path) => Json.Text(value, path) ?? "";

    /// <summary>An integer JSON number at a pointer.</summary>
    private static long? Integer(JsonNode? value, string path)
    {
        var v = Json.At(value, path);
        if (Json.Kind(v) != JsonValueKind.Number)
        {
            return null;
        }
        var text = Json.NumberSource(v)!;
        if (!Json.IsIntegerText(text))
        {
            return null;
        }
        return long.TryParse(text, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var n) ? n : null;
    }

    /// <summary>
    /// The status a session reports once its payment intent and latest charge are read: a
    /// <c>requires_capture</c> intent is authorised, a <c>canceled</c> one cancelled, and refunds come
    /// from the charge's <c>amountRefunded</c>.
    /// </summary>
    private static PaymentStatus SettledStatus(JsonNode? session)
    {
        var status = SessionStatus(TextOr(session, "/status"), TextOr(session, "/paymentStatus"));
        var intent = Json.At(session, "/paymentIntent");
        switch (TextOr(intent, "/status").ToLowerInvariant())
        {
            // `2026-06-01` writes `UNCAPTURED`.
            case "requires_capture":
            case "uncaptured":
                if (status != PaymentStatus.Paid)
                {
                    status = PaymentStatus.Authorized;
                }
                break;
            case "canceled":
            case "cancelled":
                if (status != PaymentStatus.Paid)
                {
                    status = PaymentStatus.Cancelled;
                }
                break;
        }
        if (status == PaymentStatus.Paid)
        {
            var charge = Json.At(intent, "/latestCharge");
            var amount = Integer(charge, "/amount") ?? 0;
            var refunded = Integer(charge, "/amountRefunded") ?? 0;
            if (refunded > 0)
            {
                status = amount > 0 && refunded >= amount ? PaymentStatus.Refunded : PaymentStatus.PartiallyRefunded;
            }
        }
        return status;
    }

    private static string CurrencyOf(JsonNode? value, string fallback)
    {
        if (Json.Text(value, "/currency") is { } code)
        {
            try
            {
                return Currencies.Parse(code);
            }
            catch (EgypayException)
            {
                // fall back
            }
        }
        return fallback;
    }

    /// <summary>What the customer paid for the goods: <c>amountTotal</c> less a passed-through platform fee.</summary>
    private static Money? SessionAmount(JsonNode? session, string fallback)
    {
        if (Integer(session, "/amountTotal") is not { } total)
        {
            return null;
        }
        var fee = Integer(session, "/totalDetails/amountPlatformFee") ?? 0;
        return new Money(unchecked(total - fee), CurrencyOf(session, fallback));
    }

    private static PaymentMethod? SessionMethod(JsonNode? session)
    {
        var kind = Json.FirstText(session, "/paymentIntent/paymentMethod/type", "/paymentIntent/latestCharge/paymentMethodDetails/type");
        return kind is null ? null : MethodOf(kind);
    }

    private static (string Code, string Message) ErrorFields(JsonNode? body) =>
        (Json.FirstText(body, "/error/code", "/error/type") ?? "", Json.FirstText(body, "/error/message", "/message") ?? "");

    private static string ReturnUrlWithSession(string url)
    {
        var separator = url.Contains('?', StringComparison.Ordinal) ? "&" : "?";
        return url + separator + ReturnSessionParam + "={CHECKOUT_SESSION_ID}";
    }

    private static BigInteger Tolerance(DriverConfig config)
    {
        if (config.Get("webhook_tolerance") is { } v)
        {
            var t = v.Trim();
            var digits = t.StartsWith('+') ? t[1..] : t;
            if (digits.Length > 0 && digits.All(char.IsAsciiDigit))
            {
                var n = BigInteger.Parse(digits, NumberStyles.None, CultureInfo.InvariantCulture);
                if (n <= ulong.MaxValue)
                {
                    return n;
                }
            }
        }
        return DefaultTolerance;
    }

    private static string Truncate(string s, int n) => string.Concat(s.EnumerateRunes().Take(n).Select(r => r.ToString()));

    public override async Task<Checkout> CheckoutAsync(Ctx ctx, DriverConfig config, CheckoutRequest request)
    {
        var headers = Headers(config);
        var currency = request.Amount.Currency;
        var types = new List<string>();
        foreach (var method in request.Methods)
        {
            var kind = MethodType(method);
            if (!types.Contains(kind))
            {
                types.Add(kind);
            }
        }
        var metadata = new JsonObject();
        foreach (var (k, v) in request.Metadata)
        {
            metadata[k] = v?.DeepClone();
        }
        metadata["reference"] = request.Reference;
        var afterCompletion = new JsonObject { ["type"] = "hosted_confirmation" };
        if (request.ReturnUrl is not null)
        {
            afterCompletion = new JsonObject
            {
                ["type"] = "redirect",
                ["redirect"] = new JsonObject { ["url"] = ReturnUrlWithSession(request.ReturnUrl) },
            };
        }
        var customer = request.Customer;
        var details = new JsonObject();
        var name = customer.FullName;
        if (name.Trim().Length > 0)
        {
            details["name"] = name;
        }
        if (customer.Email.Length > 0)
        {
            details["email"] = customer.Email;
        }
        if (customer.Phone.Length > 0)
        {
            details["phone"] = customer.Phone;
        }
        var lineItems = Json.Array(request.ItemsOrTotal().Select(item => (JsonNode?)new JsonObject
        {
            ["quantity"] = item.Quantity,
            ["priceData"] = new JsonObject
            {
                ["currency"] = currency,
                ["unitAmount"] = item.UnitPrice.Minor,
                ["productData"] = new JsonObject { ["name"] = Truncate(item.Name, 255) },
            },
        }));
        var body = new JsonObject
        {
            ["mode"] = "payment",
            ["uiMode"] = "hosted",
            ["currency"] = currency,
            ["lineItems"] = lineItems,
            ["afterCompletion"] = afterCompletion,
            ["locale"] = request.Language == "ar" ? "ar" : "en",
            ["metadata"] = metadata,
        };
        if (details.Count > 0)
        {
            body["customerDetails"] = details;
        }
        if (customer.Id is not null)
        {
            body["externalCustomerId"] = customer.Id;
        }
        if (types.Count > 0)
        {
            body["paymentMethodTypes"] = Json.StringArray(types);
        }
        if (request.ExpiresIn is { } expiresIn)
        {
            // XPay's minimum is 30 minutes (ceiling of the seconds in minutes).
            var minutes = expiresIn / 60 + (expiresIn % 60 > 0 ? 1 : 0);
            body["expiresAfterMinutes"] = Math.Max(minutes, 30);
        }
        if (request.IdempotencyKey is not null)
        {
            headers.Add(new Header("Idempotency-Key", request.IdempotencyKey));
        }
        var http = new ProviderHttp(config);
        var response = http.Ensure(await http.PostJsonAsync(ctx, Base(config) + "/checkout/sessions", headers, body), ErrorFields);
        var session = Json.Text(response.Body, "/id") ?? throw Errors.Decode(config.Name, "the session has no id");
        var url = Json.Text(response.Body, "/url") ?? throw Errors.Decode(config.Name, "the session has no url");
        return new Checkout
        {
            Provider = config.Name,
            Reference = request.Reference,
            ProviderReference = session,
            Status = PaymentStatus.Pending,
            Action = new CheckoutAction.Redirect(url),
            Amount = request.Amount,
            RawRequest = http.Redact(body),
            RawResponse = http.Redact(response.Body),
        };
    }

    public override async Task<Inquiry> InquireAsync(Ctx ctx, DriverConfig config, PaymentRef payment)
    {
        var sessionId = payment.RequireProviderReference(config.Name);
        var headers = Headers(config);
        var http = new ProviderHttp(config);
        var response = http.Ensure(await http.GetAsync(ctx, Base(config) + "/checkout/sessions/" + sessionId, headers), ErrorFields);
        var session = response.Body;
        return new Inquiry
        {
            Status = SettledStatus(session),
            RawStatus = TextOr(session, "/status") + ":" + TextOr(session, "/paymentStatus"),
            Reference = Json.Text(session, "/metadata/reference") ?? payment.Reference,
            ProviderReference = sessionId,
            TransactionId = Json.FirstText(session, "/paymentIntentId", "/paymentIntent/id"),
            Amount = SessionAmount(session, payment.Amount.Currency),
            Method = SessionMethod(session),
            Raw = http.Redact(response.Body),
        };
    }

    public override async Task<OperationResult> RefundAsync(Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request)
    {
        var intent = payment.RequireTransactionId(config.Name);
        var body = new JsonObject
        {
            ["paymentIntentId"] = intent,
            ["amount"] = request.Amount.Minor,
            ["reason"] = "requested_by_customer",
            ["metadata"] = new JsonObject { ["reference"] = payment.Reference, ["refund"] = request.RefundReference },
        };
        if (request.Reason is not null)
        {
            body["description"] = Truncate(request.Reason, 500);
        }
        var headers = Headers(config);
        headers.Add(new Header("Idempotency-Key", request.RefundReference));
        var http = new ProviderHttp(config);
        var response = http.Ensure(await http.PostJsonAsync(ctx, Base(config) + "/refunds", headers, body), ErrorFields);
        var status = TextOr(response.Body, "/status").ToLowerInvariant() switch
        {
            "succeeded" => OperationStatus.Succeeded,
            "failed" or "canceled" or "cancelled" => OperationStatus.Failed,
            _ => OperationStatus.Pending,
        };
        return new OperationResult
        {
            Status = status,
            ProviderId = Json.Text(response.Body, "/id"),
            Amount = request.Amount,
            Raw = http.Redact(response.Body),
        };
    }

    public override async Task<OperationResult> VoidAsync(Ctx ctx, DriverConfig config, PaymentRef payment)
    {
        var intent = payment.RequireTransactionId(config.Name);
        var headers = Headers(config);
        var http = new ProviderHttp(config);
        var body = new JsonObject { ["cancellationReason"] = "requested_by_customer" };
        var response = http.Ensure(
            await http.PostJsonAsync(ctx, Base(config) + "/payment-intents/" + intent + "/cancel", headers, body), ErrorFields);
        var status = TextOr(response.Body, "/status").ToLowerInvariant() switch
        {
            "canceled" or "cancelled" => OperationStatus.Succeeded,
            "processing" => OperationStatus.Pending,
            _ => OperationStatus.Failed,
        };
        return new OperationResult
        {
            Status = status,
            ProviderId = Json.Text(response.Body, "/id"),
            Amount = payment.Amount,
            Raw = http.Redact(response.Body),
        };
    }

    public override Task<WebhookEvent> ParseWebhookAsync(Ctx ctx, DriverConfig config, IncomingRequest request)
    {
        var secret = config.Secret("webhook_secret");
        var header = request.Header(SignatureHeader);
        if (header is null || header.Trim().Length == 0)
        {
            throw Errors.MissingSignature(config.Name);
        }
        var parsedHeader = ParseSignatureHeader(header) ?? throw Errors.InvalidSignature(config.Name);
        var expected = Digests.HmacSha256Hex(Encoding.UTF8.GetBytes(secret), SignedPayload(parsedHeader.Timestamp, request.Body));
        if (!parsedHeader.Signatures.Any(candidate => Digests.HexEq(expected, candidate)))
        {
            throw Errors.InvalidSignature(config.Name);
        }
        var signedAtBig = BigInteger.Parse(parsedHeader.Timestamp, NumberStyles.None, CultureInfo.InvariantCulture);
        if (signedAtBig > long.MaxValue)
        {
            throw Errors.InvalidSignature(config.Name);
        }
        var signedAt = (long)signedAtBig;
        var window = Tolerance(config);
        if (window > 0)
        {
            var current = new BigInteger(ctx.UnixNow());
            var diff = BigInteger.Abs(current - signedAtBig);
            if (diff > window)
            {
                throw Errors.StaleCallback(config.Driver);
            }
        }

        var payload = request.Json(config.Name);
        var id = TextOr(payload, "/id");
        var kindName = TextOr(payload, "/type");
        var obj = Json.At(payload, "/data/object");
        const string fallback = "EGP";
        var kind = WebhookKind.Payment;
        var status = PaymentStatus.Pending;
        if (kindName is "checkout.session.completed" or "checkout.session.async_payment_succeeded")
        {
            status = SettledStatus(obj);
        }
        else if (kindName == "checkout.session.async_payment_failed")
        {
            status = PaymentStatus.Failed;
        }
        else if (kindName == "checkout.session.expired")
        {
            status = PaymentStatus.Expired;
        }
        else if (kindName == "payment_intent.canceled")
        {
            status = PaymentStatus.Cancelled;
        }
        else if (kindName == "charge.refunded")
        {
            var amount = Integer(obj, "/amount") ?? 0;
            var refunded = Integer(obj, "/amountRefunded") ?? 0;
            kind = WebhookKind.Refund;
            status = amount > 0 && refunded >= amount ? PaymentStatus.Refunded : PaymentStatus.PartiallyRefunded;
        }
        else if (kindName.StartsWith("refund.", StringComparison.Ordinal))
        {
            // A refund that failed or is still in flight leaves the payment as it was.
            kind = WebhookKind.Refund;
            status = PaymentStatus.Paid;
        }
        // Everything else (a failed attempt the customer may retry, customer and catalog events)
        // changes nothing.
        string? reference = null;
        string? providerReference = null;
        string? transactionId = null;
        Money? money = null;
        PaymentMethod? method = null;
        switch (TextOr(obj, "/object"))
        {
            case "checkout.session":
                reference = Json.Text(obj, "/metadata/reference");
                providerReference = Json.Text(obj, "/id");
                transactionId = Json.FirstText(obj, "/paymentIntentId", "/paymentIntent/id");
                money = SessionAmount(obj, fallback);
                method = SessionMethod(obj);
                break;
            case "payment_intent":
                reference = Json.Text(obj, "/metadata/reference");
                providerReference = Json.Text(obj, "/checkoutSessionId");
                transactionId = Json.Text(obj, "/id");
                break;
            case "charge":
                transactionId = Json.Text(obj, "/paymentIntentId");
                if (kind == WebhookKind.Refund && Integer(obj, "/amountRefunded") is { } minor)
                {
                    money = new Money(minor, CurrencyOf(obj, fallback));
                }
                break;
            case "refund":
                transactionId = Json.Text(obj, "/paymentIntentId");
                break;
        }
        return Task.FromResult(new WebhookEvent
        {
            Provider = config.Name,
            Status = status,
            RawStatus = kindName,
            EventKey = id.Length > 0 ? id : kindName + ":" + signedAt.ToString(CultureInfo.InvariantCulture),
            Kind = kind,
            SignedAt = signedAt,
            Reference = reference,
            ProviderReference = providerReference,
            TransactionId = transactionId,
            Amount = money,
            Method = method,
            Raw = Redact.Value(payload, config.SecretValues()),
        });
    }

    /// <summary>XPay signs nothing on the return; it only says which session to ask about.</summary>
    public override Task<ReturnOutcome> VerifyReturnAsync(Ctx ctx, DriverConfig config, IncomingRequest request)
    {
        var fields = request.Fields();
        string? providerReference = null;
        if (fields.TryGetValue(ReturnSessionParam, out var id) && id.Length > 0 && !id.Contains('{', StringComparison.Ordinal))
        {
            providerReference = id;
        }
        return Task.FromResult(new ReturnOutcome { Reference = null, ProviderReference = providerReference, Verified = false });
    }
}
