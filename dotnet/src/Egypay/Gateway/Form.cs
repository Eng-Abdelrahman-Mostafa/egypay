using System.Globalization;
using System.Text;

namespace Egypay.Gateway;

/// <summary>One query or form parameter.</summary>
public readonly record struct QueryPair(string Name, string Value);

/// <summary>application/x-www-form-urlencoded encoding and decoding.</summary>
public static class Form
{
    private static bool IsHex(byte c) => c is (>= 0x30 and <= 0x39) or (>= 0x61 and <= 0x66) or (>= 0x41 and <= 0x46);

    /// <summary>Decode one form component: '+' is a space; bad escapes are kept as is (WHATWG).</summary>
    public static string Decode(string s)
    {
        var bytes = Encoding.UTF8.GetBytes(s.Replace('+', ' '));
        var output = new List<byte>(bytes.Length);
        for (var i = 0; i < bytes.Length; i++)
        {
            var c = bytes[i];
            if (c == 0x25 && i + 2 < bytes.Length && IsHex(bytes[i + 1]) && IsHex(bytes[i + 2]))
            {
                output.Add(byte.Parse(Encoding.ASCII.GetString(bytes, i + 1, 2), NumberStyles.HexNumber, CultureInfo.InvariantCulture));
                i += 2;
                continue;
            }
            output.Add(c);
        }
        return Encoding.UTF8.GetString([.. output]);
    }

    /// <summary>The pairs of a form or query string, in order.</summary>
    public static List<QueryPair> Parse(string text)
    {
        var output = new List<QueryPair>();
        foreach (var part in text.Split('&'))
        {
            if (part.Length == 0)
            {
                continue;
            }
            var eq = part.IndexOf('=', StringComparison.Ordinal);
            var name = eq == -1 ? part : part[..eq];
            var value = eq == -1 ? "" : part[(eq + 1)..];
            output.Add(new QueryPair(Decode(name), Decode(value)));
        }
        return output;
    }

    private static string EncodeComponent(string s)
    {
        var sb = new StringBuilder();
        foreach (var c in Encoding.UTF8.GetBytes(s))
        {
            if (c is (>= 0x61 and <= 0x7a) or (>= 0x41 and <= 0x5a) or (>= 0x30 and <= 0x39) or 0x2d or 0x2e or 0x5f or 0x2a)
            {
                sb.Append((char)c);
            }
            else if (c == 0x20)
            {
                sb.Append('+');
            }
            else
            {
                sb.Append('%').Append(c.ToString("X2", CultureInfo.InvariantCulture));
            }
        }
        return sb.ToString();
    }

    /// <summary>Encode ordered pairs as application/x-www-form-urlencoded (spaces as '+').</summary>
    public static string Encode(IEnumerable<QueryPair> pairs) =>
        string.Join('&', pairs.Select(p => EncodeComponent(p.Name) + "=" + EncodeComponent(p.Value)));
}
