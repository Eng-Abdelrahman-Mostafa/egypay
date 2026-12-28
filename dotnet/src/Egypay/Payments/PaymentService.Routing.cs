using System.Text.Json.Nodes;
using Egypay.Gateway;
using Egypay.Intents;
using Egypay.Routing;

namespace Egypay.Payments;

/// <summary>The routing admin of a scope: its merged rules, validation, storing and exporting.</summary>
public sealed partial class PaymentService
{
    /// <summary>The scope's merged routing rules (central, then for a tenant its own).</summary>
    public async Task<MergedRules> RoutingRulesAsync(Ctx? ctx = null)
    {
        var c = Manager.Bind(ctx);
        var (rules, _) = RuleMerge.Merge(await RoutedFlows.RuleLayersAsync(this, c, Owner(c)));
        return rules;
    }

    /// <summary>
    /// Validate the scope's merged routing rules against its live gateways; what merging the
    /// layers ignored (a tenant rule naming a locked central rule) is added to the warnings.
    /// </summary>
    public async Task<ValidationReport> ValidateRoutingRulesAsync(Ctx? ctx = null)
    {
        var c = Manager.Bind(ctx);
        var owner = Owner(c);
        var (rules, merging) = RuleMerge.Merge(await RoutedFlows.RuleLayersAsync(this, c, owner));
        var facts = await RoutedFlows.GatewayFactsAsync(this, c, owner);
        var report = RuleValidator.Validate(rules, facts, Manager.Rates.IsAvailable);
        report.Warnings.AddRange(merging);
        return report;
    }

    /// <summary>Validate a rule set document against the scope's live gateways.</summary>
    public async Task<ValidationReport> ValidateRuleSetAsync(JsonNode? document, Ctx? ctx = null)
    {
        var c = Manager.Bind(ctx);
        var facts = await RoutedFlows.GatewayFactsAsync(this, c, Owner(c));
        return RuleValidator.ValidateJson(document, facts, Manager.Rates.IsAvailable);
    }

    /// <summary>
    /// Validate a rule and, when it has no errors, store it in the payment_routing_rules table for
    /// the scope (at position, null: its place or last), recording who changed it. The report is
    /// returned either way.
    /// </summary>
    public async Task<ValidationReport> PutRoutingRuleAsync(RuleEntry entry, long? position = null, string? updatedBy = null, Ctx? ctx = null)
    {
        var c = Manager.Bind(ctx);
        var document = new JsonObject { ["version"] = "1", ["rules"] = new JsonArray(RulesJson.RuleEntryJson(entry)) };
        var report = await ValidateRuleSetAsync(document, c);
        if (!report.IsOk)
        {
            return report;
        }
        var owner = Owner(c);
        await new DatabaseRules().PutAsync(In(c, owner), owner, entry, position, updatedBy);
        return report;
    }

    /// <summary>Remove a stored rule of the scope; false when there was none.</summary>
    public Task<bool> DeleteRoutingRuleAsync(string id, Ctx? ctx = null)
    {
        var c = Manager.Bind(ctx);
        var owner = Owner(c);
        return new DatabaseRules().DeleteAsync(In(c, owner), owner, id);
    }

    /// <summary>The rule set that routes exactly as the current (0.2) route does.</summary>
    public async Task<RuleSet> ExportRoutingRulesAsync(Ctx? ctx = null)
    {
        var c = Manager.Bind(ctx);
        var facts = await RoutedFlows.GatewayFactsAsync(this, c, Owner(c));
        return new RuleSetBuilder()
            .Route("current-route", rule =>
            {
                foreach (var name in facts.SettingsRoute)
                {
                    rule.Gateway(new RouteEntry(name));
                }
                rule.Picker(Picker.ListedThenConfigured).Description("The route before rules (exported)");
            })
            .Build();
    }
}
