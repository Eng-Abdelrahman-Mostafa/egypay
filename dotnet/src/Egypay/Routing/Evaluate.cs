using System.Globalization;
using System.Text.Json.Nodes;
using System.Text.RegularExpressions;
using Egypay.Fx;
using Egypay.Gateway;

namespace Egypay.Routing;

/// <summary>Route or picker_only.</summary>
public enum Role
{
    /// <summary>Tried by a routed checkout, in order.</summary>
    Route,

    /// <summary>Offered by the picker only (picker listed_then_configured).</summary>
    PickerOnly,
}

/// <summary>The route of a matched route rule.</summary>
public sealed record RouteRule(string Id, IReadOnlyList<RouteEntry> Gateways, string? Currency, Fallback Fallback, Picker Picker);

/// <summary>Where the route of a plan comes from: a matched route rule, or (null) the rule set's default.</summary>
public sealed record RouteSource(RouteRule? Rule)
{
    /// <summary>The tagged JSON form: <c>{"type": "rule", …}</c> or <c>{"type": "default"}</c>.</summary>
    public JsonObject ToJson()
    {
        if (Rule is null)
        {
            return new JsonObject { ["type"] = "default" };
        }
        var o = new JsonObject
        {
            ["type"] = "rule",
            ["id"] = Rule.Id,
            ["gateways"] = RulesJson.EntriesJson(Rule.Gateways),
            ["fallback"] = Rule.Fallback.Wire(),
            ["picker"] = Rule.Picker.Wire(),
        };
        if (Rule.Currency is not null)
        {
            o["currency"] = Rule.Currency;
        }
        return o;
    }

    /// <summary>Reads the tagged form.</summary>
    public static RouteSource FromJson(JsonNode? value)
    {
        var o = RulesJson.AsObject(value, "route");
        var kind = o.Str("type");
        if (kind == "default")
        {
            return new RouteSource((RouteRule?)null);
        }
        if (kind != "rule")
        {
            throw new RulesDecodeException($"route: unknown variant `{kind}`");
        }
        var id = o.Str("id");
        var gateways = RulesJson.DecodeRouteEntries(o.Raw("gateways"));
        var currency = RulesJson.DecodeCurrencyChoice(o, "currency");
        var fallback = (Fallback)RulesJson.EnumOf(o, "fallback", RoutingWire.Fallbacks);
        var picker = (Picker)RulesJson.EnumOf(o, "picker", RoutingWire.Pickers);
        return new RouteSource(new RouteRule(id, gateways, currency, fallback, picker));
    }
}

/// <summary>One condition's outcome, for the trace (the actual value is omitted for customer.id and metadata.*).</summary>
public sealed record TraceCondition(string Attr, string Op, JsonNode? Actual, bool Result);

/// <summary>One rule's outcome, for the trace.</summary>
public sealed record TraceStep(string Rule, string Kind, bool Matched, string? Skipped, IReadOnlyList<TraceCondition> Conditions)
{
    /// <summary>The JSON form (skipped and conditions omitted when empty).</summary>
    public JsonObject ToJson()
    {
        var o = new JsonObject { ["rule"] = Rule, ["kind"] = Kind, ["matched"] = Matched };
        if (Skipped is not null)
        {
            o["skipped"] = Skipped;
        }
        if (Conditions.Count > 0)
        {
            o["conditions"] = Json.Array(Conditions.Select(c =>
            {
                var tc = new JsonObject { ["attr"] = c.Attr, ["op"] = c.Op, ["result"] = c.Result };
                if (c.Actual is not null)
                {
                    tc["actual"] = c.Actual.DeepClone();
                }
                return (JsonNode?)tc;
            }));
        }
        return o;
    }

    internal static TraceStep FromJson(JsonNode? value)
    {
        if (value is not JsonObject o)
        {
            throw new RulesDecodeException("a trace step must be an object");
        }
        var conditions = o["conditions"] is JsonArray a
            ? a.Select(c =>
            {
                var m = c as JsonObject ?? [];
                return new TraceCondition(
                    Facts.DecodeString(m["attr"], "attr") ?? "",
                    Facts.DecodeString(m["op"], "op") ?? "",
                    m["actual"]?.DeepClone(),
                    Facts.DecodeBool(m["result"], "result", false));
            }).ToList()
            : [];
        return new TraceStep(
            Facts.DecodeString(o["rule"], "rule") ?? "",
            Facts.DecodeString(o["kind"], "kind") ?? "",
            Facts.DecodeBool(o["matched"], "matched", false),
            Facts.DecodeString(o["skipped"], "skipped"),
            conditions);
    }
}

