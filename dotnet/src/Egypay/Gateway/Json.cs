using System.Globalization;
using System.Numerics;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;

namespace Egypay.Gateway;

/// <summary>
/// Lossless JSON over <see cref="JsonNode"/>. Provider payloads are decoded with every number
/// kept as its source text, because signed strings are built from those texts (<c>100</c> and
/// <c>100.0</c> sign differently) and amounts can exceed 2^53. <see cref="Encode"/> writes compact
/// JSON with object keys sorted by their UTF-8 bytes (map semantics, like the other
/// implementations) unless asked to keep their order, and escapes like JavaScript's
/// <c>JSON.stringify</c>.
/// </summary>
/// <remarks>
/// A <see cref="JsonNode"/> belongs to one parent: use <see cref="Clone"/> before putting a node
/// that is already in a tree (a request's metadata, a decoded payload) into another one.
/// </remarks>
public static class Json
{
    private static readonly JsonNodeOptions NodeOptions = new() { PropertyNameCaseInsensitive = false };
    private static readonly JsonDocumentOptions DocumentOptions = new() { MaxDepth = 256 };

    /// <summary>Decode JSON text; numbers keep their source text. Throws <see cref="JsonException"/>.</summary>
    public static JsonNode? Decode(string text) => JsonNode.Parse(text, NodeOptions, DocumentOptions);

    /// <summary>Decode UTF-8 JSON bytes; numbers keep their source text. Throws <see cref="JsonException"/>.</summary>
    public static JsonNode? Decode(ReadOnlySpan<byte> utf8)
    {
        // A leading byte order mark is not JSON.
        return JsonNode.Parse(utf8, NodeOptions, DocumentOptions);
    }

    /// <summary>Decode JSON, or false when it isn't JSON.</summary>
    public static bool TryDecode(ReadOnlySpan<byte> utf8, out JsonNode? value)
    {
        try
        {
            value = Decode(utf8);
            return true;
        }
        catch (JsonException)
        {
            value = null;
            return false;
        }
        catch (ArgumentException)
        {
            value = null;
            return false;
        }
    }

    /// <summary>Decode JSON text, or false when it isn't JSON.</summary>
    public static bool TryDecode(string text, out JsonNode? value) => TryDecode(Encoding.UTF8.GetBytes(text), out value);

    /// <summary>A JSON number with exactly this source text (validated).</summary>
    public static JsonValue Number(string text)
    {
        using var doc = JsonDocument.Parse(text);
        if (doc.RootElement.ValueKind != JsonValueKind.Number)
        {
            throw new FormatException($"`{text}` is not a JSON number");
        }
        return JsonValue.Create(doc.RootElement.Clone())!;
    }

    /// <summary>A JSON number for an integer.</summary>
    public static JsonValue Number(long value) => JsonValue.Create(value);

    /// <summary>A JSON number for an integer of any size.</summary>
    public static JsonValue Number(BigInteger value) => Number(value.ToString(CultureInfo.InvariantCulture));

    /// <summary>A deep copy (null stays null).</summary>
    public static JsonNode? Clone(JsonNode? node) => node?.DeepClone();

    /// <summary>A JSON string value.</summary>
    public static JsonValue Str(string value) => JsonValue.Create(value);

    /// <summary>Whether a node is a JSON object.</summary>
    public static bool IsObject(JsonNode? node) => node is JsonObject;

    /// <summary>The kind of a node (<see cref="JsonValueKind.Null"/> for null).</summary>
    public static JsonValueKind Kind(JsonNode? node) => node?.GetValueKind() ?? JsonValueKind.Null;

    /// <summary>The string value of a node, or null when it is not a string.</summary>
    public static string? AsString(JsonNode? node) =>
        node is JsonValue v && v.GetValueKind() == JsonValueKind.String ? v.GetValue<string>() : null;

    /// <summary>Whether the node is the boolean true.</summary>
    public static bool IsTrue(JsonNode? node) => node is JsonValue v && v.GetValueKind() == JsonValueKind.True;

    /// <summary>The source text of a number node (null when the node is not a number).</summary>
    public static string? NumberSource(JsonNode? node)
    {
        if (node is not JsonValue v || v.GetValueKind() != JsonValueKind.Number)
        {
            return null;
        }
        if (v.TryGetValue<JsonElement>(out var element))
        {
            return element.GetRawText();
        }
        if (v.TryGetValue<double>(out var d) && !v.TryGetValue<long>(out _) && !v.TryGetValue<decimal>(out _))
        {
            return DoubleText(d);
        }
        return v.ToJsonString();
    }

