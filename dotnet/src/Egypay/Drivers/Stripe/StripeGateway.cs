using System.Globalization;
using System.Numerics;
using System.Text;
using System.Text.Json.Nodes;
using Egypay.Gateway;
using Egypay.Signature;

namespace Egypay.Drivers;

/// <summary>
/// Stripe: hosted Checkout Sessions, PaymentIntent inquiry, refunds, manual capture and
/// cancellation, saved cards charged off-session, and <c>Stripe-Signature</c> webhooks (disputes
/// included).
/// </summary>
/// <remarks>
/// Credentials: <c>secret_key</c> (<c>sk_test_…</c>/<c>rk_test_…</c> in sandbox mode,
/// <c>sk_live_…</c>/<c>rk_live_…</c> in live mode: a key that contradicts the mode is refused) and
/// <c>webhook_secret</c> (the endpoint's <c>whsec_…</c>; several, comma-separated, while rolling
/// it). Options: <c>base_url</c>, <c>api_version</c>, <c>ui_mode</c> (<c>hosted_page</c> or
/// <c>embedded_page</c>), <c>capture</c> (<c>manual</c>), <c>adaptive_pricing</c> (<c>false</c>
/// turns it off), <c>account_country</c> (<c>AE</c> allows the three-decimal currencies),
/// <c>webhook_tolerance</c> (seconds, checked in both directions).
/// Webhook endpoints must send snapshot events with an API version of the same release train as
/// <see cref="ApiVersion"/>; thin events are refused as a configuration error.
/// </remarks>
public sealed class StripeGateway : GatewayBase
{
    /// <summary>The webhook signature header.</summary>
    public const string SignatureHeader = "stripe-signature";

    /// <summary>The API version egypay is written against (sent as <c>Stripe-Version</c>).</summary>
    public const string ApiVersion = "2026-12-16.endive";

    /// <summary>The replay window, in seconds.</summary>
    public const long DefaultTolerance = 300;

    /// <summary>The query parameter added to the success URL; Stripe fills in <c>{CHECKOUT_SESSION_ID}</c>.</summary>
    public const string ReturnSessionParam = "session_id";

    private const string Host = "https://api.stripe.com";

    // Currencies Stripe charges without decimals (its wire amount is whole units).
    private static readonly string[] ZeroDecimal =
        ["BIF", "CLP", "DJF", "GNF", "JPY", "KMF", "KRW", "MGA", "PYG", "RWF", "VND", "VUV", "XAF", "XOF", "XPF"];

    // Sent as two-decimal amounts whose decimals must be `00`.
    private static readonly string[] TwoDecimalWhole = ["ISK", "UGX"];

    // Three-decimal currencies (UAE accounts only).
    private static readonly string[] ThreeDecimal = ["BHD", "JOD", "KWD", "OMR", "TND"];

    private static readonly string[] IntentEvents =
    [
        "payment_intent.succeeded",
        "payment_intent.payment_failed",
        "payment_intent.canceled",
        "payment_intent.requires_action",
        "payment_intent.amount_capturable_updated",
    ];

    public StripeGateway()
        : base("stripe")
    {
    }

    private static string Base(DriverConfig config) => config.BaseUrl(Host, Host);

    /// <summary>The secret key, refused when its prefix contradicts the configured mode.</summary>
    private static string SecretKey(DriverConfig config)
    {
        var key = config.Secret("secret_key");
        var live = key.StartsWith("sk_live_", StringComparison.Ordinal) || key.StartsWith("rk_live_", StringComparison.Ordinal);
        var test = key.StartsWith("sk_test_", StringComparison.Ordinal) || key.StartsWith("rk_test_", StringComparison.Ordinal);
        var expectedLive = config.Mode == Mode.Live;
        if ((expectedLive && test) || (!expectedLive && live))
        {
            var kind = expectedLive ? "live" : "test";
            throw Errors.NotConfigured(config.Name, $"a {kind} secret_key (the key's prefix contradicts the mode)");
        }
        return key;
    }

    private static List<Header> Headers(DriverConfig config)
    {
        var key = SecretKey(config);
        return
        [
            new Header("Authorization", "Bearer " + key),
            new Header("Stripe-Version", config.GetOr("api_version", ApiVersion)),
        ];
    }

    private static List<Header> WithKey(DriverConfig config, string key)
    {
        var h = Headers(config);
        h.Add(new Header("Idempotency-Key", key));
        return h;
    }

    /// <summary>The exponent Stripe's wire amounts use for a currency.</summary>
    public static int WireExponent(string currency)
    {
        var code = currency.ToUpperInvariant();
        if (ZeroDecimal.Contains(code))
        {
            return 0;
        }
        return ThreeDecimal.Contains(code) ? 3 : 2;
    }

    /// <summary>An amount as Stripe's wire integer; invalid_request when it can't be expressed.</summary>
    public static long ToWire(Money money)
    {
        var code = money.Currency;
        var iso = Currencies.Exponent(code);
        var wire = WireExponent(code);
        long minor;
        if (wire >= iso)
        {
            var big = new BigInteger(money.Minor) * BigInteger.Pow(10, wire - iso);
            if (big > long.MaxValue || big < long.MinValue)
            {
                throw Errors.InvalidRequest("amount too large");
            }
            minor = (long)big;
        }
        else
        {
            var factor = (long)BigInteger.Pow(10, iso - wire);
            if (money.Minor % factor != 0)
            {
                throw Errors.InvalidRequest($"Stripe takes {code} in whole units");
            }
            minor = money.Minor / factor;
        }
        if (TwoDecimalWhole.Contains(code) && minor % 100 != 0)
        {
            throw Errors.InvalidRequest($"Stripe takes {code} in whole units");
        }
        return minor;
    }