/// <summary>A currency forced by a constraint, with its id (JSON: <c>[choice, rule]</c>).</summary>
public sealed record ForcedCurrency(string Choice, string Rule);

/// <summary>
/// Steps 1–3 of the evaluation: what is stored on an intent. Optional sets are null when absent
/// (an empty set is present and empty).
/// </summary>
public sealed class Plan
{
    /// <summary>The SHA-256 of the canonical merged rule set.</summary>
    public string RulesHash { get; set; } = "";

    /// <summary>No rules and the settings route; routing behaves exactly as in 0.2.</summary>
    public bool Legacy { get; set; }

    /// <summary>The matched route rule, or the default.</summary>
    public RouteSource Route { get; set; } = new((RouteRule?)null);

    /// <summary>The default route (for fallback default and when no rule matched).</summary>
    public DefaultRoute Default { get; set; } = new();

    /// <summary>The matched constraint ids, in evaluation order.</summary>
    public List<string> Constraints { get; set; } = [];

    /// <summary>The gateways denied, with the first constraint that denied them.</summary>
    public Dictionary<string, string> Deny { get; set; } = new(StringComparer.Ordinal);

    /// <summary>The intersection of allow_only lists (null: no constraint has one).</summary>
    public List<string>? AllowOnly { get; set; }

    /// <summary>The intersection of method allow-lists (null: none).</summary>
    public List<string>? AllowMethods { get; set; }

    /// <summary>The union of deny_methods.</summary>
    public List<string> DenyMethods { get; set; } = [];

    public ForcedCurrency? ForcedCurrency { get; set; }

    /// <summary>A surcharge override from the first matching constraint that has one.</summary>
    public List<SurchargeSpec>? Surcharge { get; set; }

    /// <summary>An FX markup from the matching rules (constraint first, then the route rule).</summary>
    public uint? MarkupBps { get; set; }

    /// <summary>The route rule says the country decides the price.</summary>
    public bool CountrySensitive { get; set; }

    /// <summary>The tags of every matched rule.</summary>
    public List<string> Tags { get; set; } = [];

    /// <summary>The resolved country.</summary>
    public CountryResolution Country { get; set; } = new();

    /// <summary>The redacted context.</summary>
    public JsonObject Context { get; set; } = [];

    /// <summary>The rules' outcomes.</summary>
    public List<TraceStep> Steps { get; set; } = [];

    /// <summary>The plan as stored.</summary>
    public JsonObject ToJson()
    {
        var deny = new JsonObject();
        foreach (var (k, v) in Deny)
        {
            deny[k] = v;
        }
        return new JsonObject
        {
            ["rules_hash"] = RulesHash,
            ["legacy"] = Legacy,
            ["route"] = Route.ToJson(),
            ["default"] = RulesJson.DefaultRouteJson(Default),
            ["constraints"] = Json.StringArray(Constraints),
            ["deny"] = deny,
            ["allow_only"] = AllowOnly is null ? null : Json.StringArray(AllowOnly),
            ["allow_methods"] = AllowMethods is null ? null : Json.StringArray(AllowMethods),
            ["deny_methods"] = Json.StringArray(DenyMethods),
            ["forced_currency"] = ForcedCurrency is null ? null : Json.StringArray([ForcedCurrency.Choice, ForcedCurrency.Rule]),
            ["surcharge"] = Surcharge is null ? null : Json.Array(Surcharge.Select(s => (JsonNode?)RulesJson.SurchargeJson(s))),
            ["markup_bps"] = MarkupBps is null ? null : Json.Number(MarkupBps.Value),
            ["country_sensitive"] = CountrySensitive,
            ["tags"] = Json.StringArray(Tags),
            ["country"] = Country.ToJson(),
            ["context"] = Context.DeepClone(),
            ["steps"] = Json.Array(Steps.Select(s => (JsonNode?)s.ToJson())),
        };
    }

