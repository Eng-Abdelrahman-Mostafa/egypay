using System.Text;
using Microsoft.Extensions.Configuration;

namespace Egypay.AspNetCore;

/// <summary>
/// Reads egypay's <c>EGYPAY_*</c> settings from an <see cref="IConfiguration"/> section: a key path
/// <c>Egypay:Webhook:Queue</c> stands for <c>EGYPAY_WEBHOOK_QUEUE</c> and <c>Egypay:Paymob:ApiKey</c>
/// for <c>EGYPAY_PAYMOB_API_KEY</c> (camel case becomes snake case). Keys already written in the
/// variable form (<c>Egypay:EGYPAY_MODE</c> or <c>Egypay:MODE</c>) work too. Environment variables
/// win over the section.
/// </summary>
public static class ConfigurationEnv
{
    /// <summary>The variable name a configuration key path under the section stands for.</summary>
    public static string VariableName(string relativePath)
    {
        var parts = relativePath.Split(':', StringSplitOptions.RemoveEmptyEntries).Select(Snake).ToList();
        var name = string.Join("_", parts);
        return name.StartsWith("EGYPAY_", StringComparison.Ordinal) ? name : "EGYPAY_" + name;
    }

    private static string Snake(string segment)
    {
        var output = new StringBuilder(segment.Length + 4);
        for (var i = 0; i < segment.Length; i++)
        {
            var c = segment[i];
            if (c is '-' or '.' or ' ')
            {
                output.Append('_');
                continue;
            }
            if (char.IsUpper(c) && i > 0 && (char.IsLower(segment[i - 1]) || char.IsDigit(segment[i - 1]) ||
                (i + 1 < segment.Length && char.IsLower(segment[i + 1]) && char.IsUpper(segment[i - 1]))))
            {
                output.Append('_');
            }
            output.Append(char.ToUpperInvariant(c));
        }
        return output.ToString().Replace("__", "_", StringComparison.Ordinal);
    }

    /// <summary>Every variable the section sets, by name.</summary>
    public static Dictionary<string, string> Variables(IConfiguration configuration, string section)
    {
        var output = new Dictionary<string, string>(StringComparer.Ordinal);
        var root = configuration.GetSection(section);
        foreach (var (key, value) in root.AsEnumerable(makePathsRelative: true))
        {
            if (value is null || key.Length == 0)
            {
                continue;
            }
            output[VariableName(key)] = value;
        }
        return output;
    }

    /// <summary>A variable reader: the process environment first, then the configuration section.</summary>
    public static Func<string, string?> Reader(IConfiguration? configuration, string section, Func<string, string?>? environment = null)
    {
        var fromSection = configuration is null ? [] : Variables(configuration, section);
        environment ??= EgypayConfig.OsEnv;
        // Variables without the prefix (APP_URL) are read from the section as Egypay:AppUrl.
        return key => environment(key) ?? Section(key) ?? (key.StartsWith("EGYPAY_", StringComparison.Ordinal) ? null : Section("EGYPAY_" + key));

        string? Section(string key) => fromSection.TryGetValue(key, out var v) && v.Length > 0 ? v : null;
    }
}
