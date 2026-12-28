using System.Text.Json.Nodes;
using Egypay.Gateway;

namespace Egypay.Routing;

/// <summary>Validation results.</summary>
public sealed class ValidationReport
{
    /// <summary>Problems that make the rules unusable.</summary>
    public List<Diagnostic> Errors { get; } = [];

    /// <summary>Things that are probably not what was meant.</summary>
    public List<Diagnostic> Warnings { get; } = [];

    /// <summary>No errors.</summary>
    public bool IsOk => Errors.Count == 0;

    /// <summary>The error codes, sorted and unique.</summary>
    public List<string> ErrorCodes() => Ascii.SortedSet(Errors.Select(d => d.Code));

    /// <summary>The warning codes, sorted and unique.</summary>
    public List<string> WarningCodes() => Ascii.SortedSet(Warnings.Select(d => d.Code));

    internal void Error(string code, string rule, string message) => Errors.Add(Diagnostic.Of(code, rule, message));

    internal void Warning(string code, string rule, string message) => Warnings.Add(Diagnostic.Of(code, rule, message));
}

/// <summary>
/// Rule validation: the error and warning codes shared with the other ports.
/// </summary>
/// <remarks>
/// errors: schema, duplicate_id, unknown_attribute, unknown_operator, bad_operand,
/// post_hoc_attribute, invalid_country, invalid_currency, invalid_timezone, range_empty,
/// unknown_gateway, currency_unsupported, method_unsupported, fx_unavailable,
/// fixed_fee_without_currency, empty_route. warnings: gateway_not_configured, unreachable_rule,
/// conflicting_currency, locked_override_ignored, not_operator_on_missing, no_catch_all.
/// </remarks>
public static class RuleValidator
{
    /// <summary>
    /// Validates a rule-set document as a JSON value (what an admin form or a config file holds):
    /// the shape first, then everything <see cref="Validate"/> checks.
    /// </summary>
    public static ValidationReport ValidateJson(JsonNode? value, GatewayFacts facts, bool fxAvailable)
    {
        var report = new ValidationReport();
        // Codes a typed parse would fold into schema.
        if (value is JsonObject o && o["rules"] is JsonArray rules)
        {
            var ids = new HashSet<string>(StringComparer.Ordinal);
            foreach (var rule in rules)
            {
                var m = rule as JsonObject ?? [];
                var id = Json.AsString(m["id"]) ?? "";
                if (id.Length > 0)
                {
                    if (!ids.Add(id))
                    {
                        report.Error("duplicate_id", id, $"rule id `{id}` appears twice");
                    }
                }
                if (m.ContainsKey("when"))
                {
                    ScanOperators(m["when"], id, report);
                }
            }
        }
        if (report.Errors.Count > 0)
        {
            return report;
        }
        RuleSet set;
        try
        {
            set = RulesJson.DecodeRuleSet(value);
        }
        catch (RulesDecodeException e)
        {
            report.Error("schema", "", $"invalid routing rules: {e.Message}");
            return report;
        }
        if (set.Version != "1")
        {
            report.Error("schema", "", $"version `{set.Version}` is not supported (expected \"1\")");
            return report;
        }
        var rest = Validate(RuleMerge.Single(set), facts, fxAvailable);
        report.Errors.AddRange(rest.Errors);
        report.Warnings.AddRange(rest.Warnings);
        return report;
    }

    private static void ScanOperators(JsonNode? condition, string rule, ValidationReport report)
    {
        if (condition is not JsonObject m)
        {
            return;
        }
        foreach (var key in new[] { "all", "any" })
        {
            if (m[key] is JsonArray children)
            {
                foreach (var child in children)
                {
                    ScanOperators(child, rule, report);
                }
            }
        }
        if (m.ContainsKey("not"))
        {
            ScanOperators(m["not"], rule, report);
        }
        if (Json.AsString(m["op"]) is { } op && !RoutingWire.IsOp(op))
        {
            report.Error("unknown_operator", rule, $"unknown operator `{op}`");
        }
    }

