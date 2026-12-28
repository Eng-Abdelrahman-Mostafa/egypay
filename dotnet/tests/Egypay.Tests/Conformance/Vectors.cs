using System.Globalization;
using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;
using Egypay.Gateway;

namespace Egypay.Tests.Conformance;

/// <summary>One vector case.</summary>
public sealed record VectorCase(string Id, string Operation, string Profile, JsonObject Input, JsonNode? Expected, VectorSuite Suite);

/// <summary>One vector file.</summary>
public sealed class VectorSuite
{
    public required string Path { get; init; }
    public required string Name { get; init; }
    public required string Operation { get; init; }
    public required JsonObject Raw { get; init; }
    public List<VectorCase> Cases { get; } = [];
}

/// <summary>Thrown by a handler for a case this run can't execute (an engine not configured, a driver not ported).</summary>
public sealed class NotPortedException(string message) : Exception(message);

/// <summary>The repository paths, vector loading, comparison and the vector encodings.</summary>
public static partial class Vectors
{
    private static readonly Lazy<string> RepoRoot = new(FindRepo);
    private static readonly Lazy<IReadOnlyList<VectorSuite>> AllSuites = new(Load);
    private static readonly Lazy<IReadOnlyDictionary<string, VectorCase>> ById =
        new(() => AllSuites.Value.SelectMany(s => s.Cases).ToDictionary(c => c.Id, StringComparer.Ordinal));

    /// <summary>The repository root (the directory holding <c>spec/</c>).</summary>
    public static string Repo => RepoRoot.Value;

    public static string Spec => System.IO.Path.Combine(Repo, "spec");

    public static string SpecVersion => File.ReadAllText(System.IO.Path.Combine(Spec, "SPEC_VERSION")).Trim();

    public static IReadOnlyList<VectorSuite> Suites => AllSuites.Value;

    public static VectorCase Case(string id) => ById.Value[id];

    private static string FindRepo()
    {
        if (Environment.GetEnvironmentVariable("EGYPAY_REPO") is { Length: > 0 } fromEnv)
        {
            return fromEnv;
        }
        for (var dir = new DirectoryInfo(AppContext.BaseDirectory); dir is not null; dir = dir.Parent)
        {
            if (File.Exists(System.IO.Path.Combine(dir.FullName, "spec", "SPEC_VERSION")))
            {
                return dir.FullName;
            }
        }
        throw new InvalidOperationException("the repository root (spec/SPEC_VERSION) was not found");
    }

    private static List<VectorSuite> Load()
    {
        var paths = new List<string>();
        Walk(System.IO.Path.Combine(Spec, "vectors"), paths);
        return paths.Select(LoadFile).ToList();
    }

    private static void Walk(string dir, List<string> output)
    {
        foreach (var entry in Directory.EnumerateFileSystemEntries(dir).OrderBy(p => p, StringComparer.Ordinal))
        {
            var name = System.IO.Path.GetFileName(entry);
            if (name.StartsWith("._", StringComparison.Ordinal))
            {
                continue;
            }
            if (Directory.Exists(entry))
            {
                Walk(entry, output);
            }
            else if (name.EndsWith(".json", StringComparison.Ordinal))
            {
                output.Add(entry);
            }
        }
    }

    private static VectorSuite LoadFile(string path)
    {
        var raw = (JsonObject)Json.Decode(File.ReadAllBytes(path))!;
        var suite = new VectorSuite
        {
            Path = path,
            Name = Json.AsString(raw["suite"]) ?? "",
            Operation = Json.AsString(raw["operation"]) ?? "",
            Raw = raw,
        };
        var profile = Json.AsString(raw["profile"]) ?? "core";
        foreach (var item in raw["cases"] as JsonArray ?? [])
        {
            var m = (JsonObject)item!;
            suite.Cases.Add(new VectorCase(
                Json.AsString(m["id"])!,
                Json.AsString(m["operation"]) ?? suite.Operation,
                Json.AsString(m["profile"]) ?? profile,
                m["input"] as JsonObject ?? [],
                m["expected"],
                suite));
        }
        return suite;
    }

    // -----------------------------------------------------------------------------------------
    // Comparison

    private static string DecimalKey(string text)
    {
        var m = DecimalPattern().Match(text);
        if (!m.Success)
        {
            return text;
        }
        var sign = m.Groups[1].Value;
        var whole = m.Groups[2].Value;
        var frac = m.Groups[3].Value;
        var exp = m.Groups[4].Success && m.Groups[4].Value.Length > 0 ? int.Parse(m.Groups[4].Value, CultureInfo.InvariantCulture) : 0;
        var digits = (whole + frac).TrimStart('0');
        var exponent = exp - frac.Length;
        if (digits.Length == 0)
        {
            return "0";
        }
        while (digits.EndsWith('0'))
        {
            digits = digits[..^1];
            exponent++;
        }
        return $"{sign}{digits}e{exponent}";
    }

    [GeneratedRegex(@"^(-?)(\d+)(?:\.(\d+))?(?:[eE]([+-]?\d+))?$")]
    private static partial Regex DecimalPattern();

