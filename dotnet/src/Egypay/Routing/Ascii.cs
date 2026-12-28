using System.Globalization;
using System.Text;
using Egypay.Gateway;

namespace Egypay.Routing;

/// <summary>
/// Case handling is ASCII-only, like the reference: codes and method names are ASCII, and a
/// non-ASCII letter never folds into one. Also the small set helpers the routing files share.
/// </summary>
internal static class Ascii
{
    public static string Upper(string s) => string.Create(s.Length, s, static (span, src) =>
    {
        for (var i = 0; i < src.Length; i++)
        {
            var c = src[i];
            span[i] = c is >= 'a' and <= 'z' ? (char)(c - 32) : c;
        }
    });

    public static string Lower(string s) => string.Create(s.Length, s, static (span, src) =>
    {
        for (var i = 0; i < src.Length; i++)
        {
            var c = src[i];
            span[i] = c is >= 'A' and <= 'Z' ? (char)(c + 32) : c;
        }
    });

    public static bool EqualFold(string a, string b) => a.Length == b.Length && Lower(a) == Lower(b);

    /// <summary>JavaScript's String.prototype.trim (Unicode white space and the BOM).</summary>
    public static string Trim(string s)
    {
        static bool Ws(char c) => char.IsWhiteSpace(c) || c == '\uFEFF';
        var start = 0;
        var end = s.Length;
        while (start < end && Ws(s[start]))
        {
            start++;
        }
        while (end > start && Ws(s[end - 1]))
        {
            end--;
        }
        return s[start..end];
    }

    /// <summary>Sorts strings in place by their UTF-8 bytes.</summary>
    public static void Sort(List<string> items) => items.Sort(Json.Utf8Comparer.Instance);

    /// <summary>Items sorted by their UTF-8 bytes and de-duplicated (a new list).</summary>
    public static List<string> SortedSet(IEnumerable<string> items)
    {
        var o = items.ToList();
        Sort(o);
        var result = new List<string>(o.Count);
        for (var i = 0; i < o.Count; i++)
        {
            if (i == 0 || o[i] != o[i - 1])
            {
                result.Add(o[i]);
            }
        }
        return result;
    }

    public static bool Contains(IReadOnlyList<string>? list, string item) => list is not null && list.Contains(item, StringComparer.Ordinal);

    public static int ByteLength(string s) => Encoding.UTF8.GetByteCount(s);

    public static bool AllDigits(string s, int start = 0)
    {
        if (s.Length <= start)
        {
            return false;
        }
        for (var i = start; i < s.Length; i++)
        {
            if (!char.IsAsciiDigit(s[i]))
            {
                return false;
            }
        }
        return true;
    }

    /// <summary>Go's strconv.ParseInt(text, 10, 64): an optional sign and ASCII digits, in range.</summary>
    public static long? ParseInt64(string text)
    {
        var start = text.StartsWith('+') || text.StartsWith('-') ? 1 : 0;
        if (!AllDigits(text, start))
        {
            return null;
        }
        return long.TryParse(text, NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var v) ? v : null;
    }

    /// <summary>Go's strconv.ParseUint(text, 10, bits).</summary>
    public static ulong? ParseUint(string text, int bits)
    {
        if (!AllDigits(text))
        {
            return null;
        }
        if (!ulong.TryParse(text, NumberStyles.None, CultureInfo.InvariantCulture, out var v))
        {
            return null;
        }
        return bits < 64 && v >= 1UL << bits ? null : v;
    }

    public static string Text(long v) => v.ToString(CultureInfo.InvariantCulture);
}
