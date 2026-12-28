using System.Globalization;
using System.Numerics;
using System.Text.Json;
using System.Text.Json.Nodes;
using Egypay.Gateway;
using Egypay.Signature;

namespace Egypay.Drivers;

/// <summary>
/// MyFatoorah: the hosted payment page (<c>POST /v3/payments</c>), invoice inquiry
/// (<c>GET /v3/invoices/…</c>), refunds (<c>POST /v3/refunds</c>), the methods and service charges
/// <c>InitiatePayment</c> lists for an amount (fed into the payment picker), and version 2 webhooks
/// signed with <c>MyFatoorah-Signature</c>.
/// </summary>
/// <remarks>
/// <para>
/// Credentials: <c>api_key</c> (the <c>Authorization: Bearer</c> token) and <c>webhook_secret</c>
/// (the secret the webhook v2 signature is keyed with). Options: <c>country</c> (the live host:
/// <c>EGY</c> (default) <c>api-eg.myfatoorah.com</c>; <c>KWT</c>, <c>BHR</c>, <c>OMN</c>, <c>JOR</c>
/// <c>api.myfatoorah.com</c>; <c>SAU</c> <c>api-sa…</c>; <c>ARE</c> <c>api-ae…</c>; <c>QAT</c>
/// <c>api-qa…</c>; every country tests on <c>apitest.myfatoorah.com</c>) and <c>base_url</c>.
/// </para>
/// <para>
/// The webhook signature covers the invoice id, the invoice and transaction statuses and the
/// payment id, but not the amount, so <c>signature_covers_outcome</c> is false: a verified webhook
/// only says which invoice to ask about, and the payment settles from the invoice inquiry. The
/// browser return carries an unsigned <c>paymentId</c>; the return URL also carries the reference,
/// which only triggers that inquiry. A refund is a request MyFatoorah's finance team reviews: it
/// starts pending.
/// </para>
/// </remarks>
public sealed class MyfatoorahGateway : GatewayBase
{
    /// <summary>The webhook signature header.</summary>
    public const string SignatureHeader = "myfatoorah-signature";

    /// <summary>The webhook version header (only <c>v2</c> is accepted).</summary>
    public const string VersionHeader = "myfatoorah-webhook-version";

    /// <summary>The test host every country shares.</summary>
    public const string TestHost = "https://apitest.myfatoorah.com";

    public MyfatoorahGateway()
        : base("myfatoorah")
    {
    }

    /// <summary>
    /// The live API host for a country (ISO 3166 alpha-3), as MyFatoorah's library configures it
    /// (config error for a country MyFatoorah doesn't serve).
    /// </summary>
    public static string LiveHost(string country)
    {
        var upper = country.ToUpperInvariant();
        return upper switch
        {
            "EGY" => "https://api-eg.myfatoorah.com",
            "KWT" or "BHR" or "OMN" or "JOR" => "https://api.myfatoorah.com",
            "SAU" => "https://api-sa.myfatoorah.com",
            "ARE" => "https://api-ae.myfatoorah.com",
            "QAT" => "https://api-qa.myfatoorah.com",
            _ => throw Errors.Config($"MyFatoorah has no API host for country `{upper}` (EGY, KWT, BHR, OMN, JOR, SAU, ARE, QAT)"),
        };
    }

    /// <summary>
    /// The string a version 2 webhook is signed over: the event's fields in MyFatoorah's order,
    /// <c>Name=value</c> joined with <c>,</c> (a missing or null value is empty). Null for an event
    /// code MyFatoorah doesn't document.
    /// </summary>
    public static string? WebhookSignatureString(long code, JsonNode? data)
    {
        var fields = SignedFields(code);
        if (fields is null)
        {
            return null;
        }
        return string.Join(',', fields.Select(name => name + "=" + (Field(data, name, out var v) ? PhpText(v) : "")));
    }

    /// <summary>The <c>MyFatoorah-Signature</c> of a version 2 webhook: base64(HMAC_SHA256(secret, string)).</summary>
    public static string? WebhookSignature(string secret, long code, JsonNode? data)
    {
        var message = WebhookSignatureString(code, data);
        return message is null ? null : Digests.HmacSha256Base64(secret, message);
    }

