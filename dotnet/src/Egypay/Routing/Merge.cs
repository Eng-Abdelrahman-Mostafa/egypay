using System.Security.Cryptography;
using System.Text;
using System.Text.Json.Nodes;

namespace Egypay.Routing;

/// <summary>Whose rules a layer holds.</summary>
public enum LayerOwner
{
    /// <summary>The platform's.</summary>
    Central,

    /// <summary>The tenant's (only inside a tenant scope).</summary>
    Tenant,
}

/// <summary>The rules one source holds for one owner.</summary>
public sealed record RuleLayer(LayerOwner Owner, string Source, RuleSet Rules)
{
    private static readonly string[] Owners = ["central", "tenant"];

    /// <summary>Every rule in it is locked, and tenants can't add rules (central layers only).</summary>
    public bool Locked { get; init; }

    /// <summary>A central layer.</summary>
    public static RuleLayer Central(string source, RuleSet rules) => new(LayerOwner.Central, source, rules);

    /// <summary>A tenant layer.</summary>
    public static RuleLayer Tenant(string source, RuleSet rules) => new(LayerOwner.Tenant, source, rules);

    /// <summary>The layer, locked as a whole.</summary>
    public RuleLayer WithLock() => this with { Locked = true };

    /// <summary>Reads a layer: owner, source and rules are required, locked defaults to false.</summary>
    public static RuleLayer FromJson(JsonNode? value)
    {
        var o = RulesJson.AsObject(value, "layer");
        var owner = (LayerOwner)RulesJson.EnumOf(o, "owner", Owners);
        var source = o.Str("source");
        if (!o.Has("rules"))
        {
            throw new RulesDecodeException("layer: missing field `rules`");
        }
        var rules = RulesJson.DecodeRuleSet(o.M["rules"]);
        return new RuleLayer(owner, source, rules) { Locked = o.BoolOr("locked", false) };
    }
}

/// <summary>A rule in the merged order.</summary>
public sealed record MergedRule(Rule Rule, int LayerRank, int SourceOrder, int Position, string Source);

/// <summary>A note from merging or validation.</summary>
public sealed record Diagnostic(string Code, string? Rule, string Message)
{
    /// <summary>A diagnostic ("" rule: none).</summary>
    public static Diagnostic Of(string code, string rule, string message) => new(code, rule.Length == 0 ? null : rule, message);
}

/// <summary>The merged, ordered rules and the default route.</summary>
public sealed class MergedRules
{
    /// <summary>In evaluation order.</summary>
    public List<MergedRule> Rules { get; init; } = [];

    public DefaultRoute Default { get; init; } = new();

    /// <summary>No rules at all and the 0.2 default route.</summary>
    public bool IsLegacy => Rules.Count == 0 && Default.Use == DefaultUse.SettingsRoute && Default.Picker is null;

    /// <summary>The merged rules as one rule set (for export and display).</summary>
    public RuleSet ToRuleSet() => new() { Rules = Rules.Select(r => new RuleEntry(r.Rule, null)).ToList(), Default = Default };

    /// <summary>The rule set document with keys sorted, no white space, every integer as a string, defaults written out.</summary>
    public string CanonicalJson() => RulesJson.Canonical(RulesJson.RuleSetJson(ToRuleSet()));

    /// <summary>The SHA-256 of the canonical JSON, hex.</summary>
    public string Hash() => Convert.ToHexStringLower(SHA256.HashData(Encoding.UTF8.GetBytes(CanonicalJson())));
}

/// <summary>
/// Layering merges central and tenant rules into one ordered list: central rules (later sources
/// replace earlier ones by id), then the tenant's (replacing unlocked central rules or switching
/// them off), ordered by (layer, -priority, source order, position) with layer 0 = central locked,
/// 1 = tenant, 2 = central unlocked.
/// </summary>
public static class RuleMerge
{
    private sealed class Slot
    {
        public required Rule Rule { get; set; }

        public bool Locked { get; set; }

        public int SourceOrder { get; set; }

        public int Position { get; set; }

        public required string Source { get; set; }

        public bool Tenant { get; set; }
    }

