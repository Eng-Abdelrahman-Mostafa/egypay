using System.Text;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;
using Egypay.Drivers;
using Egypay.Gateway;
using Egypay.Signature;

namespace Egypay.Testing;

/// <summary>
/// Answers provider requests from recorded fixtures; any other request fails. Use it as the
/// transport of the context the payments run with (<see cref="Ctx.WithTransport"/>).
/// </summary>
public sealed class Provider : ITransport
{
    private readonly object _lock = new();
    private readonly List<(Regex Pattern, int Status, byte[] Body)> _responses = [];
    private readonly List<OutgoingRequest> _requests = [];

    /// <summary>Answer requests whose URL matches pattern (<c>*</c> is any run of characters) with body (status 200).</summary>
    public Provider Respond(string pattern, byte[] body) => RespondStatus(pattern, 200, body);

    /// <summary>Answer requests whose URL matches pattern with body (status 200).</summary>
    public Provider Respond(string pattern, string body) => RespondStatus(pattern, 200, Encoding.UTF8.GetBytes(body));

    /// <summary>Answer requests whose URL matches pattern with status and body.</summary>
    public Provider RespondStatus(string pattern, int status, byte[] body)
    {
        lock (_lock)
        {
            _responses.Add((UrlPattern(pattern), status, body));
        }
        return this;
    }

    /// <summary>Answer requests whose URL matches pattern with status and body.</summary>
    public Provider RespondStatus(string pattern, int status, string body) => RespondStatus(pattern, status, Encoding.UTF8.GetBytes(body));

    public Task<TransportResponse> SendAsync(Ctx ctx, OutgoingRequest request)
    {
        lock (_lock)
        {
            _requests.Add(request);
            foreach (var (pattern, status, body) in _responses)
            {
                if (pattern.IsMatch(request.Url))
                {
                    return Task.FromResult(new TransportResponse(status, body));
                }
            }
        }
        throw new TransportException("stray request to " + request.Url + " (no fixture answers it)");
    }

    /// <summary>Every request sent, in order.</summary>
    public IReadOnlyList<OutgoingRequest> Sent()
    {
        lock (_lock)
        {
            return [.. _requests];
        }
    }

    private static Regex UrlPattern(string pattern) =>
        new("^" + string.Join(".*", pattern.Split('*').Select(Regex.Escape)) + "$", RegexOptions.Singleline | RegexOptions.CultureInvariant);
}