    /// <summary>
    /// The inquiry an invoice (<c>GET /v3/invoices/…</c>) answers, after checking it is this
    /// payment's (decode error when the invoice is another payment's or has no status).
    /// </summary>
    public static Inquiry InvoiceInquiry(string driver, JsonNode? body, PaymentRef payment)
    {
        var data = Json.Get(body, "Data");
        var invoice = Json.Get(data, "Invoice");
        var id = Json.Text(invoice, "/Id") ?? throw Errors.Decode(driver, "the invoice has no Id");
        // The answer must be about this payment: the stored invoice id, and the reference sent as the
        // external identifier.
        if (payment.ProviderReference is not null && payment.ProviderReference != id)
        {
            throw Errors.Decode(driver, $"asked for invoice Some({Json.EncodeString(payment.ProviderReference)}), MyFatoorah answered {id}");
        }
        if (Json.Text(invoice, "/ExternalIdentifier") is { } external && external != payment.Reference)
        {
            throw Errors.Decode(driver, $"the invoice belongs to `{external}`, not `{payment.Reference}`");
        }
        var rawStatus = (Json.Text(invoice, "/Status") ?? throw Errors.Decode(driver, "the invoice has no Status")).ToUpperInvariant();
        var transactions = Json.Get(data, "Transactions") as JsonArray ?? [];
        JsonNode? WithStatus(string wanted)
        {
            foreach (var t in transactions)
            {
                if (Json.Text(t, "/Status") is { } s && EqualFold(s, wanted))
                {
                    return t;
                }
            }
            return null;
        }
        var success = WithStatus("SUCCESS");
        var authorized = WithStatus("AUTHORIZE");
        var last = transactions.Count > 0 ? transactions[^1] : null;
        var lastFailed = Json.Text(last, "/Status") is { } lastStatus && EqualFold(lastStatus, "FAILED");
        // Paid only with a successful transaction, as MyFatoorah's own library decides.
        PaymentStatus status;
        JsonNode? transaction;
        if (rawStatus == "PAID" && success is not null)
        {
            (status, transaction) = (PaymentStatus.Paid, success);
        }
        else if (authorized is not null && rawStatus != "CANCELED")
        {
            (status, transaction) = (PaymentStatus.Authorized, authorized);
        }
        else if (rawStatus is "CANCELED" or "CANCELLED" or "EXPIRED")
        {
            (status, transaction) = (PaymentStatus.Expired, last);
        }
        else if (lastFailed)
        {
            (status, transaction) = (PaymentStatus.Failed, last);
        }
        else
        {
            (status, transaction) = (PaymentStatus.Pending, last);
        }
        var amount = Json.Get(data, "Amount");
        Money? MoneyAt(string value, string currencyPtr)
        {
            if (Json.Text(amount, currencyPtr) is not { } code || CurrencyOrNull(code) is not { } currency || !Json.Has(amount, value))
            {
                return null;
            }
            return MoneyOrNull(Json.Get(amount, value), currency);
        }
        // The order was created in the payment's currency (`DisplayCurrency`); the base currency only
        // answers when it is the same one.
        var display = MoneyAt("ValueInDisplayCurrency", "/DisplayCurrency");
        return new Inquiry
        {
            Status = status,
            RawStatus = rawStatus,
            Reference = payment.Reference,
            ProviderReference = id,
            TransactionId = Json.Text(transaction, "/PaymentId"),
            Method = Json.Text(transaction, "/PaymentMethod") is { } name ? MethodOfName(name) : null,
            Amount = display is { } d && d.Currency == payment.Amount.Currency ? d : MoneyAt("ValueInBaseCurrency", "/BaseCurrency"),
            Raw = Redact.Value(body, []),
        };
    }

