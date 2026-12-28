using System.Collections.Concurrent;
using System.Globalization;
using System.Numerics;
using System.Security.Cryptography;
using System.Security.Cryptography.X509Certificates;
using System.Text;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;
using Egypay.Gateway;
using Egypay.Signature;

namespace Egypay.Drivers;

/// <summary>The parts of a PayPal webhook signature, from its headers.</summary>
public sealed record PaypalTransmission(string Id, string Time, string Signature, string CertUrl, string Algorithm);

/// <summary>
/// PayPal: Orders v2 (the PayPal wallet button flow), the capture that completes an approved
/// order, refunds, saved PayPal wallets (vault v3, opt-in) and webhooks verified locally against
/// PayPal's signing certificate.
/// </summary>
/// <remarks>
/// Credentials: <c>client_id</c>, <c>client_secret</c>. Options: <c>webhook_id</c> (required, part
/// of every signed message), <c>base_url</c>, <c>verify</c> (<c>local</c>, the default, or
/// <c>postback</c>), <c>cert_hosts</c> (comma-separated hosts the signing certificate may come
/// from), <c>webhook_tolerance</c> (seconds, default 4 days), <c>accept_simulator</c> (sandbox
/// only), <c>brand_name</c>, <c>expires_in</c> (seconds before an unapproved order counts as
/// expired, default 3 hours), <c>vault</c>.
/// An approved order isn't paid until the merchant captures it: egypay captures it once.
/// </remarks>
public sealed partial class PaypalGateway : GatewayBase
{
    /// <summary>The signing algorithm PayPal names in <c>paypal-auth-algo</c>.</summary>
    public const string AuthAlgo = "SHA256withRSA";

    /// <summary>The webhook id the Webhooks Simulator signs with.</summary>
    public const string SimulatorWebhookId = "WEBHOOK_ID";

    /// <summary>The default transmission-time window, in seconds (4 days: deliveries are retried for 3).</summary>
    public const long DefaultTolerance = 4 * 24 * 3600;

    /// <summary>The headers a PayPal webhook carries.</summary>
    public static readonly IReadOnlyList<string> TransmissionHeaders =
    [
        "paypal-transmission-id",
        "paypal-transmission-time",
        "paypal-transmission-sig",
        "paypal-cert-url",
        "paypal-auth-algo",
    ];

    /// <summary>The currencies PayPal takes (BRL, CNY and MYR only for in-country accounts).</summary>
    public static readonly IReadOnlyList<string> SupportedCurrencies =
    [
        "AUD", "BRL", "CAD", "CNY", "CZK", "DKK", "EUR", "HKD", "HUF", "ILS", "JPY", "MYR", "MXN",
        "TWD", "NZD", "NOK", "PHP", "PLN", "GBP", "SGD", "SEK", "CHF", "THB", "USD",
    ];

    private const string LiveHost = "https://api-m.paypal.com";
    private const string SandboxHost = "https://api-m.sandbox.paypal.com";

    // Currencies PayPal takes without decimals.
    private static readonly string[] ZeroDigit = ["HUF", "JPY", "TWD"];

    // Cached OAuth tokens, by base URL, client id and a hash of the secret.
    private static readonly ConcurrentDictionary<string, (string Token, long Expires)> Tokens = new(StringComparer.Ordinal);

    public PaypalGateway()
        : base("paypal")
    {
    }

    private static string Base(DriverConfig config) => config.BaseUrl(SandboxHost, LiveHost);

    /// <summary>
    /// A PayPal amount (<c>"20.73"</c>, <c>"500"</c> for zero-digit currencies) from egypay minor
    /// units; invalid_request for a currency PayPal doesn't take, or a fraction of a zero-digit one.
    /// </summary>
    public static string AmountValue(Money money)
    {
        var code = money.Currency;
        if (!SupportedCurrencies.Contains(code))
        {
            throw Errors.InvalidRequest($"PayPal doesn't take {code}; route it with a currency PayPal takes (USD, EUR, …)");
        }
        if (ZeroDigit.Contains(code))
        {
            var factor = (long)BigInteger.Pow(10, Currencies.Exponent(code));
            if (money.Minor % factor != 0)
            {
                throw Errors.InvalidRequest($"PayPal takes {code} in whole units");
            }
            return (money.Minor / factor).ToString(CultureInfo.InvariantCulture);
        }
        return Currencies.ToDecimal(money);
    }

    /// <summary>An egypay amount from PayPal's <c>{currency_code, value}</c>.</summary>
    public static Money? MoneyOf(JsonNode? value)
    {
        if (Json.Text(value, "/currency_code") is not { } code || Json.Text(value, "/value") is not { } amount)
        {
            return null;
        }
        try
        {
            return Currencies.FromDecimal(amount, Currencies.Parse(code));
        }
        catch (EgypayException)
        {
            return null;
        }
    }

    private static Money? MoneyAt(JsonNode? value, string path) =>
        Json.TryPointer(value, path, out var found) ? MoneyOf(found) : null;

    /// <summary>The CRC-32 (IEEE) of the raw body, as PayPal's signed message writes it.</summary>
    public static uint Crc32Of(byte[] body) => Digests.Crc32(body);

