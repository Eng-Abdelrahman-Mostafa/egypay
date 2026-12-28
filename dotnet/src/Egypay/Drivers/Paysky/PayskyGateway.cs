using System.Globalization;
using System.Numerics;
using System.Text.Json.Nodes;
using Egypay.Gateway;
using Egypay.Signature;

namespace Egypay.Drivers;

/// <summary>
/// PaySky OMNI: the PayForm Plus lightbox (there is no server-side create call), signed server
/// notifications and the FilterTransactions data service.
/// </summary>
/// <remarks>
/// Credentials: <c>secret_key</c> (hex). Options: <c>merchant_id</c>, <c>terminal_id</c>,
/// <c>script_url</c>, <c>inquiry_url</c>.
///
/// The notification signature covers the amount, currency, merchant and terminal but not the
/// outcome (<c>ActionCode</c>) or your reference, so the capabilities say the signature does not
/// cover the outcome and the webhook pipeline confirms with an inquiry before settling. PaySky has
/// no public refund or void API.
/// </remarks>
public sealed class PayskyGateway : GatewayBase
{
    /// <summary>The fields a server notification's <c>SecureHash</c> covers.</summary>
    public static readonly IReadOnlyList<string> NotificationFields = ["Amount", "Currency", "DateTimeLocalTrxn", "MerchantId", "TerminalId"];

    public PayskyGateway()
        : base("paysky")
    {
    }

    /// <summary>
    /// <c>UPPER(hex(HMAC_SHA256(hex_decode(secret), "k1=v1&amp;k2=v2…")))</c> with the fields sorted
    /// by name. A secret that isn't hex is a config error.
    /// </summary>
    public static string SecureHash(string secretHex, IReadOnlyDictionary<string, string> fields)
    {
        var trimmed = secretHex.Trim();
        if (trimmed.Length % 2 != 0 || !trimmed.All(char.IsAsciiHexDigit))
        {
            throw Errors.Config("the PaySky secret_key must be hex");
        }
        var key = Convert.FromHexString(trimmed);
        var message = string.Join("&", SortedKeys(fields.Keys).Select(name => name + "=" + fields[name]));
        return Digests.HmacSha256Hex(key, System.Text.Encoding.UTF8.GetBytes(message)).ToUpperInvariant();
    }

    /// <summary>The notification fields a test or a replay tool signs, as a JSON object with its <c>SecureHash</c>.</summary>
    public static JsonObject SignedNotification(string secretHex, IEnumerable<(string Name, string Value)> fields)
    {
        var output = new JsonObject();
        foreach (var (k, v) in fields)
        {
            output[k] = v;
        }
        var signedFields = new Dictionary<string, string>(StringComparer.Ordinal);
        foreach (var key in NotificationFields)
        {
            signedFields[key] = output.TryGetPropertyValue(key, out var v) ? Json.ValueText(v) : "";
        }
        output["SecureHash"] = SecureHash(secretHex, signedFields);
        return output;
    }

    private static string ScriptUrl(DriverConfig config) =>
        config.Get("script_url") ?? (config.Mode == Mode.Live
            ? "https://cube.paysky.io:6006/js/LightBox.js"
            : "https://grey.paysky.io:9006/invchost/JS/LightBox.js");

    private static string InquiryUrl(DriverConfig config) =>
        config.Get("inquiry_url") ?? (config.Mode == Mode.Live
            ? "https://cube.paysky.io/cube/paylink.svc/api/FilterTransactions"
            : "https://grey.paysky.io/cube/paylink.svc/api/FilterTransactions");

    private static string CurrencyOf(string? code)
    {
        if (code is null)
        {
            return "EGP";
        }
        if (code.Length > 0 && code.All(char.IsAsciiDigit) && BigInteger.Parse(code, CultureInfo.InvariantCulture) <= 65535)
        {
            if (Currencies.FromNumeric(int.Parse(code, CultureInfo.InvariantCulture)) is { } c)
            {
                return c;
            }
        }
        try
        {
            return Currencies.Parse(code);
        }
        catch (EgypayException)
        {
            return "EGP";
        }
    }

    private static PaymentMethod MethodOf(string paidThrough)
    {
        var lower = paidThrough.ToLowerInvariant();
        return lower switch
        {
            "card" => PaymentMethod.Card,
            "tahweel" or "wallet" => PaymentMethod.Wallet("any"),
            "mvisa" or "qr" => PaymentMethod.Simple(MethodKind.Meeza),
            _ => PaymentMethod.Other(lower),
        };
    }

    private static (string Code, string Message) MessageField(JsonNode? body) => ("", Json.FirstText(body, "/Message") ?? "");

    private static string? FirstNonEmpty(Dictionary<string, string> fields, params string[] keys)
    {
        foreach (var key in keys)
        {
            if (fields.TryGetValue(key, out var v) && v.Length > 0 && v != "null")
            {
                return v;
            }
        }
        return null;
    }