    /// <summary>Validates merged rules against the owner's gateways. fxAvailable: a rate source is registered.</summary>
    public static ValidationReport Validate(MergedRules rules, GatewayFacts facts, bool fxAvailable)
    {
        var report = new ValidationReport();
        var routeCatchAll = "";
        var forced = new List<(string Currency, string Rule)>();
        var hasCatchAll = false;
        foreach (var merged in rules.Rules)
        {
            var rule = merged.Rule;
            try
            {
                rule.CheckShape();
            }
            catch (EgypayException e)
            {
                var code = rule.Kind == RuleKind.Route && rule.Then.Gateways.Count == 0 ? "empty_route" : "bad_operand";
                report.Error(code, rule.Id, e.Message);
            }
            if (rule.When is not null)
            {
                CheckCondition(rule.When, rule, report);
            }
            CheckAction(rule, facts, fxAvailable, report);
            if (!rule.Enabled)
            {
                continue;
            }
            if (rule.Kind == RuleKind.Route)
            {
                if (routeCatchAll.Length > 0)
                {
                    report.Warning("unreachable_rule", rule.Id, $"route rule `{rule.Id}` never runs: `{routeCatchAll}` matches everything before it");
                }
                if (IsCatchAll(rule.When))
                {
                    hasCatchAll = true;
                    if (routeCatchAll.Length == 0)
                    {
                        routeCatchAll = rule.Id;
                    }
                }
            }
            else if (rule.Then.Currency is not null)
            {
                forced.Add((rule.Then.Currency, rule.Id));
            }
        }
        if (forced.Select(f => f.Currency).Distinct(StringComparer.Ordinal).Count() > 1)
        {
            foreach (var f in forced)
            {
                report.Warning("conflicting_currency", f.Rule, "constraints force different currencies; the first matching one wins");
            }
        }
        if (rules.Default.Use == DefaultUse.None && !hasCatchAll)
        {
            report.Warning("no_catch_all", "", "the default is `none` and no route rule matches everything: some checkouts get no gateway");
        }
        foreach (var entry in rules.Default.Gateways)
        {
            CheckEntry("default", entry, null, facts, fxAvailable, report);
        }
        return report;
    }

    private static bool IsCatchAll(Condition? when) => when is null || when.Kind switch
    {
        ConditionKind.Leaf => when.Leaf is { Op: Op.Any },
        ConditionKind.All => when.Children.All(c => IsCatchAll(c)),
        _ => false,
    };

    /// <summary>Attributes that always have a value.</summary>
    private static bool AlwaysPresent(string attribute) => attribute is "currency" or "amount" or "now" or "ip.anonymous";

    private static void CheckCondition(Condition condition, Rule rule, ValidationReport report)
    {
        switch (condition.Kind)
        {
            case ConditionKind.All:
            case ConditionKind.Any:
                foreach (var child in condition.Children)
                {
                    CheckCondition(child, rule, report);
                }
                break;
            case ConditionKind.Not:
                {
                    if (condition.Children.Count == 0)
                    {
                        return;
                    }
                    var child = condition.Children[0];
                    if (child is { Kind: ConditionKind.Leaf, Leaf: { } leaf } && !AlwaysPresent(leaf.Attr) && leaf.Op is not (Op.Exists or Op.Missing or Op.Any))
                    {
                        report.Warning("not_operator_on_missing", rule.Id, $"`not` around `{leaf.Op.Wire()}` is also true when `{leaf.Attr}` is missing; `not_in`/`ne` are false then");
                    }
                    CheckCondition(child, rule, report);
                    break;
                }
            case ConditionKind.Leaf:
                if (condition.Leaf is not null)
                {
                    CheckLeaf(condition.Leaf, rule, report);
                }
                break;
        }
    }

    /// <summary>Go's strconv.ParseUint(text, 10, 8) after an optional '+'.</summary>
    private static int? ParseU8(string text)
    {
        var t = text.StartsWith('+') ? text[1..] : text;
        return Ascii.ParseUint(t, 8) is { } v ? (int)v : null;
    }