    /// <summary>The message PayPal signs: <c>{transmission_id}|{transmission_time}|{webhook_id}|{crc32}</c>.</summary>
    public static string SignedMessage(string transmissionId, string transmissionTime, string webhookId, byte[] body) =>
        $"{transmissionId}|{transmissionTime}|{webhookId}|{Crc32Of(body).ToString(CultureInfo.InvariantCulture)}";

    private static bool IsAlpha(char c) => c is (>= 'a' and <= 'z') or (>= 'A' and <= 'Z');

    private static bool IsDigit(char c) => c is >= '0' and <= '9';

    [GeneratedRegex(@"^[A-Za-z0-9\-._~!$&'()*+,;=:]*\z")]
    private static partial Regex HostChars();

    [GeneratedRegex(@"^[A-Za-z0-9_-]+\z")]
    private static partial Regex CertName();

    [GeneratedRegex(@"^[A-Za-z0-9+/]*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?\z")]
    private static partial Regex Base64Chars();

    [GeneratedRegex(@"^([0-9]{4})-([0-9]{2})-([0-9]{2})T([0-9]{1,2}):([0-9]{2}):([0-9]{2})(?:[.,][0-9]+)?(Z|[+-][0-9]{2}:[0-9]{2})\z")]
    private static partial Regex Rfc3339();

    /// <summary>
    /// The certificate URL, rebuilt from its host and path, when it is on an allowed host and on
    /// PayPal's certificate path (<c>https:</c> only, no port, no query); null otherwise: nothing is
    /// fetched.
    /// </summary>
    public static string? TrustedCertUrl(string raw, IReadOnlyList<string> hosts)
    {
        // A query or a fragment, even empty, is refused.
        if (raw.Contains('?', StringComparison.Ordinal) || raw.Contains('#', StringComparison.Ordinal))
        {
            return null;
        }
        var s = raw.Trim();
        // Control characters make the URL invalid.
        if (s.Any(ch => ch < 0x20 || ch == 0x7f))
        {
            return null;
        }
        // The scheme: a letter, then letters, digits, `+`, `-`, `.`, up to `:`.
        var colon = s.IndexOf(':', StringComparison.Ordinal);
        if (colon <= 0 || !IsAlpha(s[0]))
        {
            return null;
        }
        if (!s[1..colon].All(c => IsAlpha(c) || IsDigit(c) || c is '+' or '-' or '.'))
        {
            return null;
        }
        if (s[..colon].ToLowerInvariant() != "https")
        {
            return null;
        }
        var rest = s[(colon + 1)..];
        // Without `//` there is no host (or the URL is opaque).
        if (!rest.StartsWith("//", StringComparison.Ordinal))
        {
            return null;
        }
        var afterSlashes = rest[2..];
        var slash = afterSlashes.IndexOf('/', StringComparison.Ordinal);
        var authority = slash == -1 ? afterSlashes : afterSlashes[..slash];
        var path = slash == -1 ? "" : afterSlashes[slash..];
        if (authority.Contains('@', StringComparison.Ordinal))
        {
            return null;
        }
        string hostname;
        var port = "";
        if (authority.StartsWith('['))
        {
            var close = authority.IndexOf(']', StringComparison.Ordinal);
            if (close == -1)
            {
                return null;
            }
            hostname = authority[1..close];
            var after = authority[(close + 1)..];
            if (after.Length > 0)
            {
                if (!after.StartsWith(':'))
                {
                    return null;
                }
                port = after[1..];
            }
        }
        else
        {
            var last = authority.LastIndexOf(':');
            if (last == -1)
            {
                hostname = authority;
            }
            else
            {
                hostname = authority[..last];
                port = authority[(last + 1)..];
            }
            // Escapes and characters a host can't hold make the URL invalid.
            if (!HostChars().IsMatch(hostname))
            {
                return null;
            }
        }
        if (!port.All(IsDigit))
        {
            return null;
        }
        // The default port is no port.
        if (port.Length > 0 && port != "443")
        {
            return null;
        }
        var host = hostname.ToLowerInvariant();
        if (host.Length == 0 || !hosts.Any(h => h.ToLowerInvariant() == host))
        {
            return null;
        }
        const string prefix = "/v1/notifications/certs/CERT-";
        if (!path.StartsWith(prefix, StringComparison.Ordinal))
        {
            return null;
        }
        var name = path[prefix.Length..];
        if (!CertName().IsMatch(name))
        {
            return null;
        }
        return "https://" + host + path;
    }

    private static List<string> CertHosts(DriverConfig config)
    {
        if (config.Get("cert_hosts") is { } list)
        {
            return list.Split(',').Select(h => h.Trim().ToLowerInvariant()).Where(h => h.Length > 0).ToList();
        }
        return config.Mode == Mode.Live ? ["api.paypal.com"] : ["api.sandbox.paypal.com"];
    }

    /// <summary>Standard base64 (padded); <c>\r</c> and <c>\n</c> are ignored. Null when malformed.</summary>
    private static byte[]? DecodeBase64(string value)
    {
        var s = value.Replace("\r", "", StringComparison.Ordinal).Replace("\n", "", StringComparison.Ordinal);
        if (s.Length % 4 != 0 || !Base64Chars().IsMatch(s))
        {
            return null;
        }
        try
        {
            return Convert.FromBase64String(s);
        }
        catch (FormatException)
        {
            return null;
        }
    }

