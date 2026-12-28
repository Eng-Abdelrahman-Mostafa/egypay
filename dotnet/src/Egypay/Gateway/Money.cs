using System.Globalization;
using System.Numerics;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace Egypay.Gateway;

/// <summary>Money in minor units of an ISO 4217 currency (upper case). Never a float.</summary>
public readonly record struct Money(long Minor, string Currency)
{
    /// <summary>EGP money from piasters.</summary>
    public static Money Egp(long piasters) => new(piasters, "EGP");

    /// <summary>The decimal text of the amount (<c>100.50</c>).</summary>
    public string Decimal => Currencies.ToDecimal(this);

    /// <summary><c>100.50 EGP</c>.</summary>
    public override string ToString() => $"{Decimal} {Currency}";

    /// <summary>Add an amount of the same currency.</summary>
    public Money Add(Money other)
    {
        if (Currency != other.Currency)
        {
            throw Errors.InvalidRequest($"cannot combine {Currency} with {other.Currency}");
        }
        try
        {
            return new Money(checked(Minor + other.Minor), Currency);
        }
        catch (OverflowException)
        {
            throw Errors.InvalidRequest("amount overflow");
        }
    }

    /// <summary>Subtract an amount of the same currency.</summary>
    public Money Sub(Money other) => Add(new Money(-other.Minor, other.Currency));

    /// <summary>The vector/JSON form <c>{"minor": "100", "currency": "EGP"}</c> (minor as text).</summary>
    public JsonObject ToJson() => new()
    {
        ["minor"] = Minor.ToString(CultureInfo.InvariantCulture),
        ["currency"] = Currency,
    };

    /// <summary>The JSON form with the minor units as a JSON number.</summary>
    public JsonObject ToJsonNumber() => new()
    {
        ["minor"] = Minor,
        ["currency"] = Currency,
    };

    /// <summary>Money from <c>{"minor": "100" | 100, "currency": "EGP"}</c>.</summary>
    public static Money FromJson(JsonNode? value)
    {
        if (value is not JsonObject o)
        {
            throw Errors.InvalidRequest("money must be an object");
        }
        var minorNode = o["minor"];
        long minor;
        switch (Json.Kind(minorNode))
        {
            case JsonValueKind.String:
                if (!long.TryParse(Json.AsString(minorNode)!.Trim(), NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out minor))
                {
                    throw Errors.InvalidRequest("money minor is not an integer");
                }
                break;
            case JsonValueKind.Number:
                minor = Json.ToLong(minorNode) ?? throw Errors.InvalidRequest($"money minor {Json.NumberSource(minorNode)} is not an integer");
                break;
            default:
                throw Errors.InvalidRequest("money needs minor");
        }
        var currency = Json.AsString(o["currency"]) ?? throw Errors.InvalidRequest("money needs currency");
        return new Money(minor, Currencies.Parse(currency));
    }
}

/// <summary>ISO 4217 currencies: exponents, numeric codes and decimal conversions.</summary>
public static class Currencies
{
    private static readonly (string Code, int Numeric)[] Numerics =
    [
        ("EGP", 818), ("USD", 840), ("EUR", 978), ("GBP", 826), ("SAR", 682), ("AED", 784),
        ("KWD", 414), ("QAR", 634), ("OMR", 512), ("BHD", 48), ("JOD", 400),
    ];

    /// <summary>A currency code, validated (three ASCII letters) and upper-cased.</summary>
    public static string Parse(string code)
    {
        var trimmed = code.Trim();
        if (trimmed.Length != 3 || !trimmed.All(char.IsAsciiLetter))
        {
            throw Errors.InvalidRequest($"`{code}` is not an ISO 4217 currency code");
        }
        return trimmed.ToUpperInvariant();
    }

    /// <summary>The currency's minor-unit exponent.</summary>
    public static int Exponent(string currency) => currency switch
    {
        "BHD" or "IQD" or "JOD" or "KWD" or "LYD" or "OMR" or "TND" => 3,
        "BIF" or "CLP" or "DJF" or "GNF" or "ISK" or "JPY" or "KMF" or "KRW" or "PYG" or "RWF" or "UGX"
            or "VND" or "VUV" or "XAF" or "XOF" or "XPF" => 0,
        _ => 2,
    };