    /// <summary>
    /// The refunded total a <c>GetRefundStatus</c> answer reports: refunds in the <c>Refunded</c>
    /// state, in the account's base currency (null when there is none or it can't be read).
    /// </summary>
    public static Money? RefundedTotal(JsonNode? body)
    {
        if (Json.At(body, "/Data/RefundStatusResult") is not JsonArray results)
        {
            return null;
        }
        Money? total = null;
        foreach (var refund in results)
        {
            if (Json.Text(refund, "/RefundStatus") is not { } s || !EqualFold(s, "Refunded"))
            {
                continue;
            }
            if (Json.Text(refund, "/BaseCurrency") is not { } code || CurrencyOrNull(code) is not { } currency)
            {
                return null;
            }
            string key;
            if (Json.Has(refund, "RefundAmount"))
            {
                key = "RefundAmount";
            }
            else if (Json.Has(refund, "Amount"))
            {
                key = "Amount";
            }
            else
            {
                return null;
            }
            if (MoneyOrNull(Json.Get(refund, key), currency) is not { } m)
            {
                return null;
            }
            if (total is not { } t)
            {
                total = m;
            }
            else if (t.Currency == m.Currency)
            {
                total = new Money(SaturatingAdd(t.Minor, m.Minor), t.Currency);
            }
            else
            {
                return null;
            }
        }
        return total;
    }

    /// <summary>The methods an <c>InitiatePayment</c> answer lists, with their service charges.</summary>
    public static IReadOnlyList<ProviderMethod> ListedMethods(JsonNode? body, Money amount)
    {
        var methods = Json.At(body, "/Data/PaymentMethods") as JsonArray ?? [];
        var listed = new List<ProviderMethod>();
        foreach (var entry in methods)
        {
            if (Json.Text(entry, "/PaymentMethodCode") is not { } code || MethodOfCode(code) is not { } method)
            {
                continue;
            }
            if (listed.Any(l => l.Method.Type == method.Type && l.Method.Value == method.Value))
            {
                continue;
            }
            var currency = amount.Currency;
            if (Json.Text(entry, "/CurrencyIso") is { } iso)
            {
                currency = CurrencyOrNull(iso) ?? currency;
            }
            var charge = new Money(0, currency);
            if (Json.Has(entry, "ServiceCharge"))
            {
                charge = MoneyOrNull(Json.Get(entry, "ServiceCharge"), currency) ?? charge;
            }
            var total = new Money(SaturatingAdd(amount.Minor, charge.Minor), currency);
            if (Json.Has(entry, "TotalAmount"))
            {
                total = MoneyOrNull(Json.Get(entry, "TotalAmount"), currency) ?? total;
            }
            listed.Add(new ProviderMethod
            {
                Method = method,
                Code = code,
                Label = Json.FirstText(entry, "/PaymentMethodEn", "/PaymentMethodAr") ?? "",
                ServiceCharge = charge,
                Total = total,
                ImageUrl = Json.Text(entry, "/ImageUrl"),
            });
        }
        return listed;
    }

    public override ConfigKeys ConfigKeys { get; } = new(["api_key", "webhook_secret"], ["country", "base_url"], ["api_key", "webhook_secret"]);

    public override Capabilities Capabilities { get; } = new()
    {
        Operations = [Operation.Checkout, Operation.Inquire, Operation.Refund, Operation.Webhook],
        Methods = [MethodKind.Card, MethodKind.ApplePay],
        SignatureCoversOutcome = false,
        SignedTimestamp = false,
        PartialRefunds = true,
        Currencies = CurrencyFacts.Of(),
    };

    private static string Base(DriverConfig config)
    {
        if (config.Get("base_url") is { } url)
        {
            return url.TrimEnd('/');
        }
        if (config.Mode != Mode.Live)
        {
            return TestHost;
        }
        return LiveHost(config.GetOr("country", "EGY"));
    }

    private static bool IsInt(string t)
    {
        var digits = t.StartsWith('+') || t.StartsWith('-') ? t[1..] : t;
        return digits.Length > 0 && digits.All(char.IsAsciiDigit);
    }