/// <summary>Recorded provider fixtures, a transport that answers from them, and webhook signing for tests.</summary>
public static class Providers
{
    /// <summary>
    /// Each recorded provider fixture and the URL pattern it answers in <see cref="FakeProvider"/>
    /// (<c>*</c> is any run of characters); "" for fixtures answered by hand, such as webhook
    /// bodies. More specific patterns come first: the first matching pattern answers.
    /// </summary>
    public static readonly IReadOnlyList<(string Path, string Pattern)> Fixtures =
    [
        ("paymob/auth_tokens.json", "*/api/auth/tokens"),
        ("paymob/intention.json", "*/v1/intention/"),
        ("paymob/transaction_inquiry.json", "*/api/ecommerce/orders/transaction_inquiry"),
        ("paymob/orders.json", "*/api/ecommerce/orders"),
        ("paymob/payment_keys.json", "*/api/acceptance/payment_keys"),
        ("paymob/pay.json", "*/api/acceptance/payments/pay"),
        ("paymob/refund.json", "*/api/acceptance/void_refund/refund"),
        ("paymob/void.json", "*/api/acceptance/void_refund/void"),
        ("paymob/webhook_paid.json", ""),
        ("fawry/charge.json", "*/ECommerceWeb/Fawry/payments/charge"),
        ("fawry/status.json", "*/ECommerceWeb/Fawry/payments/status/v2*"),
        ("fawry/refund.json", "*/ECommerceWeb/Fawry/payments/refund"),
        ("fawry/cancel.json", "*/ECommerceWeb/api/orders/cancel-unpaid-order"),
        ("fawry/init.json", "*/fawrypay-api/api/payments/init"),
        ("fawry/webhook_paid.json", ""),
        ("kashier/session_payment.json", "*/v3/payment/sessions/*/payment"),
        ("kashier/session.json", "*/v3/payment/sessions"),
        ("kashier/refund.json", "*/v3/orders/*"),
        ("kashier/pay_with_token.json", "*/v3/orders"),
        ("kashier/transactions.json", "*/v2/aggregator/transactions*"),
        ("kashier/cards_customer.json", "*/v3/cards/customer*"),
        ("kashier/webhook_paid.json", ""),
        ("geidea/session.json", "*/payment-intent/api/v2/direct/session"),
        ("geidea/order.json", "*/pgw/api/v1/direct/order/*"),
        ("geidea/refund.json", "*/pgw/api/v2/direct/refund"),
        ("geidea/void.json", "*/pgw/api/v3/direct/void"),
        ("geidea/cancel.json", "*/pgw/api/v1/direct/cancel"),
        ("geidea/webhook_paid.json", ""),
        ("paysky/filter_transactions.json", "*/FilterTransactions*"),
        ("paysky/webhook_paid.json", ""),
        ("opay/create.json", "*/api/v1/international/cashier/create"),
        ("opay/status.json", "*/api/v1/international/cashier/status"),
        ("opay/refund.json", "*/api/v1/international/payment/refund/create"),
        ("opay/webhook_paid.json", ""),
        ("fawaterak/invoice_init_pay.json", "*/api/v2/invoiceInitPay"),
        ("fawaterak/invoice_data.json", "*/api/v2/getInvoiceData/*"),
        ("fawaterak/webhook_paid.json", ""),
        ("paytabs/request.json", "*/payment/request"),
        ("paytabs/query.json", "*/payment/query"),
        ("paytabs/follow_up.json", ""),
        ("paytabs/webhook_paid.json", ""),
        ("xpay/checkout_session_paid.json", "*/checkout/sessions/*"),
        ("xpay/checkout_session.json", "*/checkout/sessions"),
        ("xpay/refund.json", "*/refunds"),
        ("xpay/cancel.json", "*/payment-intents/*/cancel"),
        ("xpay/webhook_paid.json", ""),
        ("myfatoorah/payment.json", "*/v3/payments"),
        ("myfatoorah/invoice.json", "*/v3/invoices/*"),
        ("myfatoorah/refund.json", "*/v3/refunds"),
        ("myfatoorah/initiate_payment.json", "*/v2/InitiatePayment"),
        ("myfatoorah/refund_status.json", "*/v2/GetRefundStatus"),
        ("myfatoorah/webhook_paid.json", ""),
        ("myfatoorah/webhook_refund.json", ""),
        ("stripe/payment_intent_cancel.json", "*/v1/payment_intents/*/cancel"),
        ("stripe/payment_intent.json", "*/v1/payment_intents"),
        ("stripe/checkout_session_paid.json", "*/v1/checkout/sessions/*"),
        ("stripe/checkout_session.json", "*/v1/checkout/sessions"),
        ("stripe/refund.json", "*/v1/refunds"),
        ("stripe/webhook_paid.json", ""),
        ("stripe/webhook_dispute.json", ""),
        ("paypal/oauth_token.json", "*/v1/oauth2/token"),
        ("paypal/order_capture.json", "*/v2/checkout/orders/*/capture"),
        ("paypal/order.json", "*/v2/checkout/orders/*"),
        ("paypal/order_create.json", "*/v2/checkout/orders"),
        ("paypal/refund.json", "*/v2/payments/captures/*/refund"),
    ];

    /// <summary>A recorded fixture by path ("paymob/intention.json"), parsed (null when missing).</summary>
    public static JsonNode? Fixture(string path)
    {
        var bytes = EmbeddedData.TryRead("fixtures/" + path);
        return bytes is null ? null : Json.Decode(bytes);
    }

    /// <summary>A <see cref="Provider"/> answering driver's API with its recorded fixtures (paymob_legacy answers from the paymob fixtures).</summary>
    public static Provider FakeProvider(string driver)
    {
        var folder = driver == "paymob_legacy" ? "paymob" : driver;
        var provider = new Provider();
        foreach (var (path, pattern) in Fixtures)
        {
            if (pattern.Length == 0 || !path.StartsWith(folder + "/", StringComparison.Ordinal))
            {
                continue;
            }
            var bytes = EmbeddedData.TryRead("fixtures/" + path);
            if (bytes is not null)
            {
                provider.Respond(pattern, bytes);
            }
        }
        return provider;
    }

