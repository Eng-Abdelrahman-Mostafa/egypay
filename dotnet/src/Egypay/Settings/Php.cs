using System.Globalization;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.Unicode;
using Egypay.Gateway;

namespace Egypay.Settings;

/// <summary>PHP's <c>serialize()</c> and a safe subset of <c>unserialize()</c>.</summary>
public static class Php
{
    /// <summary>
    /// Serialize a value as PHP's serialize() would: strings (<c>s:&lt;bytes&gt;:"…";</c>),
    /// integers, floats, booleans, null and arrays (a JSON array is a list, a JSON object an array
    /// with its keys in order). A JSON number is an integer when it is a whole number in the signed
    /// 64-bit range, a float otherwise. A number JSON can't hold is a config error.
    /// </summary>
    public static string Serialize(JsonNode? value)
    {
        var sb = new StringBuilder();
        SerializeInto(sb, value);
        return sb.ToString();
    }

    private static void SerializeInto(StringBuilder sb, JsonNode? value)
    {
        switch (value)
        {
            case null:
                sb.Append("N;");
                return;
            case JsonArray array:
                sb.Append("a:").Append(array.Count.ToString(CultureInfo.InvariantCulture)).Append(":{");
                for (var i = 0; i < array.Count; i++)
                {
                    sb.Append("i:").Append(i.ToString(CultureInfo.InvariantCulture)).Append(';');
                    SerializeInto(sb, array[i]);
                }
                sb.Append('}');
                return;
            case JsonObject obj:
                sb.Append("a:").Append(obj.Count.ToString(CultureInfo.InvariantCulture)).Append(":{");
                foreach (var (key, item) in obj)
                {
                    SerializeString(sb, key);
                    SerializeInto(sb, item);
                }
                sb.Append('}');
                return;
        }
        switch (value.GetValueKind())
        {
            case JsonValueKind.Null:
                sb.Append("N;");
                return;
            case JsonValueKind.True:
                sb.Append("b:1;");
                return;
            case JsonValueKind.False:
                sb.Append("b:0;");
                return;
            case JsonValueKind.String:
                SerializeString(sb, value.GetValue<string>());
                return;
            case JsonValueKind.Number:
                var n = SettingsJson.NumberOf(value)!.Value;
                if (n.Invalid)
                {
                    throw Errors.Config($"{Json.NumberSource(value)} can't be serialized");
                }
                if (n.IsInt)
                {
                    sb.Append("i:").Append(n.Int.ToString(CultureInfo.InvariantCulture)).Append(';');
                }
                else
                {
                    sb.Append("d:").Append(SettingsJson.PlainFloat(n.Float)).Append(';');
                }
                return;
        }
        throw Errors.Config($"a {value.GetValueKind()} can't be serialized");
    }

    private static void SerializeString(StringBuilder sb, string s) =>
        sb.Append("s:").Append(Encoding.UTF8.GetByteCount(s).ToString(CultureInfo.InvariantCulture)).Append(":\"").Append(s).Append("\";");

    /// <summary>
    /// Unserialize a PHP serialize() string holding a scalar or an array of scalars and arrays. It
    /// returns null, booleans, integers, floats and strings as JSON values, a JSON array for an
    /// array whose keys are 0..n-1 in order, and a JSON object for any other array (keys as text,
    /// in order; a repeated key keeps its first position and its last value).
    /// </summary>
    /// <remarks>
    /// Objects (<c>O:</c>, <c>C:</c>) and references are refused: unserializing them is how PHP
    /// object injection works, and a settings value never needs one. Malformed input, trailing
    /// bytes, invalid UTF-8 or arrays nested deeper than 32 are config errors as well. Lengths and
    /// offsets are in bytes.
    /// </remarks>
    public static JsonNode? Unserialize(string input)
    {
        var p = new Parser(Encoding.UTF8.GetBytes(input));
        var value = p.Value();
        if (p.At != p.Bytes.Length)
        {
            throw p.Error("trailing data");
        }
        return value;
    }

    private sealed class Parser(byte[] bytes)
    {
        public byte[] Bytes { get; } = bytes;

        public int At { get; private set; }

        private int _depth;

        public EgypayException Error(string what) =>
            Errors.Config($"invalid PHP serialized value at byte {At.ToString(CultureInfo.InvariantCulture)}: {what}");

        private void Expect(char c)
        {
            if (At < Bytes.Length && Bytes[At] == (byte)c)
            {
                At++;
                return;
            }
            throw Error($"expected `{c}`");
        }