    /// <summary>Merges layers (in source order) into one ordered list, with diagnostics.</summary>
    public static (MergedRules Rules, List<Diagnostic> Diagnostics) Merge(IReadOnlyList<RuleLayer> layers)
    {
        var diagnostics = new List<Diagnostic>();
        var slots = new Dictionary<string, Slot>(StringComparer.Ordinal);
        var order = new List<string>();
        DefaultRoute? centralDefault = null;
        DefaultRoute? tenantDefault = null;
        var centralLocked = false;
        for (var sourceOrder = 0; sourceOrder < layers.Count; sourceOrder++)
        {
            var layer = layers[sourceOrder];
            if (layer.Owner != LayerOwner.Central)
            {
                continue;
            }
            centralLocked = centralLocked || layer.Locked;
            if (layer.Rules.Default is not null)
            {
                centralDefault = layer.Rules.Default;
            }
            for (var position = 0; position < layer.Rules.Rules.Count; position++)
            {
                var entry = layer.Rules.Rules[position];
                if (entry.Rule is not null)
                {
                    var rule = entry.Rule.Clone();
                    if (!slots.ContainsKey(rule.Id))
                    {
                        order.Add(rule.Id);
                    }
                    slots[rule.Id] = new Slot
                    {
                        Rule = rule,
                        Locked = rule.Locked || layer.Locked,
                        SourceOrder = sourceOrder,
                        Position = position,
                        Source = layer.Source,
                    };
                }
                else if (entry.Patch is not null && slots.TryGetValue(entry.Patch.Id, out var s))
                {
                    s.Rule.Enabled = entry.Patch.Enabled;
                }
            }
        }
        for (var sourceOrder = 0; sourceOrder < layers.Count; sourceOrder++)
        {
            var layer = layers[sourceOrder];
            if (layer.Owner != LayerOwner.Tenant)
            {
                continue;
            }
            if (layer.Rules.Default is not null && !centralLocked)
            {
                tenantDefault = layer.Rules.Default;
            }
            for (var position = 0; position < layer.Rules.Rules.Count; position++)
            {
                var entry = layer.Rules.Rules[position];
                var id = entry.Id;
                slots.TryGetValue(id, out var existing);
                if (existing is { Locked: true, Tenant: false })
                {
                    diagnostics.Add(Diagnostic.Of("locked_override_ignored", id, $"rule `{id}` is locked centrally; the tenant's version is ignored"));
                    continue;
                }
                if (centralLocked)
                {
                    diagnostics.Add(Diagnostic.Of("locked_override_ignored", id, "the central rules are locked; tenants can't add rules"));
                    continue;
                }
                if (entry.Patch is not null)
                {
                    if (existing is not null)
                    {
                        existing.Rule.Enabled = entry.Patch.Enabled;
                    }
                }
                else if (entry.Rule is not null)
                {
                    if (existing is null)
                    {
                        order.Add(id);
                    }
                    // locked means something on central rules only.
                    var rule = entry.Rule.Clone();
                    rule.Locked = false;
                    slots[id] = new Slot { Rule = rule, SourceOrder = sourceOrder, Position = position, Source = layer.Source, Tenant = true };
                }
            }
        }
        var rules = new List<MergedRule>();
        foreach (var id in order)
        {
            if (!slots.Remove(id, out var s))
            {
                continue;
            }
            var rank = !s.Tenant && s.Locked ? 0 : s.Tenant ? 1 : 2;
            var rule = s.Rule;
            if (!s.Tenant)
            {
                rule = rule.Clone();
                rule.Locked = s.Locked;
            }
            rules.Add(new MergedRule(rule, rank, s.SourceOrder, s.Position, s.Source));
        }
        // A stable sort, like Array.prototype.sort.
        rules = rules
            .OrderBy(r => r.LayerRank)
            .ThenByDescending(r => r.Rule.Priority)
            .ThenBy(r => r.SourceOrder)
            .ThenBy(r => r.Position)
            .ToList();
        return (new MergedRules { Rules = rules, Default = tenantDefault ?? centralDefault ?? new DefaultRoute() }, diagnostics);
    }

    /// <summary>Merges a single rule set as the only (central) layer.</summary>
    public static MergedRules Single(RuleSet rules) => Merge([RuleLayer.Central("code", rules)]).Rules;
}