    /// <summary>A test config for a built-in driver with placeholder credentials.</summary>
    public static DriverConfig TestConfig(string driver)
    {
        var config = new DriverConfig(driver);
        var keys = DriverRegistry.ConfigKeysOf(driver);
        foreach (var key in keys.Secrets)
        {
            var value = (driver, key) switch
            {
                ("paysky", _) => "74657374",
                ("fake", "secret") => FakeGateway.TestSecret,
                ("stripe", "secret_key") => "sk_test_egypay",
                ("stripe", "webhook_secret") => "whsec_test_secret",
                _ => "test-" + key,
            };
            config.Credential(key, value);
        }
        if (driver == "paypal")
        {
            config.Option("webhook_id", "1JE4291016473214C");
        }
        foreach (var key in keys.Required)
        {
            if (config.Get(key) is null && config.SecretOrNull(key) is null)
            {
                config.Option(key, "test-" + key);
            }
        }
        return config;
    }

    /// <summary>The environment that configures driver like <see cref="TestConfig"/> plus options.</summary>
    public static Dictionary<string, string> TestEnv(string driver, IReadOnlyDictionary<string, string>? options = null)
    {
        var config = TestConfig(driver);
        var keys = DriverRegistry.ConfigKeysOf(driver);
        var prefix = "EGYPAY_" + ConfigWords.EnvName(driver) + "_";
        var env = new Dictionary<string, string>(StringComparer.Ordinal);
        foreach (var key in keys.Secrets.Concat(keys.Options))
        {
            var value = config.SecretOrNull(key) ?? config.Get(key);
            if (value is not null)
            {
                env[prefix + key.ToUpperInvariant()] = value;
            }
        }
        foreach (var (key, value) in options ?? new Dictionary<string, string>())
        {
            env[prefix + key.ToUpperInvariant()] = value;
        }
        return env;
    }

    private static IncomingRequest JsonPost(JsonNode? payload) =>
        IncomingRequest.Post(Json.Encode(payload)).WithHeader("content-type", "application/json");

    private static JsonObject ObjectOf(JsonNode? payload, string message) =>
        payload?.DeepClone() as JsonObject ?? throw Errors.InvalidRequest(message);

    private static long NowSeconds() => DateTimeOffset.UtcNow.ToUnixTimeSeconds();

