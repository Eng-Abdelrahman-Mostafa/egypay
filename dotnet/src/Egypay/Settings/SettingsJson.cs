using System.Globalization;
using System.Numerics;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using Egypay.Gateway;

namespace Egypay.Settings;

/// <summary>
/// A JSON number classified as a JSON parser that keeps integers exact sees it: a signed 64-bit
/// integer, an unsigned 64-bit integer beyond the signed range, else a float.
/// </summary>
internal readonly record struct NumberClass(bool IsInt, bool IsUint, BigInteger Int, double Float, bool Invalid);

/// <summary>Text and number helpers shared by the settings reader (Node's settings/json.ts).</summary>
internal static class SettingsJson
{
    private static readonly BigInteger I64Min = long.MinValue;
    private static readonly BigInteger I64Max = long.MaxValue;
    private static readonly BigInteger U64Max = ulong.MaxValue;

    /// <summary>Go's strings.TrimSpace: trims Unicode white space.</summary>
    public static string TrimSpace(string s)
    {
        var start = 0;
        var end = s.Length;
        while (start < end && IsSpace(s[start]))
        {
            start++;
        }
        while (end > start && IsSpace(s[end - 1]))
        {
            end--;
        }
        return s[start..end];
    }

    private static bool IsSpace(char c) => c switch
    {
        '\t' or '\n' or '\v' or '\f' or '\r' or ' ' or '\u0085' or '\u00a0' or '\u1680' => true,
        >= '\u2000' and <= '\u200a' => true,
        '\u2028' or '\u2029' or '\u202f' or '\u205f' or '\u3000' => true,
        _ => false,
    };

    /// <summary>Lowercase ASCII letters only.</summary>
    public static string AsciiLower(string s)
    {
        var sb = new StringBuilder(s.Length);
        foreach (var c in s)
        {
            sb.Append(c is >= 'A' and <= 'Z' ? (char)(c + 32) : c);
        }
        return sb.ToString();
    }

    /// <summary>Strict standard padded base64, refusing line breaks and non-canonical padding bits.</summary>
    public static byte[]? StrictBase64(string text)
    {
        if (text.Length % 4 != 0)
        {
            return null;
        }
        var padding = 0;
        for (var i = 0; i < text.Length; i++)
        {
            var c = text[i];
            if (c == '=')
            {
                padding++;
                continue;
            }
            if (padding > 0 || !(char.IsAsciiLetterOrDigit(c) || c == '+' || c == '/'))
            {
                return null;
            }
        }
        if (padding > 2)
        {
            return null;
        }
        byte[] out_;
        try
        {
            out_ = Convert.FromBase64String(text);
        }
        catch (FormatException)
        {
            return null;
        }
        return Convert.ToBase64String(out_) == text ? out_ : null;
    }

    /// <summary>Classify a number's text.</summary>
    public static NumberClass Classify(string text)
    {
        if (text.IndexOfAny(['.', 'e', 'E']) < 0)
        {
            if (text == "-0")
            {
                return FloatClass(-0.0);
            }
            var digits = text.StartsWith('+') || text.StartsWith('-') ? text[1..] : text;
            if (digits.Length > 0 && digits.All(char.IsAsciiDigit))
            {
                var n = BigInteger.Parse(text, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture);
                if (n >= I64Min && n <= I64Max)
                {
                    return new NumberClass(true, false, n, 0, false);
                }
                if (!text.StartsWith('+') && !text.StartsWith('-') && n <= U64Max)
                {
                    return new NumberClass(false, true, n, double.Parse(text, NumberStyles.Float, CultureInfo.InvariantCulture), false);
                }
            }
        }
        if (!IsFloatText(text))
        {
            return new NumberClass(false, false, BigInteger.Zero, 0, true);
        }
        return FloatClass(double.Parse(text, NumberStyles.Float, CultureInfo.InvariantCulture));
    }

    private static NumberClass FloatClass(double f) =>
        double.IsFinite(f) ? new NumberClass(false, false, BigInteger.Zero, f, false) : new NumberClass(false, false, BigInteger.Zero, 0, true);

    /// <summary>A JSON number node as a number class; null for a node that isn't a number.</summary>
    public static NumberClass? NumberOf(JsonNode? value)
    {
        var source = Json.NumberSource(value);
        return source is null ? null : Classify(source);
    }

    /// <summary><c>^[+-]?(?:\d+\.?\d*|\.\d+)(?:[eE][+-]?\d+)?$</c> with ASCII digits.</summary>
    public static bool IsFloatText(string text)
    {
        var i = 0;
        if (i < text.Length && (text[i] == '+' || text[i] == '-'))
        {
            i++;
        }
        var intDigits = 0;
        while (i < text.Length && char.IsAsciiDigit(text[i]))
        {
            i++;
            intDigits++;
        }
        var fracDigits = 0;
        if (i < text.Length && text[i] == '.')
        {
            i++;
            while (i < text.Length && char.IsAsciiDigit(text[i]))
            {
                i++;
                fracDigits++;
            }
        }
        if (intDigits == 0 && fracDigits == 0)
        {
            return false;
        }
        if (i < text.Length && (text[i] == 'e' || text[i] == 'E'))
        {
            i++;
            if (i < text.Length && (text[i] == '+' || text[i] == '-'))
            {
                i++;
            }
            var expDigits = 0;
            while (i < text.Length && char.IsAsciiDigit(text[i]))
            {
                i++;
                expDigits++;
            }
            if (expDigits == 0)
            {
                return false;
            }
        }
        return i == text.Length;
    }

