using System.Globalization;
using System.Text;
using System.Text.Json.Nodes;
using Egypay.Gateway;
using Egypay.Signature;

namespace Egypay.Drivers;

/// <summary>
/// Geidea: Checkout v2 sessions (hosted page / JS SDK), order inquiry, refund, void, cancel and
/// signed callbacks.
/// </summary>
/// <remarks>
/// Credentials: <c>api_password</c>. Options: <c>public_key</c> (the merchant public key),
/// <c>base_url</c> (<c>https://api.merchant.geidea.net</c>; KSA and UAE have their own hosts),
/// <c>checkout_url</c>, <c>script_url</c>, <c>refund_path</c>.
///
/// Geidea has no separate sandbox host: test or live is decided by the credentials. The session
/// id is the checkout's provider reference; the order id arrives with the callback and becomes
/// the transaction id (inquiries, refunds and voids need it).
/// </remarks>
public sealed class GeideaGateway : GatewayBase
{
    private const string Api = "https://api.merchant.geidea.net";

    public GeideaGateway()
        : base("geidea")
    {
    }

    private static string Base(DriverConfig config) => config.BaseUrl(Api, Api);

    /// <summary>The timestamp format Geidea's samples send (<c>2/21/2024 5:16:48 AM</c>, UTC).</summary>
    public static string Timestamp(Ctx ctx)
    {
        var t = ctx.Now().ToUniversalTime();
        var hour = t.Hour;
        var h12 = hour % 12 == 0 ? 12 : hour % 12;
        static string Two(int n) => n.ToString("00", CultureInfo.InvariantCulture);
        return string.Create(
            CultureInfo.InvariantCulture,
            $"{t.Month}/{t.Day}/{t.Year} {h12}:{Two(t.Minute)}:{Two(t.Second)} {(hour < 12 ? "AM" : "PM")}");
    }

    /// <summary>A major-unit amount with exactly two decimals, as Geidea signs it.</summary>
    private static string TwoDp(JsonNode? value)
    {
        try
        {
            return Currencies.FromJsonMajor(value, "EGP").Decimal;
        }
        catch (EgypayException)
        {
            return Json.ValueText(value);
        }
    }

    /// <summary>
    /// The session request's signature:
    /// <c>base64(HMAC_SHA256(api_password, public_key + amount + currency + reference + timestamp))</c>.
    /// </summary>
    public static string SessionSignature(string apiPassword, string publicKey, string amount, string currency, string reference, string timestamp) =>
        Digests.HmacSha256Base64(apiPassword, publicKey + amount + currency + reference + timestamp);

    /// <summary>The string a callback is signed over (without the key).</summary>
    public static string CallbackString(string publicKey, JsonNode? order, string timestamp)
    {
        string Field(string key) => Json.TryPointer(order, "/" + key, out var f) ? Json.ValueText(f) : "";
        var amount = Json.TryPointer(order, "/amount", out var a) ? TwoDp(a) : "";
        return publicKey + amount + Field("currency") + Field("orderId") + Field("status") + Field("merchantReferenceId") + timestamp;
    }

    /// <summary>An order's <c>status</c> / <c>detailedStatus</c>, normalised (status, raw).</summary>
    public static (PaymentStatus Status, string Raw) StatusOf(JsonNode? order)
    {
        var status = Json.Text(order, "/status") ?? "";
        var detailed = Json.Text(order, "/detailedStatus") ?? "";
        var raw = detailed.Length > 0 ? status + "/" + detailed : status;
        var normalised = detailed.ToLowerInvariant() switch
        {
            "paid" or "captured" => status.Equals("success", StringComparison.OrdinalIgnoreCase) ? PaymentStatus.Paid : PaymentStatus.Pending,
            "authorized" => PaymentStatus.Authorized,
            "refunded" => PaymentStatus.Refunded,
            "partiallyrefunded" or "partially_refunded" => PaymentStatus.PartiallyRefunded,
            "voided" or "reversed" => PaymentStatus.Voided,
            "cancelled" or "canceled" => PaymentStatus.Cancelled,
            "expired" => PaymentStatus.Expired,
            "failed" or "declined" or "authenticationfailed" => PaymentStatus.Failed,
            _ => status.Equals("failed", StringComparison.OrdinalIgnoreCase) ? PaymentStatus.Failed : PaymentStatus.Pending,
        };
        return (normalised, raw);
    }