    /// <summary>The ISO 4217 numeric code, for the currencies providers ask it of.</summary>
    public static int? Numeric(string currency)
    {
        foreach (var (code, numeric) in Numerics)
        {
            if (code == currency)
            {
                return numeric;
            }
        }
        return null;
    }

    /// <summary>The currency of a numeric code.</summary>
    public static string? FromNumeric(int numeric)
    {
        foreach (var (code, n) in Numerics)
        {
            if (n == numeric)
            {
                return code;
            }
        }
        return null;
    }

    /// <summary>A decimal major-unit amount in minor units. Never rounds: too many decimals is invalid.</summary>
    public static Money FromDecimal(string amount, string currency)
    {
        EgypayException Invalid() => Errors.InvalidRequest($"`{amount}` is not a valid {currency} amount");
        var text = amount.Trim();
        var negative = false;
        if (text.StartsWith('-'))
        {
            negative = true;
            text = text[1..];
        }
        var dot = text.IndexOf('.', StringComparison.Ordinal);
        var whole = dot == -1 ? text : text[..dot];
        var fraction = dot == -1 ? string.Empty : text[(dot + 1)..];
        static bool Digits(string s) => s.All(char.IsAsciiDigit);
        if ((whole.Length == 0 && fraction.Length == 0) || !Digits(whole) || !Digits(fraction))
        {
            throw Invalid();
        }
        var exponent = Exponent(currency);
        var trimmed = fraction.TrimEnd('0');
        if (trimmed.Length > exponent)
        {
            throw Invalid();
        }
        var padded = trimmed + new string('0', exponent - trimmed.Length);
        var w = whole.Length == 0 ? BigInteger.Zero : BigInteger.Parse(whole, CultureInfo.InvariantCulture);
        var f = padded.Length == 0 ? BigInteger.Zero : BigInteger.Parse(padded, CultureInfo.InvariantCulture);
        var minor = w * BigInteger.Pow(10, exponent) + f;
        if (w > long.MaxValue || f > long.MaxValue || minor > long.MaxValue)
        {
            throw Invalid();
        }
        return new Money(negative ? -(long)minor : (long)minor, currency);
    }

    /// <summary>A provider's major-unit JSON amount (string or number) in minor units.</summary>
    public static Money FromJsonMajor(JsonNode? value, string currency) => Json.Kind(value) switch
    {
        JsonValueKind.String => FromDecimal(Json.AsString(value)!, currency),
        JsonValueKind.Number => FromDecimal(Json.NumberSource(value)!, currency),
        _ => throw Errors.InvalidRequest($"`{Json.Encode(value)}` is not an amount"),
    };

    /// <summary>A double's shortest text in plain decimal notation (no exponent).</summary>
    public static string FloatText(double value)
    {
        var s = Json.DoubleText(value, alwaysDecimal: true);
        if (s.Contains('e', StringComparison.Ordinal))
        {
            if (Math.Abs(value) >= 1)
            {
                return new BigInteger(Math.Truncate(value)).ToString(CultureInfo.InvariantCulture);
            }
            return value.ToString("F20", CultureInfo.InvariantCulture).TrimEnd('0');
        }
        return s.EndsWith(".0", StringComparison.Ordinal) ? s[..^2] : s;
    }

    /// <summary>The decimal text of an amount (<c>100.50</c>).</summary>
    public static string ToDecimal(Money m)
    {
        var exponent = Exponent(m.Currency);
        var negative = m.Minor < 0;
        var abs = BigInteger.Abs(m.Minor);
        var sign = negative ? "-" : "";
        if (exponent == 0)
        {
            return sign + abs.ToString(CultureInfo.InvariantCulture);
        }
        var scale = BigInteger.Pow(10, exponent);
        var whole = BigInteger.Divide(abs, scale);
        var frac = BigInteger.Remainder(abs, scale);
        return $"{sign}{whole.ToString(CultureInfo.InvariantCulture)}.{frac.ToString(CultureInfo.InvariantCulture).PadLeft(exponent, '0')}";
    }
}