    /// <summary>A base-10 signed 64-bit integer (Go's strconv.ParseInt).</summary>
    internal static long? ParseI64(string s)
    {
        var digits = s.Length > 0 && (s[0] == '+' || s[0] == '-') ? s[1..] : s;
        if (digits.Length == 0 || !digits.All(char.IsAsciiDigit))
        {
            return null;
        }
        return long.TryParse(s, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var n) ? n : null;
    }

    private static string Pad(int n) => n.ToString("00", CultureInfo.InvariantCulture);

    public override ConfigKeys ConfigKeys { get; } = new(
        ["secret_key"],
        ["merchant_id", "terminal_id", "script_url", "inquiry_url"],
        ["secret_key", "merchant_id", "terminal_id"]);

    public override Capabilities Capabilities { get; } = new()
    {
        Operations = [Operation.Checkout, Operation.Inquire, Operation.Webhook],
        Methods = ["card", "wallet", "meeza"],
        SignatureCoversOutcome = false,
        SignedTimestamp = false,
        PartialRefunds = false,
        Currencies = CurrencyFacts.Of(),
    };

    public override Task<Checkout> CheckoutAsync(Ctx ctx, DriverConfig config, CheckoutRequest request)
    {
        var secret = config.Secret("secret_key");
        var merchant = config.Require("merchant_id");
        var terminal = config.Require("terminal_id");
        var t = ctx.Now().ToUniversalTime();
        var when = t.Year.ToString(CultureInfo.InvariantCulture) + Pad(t.Month) + Pad(t.Day) + Pad(t.Hour) + Pad(t.Minute);
        var amount = request.Amount.Minor.ToString(CultureInfo.InvariantCulture);
        var hash = SecureHash(secret, new Dictionary<string, string>(StringComparer.Ordinal)
        {
            ["Amount"] = amount,
            ["DateTimeLocalTrxn"] = when,
            ["MerchantId"] = merchant,
            ["MerchantReference"] = request.Reference,
            ["TerminalId"] = terminal,
        });
        var parameters = new JsonObject
        {
            ["MID"] = merchant,
            ["TID"] = terminal,
            ["AmountTrxn"] = amount,
            ["MerchantReference"] = request.Reference,
            ["TrxDateTime"] = when,
            ["SecureHash"] = hash,
        };
        return Task.FromResult(new Checkout
        {
            Provider = config.Name,
            Reference = request.Reference,
            ProviderReference = null,
            Status = PaymentStatus.Pending,
            Action = new CheckoutAction.Lightbox(ScriptUrl(config), parameters),
            Amount = request.Amount,
            RawRequest = Redact.Value(parameters, config.SecretValues()),
            RawResponse = null,
        });
    }

    public override async Task<Inquiry> InquireAsync(Ctx ctx, DriverConfig config, PaymentRef payment)
    {
        var secret = config.Secret("secret_key");
        var merchant = config.Require("merchant_id");
        var terminal = config.Require("terminal_id");
        var t = ctx.Now().ToUniversalTime();
        var when = Pad(t.Year % 100) + Pad(t.Month) + Pad(t.Day) + Pad(t.Hour) + Pad(t.Minute) + Pad(t.Second);
        var hash = SecureHash(secret, new Dictionary<string, string>(StringComparer.Ordinal)
        {
            ["DateTimeLocalTrxn"] = when,
            ["MerchantId"] = merchant,
            ["TerminalId"] = terminal,
        });
        var body = new JsonObject
        {
            ["MerchantReference"] = payment.Reference,
            ["TerminalId"] = terminal,
            ["MerchantId"] = merchant,
            ["DisplayLength"] = "10",
            ["DisplayStart"] = "0",
            ["DateTimeLocalTrxn"] = when,
            ["SecureHash"] = hash,
        };
        var http = new ProviderHttp(config);
        var response = http.Ensure(await http.PostJsonReadOnlyAsync(ctx, InquiryUrl(config), [], body), MessageField);
        if (Json.TryPointer(response.Body, "/Success", out var success) && Json.Kind(success) == System.Text.Json.JsonValueKind.False)
        {
            throw http.ProviderError(response, MessageField);
        }
        var transactions = new List<JsonNode?>();
        if (Json.TryPointer(response.Body, "/Transactions", out var days) && days is JsonArray dayList)
        {
            foreach (var day in dayList)
            {
                IEnumerable<JsonNode?> entries = [day];
                if (Json.TryPointer(day, "/DateTransactions", out var inner) && inner is JsonArray innerList)
                {
                    entries = innerList;
                }
                foreach (var entry in entries)
                {
                    if (Json.Text(entry, "/MerchantReference") == payment.Reference)
                    {
                        transactions.Add(entry);
                    }
                }
            }
        }
        JsonNode? chosen = null;
        var found = false;
        foreach (var entry in transactions)
        {
            if (Json.Text(entry, "/Status") is { } s && s.Equals("approved", StringComparison.OrdinalIgnoreCase))
            {
                chosen = entry;
                found = true;
                break;
            }
        }
        if (!found && transactions.Count > 0)
        {
            chosen = transactions[0];
            found = true;
        }
        if (!found)
        {
            return new Inquiry
            {
                Status = PaymentStatus.Pending,
                RawStatus = "not_found",
                Reference = payment.Reference,
                Raw = http.Redact(response.Body),
            };
        }
        var statusText = Json.Text(chosen, "/Status") ?? "";
        var kind = (Json.Text(chosen, "/TransType") ?? "").ToLowerInvariant();
        PaymentStatus status;
        if (!statusText.Equals("approved", StringComparison.OrdinalIgnoreCase))
        {
            status = PaymentStatus.Failed;
        }
        else if (kind.Contains("refund", StringComparison.Ordinal))
        {
            status = PaymentStatus.Refunded;
        }
        else if (kind.Contains("void", StringComparison.Ordinal) || kind.Contains("reverse", StringComparison.Ordinal))
        {
            status = PaymentStatus.Voided;
        }
        else
        {
            status = PaymentStatus.Paid;
        }
        Money? amount = null;
        if (Json.Text(chosen, "/Amnt") is { } amnt && ParseI64(amnt) is { } minor)
        {
            amount = new Money(minor, CurrencyOf(Json.Text(chosen, "/Currency")));
        }
        return new Inquiry
        {
            Status = status,
            RawStatus = statusText + ":" + kind,
            Reference = payment.Reference,
            TransactionId = Json.FirstText(chosen, "/RRN", "/ReceiptNo", "/STAN"),
            Amount = amount,
            Raw = http.Redact(response.Body),
        };
    }

