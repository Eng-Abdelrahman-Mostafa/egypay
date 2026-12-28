using System.Text.Json.Nodes;
using Egypay.Gateway;

namespace Egypay.Tests.Conformance;

/// <summary>
/// The conformance report fragment this test process writes: the vector ids and scenario ids it
/// proved, its failures, and (when every operation the vectors use is registered) the operations
/// its dispatcher registers. The file is
/// <c>$EGYPAY_REPORT_DIR/dotnet-&lt;tfm&gt;-&lt;engines&gt;.json</c> (default
/// <c>dotnet/conformance-report/</c>); parity.py merges every fragment of the directory.
/// </summary>
public static class Report
{
    private static readonly object Lock = new();
    private static readonly SortedSet<string> Passed = new(StringComparer.Ordinal);
    private static readonly SortedSet<string> ScenariosPassed = new(StringComparer.Ordinal);
    private static readonly List<(string Id, string Message)> Failed = [];

    /// <summary>The fragment's path.</summary>
    public static string Path
    {
        get
        {
            var dir = Environment.GetEnvironmentVariable("EGYPAY_REPORT_DIR") is { Length: > 0 } d
                ? d
                : System.IO.Path.Combine(Vectors.Repo, "dotnet", "conformance-report");
            var tfm = "net" + Environment.Version.Major + "." + Environment.Version.Minor;
            var engines = string.Join('-', Engines.Configured());
            return System.IO.Path.Combine(dir, $"dotnet-{tfm}-{engines}.json");
        }
    }

    public static void Pass(string id) => Record(() => Passed.Add(id));

    public static void Fail(string id, string message) => Record(() => Failed.Add((id, message)));

    /// <summary>Record scenario ids proved by a test that passed.</summary>
    public static void Scenario(params string[] ids) => Record(() =>
    {
        foreach (var id in ids)
        {
            ScenariosPassed.Add(id);
        }
    });

    private static void Record(Action change)
    {
        lock (Lock)
        {
            change();
            Write();
        }
    }

    private static void Write()
    {
        var registry = HandlerRegistry.Instance;
        var used = Vectors.Suites.SelectMany(s => s.Cases).Select(c => c.Operation).ToHashSet(StringComparer.Ordinal);
        var report = new JsonObject
        {
            ["impl"] = "dotnet",
            ["impl_version"] = EgypayInfo.Version,
            ["spec"] = Vectors.SpecVersion,
            ["passed"] = Json.StringArray(Passed),
            ["failed"] = Json.Array(Failed.Select(f => (JsonNode?)new JsonObject { ["id"] = f.Id, ["message"] = f.Message })),
            ["scenarios_passed"] = Json.StringArray(ScenariosPassed),
        };
        if (used.All(registry.Has))
        {
            report["operations"] = Json.StringArray(registry.Operations.Order(StringComparer.Ordinal));
        }
        var path = Path;
        Directory.CreateDirectory(System.IO.Path.GetDirectoryName(path)!);
        var tmp = path + ".tmp";
        File.WriteAllText(tmp, report.ToJsonString(new System.Text.Json.JsonSerializerOptions { WriteIndented = true }) + "\n");
        File.Move(tmp, path, overwrite: true);
    }
}