    /// <summary>The RSA key of a PEM or DER certificate.</summary>
    private static RSA? RsaKey(byte[] certificate)
    {
        var der = certificate;
        var textForm = Encoding.Latin1.GetString(certificate);
        if (textForm.StartsWith("-----BEGIN", StringComparison.Ordinal))
        {
            var body = new StringBuilder();
            var started = false;
            foreach (var l in textForm.Split('\n'))
            {
                var line = l.EndsWith('\r') ? l[..^1] : l;
                if (!started)
                {
                    started = line.StartsWith("-----BEGIN CERTIFICATE", StringComparison.Ordinal);
                    continue;
                }
                if (line.StartsWith("-----END", StringComparison.Ordinal))
                {
                    break;
                }
                body.Append(line);
            }
            var decoded = DecodeBase64(body.ToString().Trim());
            if (decoded is null)
            {
                return null;
            }
            der = decoded;
        }
        try
        {
            using var cert = X509CertificateLoader.LoadCertificate(der);
            return cert.GetRSAPublicKey();
        }
        catch (CryptographicException)
        {
            return null;
        }
    }

    /// <summary>
    /// Verifies signature (base64) over message with the certificate's RSA key (PKCS#1 v1.5,
    /// SHA-256, a 2048 to 8192-bit key). Certificate validity dates and chains are not checked: the
    /// certificate is trusted by where it comes from (<see cref="TrustedCertUrl"/>).
    /// </summary>
    public static bool VerifyRsa(byte[] certificate, byte[] message, string signature)
    {
        using var key = RsaKey(certificate);
        if (key is null)
        {
            return false;
        }
        var bits = key.KeySize;
        if (bits is < 2048 or > 8192)
        {
            return false;
        }
        var decoded = DecodeBase64(signature.Trim());
        if (decoded is null || decoded.Length != (bits + 7) / 8)
        {
            return false;
        }
        try
        {
            return key.VerifyData(message, decoded, HashAlgorithmName.SHA256, RSASignaturePadding.Pkcs1);
        }
        catch (CryptographicException)
        {
            return false;
        }
    }

    /// <summary>Reads the headers of a request; missing_signature when one is missing or empty.</summary>
    public static PaypalTransmission TransmissionFromRequest(string driver, IncomingRequest request)
    {
        var values = new List<string>();
        foreach (var name in TransmissionHeaders)
        {
            var v = request.Header(name)?.Trim();
            if (string.IsNullOrEmpty(v))
            {
                throw Errors.MissingSignature(driver);
            }
            values.Add(v);
        }
        return new PaypalTransmission(values[0], values[1], values[2], values[3], values[4]);
    }

    private static long FloorDiv(long a, long b) => (a / b) - ((a % b != 0 && (a < 0) != (b < 0)) ? 1 : 0);

    private static long DaysFromCivil(long y, long m, long d)
    {
        y -= m <= 2 ? 1 : 0;
        var era = FloorDiv(y, 400);
        var yoe = y - (era * 400);
        var doy = FloorDiv((153 * (m + (m > 2 ? -3 : 9))) + 2, 5) + d - 1;
        var doe = (yoe * 365) + FloorDiv(yoe, 4) - FloorDiv(yoe, 100) + doy;
        return (era * 146097) + doe - 719468;
    }

    private static int DaysIn(int month, int year)
    {
        if (month == 2)
        {
            return (year % 4 == 0 && year % 100 != 0) || year % 400 == 0 ? 29 : 28;
        }
        return month is 4 or 6 or 9 or 11 ? 30 : 31;
    }

    /// <summary>An RFC 3339 time in Unix seconds; null when it isn't one.</summary>
    public static long? ParseTime(string value)
    {
        var m = Rfc3339().Match(value);
        if (!m.Success)
        {
            return null;
        }
        int N(int i) => int.Parse(m.Groups[i].Value, NumberStyles.None, CultureInfo.InvariantCulture);
        int year = N(1), month = N(2), day = N(3), hour = N(4), minute = N(5), second = N(6);
        if (month < 1 || month > 12 || day < 1 || day > DaysIn(month, year))
        {
            return null;
        }
        if (hour >= 24 || minute >= 60 || second >= 60)
        {
            return null;
        }
        long offset = 0;
        var zone = m.Groups[7].Value;
        if (zone != "Z")
        {
            var zh = int.Parse(zone[1..3], NumberStyles.None, CultureInfo.InvariantCulture);
            var zm = int.Parse(zone[4..6], NumberStyles.None, CultureInfo.InvariantCulture);
            if (zh > 24 || zm > 60)
            {
                return null;
            }
            offset = ((zh * 3600) + (zm * 60)) * (zone[0] == '-' ? -1 : 1);
        }
        return (DaysFromCivil(year, month, day) * 86400) + (hour * 3600) + (minute * 60) + second - offset;
    }