    private static PaymentMethod? MethodOf(JsonNode? order)
    {
        var kind = Json.FirstText(order, "/paymentMethod/type", "/transactions/0/paymentMethod/type", "/paymentMethod/brand");
        if (kind is null)
        {
            return null;
        }
        kind = kind.ToLowerInvariant();
        return kind switch
        {
            "card" or "visa" or "mastercard" => PaymentMethod.Card,
            "meeza" or "meezadigital" => PaymentMethod.Simple(MethodKind.Meeza),
            "valu" => PaymentMethod.Bnpl("valu"),
            "applepay" or "apple_pay" => PaymentMethod.Simple(MethodKind.ApplePay),
            "wallet" => PaymentMethod.Wallet("any"),
            _ => PaymentMethod.Other(kind),
        };
    }

    private static Money? MoneyOf(JsonNode? order)
    {
        var currency = "EGP";
        if (Json.Text(order, "/currency") is { } code)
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
        if (!Json.TryPointer(order, "/amount", out var v))
        {
            return null;
        }
        try
        {
            return Currencies.FromJsonMajor(v, currency);
        }
        catch (EgypayException)
        {
            return null;
        }
    }

    private static (string Code, string Message) ErrorFields(JsonNode? body)
    {
        var code = Json.FirstText(body, "/detailedResponseCode", "/responseCode") ?? "";
        var message = Json.FirstText(body, "/detailedResponseMessage", "/responseMessage", "/title") ?? "";
        return (code, message);
    }

    private static List<Header> Basic(DriverConfig config)
    {
        var publicKey = config.Require("public_key");
        var password = config.Secret("api_password");
        var token = Convert.ToBase64String(Encoding.UTF8.GetBytes(publicKey + ":" + password));
        return [new Header("Authorization", "Basic " + token)];
    }

    private static ProviderResponse EnsureOk(ProviderHttp http, ProviderResponse response)
    {
        http.Ensure(response, ErrorFields);
        var code = Json.Text(response.Body, "/responseCode");
        if (code is not null && code != "000")
        {
            throw http.ProviderError(response, ErrorFields);
        }
        return response;
    }

    /// <summary>A decimal amount as the JSON number Geidea is sent (parsed as a float: "100.00" is 100.0).</summary>
    private static JsonValue AmountNumber(string amount) => Json.Number(Json.NumberText(amount));

    private static async Task<OperationResult> OperateAsync(Ctx ctx, DriverConfig config, string path, JsonObject body, Money amount)
    {
        var headers = Basic(config);
        var http = new ProviderHttp(config);
        var response = EnsureOk(http, await http.PostJsonAsync(ctx, Base(config) + path, headers, body));
        return new OperationResult
        {
            Status = OperationStatus.Succeeded,
            ProviderId = Json.FirstText(response.Body, "/order/orderId", "/orderId"),
            Amount = amount,
            Raw = http.Redact(response.Body),
        };
    }

    public override ConfigKeys ConfigKeys { get; } = new(
        ["api_password"],
        ["public_key", "base_url", "checkout_url", "script_url", "refund_path"],
        ["api_password", "public_key"]);

