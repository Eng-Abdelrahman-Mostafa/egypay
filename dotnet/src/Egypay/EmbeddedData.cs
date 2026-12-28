namespace Egypay;

/// <summary>The spec files egypay ships inside its assembly (country/currency data, recorded provider fixtures).</summary>
public static class EmbeddedData
{
    private static readonly System.Reflection.Assembly Assembly = typeof(EmbeddedData).Assembly;

    private static string Normalize(string name) => name.Replace('\\', '/');

    /// <summary>The names of every embedded file under a prefix (<c>data/</c>, <c>fixtures/paymob/</c>).</summary>
    public static IReadOnlyList<string> Names(string prefix = "") =>
        [.. Assembly.GetManifestResourceNames().Select(Normalize).Where(n => n.StartsWith(prefix, StringComparison.Ordinal)).Order(StringComparer.Ordinal)];

    /// <summary>An embedded file's bytes, or null when there is none of that name.</summary>
    public static byte[]? TryRead(string name)
    {
        var resource = Assembly.GetManifestResourceNames().FirstOrDefault(n => Normalize(n) == name);
        if (resource is null)
        {
            return null;
        }
        using var stream = Assembly.GetManifestResourceStream(resource)!;
        using var buffer = new MemoryStream();
        stream.CopyTo(buffer);
        return buffer.ToArray();
    }

    /// <summary>An embedded file's bytes.</summary>
    public static byte[] Read(string name) =>
        TryRead(name) ?? throw new FileNotFoundException($"egypay has no embedded file `{name}`", name);
}