    /// <summary>Reads a stored plan (surcharge specs are read leniently, as stored).</summary>
    public static Plan FromJson(JsonNode? value)
    {
        if (value is not JsonObject o)
        {
            throw new RulesDecodeException("a plan must be an object");
        }
        List<string>? Strings(string key) => Facts.DecodeStrings(o[key], key);
        ForcedCurrency? forced = null;
        if (o["forced_currency"] is { } f)
        {
            var pair = Facts.DecodeStrings(f, "forced_currency") ?? [];
            if (pair.Count != 2)
            {
                throw new RulesDecodeException("forced_currency must be [currency, rule]");
            }
            forced = new ForcedCurrency(CurrencyChoice.Parse(pair[0]), pair[1]);
        }
        uint? markup = null;
        if (o["markup_bps"] is { } m)
        {
            var text = Json.AsString(m) ?? Json.NumberSource(m) ?? Json.ValueText(m);
            markup = (uint)(Ascii.ParseUint(text, 32) ?? throw new RulesDecodeException("markup_bps must be a u32"));
        }
        var surcharge = o["surcharge"];
        return new Plan
        {
            RulesHash = Facts.DecodeString(o["rules_hash"], "rules_hash") ?? "",
            Legacy = Facts.DecodeBool(o["legacy"], "legacy", false),
            Route = o["route"] is null ? new RouteSource((RouteRule?)null) : RouteSource.FromJson(o["route"]),
            Default = o["default"] is null ? new DefaultRoute { Use = DefaultUse.None } : RulesJson.DecodeDefaultRoute(o["default"]),
            Constraints = Strings("constraints") ?? [],
            Deny = Facts.DecodeMap(o["deny"], "deny", (x, w) => Facts.DecodeString(x, w) ?? ""),
            AllowOnly = Strings("allow_only"),
            AllowMethods = Strings("allow_methods"),
            DenyMethods = Strings("deny_methods") ?? [],
            ForcedCurrency = forced,
            Surcharge = surcharge is null ? null : RulesJson.DecodeAction(new JsonObject { ["surcharge"] = surcharge.DeepClone() }).Surcharge,
            MarkupBps = markup,
            CountrySensitive = Facts.DecodeBool(o["country_sensitive"], "country_sensitive", false),
            Tags = Strings("tags") ?? [],
            Country = CountryResolution.FromJson(o["country"]),
            Context = o["context"] is JsonObject c ? (JsonObject)c.DeepClone() : [],
            Steps = o["steps"] is JsonArray steps ? steps.Select(TraceStep.FromJson).ToList() : [],
        };
    }

    /// <summary>Every presentment currency the plan names explicitly (not base, not local), sorted.</summary>
    public List<string> FixedCurrencies()
    {
        var o = new List<string>();
        void Add(string? c)
        {
            if (c is not null && CurrencyChoice.Code(c) is { } code)
            {
                o.Add(code);
            }
        }
        if (ForcedCurrency is not null)
        {
            Add(ForcedCurrency.Choice);
        }
        if (Route.Rule is { } r)
        {
            Add(r.Currency);
            foreach (var entry in r.Gateways)
            {
                Add(entry.Currency);
                if (entry.CurrencyFallback is not null)
                {
                    o.Add(Ascii.Upper(entry.CurrencyFallback));
                }
            }
        }
        foreach (var entry in Default.Gateways)
        {
            Add(entry.Currency);
        }
        return Ascii.SortedSet(o);
    }
}

/// <summary>A gateway of a decision.</summary>
public sealed class Candidate
{
    public string Gateway { get; set; } = "";

    /// <summary>route or picker_only.</summary>
    public Role Role { get; set; }

    /// <summary>The method kinds offered through it (empty: the gateway's own, unknown here).</summary>
    public List<string> Methods { get; set; } = [];

    /// <summary>The presentment currency.</summary>
    public string Currency { get; set; } = "";

    /// <summary>The presentment amount (before any surcharge), when computed.</summary>
    public Money? Amount { get; set; }

    /// <summary>The rate used, when converted.</summary>
    public ExchangeRate? Rate { get; set; }

    /// <summary>The locked quote's reference, for a stored intent.</summary>
    public string? Quote { get; set; }

    /// <summary>The route entry's label.</summary>
    public string? Label { get; set; }

    /// <summary>Whether it can be used.</summary>
    public bool Available { get; set; }

    /// <summary>
    /// Why not (closed vocabulary: denied_by:&lt;rule&gt;, not_in_allow_only, not_configured,
    /// disabled, circuit_open, currency_unsupported:&lt;CUR&gt;, method_unavailable, below_minimum,
    /// above_maximum, rate_not_found, amount_too_small).
    /// </summary>
    public string? Reason { get; set; }

    /// <summary>The role's wire name.</summary>
    public string RoleWire => Role == Role.Route ? "route" : "picker_only";

    /// <summary>The JSON form.</summary>
    public JsonObject ToJson() => new()
    {
        ["gateway"] = Gateway,
        ["role"] = RoleWire,
        ["methods"] = Json.StringArray(Methods),
        ["currency"] = Currency,
        ["amount"] = Amount?.ToJsonNumber(),
        ["rate"] = Rate?.ToJson(),
        ["quote"] = Quote,
        ["label"] = Label,
        ["available"] = Available,
        ["reason"] = Reason,
    };
}