    public override Capabilities Capabilities { get; } = new()
    {
        Operations = [Operation.Checkout, Operation.Inquire, Operation.Refund, Operation.Void, Operation.Cancel, Operation.Webhook, Operation.Return],
        Methods = ["card", "meeza", "bnpl", "bank_installments", "apple_pay"],
        // `detailedStatus`, which tells paid from authorised or refunded, is not signed.
        SignatureCoversOutcome = false,
        SignedTimestamp = false,
        PartialRefunds = true,
        Currencies = CurrencyFacts.Of(),
    };

    public override async Task<Checkout> CheckoutAsync(Ctx ctx, DriverConfig config, CheckoutRequest request)
    {
        var headers = Basic(config);
        var publicKey = config.Require("public_key");
        var password = config.Secret("api_password");
        var amount = request.Amount.Decimal;
        var currency = request.Amount.Currency;
        var ts = Timestamp(ctx);
        var sig = SessionSignature(password, publicKey, amount, currency, request.Reference, ts);
        var body = new JsonObject
        {
            ["amount"] = AmountNumber(amount),
            ["currency"] = currency,
            ["timestamp"] = ts,
            ["merchantReferenceId"] = request.Reference,
            ["signature"] = sig,
            ["paymentOperation"] = "Pay",
            ["language"] = request.Language,
        };
        if (request.WebhookUrl is not null)
        {
            body["callbackUrl"] = request.WebhookUrl;
        }
        if (request.ReturnUrl is not null)
        {
            body["returnUrl"] = request.ReturnUrl;
        }
        var customer = request.Customer;
        if (customer.Email.Length > 0 || customer.Phone.Length > 0)
        {
            body["customer"] = new JsonObject { ["email"] = customer.Email, ["phoneNumber"] = customer.Phone };
        }
        if (request.Metadata.Count > 0)
        {
            body["metadata"] = new JsonObject { ["custom"] = Json.Encode(request.Metadata) };
        }
        var http = new ProviderHttp(config);
        var response = EnsureOk(http, await http.PostJsonAsync(ctx, Base(config) + "/payment-intent/api/v2/direct/session", headers, body));
        var session = Json.Text(response.Body, "/session/id") ?? throw Errors.Decode(config.Name, "the session response has no session.id");
        var checkoutUrl = config.Get("checkout_url");
        var url = checkoutUrl is not null ? checkoutUrl + session : "https://www.merchant.geidea.net/hpp/checkout/?" + session;
        var script = config.GetOr("script_url", "https://www.merchant.geidea.net/hpp/geideaCheckout.min.js");
        return new Checkout
        {
            Provider = config.Name,
            Reference = request.Reference,
            ProviderReference = session,
            Status = PaymentStatus.Pending,
            Action = new CheckoutAction.HostedSession(session, url, script, null),
            Amount = request.Amount,
            RawRequest = http.Redact(body),
            RawResponse = http.Redact(response.Body),
        };
    }

    public override async Task<Inquiry> InquireAsync(Ctx ctx, DriverConfig config, PaymentRef payment)
    {
        var orderId = payment.RequireTransactionId(config.Name);
        var headers = Basic(config);
        var http = new ProviderHttp(config);
        var response = EnsureOk(http, await http.GetAsync(ctx, Base(config) + "/pgw/api/v1/direct/order/" + orderId, headers));
        var order = Json.TryPointer(response.Body, "/order", out var o) ? o : null;
        var (status, rawStatus) = StatusOf(order);
        Money? refunded = null;
        if (Json.TryPointer(order, "/totalRefundedAmount", out var r))
        {
            try
            {
                var m = Currencies.FromJsonMajor(r, payment.Amount.Currency);
                if (m.Minor > 0)
                {
                    refunded = m;
                }
            }
            catch (EgypayException)
            {
                // not an amount
            }
        }
        return new Inquiry
        {
            Status = status,
            RawStatus = rawStatus,
            Reference = Json.Text(order, "/merchantReferenceId") ?? payment.Reference,
            ProviderReference = payment.ProviderReference,
            TransactionId = Json.Text(order, "/orderId"),
            Amount = MoneyOf(order),
            Refunded = refunded,
            Method = MethodOf(order),
            Raw = http.Redact(response.Body),
        };
    }