    /// <summary>The number as JSON writes it: integers as they are, floats via <see cref="FormatFloat"/>.</summary>
    public static string NumberClassText(NumberClass n) =>
        n.IsInt || n.IsUint ? n.Int.ToString(CultureInfo.InvariantCulture) : FormatFloat(n.Float);

    /// <summary>
    /// A finite float the way the reference JSON encoder writes it: shortest digits, plain notation
    /// with ".0" for whole values below 1e16, a decimal fraction down to 1e-5, scientific notation
    /// (1e16, 1.5e-7) otherwise.
    /// </summary>
    public static string FormatFloat(double f) => Json.DoubleText(f, alwaysDecimal: true);

    /// <summary>A finite float in shortest plain decimal notation, never an exponent (Go's 'f', -1).</summary>
    public static string PlainFloat(double f)
    {
        if (f == 0)
        {
            return double.IsNegative(f) ? "-0" : "0";
        }
        var (digits, exp) = Shortest(f);
        var sign = f < 0 ? "-" : "";
        var point = exp + 1;
        string out_;
        if (point <= 0)
        {
            out_ = "0." + new string('0', -point) + digits;
        }
        else if (point >= digits.Length)
        {
            out_ = digits + new string('0', point - digits.Length);
        }
        else
        {
            out_ = digits[..point] + "." + digits[point..];
        }
        return sign + out_;
    }

    /// <summary>The shortest digits and decimal exponent of a finite non-zero float (<c>d.ddd × 10^exp</c>).</summary>
    private static (string Digits, int Exp) Shortest(double f)
    {
        // "E16" gives 17 significant digits; "R" gives the shortest round-trip form.
        var s = Math.Abs(f).ToString("R", CultureInfo.InvariantCulture);
        var exp = 0;
        var e = s.IndexOfAny(['E', 'e']);
        if (e >= 0)
        {
            exp = int.Parse(s[(e + 1)..], NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture);
            s = s[..e];
        }
        var dot = s.IndexOf('.', StringComparison.Ordinal);
        var intPart = dot < 0 ? s : s[..dot];
        var frac = dot < 0 ? string.Empty : s[(dot + 1)..];
        var digits = intPart + frac;
        var pointAt = intPart.Length + exp;
        var lead = 0;
        while (lead < digits.Length - 1 && digits[lead] == '0')
        {
            lead++;
        }
        digits = digits[lead..].TrimEnd('0');
        pointAt -= lead;
        return (digits, pointAt - 1);
    }

    /// <summary>
    /// A value as compact JSON: object keys in order, numbers as <see cref="NumberClassText"/>, only
    /// quotes, backslashes and control characters escaped. Throws for a number JSON can't hold.
    /// </summary>
    public static string JsonText(JsonNode? value)
    {
        var sb = new StringBuilder();
        WriteJson(sb, value);
        return sb.ToString();
    }

    private static void WriteJson(StringBuilder sb, JsonNode? value)
    {
        switch (value)
        {
            case null:
                sb.Append("null");
                return;
            case JsonArray array:
                sb.Append('[');
                for (var i = 0; i < array.Count; i++)
                {
                    if (i > 0)
                    {
                        sb.Append(',');
                    }
                    WriteJson(sb, array[i]);
                }
                sb.Append(']');
                return;
            case JsonObject obj:
                sb.Append('{');
                var first = true;
                foreach (var (key, item) in obj)
                {
                    if (!first)
                    {
                        sb.Append(',');
                    }
                    first = false;
                    WriteString(sb, key);
                    sb.Append(':');
                    WriteJson(sb, item);
                }
                sb.Append('}');
                return;
        }
        switch (value.GetValueKind())
        {
            case JsonValueKind.Null:
                sb.Append("null");
                return;
            case JsonValueKind.True:
                sb.Append("true");
                return;
            case JsonValueKind.False:
                sb.Append("false");
                return;
            case JsonValueKind.String:
                WriteString(sb, value.GetValue<string>());
                return;
            case JsonValueKind.Number:
                var n = NumberOf(value)!.Value;
                if (n.Invalid)
                {
                    throw new FormatException($"{Json.NumberSource(value)} isn't a JSON number");
                }
                sb.Append(NumberClassText(n));
                return;
        }
        throw new FormatException("a value that can't be written as JSON");
    }

    private static void WriteString(StringBuilder sb, string s)
    {
        sb.Append('"');
        foreach (var ch in s)
        {
            switch (ch)
            {
                case '"':
                    sb.Append("\\\"");
                    break;
                case '\\':
                    sb.Append("\\\\");
                    break;
                case '\n':
                    sb.Append("\\n");
                    break;
                case '\r':
                    sb.Append("\\r");
                    break;
                case '\t':
                    sb.Append("\\t");
                    break;
                case '\b':
                    sb.Append("\\b");
                    break;
                case '\f':
                    sb.Append("\\f");
                    break;
                default:
                    if (ch < 0x20)
                    {
                        sb.Append("\\u00").Append(((int)ch).ToString("x2", CultureInfo.InvariantCulture));
                    }
                    else
                    {
                        sb.Append(ch);
                    }
                    break;
            }
        }
        sb.Append('"');
    }
}