/// <summary>The routing decision: candidates in order, what was dropped and why, and the trace.</summary>
public sealed class Decision
{
    public string RulesHash { get; set; } = "";

    /// <summary>The matched route rule (null: the default route).</summary>
    public string? RouteRule { get; set; }

    /// <summary>The matched constraints.</summary>
    public List<string> Constraints { get; set; } = [];

    /// <summary>The usable gateways, route role first.</summary>
    public List<Candidate> Candidates { get; set; } = [];

    /// <summary>The gateways that were considered and dropped.</summary>
    public List<Candidate> Dropped { get; set; } = [];

    /// <summary>The route's fallback default was used.</summary>
    public bool FallbackUsed { get; set; }

    /// <summary>no_gateway when no route candidate is usable.</summary>
    public string? Error { get; set; }

    /// <summary>The route rule says the country decides the price.</summary>
    public bool CountrySensitive { get; set; }

    /// <summary>The tags of the matched rules.</summary>
    public List<string> Tags { get; set; } = [];

    public CountryResolution Country { get; set; } = new();

    /// <summary>The redacted context.</summary>
    public JsonObject Context { get; set; } = [];

    public List<TraceStep> Steps { get; set; } = [];

    /// <summary>No rules; routing behaves exactly as in 0.2.</summary>
    public bool Legacy { get; set; }

    /// <summary>The candidates a routed checkout tries, in order.</summary>
    public List<Candidate> Route() => Candidates.Where(c => c.Role == Role.Route).ToList();

    /// <summary>The candidate for gateway.</summary>
    public Candidate? Candidate(string gateway) => Candidates.FirstOrDefault(c => c.Gateway == gateway);

    /// <summary>The trace ("why this gateway") as JSON.</summary>
    public JsonObject Trace() => new()
    {
        ["rules_hash"] = RulesHash,
        ["context"] = Context.DeepClone(),
        ["country_resolution"] = Country.ToJson(),
        ["steps"] = Json.Array(Steps.Select(s => (JsonNode?)s.ToJson())),
        ["route"] = new JsonObject { ["rule"] = RouteRule, ["fallback_used"] = FallbackUsed },
        ["candidates"] = Json.Array(Candidates.Select(c => (JsonNode?)c.ToJson())),
        ["dropped"] = Json.Array(Dropped.Select(c => (JsonNode?)c.ToJson())),
        ["error"] = Error,
    };
}

/// <summary>The options of an evaluation.</summary>
public sealed record EvaluateOptions
{
    /// <summary>Records rules that weren't evaluated (disabled, after the first route match).</summary>
    public bool Verbose { get; init; }
}

/// <summary>
/// The pure evaluation: rules + context + clock → a <see cref="Plan"/> (what is snapshotted on an
/// intent), and plan + gateway facts → a <see cref="Decision"/> (re-run whenever the snapshot is
/// used). Nothing here does I/O or reads a clock or a global.
/// </summary>
public static partial class Evaluator
{
    /// <summary>The day names, Sunday first.</summary>
    public static readonly IReadOnlyList<string> WeekdayNames = ["sun", "mon", "tue", "wed", "thu", "fri", "sat"];

    private static List<string> Intersect(List<string>? existing, List<string> set) =>
        existing is null ? set : existing.Where(set.Contains).ToList();

    private static List<string> LowerAll(IEnumerable<string> items) => items.Select(Ascii.Lower).ToList();