    /// <summary>
    /// Checks a delivery's headers, fetches the certificate through keys (only from an allowed URL)
    /// and verifies the signature over the raw body at <paramref name="now"/> (Unix seconds):
    /// missing_signature, invalid_signature, stale_callback, and the key store's error when the
    /// certificate can't be fetched.
    /// </summary>
    public static async Task VerifyTransmissionAsync(Ctx ctx, DriverConfig config, IncomingRequest request, IKeyStore keys, long now)
    {
        var driver = config.Name;
        var transmission = TransmissionFromRequest(driver, request);
        if (transmission.Algorithm != AuthAlgo)
        {
            throw Errors.InvalidSignature(driver);
        }
        var webhookId = config.Get("webhook_id") ?? throw Errors.NotConfigured(driver, "webhook_id");
        ulong window = DefaultTolerance;
        if (config.Get("webhook_tolerance") is { } tolerance && tolerance.All(IsDigit)
            && ulong.TryParse(tolerance, NumberStyles.None, CultureInfo.InvariantCulture, out var t))
        {
            window = t;
        }
        var sent = ParseTime(transmission.Time) ?? throw Errors.InvalidSignature(driver);
        if (window > 0 && BigInteger.Abs(new BigInteger(now) - sent) > window)
        {
            throw Errors.StaleCallback(config.Driver);
        }
        if (config.Get("verify") == "postback")
        {
            await PostbackAsync(ctx, config, request, transmission, webhookId);
            return;
        }
        var certUrl = TrustedCertUrl(transmission.CertUrl, CertHosts(config)) ?? throw Errors.InvalidSignature(driver);
        var certificate = await keys.FetchAsync(ctx, driver, certUrl);
        var ids = new List<string> { webhookId };
        if (config.Mode == Mode.Sandbox && config.Get("accept_simulator") is "true" or "1")
        {
            ids.Add(SimulatorWebhookId);
        }
        foreach (var id in ids)
        {
            var message = SignedMessage(transmission.Id, transmission.Time, id, request.Body);
            if (VerifyRsa(certificate, Encoding.UTF8.GetBytes(message), transmission.Signature))
            {
                return;
            }
        }
        throw Errors.InvalidSignature(driver);
    }

    /// <summary>Asks PayPal's verify API, with the raw body spliced in as it was received.</summary>
    private static async Task PostbackAsync(Ctx ctx, DriverConfig config, IncomingRequest request, PaypalTransmission t, string webhookId)
    {
        string source;
        try
        {
            source = new UTF8Encoding(false, true).GetString(request.Body);
        }
        catch (DecoderFallbackException)
        {
            throw Errors.InvalidSignature(config.Name);
        }
        if (!Json.TryDecode(source, out _))
        {
            throw Errors.InvalidSignature(config.Name);
        }
        static string F(string value) => Json.EncodeString(value);
        var body =
            $"{{\"auth_algo\":{F(t.Algorithm)},\"cert_url\":{F(t.CertUrl)},\"transmission_id\":{F(t.Id)}," +
            $"\"transmission_sig\":{F(t.Signature)},\"transmission_time\":{F(t.Time)},\"webhook_id\":{F(webhookId)}," +
            $"\"webhook_event\":{source}}}";
        var response = await CallAsync(ctx, config, (http, token) =>
            http.PostRawJsonAsync(ctx, Base(config) + "/v1/notifications/verify-webhook-signature", [new Header("Authorization", "Bearer " + token)], body, true));
        if (Json.Text(response.Body, "/verification_status") == "SUCCESS")
        {
            return;
        }
        throw Errors.InvalidSignature(config.Name);
    }

    private static (string Code, string Message) ErrorFields(JsonNode? body) =>
        (Json.FirstText(body, "/details/0/issue", "/name", "/error") ?? "",
         Json.FirstText(body, "/details/0/description", "/message", "/error_description") ?? "");

    /// <summary>The issue code of a PayPal error response.</summary>
    private static string Issue(ProviderResponse response) => Json.FirstText(response.Body, "/details/0/issue", "/name") ?? "";

    private static string TextOr(JsonNode? value, string path) => Json.Text(value, path) ?? "";

    private static IEnumerable<JsonNode?> Links(JsonNode? value) =>
        value is JsonObject o && o["links"] is JsonArray list ? list : [];

    private static string? PayerAction(JsonNode? order)
    {
        foreach (var link in Links(order))
        {
            if (TextOr(link, "/rel") is "payer-action" or "approve")
            {
                return Json.Text(link, "/href");
            }
        }
        return null;
    }

    /// <summary>The status of an order (with its first capture, when there is one).</summary>
    public static PaymentStatus OrderStatus(JsonNode? order)
    {
        if (Json.TryPointer(order, "/purchase_units/0/payments/captures/0", out var capture))
        {
            return CaptureStatus(TextOr(capture, "/status"));
        }
        return TextOr(order, "/status") == "VOIDED" ? PaymentStatus.Cancelled : PaymentStatus.Pending;
    }

    /// <summary>The status of a capture.</summary>
    public static PaymentStatus CaptureStatus(string status) => status switch
    {
        "COMPLETED" => PaymentStatus.Paid,
        "DECLINED" or "FAILED" => PaymentStatus.Failed,
        "PARTIALLY_REFUNDED" => PaymentStatus.PartiallyRefunded,
        "REFUNDED" => PaymentStatus.Refunded,
        _ => PaymentStatus.Pending,
    };

    /// <summary>An int64 option, when it is one.</summary>
    private static long? IntOption(DriverConfig config, string key)
    {
        var v = config.Get(key);
        if (v is null)
        {
            return null;
        }
        var digits = v.StartsWith('+') || v.StartsWith('-') ? v[1..] : v;
        if (digits.Length == 0 || !digits.All(IsDigit))
        {
            return null;
        }
        return long.TryParse(v, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var n) ? n : null;
    }

