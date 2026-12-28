using System.Globalization;
using System.Numerics;
using System.Text;

namespace Egypay.Db;

/// <summary>One row a query read, with the conversions that read every engine's values the same way.</summary>
public sealed class Row(Dictionary<string, object?> values)
{
    /// <summary>The raw values by column name (case-insensitive).</summary>
    public IReadOnlyDictionary<string, object?> Values => values;

    /// <summary>Whether the row has the column.</summary>
    public bool Has(string column) => values.ContainsKey(column);

    /// <summary>The raw value of a column (null when missing or NULL).</summary>
    public object? this[string column] => values.TryGetValue(column, out var v) ? v : null;

    /// <summary>A stored integer.</summary>
    public long Long(string column) => ToLong(this[column]);

    /// <summary>A stored integer, or null.</summary>
    public long? LongOrNull(string column) => this[column] is null ? null : ToLong(this[column]);

    /// <summary>A stored integer as an int.</summary>
    public int Int(string column) => checked((int)Long(column));

    /// <summary>A stored string (empty when NULL).</summary>
    public string Text(string column) => ToText(this[column]) ?? "";

    /// <summary>A stored string, or null.</summary>
    public string? TextOrNull(string column) => ToText(this[column]);

    /// <summary>A stored boolean (true/false, 0/1, '0'/'1').</summary>
    public bool Bool(string column) => ToBool(this[column]);

    /// <summary>A stored UTC timestamp, or null.</summary>
    public DateTimeOffset? Date(string column) => ToDate(this[column]);

    /// <summary>A stored integer (number or decimal text).</summary>
    public static long ToLong(object? value) => value switch
    {
        null => 0,
        long l => l,
        int i => i,
        short s => s,
        sbyte sb => sb,
        byte b => b,
        ushort us => us,
        uint ui => ui,
        ulong ul => checked((long)ul),
        decimal d => (long)decimal.Truncate(d),
        double f => (long)Math.Truncate(f),
        float f => (long)Math.Truncate(f),
        bool b => b ? 1 : 0,
        BigInteger n => (long)n,
        string s when long.TryParse(s.Trim(), NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var n) => n,
        byte[] bytes when long.TryParse(Encoding.UTF8.GetString(bytes), NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var n) => n,
        _ => 0,
    };

    /// <summary>A stored boolean.</summary>
    public static bool ToBool(object? value) => value switch
    {
        null => false,
        bool b => b,
        string s => s.Length > 0 && s != "0" && !s.Equals("false", StringComparison.OrdinalIgnoreCase),
        _ => ToLong(value) != 0,
    };

    /// <summary>A stored string, or null.</summary>
    public static string? ToText(object? value) => value switch
    {
        null => null,
        string s => s,
        byte[] bytes => Encoding.UTF8.GetString(bytes),
        DateTime at => Database.TimestampText(new DateTimeOffset(DateTime.SpecifyKind(at, DateTimeKind.Utc))),
        IFormattable f => f.ToString(null, CultureInfo.InvariantCulture),
        _ => value.ToString(),
    };

    /// <summary>A stored timestamp (text, or a DateTime a driver read as a wall clock) as UTC.</summary>
    public static DateTimeOffset? ToDate(object? value)
    {
        switch (value)
        {
            case null:
                return null;
            case DateTime at:
                return new DateTimeOffset(DateTime.SpecifyKind(at, DateTimeKind.Utc));
            case DateTimeOffset at:
                return at.ToUniversalTime();
        }
        var text = ToText(value)?.Trim() ?? "";
        if (text.Length == 0)
        {
            return null;
        }
        string[] formats = ["yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd HH:mm:ss.FFFFFFF", "yyyy-MM-dd'T'HH:mm:ss.FFFFFFF"];
        if (DateTime.TryParseExact(text, formats, CultureInfo.InvariantCulture, DateTimeStyles.AdjustToUniversal | DateTimeStyles.AssumeUniversal, out var parsed))
        {
            return new DateTimeOffset(DateTime.SpecifyKind(parsed, DateTimeKind.Utc));
        }
        return DateTimeOffset.TryParse(text, CultureInfo.InvariantCulture, DateTimeStyles.AssumeUniversal, out var any) ? any.ToUniversalTime() : null;
    }
}