    /// <summary>
    /// A JSON value as PHP's sprintf('%s', …) writes it into the signed string (the way MyFatoorah's
    /// library builds it): null and false are empty, true is 1, whole floats have no fraction.
    /// </summary>
    private static string PhpText(JsonNode? value)
    {
        switch (Json.Kind(value))
        {
            case JsonValueKind.Null:
            case JsonValueKind.Undefined:
            case JsonValueKind.False:
                return "";
            case JsonValueKind.True:
                return "1";
            case JsonValueKind.String:
                return Json.AsString(value)!;
            case JsonValueKind.Number:
                {
                    var t = Json.NumberSource(value)!;
                    if (IsInt(t))
                    {
                        var n = BigInteger.Parse(t, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture);
                        if ((n >= long.MinValue && n <= long.MaxValue) || (n >= 0 && n <= ulong.MaxValue && !t.StartsWith('-')))
                        {
                            return t;
                        }
                    }
                    if (double.TryParse(t, NumberStyles.Float, CultureInfo.InvariantCulture, out var f)
                        && double.IsFinite(f) && f == Math.Truncate(f) && Math.Abs(f) < 1e15)
                    {
                        return new BigInteger(f).ToString(CultureInfo.InvariantCulture);
                    }
                    return Json.NumberText(t);
                }
            default:
                return Json.Encode(value);
        }
    }

    /// <summary>The signed fields of a version 2 webhook, in MyFatoorah's order, per event code.</summary>
    private static string[]? SignedFields(long code) => code switch
    {
        1 => ["Invoice.Id", "Invoice.Status", "Transaction.Status", "Transaction.PaymentId", "Invoice.ExternalIdentifier"],
        2 => ["Refund.Id", "Refund.Status", "Amount.ValueInBaseCurrency", "ReferencedInvoice.Id"],
        3 => ["Deposit.Reference", "Deposit.ValueInBaseCurrency", "Deposit.NumberOfTransactions"],
        4 => ["Supplier.Code", "KycDecision.Status"],
        5 => ["Recurring.Id", "Recurring.Status", "Recurring.InitialInvoiceId"],
        _ => null,
    };

    /// <summary>A dotted path of object members (not found through a non-object or a missing key).</summary>
    private static bool Field(JsonNode? data, string path, out JsonNode? value)
    {
        value = data;
        foreach (var key in path.Split('.'))
        {
            if (!Json.Has(value, key))
            {
                value = null;
                return false;
            }
            value = Json.Get(value, key);
        }
        return true;
    }

    private static string TextOr(JsonNode? value, string path) => Json.Text(value, path) ?? "";

    private static bool EqualFold(string a, string b) => a.ToLowerInvariant() == b.ToLowerInvariant();

    private static (string Code, string Message) ErrorFields(JsonNode? body)
    {
        var errs = Json.Has(body, "ValidationErrors") ? Json.Get(body, "ValidationErrors") : Json.Get(body, "FieldsErrors");
        var message = "";
        if (errs is JsonArray list)
        {
            message = string.Join("; ", list.Select(e => TextOr(e, "/Name") + ": " + TextOr(e, "/Error")));
        }
        if (message.Length == 0)
        {
            message = Json.FirstText(body, "/Data/ErrorMessage", "/Message") ?? "";
        }
        var code = Json.FirstText(body, "/Data/ErrorCode", "/ErrorCode") ?? "";
        return (code, message);
    }

    /// <summary>The response if it is 2xx and <c>IsSuccess</c> isn't false (MyFatoorah's own success test).</summary>
    private static ProviderResponse EnsureOk(ProviderHttp http, ProviderResponse response)
    {
        response = http.Ensure(response, ErrorFields);
        var refused = false;
        if (Json.Has(response.Body, "IsSuccess"))
        {
            var v = Json.Get(response.Body, "IsSuccess");
            switch (Json.Kind(v))
            {
                case JsonValueKind.True:
                    break;
                case JsonValueKind.False:
                    refused = true;
                    break;
                case JsonValueKind.String:
                    refused = !EqualFold(Json.AsString(v)!, "true");
                    break;
            }
        }
        if (refused)
        {
            throw http.ProviderError(response, ErrorFields);
        }
        return response;
    }

    private static List<Header> Bearer(DriverConfig config) => [new Header("Authorization", "Bearer " + config.Secret("api_key"))];

    private static JsonValue AmountNumber(Money m) => Json.Number(Json.NumberText(m.Decimal));

    /// <summary>The <c>PaymentMethod</c> value <c>POST /v3/payments</c> takes; null shows every enabled method.</summary>
    private static string? V3Method(PaymentMethod method) => method.Type switch
    {
        MethodKind.Card => "CARD",
        MethodKind.ApplePay => "APPLE_PAY",
        MethodKind.Other => (method.Value ?? "").ToUpperInvariant(),
        _ => null,
    };