    public override Task<WebhookEvent> ParseWebhookAsync(Ctx ctx, DriverConfig config, IncomingRequest request)
    {
        var secret = config.Secret("secret_key");
        var fields = request.Fields();
        if (!fields.TryGetValue("SecureHash", out var received) || received.Length == 0)
        {
            throw Errors.MissingSignature(config.Name);
        }
        var signedFields = new Dictionary<string, string>(StringComparer.Ordinal);
        foreach (var key in NotificationFields)
        {
            signedFields[key] = fields.TryGetValue(key, out var v) ? v : "";
        }
        var expected = SecureHash(secret, signedFields);
        if (!Digests.HexEq(expected, received))
        {
            throw Errors.InvalidSignature(config.Name);
        }
        // A valid notification for another merchant or terminal is not ours.
        if (config.Get("merchant_id") is { } mid && fields.TryGetValue("MerchantId", out var gotMid) && gotMid != mid)
        {
            throw Errors.InvalidSignature(config.Name);
        }
        if (config.Get("terminal_id") is { } tid && fields.TryGetValue("TerminalId", out var gotTid) && gotTid != tid)
        {
            throw Errors.InvalidSignature(config.Name);
        }
        var action = fields.GetValueOrDefault("ActionCode", "");
        var txnType = fields.GetValueOrDefault("TxnType", "1");
        var kind = WebhookKind.Payment;
        var status = PaymentStatus.Failed;
        if (action == "00")
        {
            (kind, status) = txnType switch
            {
                "2" => (WebhookKind.Refund, PaymentStatus.Refunded),
                "3" => (WebhookKind.Void, PaymentStatus.Voided),
                "4" => (WebhookKind.Void, PaymentStatus.Paid),
                _ => (WebhookKind.Payment, PaymentStatus.Paid),
            };
        }
        var system = FirstNonEmpty(fields, "SystemReference", "NetworkReference") ?? "";
        Money? amount = null;
        if (fields.TryGetValue("Amount", out var amountText) && ParseI64(amountText) is { } minor)
        {
            amount = new Money(minor, CurrencyOf(fields.TryGetValue("Currency", out var cur) ? cur : null));
        }
        var raw = new JsonObject();
        foreach (var (k, v) in fields)
        {
            raw[k] = v;
        }
        return Task.FromResult(new WebhookEvent
        {
            Provider = config.Name,
            Status = status,
            RawStatus = action + ":" + txnType,
            EventKey = $"{system}:{fields.GetValueOrDefault("DateTimeLocalTrxn", "")}:{txnType}:{action}",
            Kind = kind,
            Reference = FirstNonEmpty(fields, "MerchantReference"),
            TransactionId = system.Length == 0 ? null : system,
            Amount = amount,
            Method = fields.TryGetValue("PaidThrough", out var paid) ? MethodOf(paid) : null,
            Raw = Redact.Value(raw, config.SecretValues()),
        });
    }

    public override WebhookAck WebhookAck { get; } = new(200, "application/json", "{\"Message\":\"Success\",\"Success\":true}");
}
