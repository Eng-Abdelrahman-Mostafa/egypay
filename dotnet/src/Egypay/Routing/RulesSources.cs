using System.Text.Json.Nodes;
using Egypay.Gateway;
using Egypay.Settings;
using Egypay.Store;
using Egypay.Tenancy;

namespace Egypay.Routing;

/// <summary>
/// Where routing rules come from. <see cref="RulesAsync"/> returns the layers it holds for owner
/// (the central application, or one tenant's own).
/// </summary>
public interface IRulesSource
{
    Task<IReadOnlyList<RuleLayer>> RulesAsync(Ctx ctx, string owner);

    /// <summary><c>code</c>, <c>config</c>, <c>settings</c> or <c>database</c>.</summary>
    string Name { get; }

    /// <summary>The source reads egypay's own tables, so it runs with the owner's storage bound.</summary>
    bool UsesStorage { get; }
}

/// <summary>Helpers shared by the rule sources.</summary>
public static class RuleSources
{
    /// <summary>The layer of rules for owner.</summary>
    public static RuleLayer LayerFor(string owner, string source, RuleSet rules) =>
        owner == Owners.Central ? RuleLayer.Central(source, rules) : RuleLayer.Tenant(source, rules);

    /// <summary>A rules document from a setting: JSON text or an already decoded value (null: none).</summary>
    public static RuleSet? ParseRulesDocument(JsonNode? value)
    {
        if (value is null)
        {
            return null;
        }
        if (value is JsonValue v && v.TryGetValue<string>(out var text))
        {
            return text.Trim().Length == 0 ? null : RuleSet.Parse(text);
        }
        return RuleSet.FromJson(value);
    }

    /// <summary>One rule (or patch) from its JSON value.</summary>
    public static RuleEntry RuleEntryFrom(JsonNode? value)
    {
        var set = RuleSet.FromJson(new JsonObject { ["version"] = "1", ["rules"] = new JsonArray(value?.DeepClone()) });
        return set.Rules.Count == 1 ? set.Rules[0] : throw Errors.InvalidRequest("a rule is required");
    }
}

/// <summary>Rules set in code: central (optionally locked) and per tenant.</summary>
public sealed class StaticRules : IRulesSource
{
    private readonly List<(string Tenant, RuleSet Rules)> _tenants = [];
    private RuleSet? _central;
    private bool _centralLocked;

    /// <summary>Set the central rules.</summary>
    public StaticRules Central(RuleSet rules)
    {
        _central = rules;
        _centralLocked = false;
        return this;
    }

    /// <summary>Set the central rules, every one locked.</summary>
    public StaticRules CentralLocked(RuleSet rules)
    {
        _central = rules;
        _centralLocked = true;
        return this;
    }

    /// <summary>Add a tenant's rules.</summary>
    public StaticRules Tenant(string tenant, RuleSet rules)
    {
        _tenants.Add((tenant, rules));
        return this;
    }

    public string Name => "code";

    public bool UsesStorage => false;

    public Task<IReadOnlyList<RuleLayer>> RulesAsync(Ctx ctx, string owner)
    {
        var list = new List<RuleLayer>();
        if (owner == Owners.Central)
        {
            if (_central is not null)
            {
                var layer = RuleLayer.Central("code", _central);
                list.Add(_centralLocked ? layer.WithLock() : layer);
            }
        }
        else
        {
            list.AddRange(_tenants.Where(t => t.Tenant == owner).Select(t => RuleLayer.Tenant("code", t.Rules)));
        }
        return Task.FromResult<IReadOnlyList<RuleLayer>>(list);
    }
}

/// <summary>
/// The central rules of the configuration (EGYPAY_ROUTING_RULES or EGYPAY_ROUTING_RULES_PATH).
/// Rules that could not be read fail every routing decision with <c>config</c> until fixed.
/// </summary>
public sealed class ConfigRules(RuleSet? rules, string error = "") : IRulesSource
{
    public RuleSet? RuleSet { get; } = rules;

    public string Error { get; } = error;

    /// <summary>The source of the routing configuration.</summary>
    public static ConfigRules From(RoutingConfig config) => new(config.Rules, config.RulesError);

    public string Name => "config";

    public bool UsesStorage => false;

    public Task<IReadOnlyList<RuleLayer>> RulesAsync(Ctx ctx, string owner)
    {
        if (Error.Length > 0)
        {
            throw Errors.Config($"routing rules: {Error}");
        }
        IReadOnlyList<RuleLayer> list = RuleSet is not null && owner == Owners.Central ? [RuleLayer.Central("config", RuleSet)] : [];
        return Task.FromResult(list);
    }
}

/// <summary>
/// The rules in the egypay.routing_rules setting of every settings provider (a central value
/// stored locked locks its rules).
/// </summary>
public sealed class SettingsRules(Func<IReadOnlyList<ISettingsProvider>> providers) : IRulesSource
{
    /// <summary>The group egypay's settings live in.</summary>
    public const string Group = "egypay";