    /// <summary>The method an <c>InitiatePayment</c> code selects, when <c>POST /v3/payments</c> can target it.</summary>
    private static PaymentMethod? MethodOfCode(string code) => code.ToLowerInvariant() switch
    {
        "vm" => PaymentMethod.Card,
        "ap" => PaymentMethod.Simple(MethodKind.ApplePay),
        "gp" => PaymentMethod.Other("GOOGLE_PAY"),
        "kn" => PaymentMethod.Other("KNET"),
        _ => null,
    };

    private static PaymentMethod MethodOfName(string name)
    {
        var upper = name.ToUpperInvariant().Replace(" ", "", StringComparison.Ordinal).Replace("_", "", StringComparison.Ordinal);
        if (upper.Contains("VISA", StringComparison.Ordinal) || upper.Contains("MASTER", StringComparison.Ordinal) || upper == "CARD")
        {
            return PaymentMethod.Card;
        }
        if (upper.Contains("APPLEPAY", StringComparison.Ordinal))
        {
            return PaymentMethod.Simple(MethodKind.ApplePay);
        }
        return PaymentMethod.Other(name.ToLowerInvariant());
    }

    private static string WithReference(string url, string reference) =>
        url + (url.Contains('?', StringComparison.Ordinal) ? "&" : "?") + "reference=" + reference;

    private static Money? MoneyOrNull(JsonNode? value, string currency)
    {
        try
        {
            return Currencies.FromJsonMajor(value, currency);
        }
        catch (EgypayException)
        {
            return null;
        }
    }

    private static string? CurrencyOrNull(string code)
    {
        try
        {
            return Currencies.Parse(code);
        }
        catch (EgypayException)
        {
            return null;
        }
    }

    private static long SaturatingAdd(long a, long b)
    {
        var sum = (Int128)a + b;
        if (sum > long.MaxValue)
        {
            return long.MaxValue;
        }
        if (sum < long.MinValue)
        {
            return long.MinValue;
        }
        return (long)sum;
    }

    private static async Task<Money?> RefundStatusAsync(Ctx ctx, DriverConfig config, string invoice)
    {
        var root = Base(config);
        var headers = Bearer(config);
        var http = new ProviderHttp(config);
        var response = await http.PostJsonReadOnlyAsync(ctx, root + "/v2/GetRefundStatus", headers, new JsonObject
        {
            ["Key"] = invoice,
            ["KeyType"] = "InvoiceId",
        });
        // An invoice with no refunds may answer with a refusal: that is no refund.
        ProviderResponse ok;
        try
        {
            ok = EnsureOk(http, response);
        }
        catch (EgypayException)
        {
            return null;
        }
        return RefundedTotal(ok.Body);
    }

    /// <summary>Create a payment and redirect to its page.</summary>
    public override async Task<Checkout> CheckoutAsync(Ctx ctx, DriverConfig config, CheckoutRequest request)
    {
        var headers = Bearer(config);
        var customer = request.Customer;
        var customerJson = new JsonObject { ["Reference"] = request.Reference };
        var name = $"{customer.FirstName} {customer.LastName}".Trim();
        if (name.Length > 0)
        {
            customerJson["Name"] = name;
        }
        if (customer.Email.Length > 0)
        {
            customerJson["Email"] = customer.Email;
        }
        var urls = new JsonObject();
        if (request.ReturnUrl is not null)
        {
            urls["Redirection"] = WithReference(request.ReturnUrl, request.Reference);
        }
        if (request.WebhookUrl is not null)
        {
            urls["Webhook"] = request.WebhookUrl;
        }
        var body = new JsonObject
        {
            ["Order"] = new JsonObject
            {
                ["Amount"] = AmountNumber(request.Amount),
                ["Currency"] = request.Amount.Currency,
                ["ExternalIdentifier"] = request.Reference,
            },
            ["Customer"] = customerJson,
            ["IntegrationUrls"] = urls,
            ["Language"] = request.Language.ToUpperInvariant(),
        };
        if (request.PrimaryMethod is { } primary && V3Method(primary) is { } method)
        {
            body["PaymentMethod"] = method;
        }
        var root = Base(config);
        var http = new ProviderHttp(config);
        var response = EnsureOk(http, await http.PostJsonAsync(ctx, root + "/v3/payments", headers, body));
        var data = Json.Get(response.Body, "Data");
        var invoice = Json.Text(data, "/InvoiceId") ?? throw Errors.Decode(config.Name, "the payment has no InvoiceId");
        var url = Json.Text(data, "/PaymentURL") ?? throw Errors.Decode(config.Name, "the payment has no PaymentURL");
        return new Checkout
        {
            Provider = config.Name,
            Reference = request.Reference,
            ProviderReference = invoice,
            // Even a payment MyFatoorah reports complete settles only from the inquiry.
            Status = PaymentStatus.Pending,
            Action = new CheckoutAction.Redirect(url),
            Amount = request.Amount,
            RawRequest = http.Redact(body),
            RawResponse = http.Redact(response.Body),
        };
    }