    private static bool IsHhmm(string? text)
    {
        if (text is null)
        {
            return true;
        }
        if (text.Length != 5 || text[2] != ':')
        {
            return false;
        }
        var h = ParseU8(text[..2]);
        var m = ParseU8(text[3..]);
        return h is not null && m is not null && h <= 24 && m < 60 && (text[..2] != "24" || text[3..] == "00");
    }

    private static bool IsCurrency(string code) => RulesJson.IsAlpha3(Ascii.Trim(code));

    private static void CheckLeaf(Leaf leaf, Rule rule, ValidationReport report)
    {
        var id = rule.Id;
        if (RoutingContext.PostHocAttributes.Contains(leaf.Attr, StringComparer.Ordinal))
        {
            report.Error("post_hoc_attribute", id, $"`{leaf.Attr}` is known only after the payment; it can't route");
            return;
        }
        if (!RoutingContext.IsAttribute(leaf.Attr))
        {
            report.Error("unknown_attribute", id, $"unknown attribute `{leaf.Attr}`");
            return;
        }
        var setAttribute = leaf.Attr is "customer.groups" or "methods";
        void Bad(string what) => report.Error("bad_operand", id, what);
        switch (leaf.Op)
        {
            case Op.Eq:
            case Op.Ne:
                if (setAttribute)
                {
                    Bad($"`{leaf.Attr}` is a set: use intersects / contains_all");
                }
                break;
            case Op.Intersects:
            case Op.Disjoint:
            case Op.ContainsAll:
                if (!setAttribute)
                {
                    Bad($"`{leaf.Op.Wire()}` on `{leaf.Attr}` (not a set)");
                }
                break;
            case Op.Between:
                if (leaf.Attr != "amount")
                {
                    Bad("`between` applies only to `amount`");
                }
                break;
            case Op.Time:
                {
                    if (leaf.Tz is not null && !Evaluator.IsTimeZone(leaf.Tz))
                    {
                        report.Error("invalid_timezone", id, $"unknown time zone `{leaf.Tz}`");
                    }
                    var daysOk = (leaf.Days ?? []).All(day => Evaluator.WeekdayNames.Contains(day, StringComparer.Ordinal));
                    if (!daysOk || !IsHhmm(leaf.From) || !IsHhmm(leaf.To))
                    {
                        Bad("`time` needs days mon…sun and HH:MM bounds");
                    }
                    break;
                }
        }
        var operands = new List<string>(leaf.Values ?? []);
        if (leaf.StringValue is { } sv)
        {
            operands.Add(sv);
        }
        if (RoutingContext.IsCountryAttribute(leaf.Attr))
        {
            foreach (var value in operands)
            {
                if (Countries.Normalize(value) is null)
                {
                    report.Error("invalid_country", id, $"`{value}` is not an ISO 3166-1 alpha-2 code");
                }
            }
        }
        if (leaf.Attr == "currency")
        {
            foreach (var value in operands)
            {
                if (!IsCurrency(value))
                {
                    report.Error("invalid_currency", id, $"`{value}` is not an ISO 4217 code");
                }
            }
        }
        if (leaf.Op == Op.Between)
        {
            var currencies = new HashSet<string>(StringComparer.Ordinal);
            var bounds = new List<long>();
            foreach (var bound in new[] { leaf.Min, leaf.Max })
            {
                if (bound is null)
                {
                    continue;
                }
                if (!IsCurrency(bound.Currency))
                {
                    report.Error("invalid_currency", id, $"`{bound.Currency}` is not an ISO 4217 code");
                }
                currencies.Add(Ascii.Upper(Ascii.Trim(bound.Currency)));
                if (bound.MinorUnits is { } minor)
                {
                    bounds.Add(minor);
                }
                else
                {
                    Bad($"`{bound.Minor}` is not minor units");
                }
            }
            var empty = currencies.Count > 1 || (leaf.Min is not null && leaf.Max is not null && bounds.Count == 2 && bounds[0] >= bounds[1]);
            if (empty)
            {
                report.Error("range_empty", id, "`between` with min ≥ max, or bounds in different currencies");
            }
        }
    }