    /// <summary>A property of an object node (null when missing, JSON null, or not an object).</summary>
    public static JsonNode? Get(JsonNode? node, string key) =>
        node is JsonObject o && o.TryGetPropertyValue(key, out var v) ? v : null;

    /// <summary>Whether an object node has the key (even with a null value).</summary>
    public static bool Has(JsonNode? node, string key) => node is JsonObject o && o.ContainsKey(key);

    // -----------------------------------------------------------------------------------------
    // Encoding

    /// <summary>Encode as compact JSON (keys sorted by UTF-8 bytes unless <paramref name="sortKeys"/> is false).</summary>
    public static string Encode(JsonNode? node, bool sortKeys = true)
    {
        var sb = new StringBuilder();
        EncodeInto(node, sortKeys, sb);
        return sb.ToString();
    }

    /// <summary>Encode as UTF-8 bytes.</summary>
    public static byte[] EncodeBytes(JsonNode? node, bool sortKeys = true) => Encoding.UTF8.GetBytes(Encode(node, sortKeys));

    private static void EncodeInto(JsonNode? node, bool sortKeys, StringBuilder sb)
    {
        switch (node)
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
                    EncodeInto(array[i], sortKeys, sb);
                }
                sb.Append(']');
                return;
            case JsonObject obj:
                {
                    IEnumerable<KeyValuePair<string, JsonNode?>> entries = obj;
                    if (sortKeys)
                    {
                        entries = obj.OrderBy(p => p.Key, Utf8Comparer.Instance);
                    }
                    sb.Append('{');
                    var first = true;
                    foreach (var (key, value) in entries)
                    {
                        if (!first)
                        {
                            sb.Append(',');
                        }
                        first = false;
                        EncodeString(key, sb);
                        sb.Append(':');
                        EncodeInto(value, sortKeys, sb);
                    }
                    sb.Append('}');
                    return;
                }
            case JsonValue value:
                switch (value.GetValueKind())
                {
                    case JsonValueKind.String:
                        EncodeString(value.GetValue<string>(), sb);
                        return;
                    case JsonValueKind.True:
                        sb.Append("true");
                        return;
                    case JsonValueKind.False:
                        sb.Append("false");
                        return;
                    case JsonValueKind.Number:
                        sb.Append(NumberSource(value));
                        return;
                    case JsonValueKind.Null:
                    case JsonValueKind.Undefined:
                        sb.Append("null");
                        return;
                    default:
                        sb.Append(value.ToJsonString());
                        return;
                }
            default:
                sb.Append(node.ToJsonString());
                return;
        }
    }

    /// <summary>A string as JavaScript's <c>JSON.stringify</c> writes it (plus U+2028/U+2029 escaped).</summary>
    public static string EncodeString(string value)
    {
        var sb = new StringBuilder(value.Length + 2);
        EncodeString(value, sb);
        return sb.ToString();
    }

    private static void EncodeString(string value, StringBuilder sb)
    {
        sb.Append('"');
        for (var i = 0; i < value.Length; i++)
        {
            var c = value[i];
            switch (c)
            {
                case '"':
                    sb.Append("\\\"");
                    break;
                case '\\':
                    sb.Append("\\\\");
                    break;
                case '\b':
                    sb.Append("\\b");
                    break;
                case '\f':
                    sb.Append("\\f");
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
                case '\u2028':
                    sb.Append("\\u2028");
                    break;
                case '\u2029':
                    sb.Append("\\u2029");
                    break;
                default:
                    if (c < 0x20)
                    {
                        sb.Append("\\u").Append(((int)c).ToString("x4", CultureInfo.InvariantCulture));
                    }
                    else if (char.IsHighSurrogate(c))
                    {
                        if (i + 1 < value.Length && char.IsLowSurrogate(value[i + 1]))
                        {
                            sb.Append(c).Append(value[i + 1]);
                            i++;
                        }
                        else
                        {
                            sb.Append("\\u").Append(((int)c).ToString("x4", CultureInfo.InvariantCulture));
                        }
                    }
                    else if (char.IsLowSurrogate(c))
                    {
                        sb.Append("\\u").Append(((int)c).ToString("x4", CultureInfo.InvariantCulture));
                    }
                    else
                    {
                        sb.Append(c);
                    }
                    break;
            }
        }
        sb.Append('"');
    }

    /// <summary>Compares strings by their UTF-8 bytes (the order the other implementations sort map keys in).</summary>
    public sealed class Utf8Comparer : IComparer<string>
    {
        public static readonly Utf8Comparer Instance = new();

        public int Compare(string? x, string? y)
        {
            if (ReferenceEquals(x, y))
            {
                return 0;
            }
            if (x is null)
            {
                return -1;
            }
            if (y is null)
            {
                return 1;
            }
            var a = Encoding.UTF8.GetBytes(x);
            var b = Encoding.UTF8.GetBytes(y);
            return a.AsSpan().SequenceCompareTo(b);
        }
    }

    // -----------------------------------------------------------------------------------------
    // Reading

    /// <summary>Resolve a JSON pointer (RFC 6901).</summary>
    public static bool TryPointer(JsonNode? value, string path, out JsonNode? found)
    {
        found = null;
        if (path.Length == 0)
        {
            found = value;
            return true;
        }
        if (path[0] != '/')
        {
            return false;
        }
        var current = value;
        foreach (var raw in path[1..].Split('/'))
        {
            var token = raw.Replace("~1", "/", StringComparison.Ordinal).Replace("~0", "~", StringComparison.Ordinal);
            switch (current)
            {
                case JsonArray array:
                    if (token.Length == 0 || !token.All(char.IsAsciiDigit) || (token.Length > 1 && token[0] == '0'))
                    {
                        return false;
                    }
                    if (!int.TryParse(token, NumberStyles.None, CultureInfo.InvariantCulture, out var index) || index >= array.Count)
                    {
                        return false;
                    }
                    current = array[index];
                    break;
                case JsonObject obj:
                    if (!obj.TryGetPropertyValue(token, out var next))
                    {
                        return false;
                    }
                    current = next;
                    break;
                default:
                    return false;
            }
        }
        found = current;
        return true;
    }

    /// <summary>The node at a pointer, or null.</summary>
    public static JsonNode? At(JsonNode? value, string path) => TryPointer(value, path, out var found) ? found : null;

    /// <summary>
    /// A scalar at a pointer as text: strings (non-empty), numbers (their text, see
    /// <see cref="NumberText"/>) and booleans. Null when missing, null, an object or an empty string.
    /// </summary>
    public static string? Text(JsonNode? value, string path)
    {
        if (!TryPointer(value, path, out var v) || v is not JsonValue scalar)
        {
            return null;
        }
        return scalar.GetValueKind() switch
        {
            JsonValueKind.String => scalar.GetValue<string>() is { Length: > 0 } s ? s : null,
            JsonValueKind.Number => NumberText(NumberSource(scalar)!),
            JsonValueKind.True => "true",
            JsonValueKind.False => "false",
            _ => null,
        };
    }

    /// <summary>The first pointer that has text.</summary>
    public static string? FirstText(JsonNode? value, params string[] paths)
    {
        foreach (var path in paths)
        {
            var t = Text(value, path);
            if (t is not null)
            {
                return t;
            }
        }
        return null;
    }

    /// <summary>Any value as text: strings as is, null as "", numbers as their text, the rest as JSON.</summary>
    public static string ValueText(JsonNode? value)
    {
        if (value is null)
        {
            return string.Empty;
        }
        if (value is JsonValue v)
        {
            switch (v.GetValueKind())
            {
                case JsonValueKind.String:
                    return v.GetValue<string>();
                case JsonValueKind.Number:
                    return NumberText(NumberSource(v)!);
                case JsonValueKind.Null:
                    return string.Empty;
            }
        }
        return Encode(value);
    }

    /// <summary>
    /// A number's text the way the reference implementation prints it: integers as is, other
    /// numbers as the shortest float text with at least one decimal (<c>1.0</c>, <c>100.5</c>), in
    /// exponent form below 1e-5 or from 1e16 (<c>1e16</c>, <c>1.5e-7</c>).
    /// </summary>
    public static string NumberText(string text)
    {
        if (IsIntegerText(text) && BigInteger.TryParse(text, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var big)
            && big >= long.MinValue && big <= ulong.MaxValue)
        {
            return text;
        }
        if (!double.TryParse(text, NumberStyles.Float, CultureInfo.InvariantCulture, out var f) || !double.IsFinite(f))
        {
            return text;
        }
        return DoubleText(f, alwaysDecimal: true);
    }

    /// <summary>A double as the shortest round-trip text (<c>1.5</c>, <c>1e16</c>, <c>1.5e-7</c>).</summary>
    public static string DoubleText(double f, bool alwaysDecimal = false)
    {
        var abs = Math.Abs(f);
        var (negative, digits, pointAt) = ShortestDigits(f);
        if (digits == "0")
        {
            return alwaysDecimal ? (negative ? "-0.0" : "0.0") : "0";
        }
        string outText;
        if (abs != 0 && (abs < 1e-5 || abs >= 1e16))
        {
            var mantissa = digits.Length == 1 ? digits : digits[..1] + "." + digits[1..];
            outText = mantissa + "e" + (pointAt - 1).ToString(CultureInfo.InvariantCulture);
            return (negative ? "-" : "") + outText;
        }
        if (pointAt <= 0)
        {
            outText = "0." + new string('0', -pointAt) + digits;
        }
        else if (pointAt >= digits.Length)
        {
            outText = digits + new string('0', pointAt - digits.Length);
        }
        else
        {
            outText = digits[..pointAt] + "." + digits[pointAt..];
        }
        if (alwaysDecimal && !outText.Contains('.', StringComparison.Ordinal))
        {
            outText += ".0";
        }
        return (negative ? "-" : "") + outText;
    }

    /// <summary>The shortest round-trip digits of a double (no leading or trailing zeros) and where the point goes.</summary>
    private static (bool Negative, string Digits, int PointAt) ShortestDigits(double f)
    {
        var s = f.ToString("R", CultureInfo.InvariantCulture);
        var negative = s.StartsWith('-');
        if (negative)
        {
            s = s[1..];
        }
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
        digits = digits[lead..];
        pointAt -= lead;
        digits = digits.TrimEnd('0');
        if (digits.Length == 0)
        {
            return (negative, "0", 1);
        }
        return (negative, digits, pointAt);
    }

    /// <summary>Whether a text is an optionally signed run of digits.</summary>
    public static bool IsIntegerText(string text)
    {
        var s = text.StartsWith('-') ? text.AsSpan(1) : text.AsSpan();
        if (s.Length == 0)
        {
            return false;
        }
        foreach (var c in s)
        {
            if (!char.IsAsciiDigit(c))
            {
                return false;
            }
        }
        return true;
    }

    /// <summary>A decimal integer (JSON number, or a string of digits) as a long, or null.</summary>
    public static long? ToLong(JsonNode? value)
    {
        string? text = null;
        if (value is JsonValue v)
        {
            text = v.GetValueKind() switch
            {
                JsonValueKind.Number => NumberSource(v),
                JsonValueKind.String => v.GetValue<string>().Trim(),
                _ => null,
            };
        }
        if (text is null || !IsIntegerText(text.StartsWith('+') ? text[1..] : text))
        {
            return null;
        }
        return long.TryParse(text, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var n) ? n : null;
    }

    /// <summary>A decimal integer (JSON number, or a string of digits) as a big integer, or null.</summary>
    public static BigInteger? ToBigInteger(JsonNode? value)
    {
        string? text = null;
        if (value is JsonValue v)
        {
            text = v.GetValueKind() switch
            {
                JsonValueKind.Number => NumberSource(v),
                JsonValueKind.String => v.GetValue<string>().Trim(),
                _ => null,
            };
        }
        if (text is null || !IsIntegerText(text))
        {
            return null;
        }
        return BigInteger.Parse(text, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture);
    }

    /// <summary>The value of a node as a plain .NET object tree (for diagnostics).</summary>
    public static JsonObject Object(params (string Key, JsonNode? Value)[] entries)
    {
        var o = new JsonObject();
        foreach (var (k, v) in entries)
        {
            o[k] = v;
        }
        return o;
    }

    /// <summary>A JSON array of the nodes.</summary>
    public static JsonArray Array(IEnumerable<JsonNode?> items)
    {
        var a = new JsonArray();
        foreach (var item in items)
        {
            a.Add(item);
        }
        return a;
    }

    /// <summary>A JSON array of strings.</summary>
    public static JsonArray StringArray(IEnumerable<string> items) => Array(items.Select(s => (JsonNode?)JsonValue.Create(s)));
}