    /// <summary>
    /// Read the invoice (by its id, or by the reference sent as its external identifier) and, for a
    /// paid or authorised one, the refunds made since.
    /// </summary>
    public override async Task<Inquiry> InquireAsync(Ctx ctx, DriverConfig config, PaymentRef payment)
    {
        var root = Base(config);
        // Without the invoice id (the create call's answer was lost), find the invoice by the
        // reference sent as its external identifier.
        var url = payment.ProviderReference is not null
            ? root + "/v3/invoices/" + Digests.Rfc3986(payment.ProviderReference)
            : root + "/v3/invoices/externalIdentifier/" + Digests.Rfc3986(payment.Reference);
        var headers = Bearer(config);
        var http = new ProviderHttp(config);
        var response = EnsureOk(http, await http.GetAsync(ctx, url, headers));
        var inquiry = InvoiceInquiry(config.Name, response.Body, payment);
        if (inquiry.Status is PaymentStatus.Paid or PaymentStatus.Authorized && inquiry.ProviderReference is not null)
        {
            // Refunds made since (by egypay or in the portal), as MyFatoorah reports them. A failed
            // lookup leaves the refunded amount unknown.
            try
            {
                inquiry = inquiry with { Refunded = await RefundStatusAsync(ctx, config, inquiry.ProviderReference) };
            }
            catch (EgypayException)
            {
                // unknown
            }
        }
        return inquiry;
    }

    /// <summary>Request a refund (reviewed by MyFatoorah: it starts pending).</summary>
    public override async Task<OperationResult> RefundAsync(Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request)
    {
        var paymentId = payment.RequireTransactionId(config.Name);
        var body = new JsonObject
        {
            ["PaymentId"] = paymentId,
            ["Amount"] = AmountNumber(request.Amount),
            ["ExternalIdentifier"] = request.RefundReference,
        };
        if (request.Reason is not null)
        {
            body["Comment"] = request.Reason;
        }
        var root = Base(config);
        var headers = Bearer(config);
        var http = new ProviderHttp(config);
        var response = EnsureOk(http, await http.PostJsonAsync(ctx, root + "/v3/refunds", headers, body));
        var refund = Json.At(response.Body, "/Data/Refund");
        // A refund is a request MyFatoorah reviews: it starts pending.
        var status = TextOr(refund, "/Status").ToUpperInvariant() switch
        {
            "REFUNDED" => OperationStatus.Succeeded,
            "CANCELED" or "CANCELLED" or "REJECTED" => OperationStatus.Failed,
            _ => OperationStatus.Pending,
        };
        return new OperationResult
        {
            Status = status,
            ProviderId = Json.Text(refund, "/Id"),
            Amount = request.Amount,
            Raw = http.Redact(response.Body),
        };
    }

    /// <summary>The methods <c>InitiatePayment</c> offers for amount, with their service charges.</summary>
    public override async Task<IReadOnlyList<ProviderMethod>> ProviderMethodsAsync(Ctx ctx, DriverConfig config, Money amount)
    {
        var http = new ProviderHttp(config);
        var body = new JsonObject { ["InvoiceAmount"] = AmountNumber(amount), ["CurrencyIso"] = amount.Currency };
        var root = Base(config);
        var headers = Bearer(config);
        var response = EnsureOk(http, await http.PostJsonReadOnlyAsync(ctx, root + "/v2/InitiatePayment", headers, body));
        return ListedMethods(response.Body, amount);
    }