    /// <summary>JSON equality: key order irrelevant, arrays ordered, numbers compared as rationals.</summary>
    public static bool JsonEqual(JsonNode? a, JsonNode? b)
    {
        var ka = Json.Kind(a);
        var kb = Json.Kind(b);
        if (ka == JsonValueKind.Number || kb == JsonValueKind.Number)
        {
            return ka == kb && DecimalKey(Json.NumberSource(a)!) == DecimalKey(Json.NumberSource(b)!);
        }
        switch (a)
        {
            case JsonArray arr:
                return b is JsonArray brr && arr.Count == brr.Count && arr.Zip(brr).All(p => JsonEqual(p.First, p.Second));
            case JsonObject obj:
                if (b is not JsonObject bo || obj.Count != bo.Count)
                {
                    return false;
                }
                foreach (var (k, v) in obj)
                {
                    if (!bo.TryGetPropertyValue(k, out var bv) || !JsonEqual(v, bv))
                    {
                        return false;
                    }
                }
                return true;
        }
        if (ka != kb)
        {
            return false;
        }
        return ka switch
        {
            JsonValueKind.Null or JsonValueKind.True or JsonValueKind.False => true,
            JsonValueKind.String => Json.AsString(a) == Json.AsString(b),
            _ => Json.Encode(a) == Json.Encode(b),
        };
    }

    /// <summary>'' when equal, else the difference.</summary>
    public static string Diff(JsonNode? actual, JsonNode? expected) =>
        JsonEqual(actual, expected) ? "" : $"expected {Json.Encode(expected)}\n     got {Json.Encode(actual)}";

    // -----------------------------------------------------------------------------------------
    // Encodings

    /// <summary>An error in vector form.</summary>
    public static JsonObject ErrorJson(Exception error)
    {
        var e = EgypayException.From(error);
        var output = new JsonObject { ["error"] = e.CodeString };
        switch (e.Code)
        {
            case ErrorCode.NotConfigured:
                output["missing"] = e.Missing;
                break;
            case ErrorCode.Unsupported:
                output["operation"] = e.OperationName;
                break;
            case ErrorCode.Provider:
                output["status"] = e.Status != 0 ? Json.Number(e.Status) : null;
                break;
        }
        return output;
    }

    /// <summary><c>{"result": …}</c> or the error.</summary>
    public static async Task<JsonObject> ResultJson(Func<Task<JsonNode?>> run)
    {
        try
        {
            return new JsonObject { ["result"] = await run() };
        }
        catch (EgypayException e)
        {
            return ErrorJson(e);
        }
    }

    /// <summary>Bytes from <c>{"utf8": …}</c>, <c>{"base64": …}</c> or a base64 string.</summary>
    public static byte[] Bytes(JsonNode? value)
    {
        if (Json.AsString(value) is { } b64)
        {
            return Convert.FromBase64String(b64);
        }
        if (value is JsonObject o)
        {
            if (Json.AsString(o["utf8"]) is { } text)
            {
                return Encoding.UTF8.GetBytes(text);
            }
            if (Json.AsString(o["base64"]) is { } base64)
            {
                return Convert.FromBase64String(base64);
            }
        }
        throw new InvalidOperationException($"bytes need `utf8` or `base64`: {Json.Encode(value)}");
    }

    /// <summary>Bytes in vector form: utf8 when valid, else base64.</summary>
    public static JsonObject BytesJson(byte[] b)
    {
        try
        {
            var text = new UTF8Encoding(false, true).GetString(b);
            return new JsonObject { ["utf8"] = text };
        }
        catch (DecoderFallbackException)
        {
            return new JsonObject { ["base64"] = Convert.ToBase64String(b) };
        }
    }

    public static string Str(JsonObject m, string key) =>
        Json.AsString(m[key]) ?? throw new InvalidOperationException($"`{key}` is not a string in {Json.Encode(m)}");

    public static string? OptStr(JsonObject m, string key) => Json.AsString(m[key]);

    public static long Int(JsonObject m, string key)
    {
        var v = m[key];
        if (Json.AsString(v) is { } s)
        {
            return long.Parse(s.Trim(), CultureInfo.InvariantCulture);
        }
        return Json.ToLong(v) ?? throw new InvalidOperationException($"`{key}` is not an integer: {Json.Encode(v)}");
    }

    public static JsonObject Obj(JsonObject m, string key) => m[key] as JsonObject ?? [];

    public static Money MoneyOf(JsonNode? value) => Money.FromJson(value);

    /// <summary>String values of an object.</summary>
    public static Dictionary<string, string> StringMap(JsonObject input, string key)
    {
        var output = new Dictionary<string, string>(StringComparer.Ordinal);
        foreach (var (k, v) in Obj(input, key))
        {
            output[k] = Json.AsString(v) ?? throw new InvalidOperationException($"`input.{key}.{k}` must be a string");
        }
        return output;
    }

    /// <summary>A signed string result with the signature when the input has a key.</summary>
    public static JsonObject Signed(string message, JsonObject input, Func<string, string, string> sign)
    {
        var output = new JsonObject { ["message"] = message };
        if (Json.AsString(input["key"]) is { } key)
        {
            output["signature"] = sign(key, message);
        }
        return output;
    }
}