    /// <summary>Runs steps 1–3: match the rules against the context.</summary>
    public static Plan PlanFor(MergedRules rules, RoutingContext context, DateTimeOffset now, EvaluateOptions? options = null)
    {
        var verbose = options?.Verbose ?? false;
        var country = context.ResolveCountry();
        var plan = new Plan
        {
            RulesHash = rules.Hash(),
            Legacy = rules.IsLegacy,
            Default = rules.Default,
            Country = country,
            Context = context.Redacted(),
        };
        uint? constraintMarkup = null;
        uint? routeMarkup = null;
        var routed = false;
        void Skip(Rule rule, string kind, string why)
        {
            if (verbose)
            {
                plan.Steps.Add(new TraceStep(rule.Id, kind, false, why, []));
            }
        }
        foreach (var merged in rules.Rules)
        {
            var rule = merged.Rule;
            if (!rule.Enabled)
            {
                Skip(rule, rule.Kind.Wire(), "disabled");
                continue;
            }
            if (rule.Kind == RuleKind.Route && routed)
            {
                Skip(rule, "route", "earlier_route_matched");
                continue;
            }
            var conditions = new List<TraceCondition>();
            var matched = rule.When is null || Matches(rule.When, context, country, now, conditions);
            plan.Steps.Add(new TraceStep(rule.Id, rule.Kind.Wire(), matched, null, conditions));
            if (!matched)
            {
                continue;
            }
            var then = rule.Then;
            plan.Tags.AddRange(then.Tags);
            if (rule.Kind == RuleKind.Constrain)
            {
                plan.Constraints.Add(rule.Id);
                foreach (var g in then.Deny)
                {
                    plan.Deny.TryAdd(g, rule.Id);
                }
                if (then.AllowOnly.Count > 0)
                {
                    plan.AllowOnly = Intersect(plan.AllowOnly, Ascii.SortedSet(then.AllowOnly));
                }
                if (then.Methods is not null)
                {
                    plan.AllowMethods = Intersect(plan.AllowMethods, Ascii.SortedSet(LowerAll(then.Methods)));
                }
                plan.DenyMethods = Ascii.SortedSet([.. plan.DenyMethods, .. LowerAll(then.DenyMethods)]);
                if (plan.ForcedCurrency is null && then.Currency is not null)
                {
                    plan.ForcedCurrency = new ForcedCurrency(then.Currency, rule.Id);
                }
                if (plan.Surcharge is null && then.Surcharge is not null)
                {
                    plan.Surcharge = [.. then.Surcharge];
                }
                constraintMarkup ??= then.Markup;
            }
            else
            {
                routed = true;
                plan.Route = new RouteSource(new RouteRule(rule.Id, [.. then.Gateways], then.Currency, then.Fallback ?? Fallback.None, then.Picker ?? Picker.Listed));
                plan.CountrySensitive = then.CountrySensitive;
                routeMarkup = then.Markup;
            }
        }
        plan.MarkupBps = constraintMarkup ?? routeMarkup;
        return plan;
    }

    /// <summary>Runs steps 4–6: filter the plan's candidates with the facts of the moment.</summary>
    public static Decision Refilter(Plan plan, RoutingContext context, GatewayFacts facts)
    {
        var decision = new Decision
        {
            RulesHash = plan.RulesHash,
            Constraints = [.. plan.Constraints],
            CountrySensitive = plan.CountrySensitive,
            Tags = [.. plan.Tags],
            Country = plan.Country,
            Context = plan.Context,
            Steps = [.. plan.Steps],
            Legacy = plan.Legacy,
        };
        IReadOnlyList<RouteEntry> entries;
        string? routeCurrency = null;
        var fallback = Fallback.None;
        Picker picker;
        if (plan.Route.Rule is { } r)
        {
            decision.RouteRule = r.Id;
            entries = r.Gateways;
            routeCurrency = r.Currency;
            fallback = r.Fallback;
            picker = r.Picker;
        }
        else
        {
            (entries, picker) = DefaultEntries(plan, facts);
        }
        var f = new Filter(plan, context, facts);
        f.Run(entries, routeCurrency, picker, decision.Candidates, decision.Dropped);
        if (!HasRoute(decision.Candidates) && fallback == Fallback.Default)
        {
            decision.FallbackUsed = true;
            var candidates = new List<Candidate>();
            var (defEntries, defPicker) = DefaultEntries(plan, facts);
            f.Run(defEntries, null, defPicker, candidates, decision.Dropped);
            decision.Candidates = candidates;
        }
        if (!HasRoute(decision.Candidates))
        {
            decision.Error = "no_gateway";
        }
        return decision;
    }

    /// <summary>Runs steps 1–6 in one go.</summary>
    public static Decision Evaluate(MergedRules rules, RoutingContext context, GatewayFacts facts, DateTimeOffset now, EvaluateOptions? options = null) =>
        Refilter(PlanFor(rules, context, now, options), context, facts);

    private static bool HasRoute(List<Candidate> candidates) => candidates.Any(c => c.Role == Role.Route);

    private static (IReadOnlyList<RouteEntry>, Picker) DefaultEntries(Plan plan, GatewayFacts facts)
    {
        var def = plan.Default;
        var picker = def.Picker ?? Picker.ListedThenConfigured;
        return def.Use switch
        {
            DefaultUse.SettingsRoute => (facts.SettingsRoute.Select(n => new RouteEntry(n)).ToList(), picker),
            DefaultUse.Gateways => (def.Gateways, picker),
            _ => ([], picker),
        };
    }