    /// <summary>An inquiry from an order.</summary>
    private static Inquiry ReadOrder(Ctx ctx, DriverConfig config, JsonNode? order, PaymentRef payment)
    {
        var statusName = TextOr(order, "/status");
        var hasCapture = Json.TryPointer(order, "/purchase_units/0/payments/captures/0", out var capture);
        var status = OrderStatus(order);
        var raw = statusName;
        if (hasCapture)
        {
            raw = statusName + ":" + TextOr(capture, "/status");
            if (Json.Text(capture, "/status_details/reason") is { } reason)
            {
                raw += ":" + reason;
            }
        }
        // An order nobody approved in time is expired.
        if (!hasCapture && statusName is "CREATED" or "PAYER_ACTION_REQUIRED" or "SAVED"
            && Json.Text(order, "/create_time") is { } created && ParseTime(created) is { } t)
        {
            var limit = IntOption(config, "expires_in") ?? 3 * 3600;
            if (ctx.UnixNow() - t > limit)
            {
                status = PaymentStatus.Expired;
            }
        }
        string? transactionId = null;
        Money? amount = null;
        Money? settled = null;
        Money? refunded = null;
        if (hasCapture)
        {
            transactionId = Json.Text(capture, "/id");
            if (status is PaymentStatus.Paid or PaymentStatus.PartiallyRefunded or PaymentStatus.Refunded)
            {
                amount = MoneyAt(capture, "/amount");
                settled = MoneyAt(capture, "/seller_receivable_breakdown/net_amount");
            }
            if (status is PaymentStatus.PartiallyRefunded or PaymentStatus.Refunded)
            {
                BigInteger total = 0;
                if (Json.TryPointer(order, "/purchase_units/0/payments/refunds", out var list) && list is JsonArray refunds)
                {
                    foreach (var r in refunds)
                    {
                        if (TextOr(r, "/status") != "COMPLETED")
                        {
                            continue;
                        }
                        if (MoneyAt(r, "/amount") is { } m)
                        {
                            total += m.Minor;
                        }
                    }
                }
                if (amount is { } a && total > 0)
                {
                    refunded = new Money((long)total, a.Currency);
                }
            }
        }
        CardToken? card = null;
        if (Json.TryPointer(order, "/payment_source/paypal/attributes/vault", out var vault)
            && TextOr(vault, "/status") == "VAULTED" && Json.Text(vault, "/id") is { } vaultId)
        {
            card = new CardToken { Token = vaultId, Kind = "paypal", ProviderCustomer = Json.Text(vault, "/customer/id") };
        }
        return new Inquiry
        {
            Status = status,
            RawStatus = raw,
            Reference = Json.Text(order, "/purchase_units/0/custom_id") ?? payment.Reference,
            ProviderReference = Json.Text(order, "/id"),
            Method = PaymentMethod.Simple(MethodKind.PayPal),
            Completion = statusName == "APPROVED" && !hasCapture ? Gateway.Completion.Capture : null,
            TransactionId = transactionId,
            Amount = amount,
            Settled = settled,
            Refunded = refunded,
            PayerCountry = Json.FirstText(order, "/payer/address/country_code", "/payment_source/paypal/address/country_code"),
            Card = card,
            Raw = new ProviderHttp(config).Redact(order),
        };
    }

    /// <summary>A bearer token, from the cache unless fresh.</summary>
    private static async Task<string> TokenAsync(Ctx ctx, DriverConfig config, bool fresh)
    {
        var clientId = config.Secret("client_id");
        var secret = config.Secret("client_secret");
        // Client ids aren't secret: the cache is keyed by the secret too.
        var key = Base(config) + "|" + clientId + "|" + Digests.Sha256Hex(secret);
        var now = ctx.UnixNow();
        if (!fresh && Tokens.TryGetValue(key, out var cached) && cached.Expires > now)
        {
            return cached.Token;
        }
        var basic = Convert.ToBase64String(Encoding.UTF8.GetBytes(clientId + ":" + secret));
        var http = new ProviderHttp(config);
        var response = await http.PostFormAsync(
            ctx,
            Base(config) + "/v1/oauth2/token",
            [new Header("Authorization", "Basic " + basic)],
            [new QueryPair("grant_type", "client_credentials")]);
        if (response.Status == 401)
        {
            throw Errors.NotConfigured(config.Name, "valid client_id/client_secret (PayPal refused them)");
        }
        response = http.Ensure(response, ErrorFields);
        var access = Json.Text(response.Body, "/access_token") ?? throw Errors.Decode(config.Name, "no access token");
        long lifetime = 3600;
        if (Json.TryPointer(response.Body, "/expires_in", out var expires) && Json.NumberSource(expires) is { } source)
        {
            var digits = source.StartsWith('+') || source.StartsWith('-') ? source[1..] : source;
            if (digits.Length > 0 && digits.All(IsDigit)
                && long.TryParse(source, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var n))
            {
                lifetime = n;
            }
        }
        Tokens[key] = (access, now + Math.Max(lifetime - 300, 60));
        return access;
    }

    /// <summary>Sends a request with a bearer token; a 401 refreshes the token and retries once.</summary>
    private static async Task<ProviderResponse> CallAsync(Ctx ctx, DriverConfig config, Func<ProviderHttp, string, Task<ProviderResponse>> send)
    {
        var t = await TokenAsync(ctx, config, false);
        var response = await send(new ProviderHttp(config), t);
        if (response.Status != 401)
        {
            return response;
        }
        t = await TokenAsync(ctx, config, true);
        return await send(new ProviderHttp(config), t);
    }