    /// <summary>A Stripe wire integer as an amount.</summary>
    public static Money FromWire(long amount, string currency)
    {
        var iso = Currencies.Exponent(currency);
        var wire = WireExponent(currency);
        long minor;
        if (wire >= iso)
        {
            minor = (long)(new BigInteger(amount) / BigInteger.Pow(10, wire - iso));
        }
        else
        {
            var big = new BigInteger(amount) * BigInteger.Pow(10, iso - wire);
            minor = big > long.MaxValue ? long.MaxValue : big < long.MinValue ? long.MinValue : (long)big;
        }
        return new Money(minor, currency);
    }

    private static string TextOr(JsonNode? value, string path) => Json.Text(value, path) ?? "";

    /// <summary>The value at a pointer when it is a JSON integer (i64).</summary>
    private static long? Integer(JsonNode? value, string path)
    {
        if (!Json.TryPointer(value, path, out var v) || Json.NumberSource(v) is not { } source || !Json.IsIntegerText(source))
        {
            return null;
        }
        return long.TryParse(source, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var n) ? n : null;
    }

    /// <summary>The value at a pointer when it is a non-negative JSON integer (u64).</summary>
    private static ulong? Unsigned(JsonNode? value, string path)
    {
        if (!Json.TryPointer(value, path, out var v) || Json.NumberSource(v) is not { } source || source.Length == 0 || !source.All(char.IsAsciiDigit))
        {
            return null;
        }
        return ulong.TryParse(source, NumberStyles.None, CultureInfo.InvariantCulture, out var n) ? n : null;
    }

    /// <summary>A property of an object, whether present.</summary>
    private static bool Field(JsonNode? value, string key, out JsonNode? found)
    {
        found = null;
        return value is JsonObject o && o.TryGetPropertyValue(key, out found);
    }

    private static string? TryCurrency(string code)
    {
        try
        {
            return Currencies.Parse(code.ToUpperInvariant());
        }
        catch (EgypayException)
        {
            return null;
        }
    }

    private static string CurrencyOf(JsonNode? value, string fallback) =>
        Json.Text(value, "/currency") is { } code && TryCurrency(code) is { } c ? c : fallback;

    private static Money? MoneyAt(JsonNode? value, string path, string fallback) =>
        Integer(value, path) is { } amount ? FromWire(amount, CurrencyOf(value, fallback)) : null;

    /// <summary>The bytes a webhook is signed over: <c>"{t}.{raw body}"</c>.</summary>
    public static byte[] SignedPayload(string timestamp, byte[] body)
    {
        var prefix = Encoding.UTF8.GetBytes(timestamp + ".");
        var output = new byte[prefix.Length + body.Length];
        prefix.CopyTo(output, 0);
        body.CopyTo(output, prefix.Length);
        return output;
    }

    /// <summary>A <c>Stripe-Signature</c> header for a body signed at a timestamp with a secret.</summary>
    public static string SignatureHeaderValue(string secret, long timestamp, byte[] body)
    {
        var t = timestamp.ToString(CultureInfo.InvariantCulture);
        return $"t={t},v1={Digests.HmacSha256Hex(Encoding.UTF8.GetBytes(secret), SignedPayload(t, body))}";
    }