    private sealed class Filter(Plan plan, RoutingContext context, GatewayFacts facts)
    {
        private readonly RateTable _rates = new(facts.Rates);

        public void Run(IReadOnlyList<RouteEntry> entries, string? routeCurrency, Picker picker, List<Candidate> candidates, List<Candidate> dropped)
        {
            var seen = new HashSet<string>(StringComparer.Ordinal);
            var all = new List<(RouteEntry Entry, Role Role, string? Currency)>();
            foreach (var entry in entries)
            {
                if (seen.Add(entry.Gateway))
                {
                    all.Add((entry, Role.Route, entry.Currency ?? routeCurrency));
                }
            }
            if (picker == Picker.ListedThenConfigured)
            {
                var names = facts.Gateways.Keys.ToList();
                Ascii.Sort(names);
                foreach (var name in names)
                {
                    if (seen.Add(name))
                    {
                        all.Add((new RouteEntry(name), Role.PickerOnly, null));
                    }
                }
            }
            foreach (var (entry, role, currency) in all)
            {
                var candidate = Candidate(entry, role, currency);
                (candidate.Available ? candidates : dropped).Add(candidate);
            }
        }

        private Candidate Candidate(RouteEntry entry, Role role, string? entryCurrency)
        {
            var amountBase = context.Amount;
            var candidate = new Candidate { Gateway = entry.Gateway, Role = role, Currency = amountBase.Currency, Label = entry.Label };
            Candidate Drop(string reason)
            {
                candidate.Reason = reason;
                return candidate;
            }
            if (plan.Deny.TryGetValue(entry.Gateway, out var deniedBy))
            {
                return Drop("denied_by:" + deniedBy);
            }
            if (plan.AllowOnly is not null && !plan.AllowOnly.Contains(entry.Gateway))
            {
                return Drop("not_in_allow_only");
            }
            if (!facts.Gateways.TryGetValue(entry.Gateway, out var fact) || !fact.Configured)
            {
                return Drop("not_configured");
            }
            candidate.Label ??= fact.Label;
            if (!fact.Enabled)
            {
                return Drop("disabled");
            }
            if (fact.CircuitOpen)
            {
                return Drop("circuit_open");
            }
            // The presentment currency: a constraint forces, else the entry, else the route, else base.
            var choice = plan.ForcedCurrency?.Choice ?? entryCurrency ?? CurrencyChoice.Base;
            string currency;
            if (choice == CurrencyChoice.Base)
            {
                currency = amountBase.Currency;
            }
            else if (choice == CurrencyChoice.Local)
            {
                var local = plan.Country.Value is { } cv ? facts.LocalCurrency(cv) : null;
                if (local is not null && fact.Takes(local))
                {
                    currency = local;
                }
                else if (entry.CurrencyFallback is not null)
                {
                    currency = Ascii.Upper(entry.CurrencyFallback);
                }
                else
                {
                    currency = local ?? amountBase.Currency;
                }
            }
            else
            {
                currency = choice;
            }
            candidate.Currency = currency;
            if (!fact.Takes(currency))
            {
                return Drop("currency_unsupported:" + currency);
            }
            // Methods: the entry's (else the gateway's) ∩ allow-lists − denials, in this currency, ∩
            // the requested ones. A gateway with no known methods and no listed ones offers its own.
            var offered = LowerAll(fact.Methods);
            var requested = context.Methods.Select(raw => Ascii.Lower(Ascii.Trim(raw))).Where(m => m.Length > 0).ToList();
            var unknown = offered.Count == 0 && entry.Methods is null;
            List<string> methods;
            if (unknown)
            {
                methods = [.. requested];
            }
            else if (entry.Methods is not null)
            {
                methods = LowerAll(entry.Methods).Where(m => offered.Count == 0 || offered.Contains(m)).ToList();
            }
            else
            {
                methods = [.. offered];
            }
            if (plan.AllowMethods is { } allow)
            {
                methods = methods.Where(allow.Contains).ToList();
            }
            methods = methods.Where(m => !plan.DenyMethods.Contains(m)).ToList();
            methods = methods.Where(m => !fact.MethodCurrencies.TryGetValue(m, out var cs) || cs.Any(c => Ascii.EqualFold(c, currency))).ToList();
            if (requested.Count > 0)
            {
                methods = methods.Where(requested.Contains).ToList();
            }
            if (methods.Count == 0 && !(unknown && requested.Count == 0))
            {
                return Drop("method_unavailable");
            }
            candidate.Methods = methods;
            // The amount, converted once with the gateway's step.
            string to;
            try
            {
                to = Currencies.Parse(currency);
            }
            catch (EgypayException)
            {
                return Drop("currency_unsupported:" + currency);
            }
            var rate = _rates.Find(amountBase.Currency, to);
            if (rate is null)
            {
                return Drop("rate_not_found");
            }
            uint markup = 0;
            if (to != amountBase.Currency)
            {
                markup = plan.MarkupBps ?? facts.Fx.MarkupBps;
            }
            Money amount;
            try
            {
                amount = Conversion.Convert(amountBase, rate, facts.Fx.Rounding, markup, fact.Step(currency));
            }
            catch (FxException e)
            {
                return Drop(e.Code);
            }
            if (to != amountBase.Currency)
            {
                candidate.Rate = rate;
            }
            candidate.Amount = amount;
            if (fact.Limits.TryGetValue(currency, out var limit))
            {
                if (limit.Min is { } min && amount.Minor < min)
                {
                    return Drop("below_minimum");
                }
                if (limit.Max is { } max && amount.Minor > max)
                {
                    return Drop("above_maximum");
                }
            }
            candidate.Available = true;
            return candidate;
        }
    }