        private string Until(char end)
        {
            var start = At;
            var i = Array.IndexOf(Bytes, (byte)end, start);
            if (i < 0)
            {
                throw Error($"missing `{end}`");
            }
            At = i + 1;
            var slice = Bytes.AsSpan(start, i - start);
            if (!Utf8.IsValid(slice))
            {
                throw Error("not UTF-8");
            }
            return Encoding.UTF8.GetString(slice);
        }

        private long Integer(char end)
        {
            var text = Until(end);
            var digits = text.StartsWith('+') || text.StartsWith('-') ? text[1..] : text;
            if (digits.Length > 0 && digits.All(char.IsAsciiDigit)
                && long.TryParse(text, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var n))
            {
                return n;
            }
            throw Error($"`{text}` is not an integer");
        }

        /// <summary>A decimal float parser's view of text (digits, a point, an exponent, inf, nan).</summary>
        private static double? ParseFloat(string text)
        {
            if (text.IndexOfAny(['_', 'x', 'X', 'p', 'P']) >= 0)
            {
                return null;
            }
            if (SettingsJson.IsFloatText(text))
            {
                return double.Parse(text, NumberStyles.Float, CultureInfo.InvariantCulture);
            }
            var word = SettingsJson.AsciiLower(text.StartsWith('+') || text.StartsWith('-') ? text[1..] : text);
            return word switch
            {
                "nan" => double.NaN,
                "inf" or "infinity" => text.StartsWith('-') ? double.NegativeInfinity : double.PositiveInfinity,
                _ => null,
            };
        }

        public JsonNode? Value()
        {
            if (At >= Bytes.Length)
            {
                throw Error("unexpected end");
            }
            var tag = (char)Bytes[At];
            At++;
            switch (tag)
            {
                case 'N':
                    Expect(';');
                    return null;
                case 'b':
                    {
                        Expect(':');
                        return Integer(';') switch
                        {
                            0 => JsonValue.Create(false),
                            1 => JsonValue.Create(true),
                            _ => throw Error("a boolean is 0 or 1"),
                        };
                    }
                case 'i':
                    Expect(':');
                    return Json.Number(Integer(';'));
                case 'd':
                    {
                        Expect(':');
                        var text = Until(';');
                        var f = ParseFloat(text) ?? throw Error($"`{text}` is not a float");
                        if (!double.IsFinite(f))
                        {
                            throw Error("a float that JSON can't hold");
                        }
                        return Json.Number(SettingsJson.FormatFloat(f));
                    }
                case 's':
                    {
                        Expect(':');
                        var length = Integer(':');
                        if (length < 0)
                        {
                            throw Error("negative string length");
                        }
                        Expect('"');
                        if (length > Bytes.Length - At)
                        {
                            throw Error("string longer than the input");
                        }
                        var slice = Bytes.AsSpan(At, (int)length);
                        if (!Utf8.IsValid(slice))
                        {
                            throw Error("string is not UTF-8");
                        }
                        var s = Encoding.UTF8.GetString(slice);
                        At += (int)length;
                        Expect('"');
                        Expect(';');
                        return JsonValue.Create(s);
                    }
                case 'a':
                    return Array_();
                case 'O' or 'C' or 'r' or 'R' or 'E':
                    throw Error("objects and references are refused");
            }
            throw Error($"unknown type `{tag}`");
        }

        private JsonNode Array_()
        {
            _depth++;
            if (_depth > 32)
            {
                throw Error("nested too deeply");
            }
            Expect(':');
            var count = Integer(':');
            if (count < 0)
            {
                throw Error("negative array length");
            }
            Expect('{');
            var entries = new List<(string Key, JsonNode? Value)>();
            for (long i = 0; i < count; i++)
            {
                var k = Value();
                string key;
                switch (Json.Kind(k))
                {
                    case JsonValueKind.Number:
                        var n = SettingsJson.NumberOf(k)!.Value;
                        key = SettingsJson.NumberClassText(n);
                        break;
                    case JsonValueKind.String:
                        key = k!.GetValue<string>();
                        break;
                    default:
                        throw Error("array keys are integers or strings");
                }
                entries.Add((key, Value()));
            }
            Expect('}');
            _depth--;
            var isList = true;
            for (var i = 0; i < entries.Count; i++)
            {
                if (entries[i].Key != i.ToString(CultureInfo.InvariantCulture))
                {
                    isList = false;
                    break;
                }
            }
            if (isList)
            {
                return new JsonArray(entries.Select(e => e.Value).ToArray());
            }
            var obj = new JsonObject();
            foreach (var (key, v) in entries)
            {
                obj[key] = v;
            }
            return obj;
        }
    }
}
