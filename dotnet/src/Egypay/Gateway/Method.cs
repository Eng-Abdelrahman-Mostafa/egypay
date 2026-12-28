using System.Text.Json.Nodes;

namespace Egypay.Gateway;

/// <summary>The payment method kinds.</summary>
public static class MethodKind
{
    public const string Card = "card";
    public const string Wallet = "wallet";
    public const string FawryReference = "fawry_reference";
    public const string Kiosk = "kiosk";
    public const string Bnpl = "bnpl";
    public const string BankInstallments = "bank_installments";
    public const string Meeza = "meeza";
    public const string ApplePay = "apple_pay";
    public const string InstaPay = "instapay";
    public const string PayPal = "paypal";
    public const string GooglePay = "google_pay";
    public const string Link = "link";
    public const string Other = "other";

    public static readonly IReadOnlyList<string> All =
    [
        Card, Wallet, FawryReference, Kiosk, Bnpl, BankInstallments, Meeza, ApplePay, InstaPay, PayPal,
        GooglePay, Link, Other,
    ];

    public static readonly IReadOnlyList<string> WalletProviders = ["vodafone_cash", "orange_cash", "etisalat_cash", "we_pay", "any"];
    public static readonly IReadOnlyList<string> KioskNetworks = ["aman", "masary", "any"];
    public static readonly IReadOnlyList<string> BnplProviders = ["valu", "souhoola", "shahry", "sympl", "halan", "contact", "any"];
}

/// <summary>
/// A payment method: a tagged value (R6). Wallets and BNPL carry a provider, kiosks a network,
/// <c>other</c> a free value.
/// </summary>
public sealed record PaymentMethod(string Type, string? Provider = null, string? Network = null, string? Value = null)
{
    public static readonly PaymentMethod Card = new(MethodKind.Card);

    public static PaymentMethod Wallet(string provider) => new(MethodKind.Wallet, Provider: provider);

    public static PaymentMethod Kiosk(string network) => new(MethodKind.Kiosk, Network: network);

    public static PaymentMethod Bnpl(string provider) => new(MethodKind.Bnpl, Provider: provider);

    public static PaymentMethod Other(string value) => new(MethodKind.Other, Value: value);

    public static PaymentMethod Simple(string kind) => new(kind);

    /// <summary>A Fawry reference code or a kiosk: paid later at a counter.</summary>
    public bool IsReferenceCode => Type is MethodKind.FawryReference or MethodKind.Kiosk;

    /// <summary><c>wallet:vodafone_cash</c>, <c>kiosk:aman</c>, <c>other:x</c>, <c>card</c>.</summary>
    public override string ToString() => Type switch
    {
        MethodKind.Other => "other:" + (Value ?? ""),
        MethodKind.Wallet or MethodKind.Bnpl => Type + ":" + (Provider ?? ""),
        MethodKind.Kiosk => "kiosk:" + (Network ?? ""),
        _ => Type,
    };

    /// <summary>The JSON form: only the fields its type carries.</summary>
    public JsonObject ToJson()
    {
        var o = new JsonObject { ["type"] = Type };
        switch (Type)
        {
            case MethodKind.Wallet:
            case MethodKind.Bnpl:
                o["provider"] = Provider ?? "";
                break;
            case MethodKind.Kiosk:
                o["network"] = Network ?? "";
                break;
            case MethodKind.Other:
                o["value"] = Value ?? "";
                break;
        }
        return o;
    }

    /// <summary>The canonical shape (only the fields its type carries).</summary>
    public PaymentMethod Normalize() => Type switch
    {
        MethodKind.Wallet or MethodKind.Bnpl => new PaymentMethod(Type, Provider: Provider ?? ""),
        MethodKind.Kiosk => new PaymentMethod(Type, Network: Network ?? ""),
        MethodKind.Other => new PaymentMethod(Type, Value: Value ?? ""),
        _ => new PaymentMethod(Type),
    };

    /// <summary>Parse the JSON form; throws <see cref="FormatException"/> on an unknown type, provider or network.</summary>
    public static PaymentMethod Parse(JsonNode? value)
    {
        if (value is not JsonObject o)
        {
            throw new FormatException("a payment method must be an object");
        }
        var type = Json.AsString(o["type"]) ?? "";
        var provider = Json.AsString(o["provider"]) ?? "";
        var network = Json.AsString(o["network"]) ?? "";
        var v = Json.AsString(o["value"]) ?? "";
        if (!MethodKind.All.Contains(type))
        {
            throw new FormatException($"unknown payment method type \"{type}\"");
        }
        switch (type)
        {
            case MethodKind.Wallet:
                if (!MethodKind.WalletProviders.Contains(provider))
                {
                    throw new FormatException($"unknown wallet provider \"{provider}\"");
                }
                return Wallet(provider);
            case MethodKind.Bnpl:
                if (!MethodKind.BnplProviders.Contains(provider))
                {
                    throw new FormatException($"unknown bnpl provider \"{provider}\"");
                }
                return Bnpl(provider);
            case MethodKind.Kiosk:
                if (!MethodKind.KioskNetworks.Contains(network))
                {
                    throw new FormatException($"unknown kiosk network \"{network}\"");
                }
                return Kiosk(network);
            case MethodKind.Other:
                return Other(v);
            default:
                return new PaymentMethod(type);
        }
    }

    /// <summary>Parse the stored string form (<c>wallet:vodafone_cash</c>, <c>card</c>...), or null.</summary>
    public static PaymentMethod? ParseString(string text)
    {
        var colon = text.IndexOf(':', StringComparison.Ordinal);
        var kind = colon < 0 ? text : text[..colon];
        var rest = colon < 0 ? "" : text[(colon + 1)..];
        try
        {
            return kind switch
            {
                MethodKind.Wallet or MethodKind.Bnpl => Parse(new JsonObject { ["type"] = kind, ["provider"] = rest }),
                MethodKind.Kiosk => Parse(new JsonObject { ["type"] = kind, ["network"] = rest }),
                MethodKind.Other => Parse(new JsonObject { ["type"] = kind, ["value"] = rest }),
                _ => Parse(new JsonObject { ["type"] = kind }),
            };
        }
        catch (FormatException)
        {
            return null;
        }
    }

    /// <summary>Whether two methods are the same.</summary>
    public bool SameAs(PaymentMethod other) => ToString() == other.ToString();
}