    /// <summary>
    /// The timestamp and the <c>v1</c> signatures of a <c>Stripe-Signature</c> header (other entries
    /// are ignored). <c>Ok</c> is false without a numeric <c>t</c>; the list is empty without any <c>v1</c>.
    /// </summary>
    public static (string Timestamp, List<string> Signatures, bool Ok) ParseSignatureHeader(string header)
    {
        var timestamp = "";
        var ok = false;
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
                ok = true;
            }
            else if (key == "v1" && value.Length > 0)
            {
                signatures.Add(value.ToLowerInvariant());
            }
        }
        return (timestamp, signatures, ok);
    }

    /// <summary>
    /// Verify a <c>Stripe-Signature</c> header (null: absent) over a body with any of the secrets at
    /// <paramref name="now"/> (Unix seconds), rejecting timestamps more than
    /// <paramref name="tolerance"/> seconds away in either direction (0: no check). Returns the
    /// signed timestamp; missing_signature (no header, or no <c>v1</c>), invalid_signature,
    /// stale_callback.
    /// </summary>
    public static long VerifySignature(string driver, string? header, byte[] body, IReadOnlyList<string> secrets, long now, ulong tolerance)
    {
        if (header is null || header.Trim().Length == 0)
        {
            throw Errors.MissingSignature(driver);
        }
        var (timestamp, signatures, ok) = ParseSignatureHeader(header);
        if (!ok)
        {
            throw Errors.InvalidSignature(driver);
        }
        if (signatures.Count == 0)
        {
            throw Errors.MissingSignature(driver);
        }
        var payload = SignedPayload(timestamp, body);
        var matched = false;
        foreach (var secret in secrets)
        {
            if (secret.Length == 0)
            {
                continue;
            }
            var expected = Digests.HmacSha256Hex(Encoding.UTF8.GetBytes(secret), payload);
            foreach (var candidate in signatures)
            {
                if (Digests.HexEq(expected, candidate))
                {
                    matched = true;
                }
            }
        }
        if (!matched)
        {
            throw Errors.InvalidSignature(driver);
        }
        if (!long.TryParse(timestamp, NumberStyles.None, CultureInfo.InvariantCulture, out var signedAt))
        {
            throw Errors.InvalidSignature(driver);
        }
        var diff = BigInteger.Abs(new BigInteger(now) - signedAt);
        if (tolerance > 0 && diff > tolerance)
        {
            throw Errors.StaleCallback(driver);
        }
        return signedAt;
    }

    private static ulong Tolerance(DriverConfig config)
    {
        if (config.Get("webhook_tolerance") is { } v)
        {
            var t = v.Trim();
            if (t.Length > 0 && t.All(char.IsAsciiDigit) && ulong.TryParse(t, NumberStyles.None, CultureInfo.InvariantCulture, out var n))
            {
                return n;
            }
        }
        return DefaultTolerance;
    }

    /// <summary>The Stripe <c>payment_method_types</c> value of a method; invalid_request for one Checkout doesn't name.</summary>
    public static string MethodType(PaymentMethod method) => method.Type switch
    {
        MethodKind.Card or MethodKind.ApplePay or MethodKind.GooglePay => "card",
        MethodKind.Link => "link",
        MethodKind.PayPal => "paypal",
        MethodKind.Other => method.Value ?? "",
        _ => throw Errors.InvalidRequest($"Stripe Checkout doesn't offer {method}"),
    };

    private static PaymentMethod MethodOf(string kind, string? wallet) => kind switch
    {
        "card" => wallet switch
        {
            "apple_pay" => PaymentMethod.Simple(MethodKind.ApplePay),
            "google_pay" => PaymentMethod.Simple(MethodKind.GooglePay),
            _ => PaymentMethod.Card,
        },
        "link" => PaymentMethod.Simple(MethodKind.Link),
        "paypal" => PaymentMethod.Simple(MethodKind.PayPal),
        _ => PaymentMethod.Other(kind),
    };

    private static PaymentMethod? ChargeMethod(JsonNode? charge) =>
        Json.Text(charge, "/payment_method_details/type") is { } kind
            ? MethodOf(kind, Json.Text(charge, "/payment_method_details/card/wallet/type"))
            : null;

    /// <summary>
    /// The status of a PaymentIntent. <paramref name="session"/> says whether it belongs to a
    /// Checkout Session (the customer may retry a failed attempt on the page, so it stays pending).
    /// </summary>
    public static PaymentStatus IntentStatus(string status, bool session) => status switch
    {
        "succeeded" => PaymentStatus.Paid,
        "requires_capture" => PaymentStatus.Authorized,
        "canceled" => PaymentStatus.Cancelled,
        "requires_action" => PaymentStatus.RequiresAction,
        "requires_payment_method" when !session => PaymentStatus.Failed,
        _ => PaymentStatus.Pending,
    };

    /// <summary>The status of a Checkout Session (with its expanded PaymentIntent, when there is one).</summary>
    public static PaymentStatus SessionStatus(JsonNode? session)
    {
        var status = TextOr(session, "/status");
        var paid = TextOr(session, "/payment_status");
        var result = paid == "paid" ? PaymentStatus.Paid : status == "expired" ? PaymentStatus.Expired : PaymentStatus.Pending;
        if (Field(session, "payment_intent", out var intent) && intent is JsonObject)
        {
            switch (TextOr(intent, "/status"))
            {
                case "requires_capture":
                    if (result != PaymentStatus.Paid)
                    {
                        result = PaymentStatus.Authorized;
                    }
                    break;
                case "canceled":
                    if (result != PaymentStatus.Paid)
                    {
                        result = PaymentStatus.Cancelled;
                    }
                    break;
                case "succeeded":
                    result = PaymentStatus.Paid;
                    break;
            }
        }
        return result;
    }

    /// <summary>A paid charge's refund progress.</summary>
    private static PaymentStatus RefundedStatus(JsonNode? charge, PaymentStatus status)
    {
        if (status != PaymentStatus.Paid)
        {
            return status;
        }
        var amount = Integer(charge, "/amount") ?? 0;
        var refunded = Integer(charge, "/amount_refunded") ?? 0;
        if (refunded == 0)
        {
            return status;
        }
        return amount > 0 && refunded >= amount ? PaymentStatus.Refunded : PaymentStatus.PartiallyRefunded;
    }

    /// <summary>The saved card a PaymentIntent set up for later off-session charges.</summary>
    private static CardToken? SavedCard(JsonNode? intent)
    {
        if (TextOr(intent, "/setup_future_usage") != "off_session")
        {
            return null;
        }
        var customer = Json.FirstText(intent, "/customer/id", "/customer");
        if (customer is null)
        {
            return null;
        }
        if (!Field(intent, "payment_method", out var method))
        {
            return null;
        }
        string id;
        if (method is JsonObject)
        {
            if (Json.Text(method, "/id") is not { } t)
            {
                return null;
            }
            id = t;
        }
        else
        {
            if (Json.AsString(method) is not { } s)
            {
                return null;
            }
            id = s;
        }
        string? lastFour = null;
        string? brand = null;
        int? month = null;
        int? year = null;
        if (Field(method, "card", out var details))
        {
            lastFour = Json.Text(details, "/last4");
            brand = Json.Text(details, "/brand");
            if (Unsigned(details, "/exp_month") is { } m && m <= 255)
            {
                month = (int)m;
            }
            if (Unsigned(details, "/exp_year") is { } y && y <= 65535)
            {
                year = (int)y;
            }
        }
        return new CardToken
        {
            Token = id,
            ProviderCustomer = customer,
            LastFour = lastFour,
            Brand = brand,
            ExpiryMonth = month,
            ExpiryYear = year,
        };
    }

    private static (string Code, string Message) ErrorFields(JsonNode? body) =>
        (Json.FirstText(body, "/error/decline_code", "/error/code", "/error/type") ?? "", Json.Text(body, "/error/message") ?? "");

    private static string ReturnUrlWithSession(string url) =>
        url + (url.Contains('?', StringComparison.Ordinal) ? "&" : "?") + ReturnSessionParam + "={CHECKOUT_SESSION_ID}";

    private static string CancelUrl(string url) =>
        url + (url.Contains('?', StringComparison.Ordinal) ? "&" : "?") + "cancelled=1";

    /// <summary>Fill inquiry fields from a PaymentIntent (expanded <c>latest_charge</c> and <c>payment_method</c>).</summary>
    private static Inquiry ReadIntent(Inquiry inquiry, JsonNode? intent, string fallback)
    {
        inquiry = inquiry with { TransactionId = Json.Text(intent, "/id") };
        var hasCharge = Field(intent, "latest_charge", out var charge) && charge is JsonObject;
        if (inquiry.Status == PaymentStatus.Paid)
        {
            inquiry = inquiry with { Amount = MoneyAt(intent, "/amount_received", fallback) };
            if (hasCharge)
            {
                var refunded = MoneyAt(charge, "/amount_refunded", fallback);
                inquiry = inquiry with
                {
                    Status = RefundedStatus(charge, inquiry.Status),
                    Refunded = refunded is { Minor: > 0 } ? refunded : null,
                };
            }
        }
        if (hasCharge)
        {
            inquiry = inquiry with
            {
                Method = ChargeMethod(charge),
                PayerCountry = Json.Text(charge, "/payment_method_details/card/country"),
            };
            if (Field(charge, "balance_transaction", out var balance) && balance is JsonObject
                && Integer(balance, "/net") is { } net && Json.Text(balance, "/currency") is { } code && TryCurrency(code) is { } currency)
            {
                inquiry = inquiry with { Settled = FromWire(net, currency) };
            }
        }
        if (Field(intent, "presentment_details", out var details)
            && Integer(details, "/presentment_amount") is { } amount && Json.Text(details, "/presentment_currency") is { } pcode
            && TryCurrency(pcode) is { } pcurrency)
        {
            inquiry = inquiry with { CustomerPaid = FromWire(amount, pcurrency) };
        }
        return inquiry with { Card = SavedCard(intent) };
    }

    private static OperationStatus OperationStatusOf(string status) => status switch
    {
        "succeeded" or "canceled" => OperationStatus.Succeeded,
        "failed" => OperationStatus.Failed,
        _ => OperationStatus.Pending,
    };

    /// <summary>The form as a JSON object (the request recorded on the checkout).</summary>
    private static JsonObject FormJson(List<QueryPair> form)
    {
        var output = new JsonObject();
        foreach (var p in form)
        {
            output[p.Name] = p.Value;
        }
        return output;
    }

    private static string Truncate(string s, int n)
    {
        var sb = new StringBuilder();
        var count = 0;
        foreach (var rune in s.EnumerateRunes())
        {
            if (count++ >= n)
            {
                break;
            }
            sb.Append(rune.ToString());
        }
        return sb.ToString();
    }

    private static string? IntentIdOf(JsonNode? body) => Json.FirstText(body, "/payment_intent/id", "/payment_intent");

    private async Task<string?> SessionIntentAsync(Ctx ctx, DriverConfig config, string session)
    {
        var http = new ProviderHttp(config);
        var h = Headers(config);
        var response = http.Ensure(await http.GetAsync(ctx, Base(config) + "/v1/checkout/sessions/" + session, h), ErrorFields);
        return IntentIdOf(response.Body);
    }

    private async Task<string> IntentIdAsync(Ctx ctx, DriverConfig config, PaymentRef payment)
    {
        if (payment.TransactionId is { Length: > 0 } tx)
        {
            return tx;
        }
        var reference = payment.RequireProviderReference(config.Name);
        if (reference.StartsWith("pi_", StringComparison.Ordinal))
        {
            return reference;
        }
        return await SessionIntentAsync(ctx, config, reference)
            ?? throw Errors.InvalidState(payment.Reference, "without a PaymentIntent yet", "refunded or captured");
    }

    private static async Task<JsonNode?> PostAsync(Ctx ctx, DriverConfig config, string path, List<QueryPair> form, string key)
    {
        var http = new ProviderHttp(config);
        var h = WithKey(config, key);
        var response = http.Ensure(await http.PostFormAsync(ctx, Base(config) + path, h, form), ErrorFields);
        return response.Body;
    }

    public override ConfigKeys ConfigKeys => new(
        ["secret_key", "webhook_secret"],
        ["base_url", "api_version", "ui_mode", "capture", "adaptive_pricing", "account_country", "publishable_key", "webhook_tolerance"],
        ["secret_key", "webhook_secret"]);

    /// <summary>
    /// Stripe presents most ISO currencies; the minimums are the documented ones. Three-decimal
    /// amounts are kept to multiples of 10.
    /// </summary>
    public override Capabilities Capabilities => new()
    {
        Operations =
        [
            Operation.Checkout, Operation.Inquire, Operation.Refund, Operation.Void, Operation.Capture,
            Operation.Cancel, Operation.Webhook, Operation.Return, Operation.ChargeSavedCard,
        ],
        Methods = ["card", "apple_pay", "google_pay", "link"],
        SignatureCoversOutcome = true,
        SignedTimestamp = true,
        PartialRefunds = true,
        Currencies = new CurrencyFacts
        {
            Minimums = new Dictionary<string, long>(StringComparer.Ordinal) { ["USD"] = 50, ["EUR"] = 50, ["GBP"] = 30, ["AED"] = 200 },
            Granularity = ThreeDecimal.ToDictionary(c => c, _ => 10L, StringComparer.Ordinal),
        },
    };

    /// <summary>Create a Checkout Session.</summary>
    public override async Task<Checkout> CheckoutAsync(Ctx ctx, DriverConfig config, CheckoutRequest request)
    {
        var code = request.Amount.Currency;
        if (ThreeDecimal.Contains(code))
        {
            var country = config.Get("account_country");
            if (country is null || country.ToUpperInvariant() != "AE")
            {
                throw Errors.InvalidRequest($"Stripe takes {code} only on UAE accounts (account_country=AE)");
            }
        }
        var currency = code.ToLowerInvariant();
        var locale = request.Language == "ar" ? "ar" : "en";
        var form = new List<QueryPair>
        {
            new("mode", "payment"),
            new("client_reference_id", request.Reference),
            new("metadata[egypay_reference]", request.Reference),
            new("payment_intent_data[metadata][egypay_reference]", request.Reference),
            new("locale", locale),
        };
        // The lines must add up to the attempt's amount: one line for the whole amount otherwise.
        var items = request.ItemsOrTotal();
        BigInteger sum = 0;
        var sameCurrency = true;
        foreach (var item in items)
        {
            sum += new BigInteger(item.UnitPrice.Minor) * item.Quantity;
            sameCurrency = sameCurrency && item.UnitPrice.Currency == request.Amount.Currency;
        }
        List<(string Name, Money Price, long Quantity)> lines = sum == request.Amount.Minor && sameCurrency
            ? items.Select(i => (i.Name, i.UnitPrice, i.Quantity)).ToList()
            : [(request.DescriptionOr("Order " + request.Reference), request.Amount, 1L)];
        for (var i = 0; i < lines.Count; i++)
        {
            var l = lines[i];
            var prefix = $"line_items[{i.ToString(CultureInfo.InvariantCulture)}]";
            var wire = ToWire(l.Price);
            var name = Truncate(l.Name, 250);
            if (name.Trim().Length == 0)
            {
                name = request.Reference;
            }
            form.Add(new(prefix + "[quantity]", l.Quantity.ToString(CultureInfo.InvariantCulture)));
            form.Add(new(prefix + "[price_data][currency]", currency));
            form.Add(new(prefix + "[price_data][unit_amount]", wire.ToString(CultureInfo.InvariantCulture)));
            form.Add(new(prefix + "[price_data][product_data][name]", name));
        }
        foreach (var key in SortedKeys(request.Metadata.Select(p => p.Key)))
        {
            if (Json.AsString(request.Metadata[key]) is { } value && Encoding.UTF8.GetByteCount(key) <= 40
                && !key.StartsWith("egypay_", StringComparison.Ordinal))
            {
                form.Add(new("metadata[" + key + "]", Truncate(value, 500)));
            }
        }
        var mode = config.Get("ui_mode");
        var embedded = mode is "embedded_page" or "embedded";
        if (embedded)
        {
            form.Add(new("ui_mode", "embedded_page"));
            if (request.ReturnUrl is null)
            {
                throw Errors.InvalidRequest("an embedded Stripe Checkout needs a return URL");
            }
            form.Add(new("return_url", ReturnUrlWithSession(request.ReturnUrl)));
        }
        else if (request.ReturnUrl is not null)
        {
            form.Add(new("success_url", ReturnUrlWithSession(request.ReturnUrl)));
            form.Add(new("cancel_url", CancelUrl(request.ReturnUrl)));
        }
        var seconds = Math.Clamp(request.ExpiresIn ?? 24 * 3600, 1800, 24 * 3600);
        var expires = ctx.UnixNow() + seconds;
        form.Add(new("expires_at", expires.ToString(CultureInfo.InvariantCulture)));
        var save = request.OptionBool("save_card");
        if (Json.AsString(request.Options["provider_customer"]) is { } providerCustomer)
        {
            form.Add(new("customer", providerCustomer));
        }
        else
        {
            if (request.Customer.Email.Length > 0)
            {
                form.Add(new("customer_email", request.Customer.Email));
            }
            if (save)
            {
                form.Add(new("customer_creation", "always"));
            }
        }
        if (save)
        {
            form.Add(new("payment_intent_data[setup_future_usage]", "off_session"));
        }
        if (config.Get("capture") == "manual")
        {
            form.Add(new("payment_intent_data[capture_method]", "manual"));
        }
        if (config.Get("adaptive_pricing") is "false" or "0" or "off")
        {
            form.Add(new("adaptive_pricing[enabled]", "false"));
        }
        var types = new List<string>();
        foreach (var method in request.Methods)
        {
            var kind = MethodType(method);
            if (!types.Contains(kind))
            {
                types.Add(kind);
            }
        }
        for (var i = 0; i < types.Count; i++)
        {
            form.Add(new($"payment_method_types[{i.ToString(CultureInfo.InvariantCulture)}]", types[i]));
        }
        var http = new ProviderHttp(config);
        var h = WithKey(config, "egypay:" + request.Reference + ":checkout");
        var response = http.Ensure(await http.PostFormAsync(ctx, Base(config) + "/v1/checkout/sessions", h, form), ErrorFields);
        var session = Json.Text(response.Body, "/id") ?? throw Errors.Decode(config.Name, "the session has no id");
        CheckoutAction action;
        if (embedded)
        {
            action = new CheckoutAction.HostedSession(TextOr(response.Body, "/client_secret"), "", "https://js.stripe.com/v3/", config.Get("publishable_key"));
        }
        else
        {
            var url = Json.Text(response.Body, "/url") ?? throw Errors.Decode(config.Name, "the session has no url");
            action = new CheckoutAction.Redirect(url);
        }
        return new Checkout
        {
            Provider = config.Name,
            Reference = request.Reference,
            ProviderReference = session,
            Status = PaymentStatus.Pending,
            Action = action,
            Amount = request.Amount,
            RawRequest = http.Redact(FormJson(form)),
            RawResponse = http.Redact(response.Body),
        };
    }

    /// <summary>Read a PaymentIntent (<c>pi_…</c>) or a Checkout Session with its PaymentIntent expanded.</summary>
    public override async Task<Inquiry> InquireAsync(Ctx ctx, DriverConfig config, PaymentRef payment)
    {
        var id = payment.RequireProviderReference(config.Name);
        var http = new ProviderHttp(config);
        var fallback = payment.Amount.Currency;
        var h = Headers(config);
        if (id.StartsWith("pi_", StringComparison.Ordinal))
        {
            var response = http.Ensure(
                await http.GetAsync(ctx, Base(config) + "/v1/payment_intents/" + id, h,
                [
                    new("expand[]", "latest_charge.balance_transaction"),
                    new("expand[]", "payment_method"),
                ]),
                ErrorFields);
            var intent = response.Body;
            var raw = TextOr(intent, "/status");
            var inquiry = new Inquiry
            {
                Status = IntentStatus(raw, false),
                RawStatus = raw,
                Reference = Json.Text(intent, "/metadata/egypay_reference"),
                ProviderReference = id,
            };
            inquiry = ReadIntent(inquiry, intent, fallback);
            return inquiry with { Raw = http.Redact(intent) };
        }
        var sessionResponse = http.Ensure(
            await http.GetAsync(ctx, Base(config) + "/v1/checkout/sessions/" + id, h,
            [
                new("expand[]", "payment_intent"),
                new("expand[]", "payment_intent.latest_charge.balance_transaction"),
                new("expand[]", "payment_intent.payment_method"),
            ]),
            ErrorFields);
        var session = sessionResponse.Body;
        var sessionRaw = TextOr(session, "/status") + ":" + TextOr(session, "/payment_status");
        var result = new Inquiry
        {
            Status = SessionStatus(session),
            RawStatus = sessionRaw,
            Reference = Json.FirstText(session, "/metadata/egypay_reference", "/client_reference_id"),
            ProviderReference = id,
        };
        if (Field(session, "payment_intent", out var expanded) && expanded is JsonObject)
        {
            result = ReadIntent(result, expanded, fallback);
        }
        else if (result.Status == PaymentStatus.Paid)
        {
            result = result with { Amount = MoneyAt(session, "/amount_total", fallback) };
        }
        return result with { Raw = http.Redact(session) };
    }

    /// <summary>Refund part or all of the payment's PaymentIntent.</summary>
    public override async Task<OperationResult> RefundAsync(Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request)
    {
        var intent = await IntentIdAsync(ctx, config, payment);
        var wire = ToWire(request.Amount);
        var form = new List<QueryPair>
        {
            new("payment_intent", intent),
            new("amount", wire.ToString(CultureInfo.InvariantCulture)),
            new("metadata[egypay_reference]", payment.Reference),
            new("metadata[egypay_refund]", request.RefundReference),
        };
        if (request.Reason is "duplicate" or "fraudulent" or "requested_by_customer")
        {
            form.Add(new("reason", request.Reason));
        }
        var body = await PostAsync(ctx, config, "/v1/refunds", form, "egypay:" + request.RefundReference + ":refund");
        var status = TextOr(body, "/status") switch
        {
            "succeeded" => OperationStatus.Succeeded,
            "failed" or "canceled" => OperationStatus.Failed,
            _ => OperationStatus.Pending,
        };
        return new OperationResult
        {
            Status = status,
            ProviderId = Json.Text(body, "/id"),
            Amount = request.Amount,
            Raw = new ProviderHttp(config).Redact(body),
        };
    }

    /// <summary>Cancel the payment's PaymentIntent.</summary>
    public override async Task<OperationResult> VoidAsync(Ctx ctx, DriverConfig config, PaymentRef payment)
    {
        var intent = await IntentIdAsync(ctx, config, payment);
        var body = await PostAsync(ctx, config, "/v1/payment_intents/" + intent + "/cancel", [], "egypay:" + payment.Reference + ":cancel");
        return new OperationResult
        {
            Status = OperationStatusOf(TextOr(body, "/status")),
            ProviderId = Json.Text(body, "/id"),
            Amount = payment.Amount,
            Raw = new ProviderHttp(config).Redact(body),
        };
    }

    /// <summary>Capture an authorised PaymentIntent.</summary>
    public override async Task<OperationResult> CaptureAsync(Ctx ctx, DriverConfig config, PaymentRef payment, Money amount)
    {
        var intent = await IntentIdAsync(ctx, config, payment);
        var w = ToWire(amount).ToString(CultureInfo.InvariantCulture);
        var body = await PostAsync(
            ctx,
            config,
            "/v1/payment_intents/" + intent + "/capture",
            [new("amount_to_capture", w)],
            "egypay:" + payment.Reference + ":capture:" + w);
        return new OperationResult
        {
            Status = OperationStatusOf(TextOr(body, "/status")),
            ProviderId = Json.Text(body, "/id"),
            Amount = amount,
            Raw = new ProviderHttp(config).Redact(body),
        };
    }

    /// <summary>Expire an open Checkout Session (a PaymentIntent is voided).</summary>
    public override async Task<OperationResult> CancelAsync(Ctx ctx, DriverConfig config, PaymentRef payment)
    {
        var id = payment.RequireProviderReference(config.Name);
        if (id.StartsWith("pi_", StringComparison.Ordinal))
        {
            return await VoidAsync(ctx, config, payment);
        }
        var body = await PostAsync(ctx, config, "/v1/checkout/sessions/" + id + "/expire", [], "egypay:" + payment.Reference + ":cancel");
        return new OperationResult
        {
            Status = TextOr(body, "/status") == "expired" ? OperationStatus.Succeeded : OperationStatus.Failed,
            ProviderId = Json.Text(body, "/id"),
            Amount = payment.Amount,
            Raw = new ProviderHttp(config).Redact(body),
        };
    }

    /// <summary>Charge a saved card off-session with a confirmed PaymentIntent.</summary>
    public override async Task<Checkout> ChargeSavedAsync(Ctx ctx, DriverConfig config, CheckoutRequest request, CardToken card)
    {
        if (card.ProviderCustomer is null)
        {
            throw Errors.InvalidRequest("a saved Stripe card needs its customer");
        }
        var wire = ToWire(request.Amount);
        var form = new List<QueryPair>
        {
            new("amount", wire.ToString(CultureInfo.InvariantCulture)),
            new("currency", request.Amount.Currency.ToLowerInvariant()),
            new("customer", card.ProviderCustomer),
            new("payment_method", card.Token),
            new("off_session", "true"),
            new("confirm", "true"),
            new("metadata[egypay_reference]", request.Reference),
            new("metadata[egypay_flow]", "off_session"),
        };
        var http = new ProviderHttp(config);
        var h = WithKey(config, "egypay:" + request.Reference + ":charge");
        var response = http.Ensure(await http.PostFormAsync(ctx, Base(config) + "/v1/payment_intents", h, form), ErrorFields);
        var intent = response.Body;
        var id = Json.Text(intent, "/id") ?? throw Errors.Decode(config.Name, "the payment intent has no id");
        return new Checkout
        {
            Provider = config.Name,
            Reference = request.Reference,
            ProviderReference = id,
            Status = IntentStatus(TextOr(intent, "/status"), false),
            Action = new CheckoutAction.AwaitApproval("card", null),
            Amount = request.Amount,
            RawRequest = http.Redact(FormJson(form)),
            RawResponse = http.Redact(response.Body),
        };
    }

    /// <summary>Verify the <c>Stripe-Signature</c> header and normalise the event.</summary>
    public override Task<WebhookEvent> ParseWebhookAsync(Ctx ctx, DriverConfig config, IncomingRequest request)
    {
        try
        {
            var secret = config.Secret("webhook_secret");
            var secrets = secret.Split(',').Select(s => s.Trim()).ToList();
            var header = request.Header(SignatureHeader);
            var signedAt = VerifySignature(config.Name, header, request.Body, secrets, ctx.UnixNow(), Tolerance(config));
            var e = request.Json(config.Name);
            return Task.FromResult(ParseEvent(config, e, signedAt));
        }
        catch (EgypayException error)
        {
            return Task.FromException<WebhookEvent>(error);
        }
    }

    /// <summary>A <c>Stripe-Signature</c> header is present.</summary>
    public override bool ClaimsWebhook(IncomingRequest request) => request.Header(SignatureHeader) is not null;

    public override long WebhookTolerance => DefaultTolerance;

    /// <summary>The session id from the return; unsigned: it only names the session to ask about.</summary>
    public override Task<ReturnOutcome> VerifyReturnAsync(Ctx ctx, DriverConfig config, IncomingRequest request)
    {
        request.Fields().TryGetValue(ReturnSessionParam, out var id);
        var valid = id is { Length: > 0 } && !id.Contains('{', StringComparison.Ordinal);
        return Task.FromResult(new ReturnOutcome { ProviderReference = valid ? id : null });
    }

    /// <summary>The release train of an API version (<c>2026-12-16.endive</c> is <c>endive</c>).</summary>
    private static string Train(string version)
    {
        var i = version.LastIndexOf('.');
        return i >= 0 ? version[(i + 1)..] : version;
    }

    /// <summary>Normalise a verified event.</summary>
    private static WebhookEvent ParseEvent(DriverConfig config, JsonNode? e, long signedAt)
    {
        var objectFound = Json.TryPointer(e, "/data/object", out var obj);
        if (TextOr(e, "/object") == "v2.core.event" || !objectFound)
        {
            throw Errors.Config($"{config.Name}: a thin Stripe event; the webhook endpoint must send snapshot events");
        }
        var pinned = config.GetOr("api_version", ApiVersion);
        if (Json.Text(e, "/api_version") is { } version && Train(version) != Train(pinned))
        {
            throw Errors.InvalidRequest(
                $"{config.Name}: the webhook endpoint renders events with API version {version}, not the {Train(pinned)} release train egypay pins");
        }
        var id = TextOr(e, "/id");
        var kindName = TextOr(e, "/type");
        const string fallback = "USD";
        var kind = WebhookKind.Payment;
        PaymentStatus status;
        if (kindName is "checkout.session.completed" or "checkout.session.async_payment_succeeded")
        {
            status = SessionStatus(obj);
        }
        else if (kindName == "checkout.session.async_payment_failed")
        {
            status = PaymentStatus.Failed;
        }
        else if (kindName == "checkout.session.expired")
        {
            status = PaymentStatus.Expired;
        }
        else if (IntentEvents.Contains(kindName))
        {
            // A failed attempt inside a Checkout Session can be retried on the page; only an
            // off-session charge fails for good.
            var offSession = TextOr(obj, "/metadata/egypay_flow") == "off_session";
            status = kindName == "payment_intent.payment_failed" && offSession
                ? PaymentStatus.Failed
                : IntentStatus(TextOr(obj, "/status"), !offSession);
        }
        else if (kindName == "charge.refunded")
        {
            kind = WebhookKind.Refund;
            status = RefundedStatus(obj, PaymentStatus.Paid);
        }
        else if (kindName.StartsWith("refund.", StringComparison.Ordinal))
        {
            kind = WebhookKind.Refund;
            status = PaymentStatus.Paid;
        }
        else if (kindName.StartsWith("charge.dispute.", StringComparison.Ordinal))
        {
            kind = WebhookKind.Dispute;
            status = PaymentStatus.Paid;
        }
        else
        {
            status = PaymentStatus.Pending;
        }
        string? reference = null;
        string? providerReference = null;
        string? transactionId = null;
        Money? amount = null;
        Dispute? dispute = null;
        switch (TextOr(obj, "/object"))
        {
            case "checkout.session":
                reference = Json.FirstText(obj, "/metadata/egypay_reference", "/client_reference_id");
                providerReference = Json.Text(obj, "/id");
                transactionId = IntentIdOf(obj);
                if (status == PaymentStatus.Paid)
                {
                    amount = MoneyAt(obj, "/amount_total", fallback);
                }
                break;
            case "payment_intent":
                reference = Json.Text(obj, "/metadata/egypay_reference");
                transactionId = Json.Text(obj, "/id");
                if (status == PaymentStatus.Paid)
                {
                    amount = MoneyAt(obj, "/amount_received", fallback);
                }
                else if (status == PaymentStatus.Authorized)
                {
                    amount = MoneyAt(obj, "/amount_capturable", fallback);
                }
                break;
            case "charge":
                transactionId = Json.Text(obj, "/payment_intent");
                reference = Json.Text(obj, "/metadata/egypay_reference");
                if (kind == WebhookKind.Refund)
                {
                    amount = MoneyAt(obj, "/amount_refunded", fallback);
                }
                break;
            case "refund":
                transactionId = Json.Text(obj, "/payment_intent");
                reference = Json.Text(obj, "/metadata/egypay_reference");
                break;
            case "dispute":
                transactionId = Json.Text(obj, "/payment_intent");
                dispute = new Dispute(TextOr(obj, "/id"), TextOr(obj, "/status"), Json.Text(obj, "/reason"));
                amount = MoneyAt(obj, "/amount", fallback);
                break;
        }
        return new WebhookEvent
        {
            Provider = config.Name,
            Kind = kind,
            Status = status,
            RawStatus = kindName,
            EventKey = id.Length == 0
                ? $"stripe:{kindName}:{signedAt.ToString(CultureInfo.InvariantCulture)}"
                : "stripe:" + id,
            SignedAt = signedAt,
            Reference = reference,
            ProviderReference = providerReference,
            TransactionId = transactionId,
            Amount = amount,
            Dispute = dispute,
            Raw = Redact.Value(e, config.SecretValues()),
        };
    }
}