    /// <summary>
    /// Verify a version 2 webhook and normalise it. Only the signed fields are read: the invoice id
    /// locates the payment and the inquiry settles it.
    /// </summary>
    public override Task<WebhookEvent> ParseWebhookAsync(Ctx ctx, DriverConfig config, IncomingRequest request)
    {
        var received = request.Header(SignatureHeader) ?? throw Errors.MissingSignature(config.Name);
        var secret = config.Secret("webhook_secret");
        var version = request.Header(VersionHeader);
        if (version is null || !EqualFold(version.Trim(), "v2"))
        {
            // Version 1 signs a different string; this driver verifies version 2 only.
            throw Errors.MissingSignature(config.Name);
        }
        var payload = request.Json(config.Name);
        var codeValue = Json.At(payload, "/Event/Code");
        var codeText = Json.Kind(codeValue) switch
        {
            JsonValueKind.Number => Json.NumberSource(codeValue)!,
            JsonValueKind.String => Json.AsString(codeValue)!,
            _ => throw Errors.MissingSignature(config.Name),
        };
        if (!IsInt(codeText))
        {
            throw Errors.MissingSignature(config.Name);
        }
        var codeBig = BigInteger.Parse(codeText, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture);
        if (codeBig > long.MaxValue || codeBig < long.MinValue)
        {
            throw Errors.MissingSignature(config.Name);
        }
        var code = (long)codeBig;
        if (!Json.Has(payload, "Data") || Json.Get(payload, "Data") is not JsonObject data)
        {
            throw Errors.MissingSignature(config.Name);
        }
        var expected = WebhookSignature(secret, code, data) ?? throw Errors.MissingSignature(config.Name);
        if (!Digests.ExactEq(expected, received))
        {
            throw Errors.InvalidSignature(config.Name);
        }
        string Signed(string path) => Field(data, path, out var v) ? PhpText(v) : "";
        static string? OrNull(string s) => s.Length == 0 ? null : s;
        WebhookEvent ev;
        switch (code)
        {
            case 1:
                {
                    var rawStatus = Signed("Transaction.Status").ToUpperInvariant();
                    var status = rawStatus switch
                    {
                        "SUCCESS" => PaymentStatus.Paid,
                        "AUTHORIZE" => PaymentStatus.Authorized,
                        "FAILED" => PaymentStatus.Failed,
                        "CANCELED" or "CANCELLED" => PaymentStatus.Expired,
                        _ => PaymentStatus.Pending,
                    };
                    var invoice = Signed("Invoice.Id");
                    var paymentId = Signed("Transaction.PaymentId");
                    // Only the signed invoice id locates the payment; the status is a hint the invoice
                    // inquiry confirms.
                    ev = new WebhookEvent
                    {
                        Provider = config.Name,
                        Status = status,
                        RawStatus = rawStatus,
                        EventKey = $"{invoice}:{paymentId}:{rawStatus}",
                        ProviderReference = OrNull(invoice),
                        TransactionId = OrNull(paymentId),
                    };
                    break;
                }
            case 2:
                {
                    var rawStatus = Signed("Refund.Status").ToUpperInvariant();
                    ev = new WebhookEvent
                    {
                        Provider = config.Name,
                        Status = rawStatus == "REFUNDED" ? PaymentStatus.Refunded : PaymentStatus.Paid,
                        RawStatus = "refund:" + rawStatus,
                        EventKey = $"refund:{Signed("Refund.Id")}:{rawStatus}",
                        Kind = WebhookKind.Refund,
                        ProviderReference = OrNull(Signed("ReferencedInvoice.Id")),
                    };
                    break;
                }
            default:
                {
                    // Deposits, supplier KYC and recurring events are verified, then ignored: they locate no
                    // payment.
                    var c = code.ToString(CultureInfo.InvariantCulture);
                    ev = new WebhookEvent
                    {
                        Provider = config.Name,
                        Status = PaymentStatus.Pending,
                        RawStatus = "event:" + c,
                        EventKey = $"event:{c}:{expected}",
                    };
                    break;
                }
        }
        return Task.FromResult(ev with { Raw = Redact.Value(payload, config.SecretValues()) });
    }
}