    private static async Task<JsonNode?> GetOrderAsync(Ctx ctx, DriverConfig config, string id)
    {
        var url = Base(config) + "/v2/checkout/orders/" + id;
        var response = await CallAsync(ctx, config, (http, t) => http.GetAsync(ctx, url, [new Header("Authorization", "Bearer " + t)]));
        return new ProviderHttp(config).Ensure(response, ErrorFields).Body;
    }

    private static Task<ProviderResponse> PostAsync(Ctx ctx, DriverConfig config, string path, JsonNode? body, string requestId)
    {
        var url = Base(config) + path;
        return CallAsync(ctx, config, (http, t) => http.PostJsonAsync(
            ctx,
            url,
            [
                new Header("Authorization", "Bearer " + t),
                new Header("PayPal-Request-Id", requestId),
                new Header("Prefer", "return=representation"),
            ],
            body));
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

    private static JsonObject OrderBody(DriverConfig config, CheckoutRequest request)
    {
        var value = AmountValue(request.Amount);
        var unit = new JsonObject
        {
            ["reference_id"] = "default",
            ["custom_id"] = request.Reference,
            ["invoice_id"] = request.Reference,
            ["amount"] = new JsonObject { ["currency_code"] = request.Amount.Currency, ["value"] = value },
        };
        if (request.Description is not null)
        {
            unit["description"] = Truncate(request.Description, 127);
        }
        var experience = new JsonObject
        {
            ["user_action"] = "PAY_NOW",
            ["shipping_preference"] = "NO_SHIPPING",
            ["locale"] = request.Language == "ar" ? "ar-EG" : "en-US",
        };
        if (request.ReturnUrl is { } u)
        {
            var separator = u.Contains('?', StringComparison.Ordinal) ? "&" : "?";
            experience["return_url"] = u;
            experience["cancel_url"] = u + separator + "cancelled=1";
        }
        if (config.Get("brand_name") is { } brand)
        {
            experience["brand_name"] = Truncate(brand, 127);
        }
        var paypal = new JsonObject { ["experience_context"] = experience };
        if (request.OptionBool("save_card") && config.Get("vault") is "true" or "1")
        {
            var attributes = new JsonObject
            {
                ["vault"] = new JsonObject
                {
                    ["store_in_vault"] = "ON_SUCCESS",
                    ["usage_type"] = "MERCHANT",
                    ["customer_type"] = "CONSUMER",
                    ["permit_multiple_payment_tokens"] = false,
                },
            };
            if (Json.AsString(request.Options["provider_customer"]) is { } customer)
            {
                attributes["customer"] = new JsonObject { ["id"] = customer };
            }
            paypal["attributes"] = attributes;
        }
        return new JsonObject
        {
            ["intent"] = "CAPTURE",
            ["purchase_units"] = new JsonArray(unit),
            ["payment_source"] = new JsonObject { ["paypal"] = paypal },
        };
    }

    /// <summary>The capture id in a refund's <c>up</c> link.</summary>
    private static string? CaptureOfRefund(JsonNode? resource)
    {
        foreach (var link in Links(resource))
        {
            if (TextOr(link, "/rel") != "up" || Json.Text(link, "/href") is not { } href)
            {
                continue;
            }
            var parts = href.Split("/captures/");
            if (parts.Length > 1)
            {
                return parts[1].TrimEnd('/');
            }
        }
        return null;
    }

    /// <summary>Normalises a verified event.</summary>
    private static WebhookEvent ParseEvent(DriverConfig config, JsonNode? e)
    {
        var id = TextOr(e, "/id");
        var kindName = TextOr(e, "/event_type");
        var resource = Json.At(e, "/resource");
        var kind = WebhookKind.Payment;
        var status = PaymentStatus.Pending;
        if (kindName == "PAYMENT.CAPTURE.COMPLETED")
        {
            status = PaymentStatus.Paid;
        }
        else if (kindName is "PAYMENT.CAPTURE.DECLINED" or "PAYMENT.CAPTURE.DENIED")
        {
            status = PaymentStatus.Failed;
        }
        else if (kindName == "PAYMENT.CAPTURE.REFUNDED")
        {
            kind = WebhookKind.Refund;
            status = PaymentStatus.PartiallyRefunded;
        }
        else if (kindName is "PAYMENT.REFUND.PENDING" or "PAYMENT.REFUND.FAILED")
        {
            kind = WebhookKind.Refund;
            status = PaymentStatus.Paid;
        }
        else if (kindName == "PAYMENT.CAPTURE.REVERSED" || kindName.StartsWith("CUSTOMER.DISPUTE.", StringComparison.Ordinal))
        {
            kind = WebhookKind.Dispute;
            status = PaymentStatus.Paid;
        }
        // CHECKOUT.ORDER.APPROVED (a completion), PAYMENT.CAPTURE.PENDING and the rest are pending.
        string? reference = null;
        string? providerReference = null;
        string? transactionId = null;
        string? completion = null;
        string? payerCountry = null;
        Money? amount = null;
        Dispute? dispute = null;
        if (kindName == "CHECKOUT.ORDER.APPROVED")
        {
            providerReference = Json.Text(resource, "/id");
            reference = Json.Text(resource, "/purchase_units/0/custom_id");
            completion = Gateway.Completion.Capture;
            payerCountry = Json.Text(resource, "/payer/address/country_code");
        }
        else if (kindName == "PAYMENT.CAPTURE.REVERSED")
        {
            // A reversal's resource is a refund (PayPal took the money back), like a refund's.
            transactionId = CaptureOfRefund(resource);
            reference = Json.Text(resource, "/custom_id");
            dispute = new Dispute(TextOr(resource, "/id"), "reversed", Json.FirstText(resource, "/status_details/reason", "/note_to_payer"));
            amount = MoneyAt(resource, "/amount");
        }
        else if (kindName.StartsWith("CUSTOMER.DISPUTE.", StringComparison.Ordinal))
        {
            transactionId = Json.Text(resource, "/disputed_transactions/0/seller_transaction_id");
            dispute = new Dispute(TextOr(resource, "/dispute_id"), TextOr(resource, "/status"), Json.Text(resource, "/reason"));
        }
        else if (kind == WebhookKind.Refund)
        {
            transactionId = CaptureOfRefund(resource);
            reference = Json.Text(resource, "/custom_id");
            amount = MoneyAt(resource, "/amount");
        }
        else if (kindName.StartsWith("PAYMENT.CAPTURE.", StringComparison.Ordinal))
        {
            transactionId = Json.Text(resource, "/id");
            providerReference = Json.Text(resource, "/supplementary_data/related_ids/order_id");
            reference = Json.Text(resource, "/custom_id");
            if (status == PaymentStatus.Paid)
            {
                amount = MoneyAt(resource, "/amount");
            }
        }
        return new WebhookEvent
        {
            Provider = config.Name,
            Kind = kind,
            Status = status,
            RawStatus = kindName,
            EventKey = "paypal:" + id,
            Reference = reference,
            ProviderReference = providerReference,
            TransactionId = transactionId,
            Completion = completion,
            PayerCountry = payerCountry,
            Amount = amount,
            Dispute = dispute,
            Method = PaymentMethod.Simple(MethodKind.PayPal),
            Raw = Redact.Value(e, config.SecretValues()),
        };
    }

    public override ConfigKeys ConfigKeys => new(
        ["client_id", "client_secret"],
        [
            "webhook_id", "base_url", "verify", "cert_hosts", "webhook_tolerance",
            "accept_simulator", "brand_name", "expires_in", "vault", "account_country",
        ],
        ["client_id", "client_secret", "webhook_id"]);

    public override Capabilities Capabilities => new()
    {
        Operations =
        [
            Operation.Checkout, Operation.Inquire, Operation.Refund, Operation.Complete, Operation.Webhook,
            Operation.Return, Operation.ChargeSavedCard,
        ],
        Methods = ["paypal"],
        SignatureCoversOutcome = true,
        SignedTimestamp = true,
        PartialRefunds = true,
        Currencies = new CurrencyFacts
        {
            Currencies = SupportedCurrencies,
            Granularity = new Dictionary<string, long>(StringComparer.Ordinal) { ["HUF"] = 100, ["TWD"] = 100 },
        },
    };

    /// <summary>Creates an order and returns its approval link.</summary>
    public override async Task<Checkout> CheckoutAsync(Ctx ctx, DriverConfig config, CheckoutRequest request)
    {
        var body = OrderBody(config, request);
        var http = new ProviderHttp(config);
        var response = await PostAsync(ctx, config, "/v2/checkout/orders", body, "egypay:" + request.Reference + ":create");
        if (Issue(response) == "DUPLICATE_INVOICE_ID")
        {
            // An order for this reference may already exist: in doubt, never fail over.
            throw Errors.Provider(config.Name, 409, "DUPLICATE_INVOICE_ID", "PayPal already has an order for this reference");
        }
        response = http.Ensure(response, ErrorFields);
        var order = response.Body;
        var id = Json.Text(order, "/id") ?? throw Errors.Decode(config.Name, "no order id");
        var url = PayerAction(order) ?? throw Errors.Decode(config.Name, "no payer-action link");
        return new Checkout
        {
            Provider = config.Name,
            Reference = request.Reference,
            ProviderReference = id,
            Status = PaymentStatus.Pending,
            Action = new CheckoutAction.Redirect(url),
            Amount = request.Amount,
            RawRequest = http.Redact(body),
            RawResponse = http.Redact(order),
        };
    }

    /// <summary>Reads the order.</summary>
    public override async Task<Inquiry> InquireAsync(Ctx ctx, DriverConfig config, PaymentRef payment)
    {
        var id = payment.RequireProviderReference(config.Name);
        var order = await GetOrderAsync(ctx, config, id);
        return ReadOrder(ctx, config, order, payment);
    }

    /// <summary>Captures the approved order (idempotent through its request id).</summary>
    public override async Task<Inquiry> CompleteAsync(Ctx ctx, DriverConfig config, PaymentRef payment)
    {
        var id = payment.RequireProviderReference(config.Name);
        var response = await PostAsync(ctx, config, "/v2/checkout/orders/" + id + "/capture", new JsonObject(), "egypay:" + payment.Reference + ":complete");
        if (response.Successful)
        {
            return ReadOrder(ctx, config, response.Body, payment);
        }
        var code = Issue(response);
        switch (code)
        {
            // Already captured (by an earlier call), or not approved yet: what the order says.
            case "ORDER_ALREADY_CAPTURED":
            case "ORDER_NOT_APPROVED":
            case "PAYER_ACTION_REQUIRED":
            case "INSTRUMENT_DECLINED":
                return await InquireAsync(ctx, config, payment);
            case "TRANSACTION_REFUSED":
            case "MAX_NUMBER_OF_PAYMENT_ATTEMPTS_EXCEEDED":
                return new Inquiry
                {
                    Status = PaymentStatus.Failed,
                    RawStatus = code,
                    ProviderReference = id,
                    Raw = new ProviderHttp(config).Redact(response.Body),
                };
            // Another request is completing it: in doubt, retried with the same request id.
            case "PREVIOUS_REQUEST_IN_PROGRESS":
            case "ORDER_COMPLETION_IN_PROGRESS":
            case "RESOURCE_CONFLICT":
                throw Errors.Provider(config.Name, 409, code, "PayPal is still completing this order");
        }
        throw new ProviderHttp(config).ProviderError(response, ErrorFields);
    }

    /// <summary>Refunds part or all of the order's capture.</summary>
    public override async Task<OperationResult> RefundAsync(Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request)
    {
        string capture;
        if (payment.TransactionId is { Length: > 0 } tx)
        {
            capture = tx;
        }
        else
        {
            var inquiry = await InquireAsync(ctx, config, payment);
            capture = inquiry.TransactionId ?? throw Errors.InvalidState(payment.Reference, "not captured", "refunded");
        }
        var value = AmountValue(request.Amount);
        var body = new JsonObject
        {
            ["amount"] = new JsonObject { ["currency_code"] = request.Amount.Currency, ["value"] = value },
            ["invoice_id"] = request.RefundReference,
        };
        if (request.Reason is not null)
        {
            body["note_to_payer"] = Truncate(request.Reason, 255);
        }
        var http = new ProviderHttp(config);
        var response = await PostAsync(ctx, config, "/v2/payments/captures/" + capture + "/refund", body, "egypay:" + request.RefundReference + ":refund");
        response = http.Ensure(response, ErrorFields);
        var status = TextOr(response.Body, "/status") switch
        {
            "COMPLETED" => OperationStatus.Succeeded,
            "FAILED" or "CANCELLED" => OperationStatus.Failed,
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

    /// <summary>Charges a vaulted PayPal wallet with a new order.</summary>
    public override async Task<Checkout> ChargeSavedAsync(Ctx ctx, DriverConfig config, CheckoutRequest request, CardToken card)
    {
        var value = AmountValue(request.Amount);
        var body = new JsonObject
        {
            ["intent"] = "CAPTURE",
            ["purchase_units"] = new JsonArray(new JsonObject
            {
                ["reference_id"] = "default",
                ["custom_id"] = request.Reference,
                ["invoice_id"] = request.Reference,
                ["amount"] = new JsonObject { ["currency_code"] = request.Amount.Currency, ["value"] = value },
            }),
            ["payment_source"] = new JsonObject { ["paypal"] = new JsonObject { ["vault_id"] = card.Token } },
        };
        var http = new ProviderHttp(config);
        var response = await PostAsync(ctx, config, "/v2/checkout/orders", body, "egypay:" + request.Reference + ":create");
        response = http.Ensure(response, ErrorFields);
        var order = response.Body;
        var id = Json.Text(order, "/id") ?? throw Errors.Decode(config.Name, "no order id");
        return new Checkout
        {
            Provider = config.Name,
            Reference = request.Reference,
            ProviderReference = id,
            Status = OrderStatus(order),
            Action = new CheckoutAction.AwaitApproval("paypal", null),
            Amount = request.Amount,
            RawRequest = http.Redact(body),
            RawResponse = http.Redact(order),
        };
    }

    /// <summary>Refuses: verification needs the signing certificate, so only <see cref="VerifyWebhookAsync"/> verifies.</summary>
    public override Task<WebhookEvent> ParseWebhookAsync(Ctx ctx, DriverConfig config, IncomingRequest request) =>
        Task.FromException<WebhookEvent>(Errors.Config($"{config.Name}: PayPal webhooks are verified asynchronously"));

    /// <summary>Verifies a delivery against PayPal's signing certificate and normalises it.</summary>
    public override async Task<WebhookEvent> VerifyWebhookAsync(Ctx ctx, DriverConfig config, IncomingRequest request, IKeyStore keys)
    {
        await VerifyTransmissionAsync(ctx, config, request, keys, ctx.UnixNow());
        var e = request.Json(config.Name);
        var parsed = ParseEvent(config, e);
        if (request.Header(TransmissionHeaders[1]) is { } v && ParseTime(v.Trim()) is { } t)
        {
            parsed = parsed with { SignedAt = t };
        }
        return parsed;
    }

    /// <summary>Every PayPal transmission header is present.</summary>
    public override bool ClaimsWebhook(IncomingRequest request) => TransmissionHeaders.All(name => request.Header(name) is not null);

    public override long WebhookTolerance => DefaultTolerance;

    /// <summary>Reads the order id: PayPal returns <c>?token=&lt;order id&gt;&amp;PayerID=…</c>, unsigned.</summary>
    public override Task<ReturnOutcome> VerifyReturnAsync(Ctx ctx, DriverConfig config, IncomingRequest request)
    {
        request.Fields().TryGetValue("token", out var id);
        return Task.FromResult(new ReturnOutcome { ProviderReference = id is { Length: > 0 } ? id : null });
    }
}