    /// <summary>
    /// Sign payload (the provider's own webhook body, see the <c>*/webhook_paid.json</c> fixtures)
    /// the way the config's driver signs webhooks (every built-in driver but PayPal, which signs
    /// with its own private key). XPay and Stripe webhooks are signed at the current time.
    /// </summary>
    public static IncomingRequest SignedWebhook(DriverConfig config, JsonNode? payload)
    {
        switch (config.Driver)
        {
            case "fake":
                return FakeGateway.Webhook(config.Secret("secret"), payload);
            case "paymob":
            case "paymob_legacy":
                {
                    if (!Json.TryPointer(payload, "/obj", out var obj))
                    {
                        throw Errors.InvalidRequest("a Paymob webhook needs `obj`");
                    }
                    var hmac = Digests.HmacSha512Hex(config.Secret("hmac_secret"), Paymob.TransactionHmacString(obj));
                    return JsonPost(payload).WithQuery("hmac", hmac);
                }
            case "fawry":
                {
                    var secret = config.Secret("secure_key");
                    var body = ObjectOf(payload, "a Fawry notification is an object");
                    body["messageSignature"] = Digests.Sha256Hex(FawryGateway.NotificationString(body) + secret);
                    return JsonPost(body);
                }
            case "kashier":
                {
                    if (!Json.TryPointer(payload, "/data", out var data))
                    {
                        throw Errors.InvalidRequest("a Kashier webhook needs `data`");
                    }
                    var sig = Digests.HmacSha256Hex(config.Secret("api_key"), Kashier.WebhookSignatureString(data));
                    return JsonPost(payload).WithHeader(Kashier.SignatureHeader, sig);
                }
            case "geidea":
                {
                    var body = ObjectOf(payload, "a Geidea callback needs `order`");
                    if (body["order"] is null)
                    {
                        throw Errors.InvalidRequest("a Geidea callback needs `order`");
                    }
                    var timestamp = Json.FirstText(body, "/timeStamp", "/timestamp") ?? "";
                    var publicKey = config.Require("public_key");
                    var key = config.Secret("api_password");
                    body["signature"] = Digests.HmacSha256Base64(key, GeideaGateway.CallbackString(publicKey, body["order"], timestamp));
                    return JsonPost(body);
                }
            case "paysky":
                {
                    var fields = (payload as JsonObject ?? [])
                        .Where(p => p.Key != "SecureHash")
                        .Select(p => (p.Key, Json.ValueText(p.Value)))
                        .ToList();
                    return JsonPost(PayskyGateway.SignedNotification(config.Secret("secret_key"), fields));
                }
            case "opay":
                {
                    var body = ObjectOf(payload, "an OPay callback needs `payload`");
                    if (body["payload"] is null)
                    {
                        throw Errors.InvalidRequest("an OPay callback needs `payload`");
                    }
                    body["sha512"] = Digests.HmacSha3512Hex(config.Secret("secret_key"), OpayGateway.CallbackString(body["payload"]));
                    return JsonPost(body);
                }
            case "fawaterak":
                return FawaterakWebhook(config, payload);
            case "paytabs":
                {
                    var body = Encoding.UTF8.GetBytes(Json.Encode(payload));
                    var sig = Digests.HmacSha256Hex(Encoding.UTF8.GetBytes(config.Secret("server_key")), body);
                    return IncomingRequest.Post(body).WithHeader("content-type", "application/json").WithHeader(PaytabsGateway.SignatureHeader, sig);
                }
            case "xpay":
                {
                    // Signed now, so the driver's replay window accepts it.
                    var body = Encoding.UTF8.GetBytes(Json.Encode(payload));
                    var header = XpayGateway.SignatureHeaderFor(config.Secret("webhook_secret"), NowSeconds(), body);
                    return IncomingRequest.Post(body).WithHeader("content-type", "application/json").WithHeader(XpayGateway.SignatureHeader, header);
                }
            case "stripe":
                {
                    // Signed now, so the driver's replay window accepts it.
                    var key = config.Secret("webhook_secret").Split(',')[0].Trim();
                    var body = Encoding.UTF8.GetBytes(Json.Encode(payload));
                    var header = StripeGateway.SignatureHeaderValue(key, NowSeconds(), body);
                    return IncomingRequest.Post(body).WithHeader("content-type", "application/json").WithHeader(StripeGateway.SignatureHeader, header);
                }
            case "myfatoorah":
                return MyfatoorahWebhook(config, payload);
            default:
                throw Errors.Config($"no webhook signing helper for driver `{config.Driver}`");
        }
    }

    private static IncomingRequest FawaterakWebhook(DriverConfig config, JsonNode? payload)
    {
        var body = payload?.DeepClone() as JsonObject ?? [];
        string Field(string key) => body.ContainsKey(key) ? Json.ValueText(body[key]) : "";
        string message;
        if (body.ContainsKey("invoice_id"))
        {
            message = FawaterakGateway.PaidHashString(Field("invoice_id"), Field("invoice_key"), Field("payment_method"));
        }
        else
        {
            var method = body.ContainsKey("paymentMethod") ? Field("paymentMethod") : Field("payment_method");
            message = FawaterakGateway.ExpiryHashString(Field("referenceId"), method);
        }
        body["hashKey"] = Digests.HmacSha256Hex(config.Secret("api_key"), message);
        return JsonPost(body);
    }

    private static IncomingRequest MyfatoorahWebhook(DriverConfig config, JsonNode? payload)
    {
        if (!Json.TryPointer(payload, "/Event/Code", out var codeNode)
            || codeNode is not JsonValue
            || !long.TryParse(Json.ValueText(codeNode), System.Globalization.NumberStyles.AllowLeadingSign, System.Globalization.CultureInfo.InvariantCulture, out var code))
        {
            throw Errors.InvalidRequest("a MyFatoorah webhook needs `Event.Code`");
        }
        if (!Json.TryPointer(payload, "/Data", out var data))
        {
            throw Errors.InvalidRequest("a MyFatoorah webhook needs `Data`");
        }
        var sig = MyfatoorahGateway.WebhookSignature(config.Secret("webhook_secret"), code, data)
            ?? throw Errors.InvalidRequest($"no MyFatoorah event code {code}");
        return JsonPost(payload).WithHeader(MyfatoorahGateway.SignatureHeader, sig).WithHeader(MyfatoorahGateway.VersionHeader, "v2");
    }
}