    /// <summary>Evaluates a condition tree, recording leaf outcomes.</summary>
    private static bool Matches(Condition condition, RoutingContext context, CountryResolution country, DateTimeOffset now, List<TraceCondition> trace)
    {
        switch (condition.Kind)
        {
            case ConditionKind.All:
                foreach (var child in condition.Children)
                {
                    if (!Matches(child, context, country, now, trace))
                    {
                        return false;
                    }
                }
                return true;
            case ConditionKind.Any:
                foreach (var child in condition.Children)
                {
                    if (Matches(child, context, country, now, trace))
                    {
                        return true;
                    }
                }
                return false;
            case ConditionKind.Not:
                return condition.Children.Count == 0 || !Matches(condition.Children[0], context, country, now, trace);
        }
        var leaf = condition.Leaf;
        if (leaf is null)
        {
            return false;
        }
        var actual = leaf.Attr != "now" ? context.Value(leaf.Attr, country) : null;
        var result = LeafMatches(leaf, actual, now);
        JsonNode? recorded = null;
        if (RoutingContext.IsRedactedAttribute(leaf.Attr))
        {
            // never recorded
        }
        else if (leaf.Attr == "now")
        {
            recorded = FormatRfc3339Nano(now);
        }
        else if (actual is not null)
        {
            recorded = actual.ToJson();
        }
        trace.Add(new TraceCondition(leaf.Attr, leaf.Op.Wire(), recorded, result));
        return result;
    }

    /// <summary>A UTC instant as Go's RFC3339Nano (trailing zeros of the fraction trimmed).</summary>
    private static string FormatRfc3339Nano(DateTimeOffset now)
    {
        var utc = now.UtcDateTime;
        var fraction = utc.ToString("fffffff", CultureInfo.InvariantCulture).TrimEnd('0');
        return utc.ToString("yyyy-MM-dd'T'HH:mm:ss", CultureInfo.InvariantCulture) + (fraction.Length == 0 ? "" : "." + fraction) + "Z";
    }

    /// <summary>Normalises a rule operand the way the attribute is normalised.</summary>
    private static string Operand(string attribute, string value)
    {
        if (RoutingContext.IsCountryAttribute(attribute) || attribute == "currency")
        {
            return Ascii.Upper(Ascii.Trim(value));
        }
        if (RoutingContext.IsLowercaseAttribute(attribute))
        {
            return Ascii.Lower(Ascii.Trim(value));
        }
        return value;
    }

    private static bool Disjoint(IReadOnlyList<string> a, IReadOnlyList<string> b) => !a.Any(b.Contains);