    public string Name => "settings";

    public bool UsesStorage => false;

    public async Task<IReadOnlyList<RuleLayer>> RulesAsync(Ctx ctx, string owner)
    {
        var list = new List<RuleLayer>();
        foreach (var provider in providers())
        {
            var values = await provider.LoadAsync(ctx, owner, Group);
            if (!values.TryGetValue("routing_rules", out var value))
            {
                continue;
            }
            if (RuleSources.ParseRulesDocument(value.Value) is not { } rules)
            {
                continue;
            }
            list.Add(RuleSources.LayerFor(owner, "settings", rules) with { Locked = value.Locked && owner == Owners.Central });
        }
        return list;
    }
}

/// <summary>The rules in the payment_routing_rules table, one row per rule (in the owner's storage).</summary>
public sealed class DatabaseRules : IRulesSource
{
    public string Name => "database";

    public bool UsesStorage => true;

    public async Task<IReadOnlyList<RuleLayer>> RulesAsync(Ctx ctx, string owner)
    {
        var rows = await PaymentStore.DbOf(ctx).Table(IntentStore.RoutingRules).Where("tenant_id", owner)
            .OrderBy("position").OrderBy("id").GetAsync(ctx.Cancellation);
        if (rows.Count == 0)
        {
            return [];
        }
        var set = new RuleSet();
        foreach (var row in rows)
        {
            var ruleId = row.Text("rule_id");
            RuleEntry entry;
            try
            {
                entry = RuleSources.RuleEntryFrom(Json.Decode(row.Text("body")));
            }
            catch (Exception error) when (error is EgypayException or System.Text.Json.JsonException)
            {
                throw Errors.Config($"stored routing rule `{ruleId}`: {error.Message}");
            }
            if (entry.Rule is { } rule)
            {
                rule.Id = ruleId;
                rule.Priority = row.Long("priority");
                rule.Enabled = row.Bool("enabled");
                rule.Locked = row.Bool("locked") && owner == Owners.Central;
                rule.CheckShape();
            }
            else if (entry.Patch is { } patch)
            {
                entry = entry with { Patch = patch with { Id = ruleId, Enabled = row.Bool("enabled") } };
            }
            set.Rules.Add(entry);
        }
        return [RuleSources.LayerFor(owner, "database", set)];
    }

    /// <summary>
    /// Store (or replace) a rule of owner, at position (null: its current place, or last), recording
    /// who changed it. Run it with the owner's storage bound.
    /// </summary>
    public async Task PutAsync(Ctx ctx, string owner, RuleEntry entry, long? position, string? updatedBy)
    {
        entry.Rule?.CheckShape();
        var id = entry.Id;
        long priority = 0;
        var enabled = true;
        var locked = false;
        if (entry.Rule is { } rule)
        {
            priority = rule.Priority;
            enabled = rule.Enabled;
            locked = rule.Locked && owner == Owners.Central;
        }
        else if (entry.Patch is { } patch)
        {
            enabled = patch.Enabled;
        }
        var body = Json.Encode(RulesJson.RuleEntryJson(entry));
        var at = ctx.Now();
        var db = PaymentStore.DbOf(ctx);
        Db.Query Scoped() => db.Table(IntentStore.RoutingRules).Where("tenant_id", owner).Where("rule_id", id);
        var versions = await Scoped().Select("version", "position").GetAsync(ctx.Cancellation);
        long place;
        if (position is { } p)
        {
            place = p;
        }
        else if (versions.Count > 0)
        {
            place = versions[0].Long("position");
        }
        else
        {
            place = await db.Table(IntentStore.RoutingRules).Where("tenant_id", owner).CountAsync(ctx.Cancellation);
        }
        var values = new Values
        {
            ["position"] = place,
            ["priority"] = priority,
            ["enabled"] = enabled,
            ["locked"] = locked,
            ["body"] = body,
            ["updated_by"] = updatedBy,
            ["updated_at"] = at,
        };
        if (versions.Count > 0)
        {
            values["version"] = versions[0].Long("version") + 1;
            await Scoped().UpdateAsync(values, ctx.Cancellation);
            return;
        }
        values["tenant_id"] = owner;
        values["rule_id"] = id;
        values["version"] = 1L;
        values["created_at"] = at;
        await db.InsertAsync(IntentStore.RoutingRules, values, ctx.Cancellation);
    }

    /// <summary>Remove a rule of owner; false when there was none.</summary>
    public async Task<bool> DeleteAsync(Ctx ctx, string owner, string id) =>
        await PaymentStore.DbOf(ctx).Table(IntentStore.RoutingRules).Where("tenant_id", owner).Where("rule_id", id).DeleteAsync(ctx.Cancellation) > 0;
}