    private static void CheckAction(Rule rule, GatewayFacts facts, bool fxAvailable, ValidationReport report)
    {
        var then = rule.Then;
        foreach (var name in then.Deny.Concat(then.AllowOnly))
        {
            if (!facts.Gateways.ContainsKey(name))
            {
                report.Error("unknown_gateway", rule.Id, $"unknown gateway `{name}`");
            }
        }
        if (then.Currency is not null)
        {
            CheckChoice(rule.Id, then.Currency, null, fxAvailable, report);
        }
        foreach (var entry in then.Gateways)
        {
            CheckEntry(rule.Id, entry, then.Currency, facts, fxAvailable, report);
        }
        if (then.MarkupBps is not null && then.Markup is null)
        {
            report.Error("bad_operand", rule.Id, "`markup_bps` must be a non-negative integer string");
        }
        foreach (var surcharge in then.Surcharge ?? [])
        {
            if (surcharge.Fixed is not null && !IsCurrency(surcharge.Fixed.Currency))
            {
                report.Error("fixed_fee_without_currency", rule.Id, "a fixed surcharge must name its currency");
            }
        }
    }

    private static void CheckChoice(string rule, string choice, GatewayFact? fact, bool fxAvailable, ValidationReport report)
    {
        if (choice == CurrencyChoice.Base)
        {
            return;
        }
        if (choice == CurrencyChoice.Local)
        {
            if (!fxAvailable)
            {
                report.Error("fx_unavailable", rule, "`currency: local` converts, but no exchange-rate source is registered");
            }
            return;
        }
        var code = choice;
        if (!IsCurrency(code))
        {
            report.Error("invalid_currency", rule, $"`{code}` is not an ISO 4217 code");
            return;
        }
        if (!fxAvailable)
        {
            report.Error("fx_unavailable", rule, $"presenting in {code} converts, but no exchange-rate source is registered");
        }
        if (fact is not null && !fact.Takes(code))
        {
            report.Error("currency_unsupported", rule, $"the gateway doesn't take {code}");
        }
    }

    private static void CheckEntry(string rule, RouteEntry entry, string? routeCurrency, GatewayFacts facts, bool fxAvailable, ValidationReport report)
    {
        if (!facts.Gateways.TryGetValue(entry.Gateway, out var fact))
        {
            report.Error("unknown_gateway", rule, $"unknown gateway `{entry.Gateway}`");
            return;
        }
        if (!fact.Configured)
        {
            report.Warning("gateway_not_configured", rule, $"`{entry.Gateway}` has no credentials for this owner");
        }
        var choice = entry.Currency ?? routeCurrency;
        if (choice is not null)
        {
            if (entry.Currency is not null)
            {
                CheckChoice(rule, entry.Currency, fact, fxAvailable, report);
            }
            else if (CurrencyChoice.Code(choice) is { } code && !fact.Takes(code))
            {
                report.Error("currency_unsupported", rule, $"`{entry.Gateway}` doesn't take {code}");
            }
        }
        if (entry.CurrencyFallback is not null)
        {
            CheckChoice(rule, Ascii.Upper(entry.CurrencyFallback), fact, fxAvailable, report);
        }
        var fixedCode = choice is not null ? CurrencyChoice.Code(choice) ?? "" : "";
        foreach (var raw in entry.Methods ?? [])
        {
            var method = Ascii.Lower(raw);
            var offered = fact.Methods.Count == 0 || fact.Methods.Any(m => Ascii.EqualFold(m, method));
            if (!offered)
            {
                report.Error("method_unsupported", rule, $"`{entry.Gateway}` doesn't offer `{method}`");
                continue;
            }
            if (fact.MethodCurrencies.TryGetValue(method, out var currencies) && fixedCode.Length > 0
                && !currencies.Any(c => Ascii.EqualFold(c, fixedCode)))
            {
                report.Error("method_unsupported", rule, $"`{method}` on `{entry.Gateway}` isn't available in {fixedCode}");
            }
        }
    }
}