    /// <summary>Evaluates one leaf. A missing attribute makes every operator false except missing (and any).</summary>
    private static bool LeafMatches(Leaf leaf, AttrValue? actual, DateTimeOffset now)
    {
        switch (leaf.Op)
        {
            case Op.Any:
                return true;
            case Op.Missing:
                return leaf.Attr != "now" && actual is null;
            case Op.Time:
                return TimeMatches(leaf, now);
        }
        if (actual is null)
        {
            return false;
        }
        var values = Ascii.SortedSet((leaf.Values ?? []).Select(v => Operand(leaf.Attr, v)));
        var op = leaf.Op;
        if (op == Op.Exists)
        {
            return true;
        }
        if (op is Op.Eq or Op.Ne && actual.Kind == AttrKind.Text)
        {
            var equal = leaf.StringValue is { } s && Operand(leaf.Attr, s) == actual.Text;
            return (op == Op.Eq) == equal;
        }
        if (op is Op.Eq or Op.Ne && actual.Kind == AttrKind.Bool)
        {
            var equal = leaf.BoolValue is { } b && b == actual.Flag;
            return (op == Op.Eq) == equal;
        }
        var set = actual.Set ?? [];
        return (op, actual.Kind) switch
        {
            (Op.In, AttrKind.Text) => values.Contains(actual.Text),
            (Op.NotIn, AttrKind.Text) => !values.Contains(actual.Text),
            (Op.In or Op.Intersects, AttrKind.Set) => !Disjoint(set, values),
            (Op.NotIn or Op.Disjoint, AttrKind.Set) => Disjoint(set, values),
            (Op.ContainsAll, AttrKind.Set) => values.All(set.Contains),
            (Op.Between, AttrKind.Money) => Between(leaf, actual.Money),
            _ => false,
        };
    }

    private static bool Between(Leaf leaf, Money amount)
    {
        foreach (var (spec, isMin) in new[] { (leaf.Min, true), (leaf.Max, false) })
        {
            if (spec is null)
            {
                continue;
            }
            if (!Ascii.EqualFold(Ascii.Trim(spec.Currency), amount.Currency))
            {
                return false;
            }
            if (spec.MinorUnits is not { } minor)
            {
                return false;
            }
            var inside = isMin ? amount.Minor >= minor : amount.Minor < minor;
            if (!inside)
            {
                return false;
            }
        }
        return true;
    }

    private static int? ParseHhmm(string text)
    {
        var colon = text.IndexOf(':', StringComparison.Ordinal);
        if (colon < 0)
        {
            return null;
        }
        var hours = Ascii.ParseInt64(text[..colon]);
        var minutes = Ascii.ParseInt64(text[(colon + 1)..]);
        if (hours is null || minutes is null || hours > int.MaxValue || hours < int.MinValue || minutes > int.MaxValue || minutes < int.MinValue)
        {
            return null;
        }
        if (hours < 0 || hours > 24 || minutes < 0 || minutes >= 60 || hours * 60 + minutes > 24 * 60)
        {
            return null;
        }
        return (int)(hours.Value * 60 + minutes.Value);
    }

    [GeneratedRegex("^[A-Za-z][A-Za-z0-9_+\\-/]*$")]
    private static partial Regex ZoneName();

    private static readonly System.Collections.Concurrent.ConcurrentDictionary<string, TimeZoneInfo?> Zones = new(StringComparer.Ordinal);

    /// <summary>An IANA zone by name (the empty name and "Local" are not zones; offsets are not zone names either).</summary>
    private static TimeZoneInfo? LoadZone(string name)
    {
        if (name.Length == 0 || name == "Local" || !ZoneName().IsMatch(name))
        {
            return null;
        }
        return Zones.GetOrAdd(name, static n =>
        {
            try
            {
                return TimeZoneInfo.FindSystemTimeZoneById(n);
            }
            catch (TimeZoneNotFoundException)
            {
                return null;
            }
            catch (InvalidTimeZoneException)
            {
                return null;
            }
        });
    }

    /// <summary>Whether tz is a known IANA zone.</summary>
    public static bool IsTimeZone(string tz) => LoadZone(tz) is not null;

    private static bool TimeMatches(Leaf leaf, DateTimeOffset now)
    {
        if (leaf.Tz is null || LoadZone(leaf.Tz) is not { } zone)
        {
            return false;
        }
        var local = TimeZoneInfo.ConvertTime(now, zone);
        var weekday = (int)local.DayOfWeek;
        var minute = local.Hour * 60 + local.Minute;
        var from = 0;
        var to = 24 * 60;
        if (leaf.From is not null)
        {
            if (ParseHhmm(leaf.From) is not { } v)
            {
                return false;
            }
            from = v;
        }
        if (leaf.To is not null)
        {
            if (ParseHhmm(leaf.To) is not { } v)
            {
                return false;
            }
            to = v;
        }
        var today = WeekdayNames[weekday];
        var yesterday = WeekdayNames[(weekday + 6) % 7];
        bool DayListed(string day) => leaf.Days is null || leaf.Days.Contains(day);
        if (from <= to)
        {
            return DayListed(today) && minute >= from && minute < to;
        }
        // Spans midnight: the window belongs to the day it starts.
        return (DayListed(today) && minute >= from) || (DayListed(yesterday) && minute < to);
    }
}