    public override Task<OperationResult> RefundAsync(Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request)
    {
        var orderId = payment.RequireTransactionId(config.Name);
        var publicKey = config.Require("public_key");
        var password = config.Secret("api_password");
        var amount = request.Amount.Decimal;
        var ts = Timestamp(ctx);
        var sig = Digests.HmacSha256Base64(password, ts + publicKey + amount + orderId);
        var body = new JsonObject
        {
            ["orderId"] = orderId,
            ["refundAmount"] = AmountNumber(amount),
            ["timestamp"] = ts,
            ["signature"] = sig,
        };
        var path = config.GetOr("refund_path", "/pgw/api/v2/direct/refund");
        return OperateAsync(ctx, config, path, body, request.Amount);
    }

    public override Task<OperationResult> VoidAsync(Ctx ctx, DriverConfig config, PaymentRef payment)
    {
        var orderId = payment.RequireTransactionId(config.Name);
        // The documented void request has `orderId` (and an optional `callbackUrl`) only.
        return OperateAsync(ctx, config, "/pgw/api/v3/direct/void", new JsonObject { ["orderId"] = orderId }, payment.Amount);
    }

    public override Task<OperationResult> CancelAsync(Ctx ctx, DriverConfig config, PaymentRef payment)
    {
        var orderId = payment.RequireTransactionId(config.Name);
        // `reason` is one of the documented `CancelledByUser`, `TimedOut`, `TimedOutOn3DS`.
        return OperateAsync(
            ctx, config, "/pgw/api/v1/direct/cancel", new JsonObject { ["orderId"] = orderId, ["reason"] = "CancelledByUser" }, payment.Amount);
    }

    public override Task<WebhookEvent> ParseWebhookAsync(Ctx ctx, DriverConfig config, IncomingRequest request)
    {
        var password = config.Secret("api_password");
        var publicKey = config.Require("public_key");
        var payload = request.Json(config.Name);
        var received = Json.Text(payload, "/signature") ?? throw Errors.MissingSignature(config.Name);
        if (!Json.TryPointer(payload, "/order", out var order))
        {
            throw Errors.Decode(config.Name, "the callback has no `order`");
        }
        var ts = Json.FirstText(payload, "/timeStamp", "/timestamp") ?? "";
        var expected = Digests.HmacSha256Base64(password, CallbackString(publicKey, order, ts));
        if (!Digests.ExactEq(expected, received))
        {
            throw Errors.InvalidSignature(config.Name);
        }
        var (status, rawStatus) = StatusOf(order);
        var orderId = Json.Text(order, "/orderId") ?? "";
        var kind = WebhookKind.Payment;
        if (status is PaymentStatus.Refunded or PaymentStatus.PartiallyRefunded)
        {
            kind = WebhookKind.Refund;
        }
        else if (status == PaymentStatus.Voided)
        {
            kind = WebhookKind.Void;
        }
        var amount = MoneyOf(order);
        if (kind == WebhookKind.Refund && Json.TryPointer(order, "/totalRefundedAmount", out var v))
        {
            try
            {
                var m = Currencies.FromJsonMajor(v, amount?.Currency ?? "EGP");
                if (m.Minor > 0)
                {
                    amount = m;
                }
            }
            catch (EgypayException)
            {
                // not an amount
            }
        }
        return Task.FromResult(new WebhookEvent
        {
            Provider = config.Name,
            Status = status,
            RawStatus = rawStatus,
            EventKey = orderId + ":" + rawStatus,
            Kind = kind,
            Reference = Json.Text(order, "/merchantReferenceId"),
            TransactionId = orderId.Length == 0 ? null : orderId,
            Amount = amount,
            Method = MethodOf(order),
            Raw = Redact.Value(payload, config.SecretValues()),
        });
    }
}
