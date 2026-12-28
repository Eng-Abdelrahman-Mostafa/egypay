using System.Text.Json.Nodes;
using Egypay.Gateway;

namespace Egypay.Routing;

/// <summary>Route or constrain.</summary>
public enum RuleKind
{
    /// <summary>Decides the ordered candidates; the first matching route rule wins.</summary>
    Route,

    /// <summary>Narrows them; every matching constraint applies.</summary>
    Constrain,
}

/// <summary>The kind of a condition node.</summary>
public enum ConditionKind
{
    /// <summary>One comparison.</summary>
    Leaf,

    /// <summary>Holds when every child holds (all: [] is true).</summary>
    All,

    /// <summary>Holds when at least one child holds (any: [] is false).</summary>
    Any,

    /// <summary>Holds when its one child doesn't.</summary>
    Not,
}

/// <summary>A comparison operator.</summary>
public enum Op
{
    /// <summary>Equal.</summary>
    Eq,

    /// <summary>Present and not equal.</summary>
    Ne,

    /// <summary>The value is in values.</summary>
    In,

    /// <summary>Present and not in values.</summary>
    NotIn,

    /// <summary>The set shares an element with values.</summary>
    Intersects,

    /// <summary>Present and shares none.</summary>
    Disjoint,

    /// <summary>The set holds every one of values.</summary>
    ContainsAll,

    /// <summary>min ≤ amount &lt; max, same currency only.</summary>
    Between,

    /// <summary>The attribute has a value.</summary>
    Exists,

    /// <summary>The attribute has no value (the only operator true for a missing attribute).</summary>
    Missing,

    /// <summary>Always true.</summary>
    Any,

    /// <summary>Now in a weekly window.</summary>
    Time,
}

/// <summary>What happens when every gateway of a route is unavailable.</summary>
public enum Fallback
{
    /// <summary>Fails with no_gateway.</summary>
    None,

    /// <summary>Continues with the default route.</summary>
    Default,
}

/// <summary>What the picker shows for a route.</summary>
public enum Picker
{
    /// <summary>Exactly the listed gateways.</summary>
    Listed,

    /// <summary>The listed gateways, then every other configured gateway in the base currency (0.2).</summary>
    ListedThenConfigured,
}

/// <summary>What the default route is.</summary>
public enum DefaultUse
{
    /// <summary>The owner's egypay.route setting, else EGYPAY_ROUTE, else the default gateway (0.2).</summary>
    SettingsRoute,

    /// <summary>An explicit list.</summary>
    Gateways,

    /// <summary>No gateway: no_gateway.</summary>
    None,
}

/// <summary>The wire names of the routing enums.</summary>
public static class RoutingWire
{
    internal static readonly string[] Kinds = ["route", "constrain"];
    internal static readonly string[] Ops = ["eq", "ne", "in", "not_in", "intersects", "disjoint", "contains_all", "between", "exists", "missing", "any", "time"];
    internal static readonly string[] Fallbacks = ["none", "default"];
    internal static readonly string[] Pickers = ["listed", "listed_then_configured"];
    internal static readonly string[] Uses = ["settings_route", "gateways", "none"];

    public static string Wire(this RuleKind v) => Kinds[(int)v];

    public static string Wire(this Op v) => Ops[(int)v];

    public static string Wire(this Fallback v) => Fallbacks[(int)v];

    public static string Wire(this Picker v) => Pickers[(int)v];

    public static string Wire(this DefaultUse v) => Uses[(int)v];

    internal static int IndexOf(string[] names, string text) => Array.IndexOf(names, text);

    /// <summary>The operator of a wire name, or null.</summary>
    public static Op? ParseOp(string text) => IndexOf(Ops, text) is var i and >= 0 ? (Op)i : null;

    /// <summary>Whether text is an operator.</summary>
    public static bool IsOp(string text) => ParseOp(text) is not null;
}

/// <summary>
/// A rule set: rules plus what happens when no route rule matches. Its JSON form is
/// spec/schemas/routing-rule-set.schema.json; parsing is strict.
/// </summary>
public sealed class RuleSet
{
    /// <summary>Always "1".</summary>
    public string Version { get; set; } = "1";

    /// <summary>The rules (and tenant patches), in source order.</summary>
    public List<RuleEntry> Rules { get; set; } = [];

    /// <summary>What happens when no route rule matches (null: the settings route).</summary>
    public DefaultRoute? Default { get; set; }

    /// <summary>The full rules (patches excluded).</summary>
    public List<Rule> FullRules() => Rules.Where(e => e.Rule is not null).Select(e => e.Rule!).ToList();

    /// <summary>Runs the structural checks JSON Schema expresses and a typed parse can't; throws a config error.</summary>
    public void CheckShape()
    {
        if (Version != "1")
        {
            throw Errors.Config($"routing rules version `{Version}` is not supported (expected \"1\")");
        }
        foreach (var entry in Rules)
        {
            entry.Rule?.CheckShape();
        }
        if (Default is { Use: DefaultUse.Gateways, Gateways.Count: 0 })
        {
            throw Errors.Config("a `default` with `use: gateways` needs `gateways`");
        }
    }

    /// <summary>Parses a rule set from JSON text and checks its shape; a config error when it doesn't match the schema.</summary>
    public static RuleSet Parse(string text)
    {
        JsonNode? value;
        try
        {
            value = Json.Decode(text);
        }
        catch (System.Text.Json.JsonException e)
        {
            throw Errors.Config($"invalid routing rules: {e.Message}");
        }
        return FromJson(value);
    }

    /// <summary>Parses a rule set from a JSON value and checks its shape.</summary>
    public static RuleSet FromJson(JsonNode? value)
    {
        RuleSet set;
        try
        {
            set = RulesJson.DecodeRuleSet(value);
        }
        catch (RulesDecodeException e)
        {
            throw Errors.Config($"invalid routing rules: {e.Message}");
        }
        set.CheckShape();
        return set;
    }

    /// <summary>The rule set's JSON (optional fields omitted when absent, priority as a string).</summary>
    public JsonObject ToJson() => RulesJson.RuleSetJson(this);
}

/// <summary>A rule, or a tenant's patch that only switches a rule of the same id on or off (exactly one is set).</summary>
public sealed record RuleEntry(Rule? Rule, RulePatch? Patch)
{
    /// <summary>The rule's (or patch's) id.</summary>
    public string Id => Rule?.Id ?? Patch?.Id ?? "";
}

/// <summary>A tenant's switch for an inherited rule: <c>{"id": "x", "enabled": false}</c>.</summary>
public sealed record RulePatch(string Id, bool Enabled);

/// <summary>One rule.</summary>
public sealed class Rule
{
    public Rule(string id, RuleKind kind)
    {
        Id = id;
        Kind = kind;
    }

    /// <summary>Matches [a-z0-9][a-z0-9._-]{0,63}.</summary>
    public string Id { get; set; }

    public string? Description { get; set; }

    public RuleKind Kind { get; set; }

    /// <summary>Higher runs first (an integer, written as a string in JSON).</summary>
    public long Priority { get; set; }

    /// <summary>Whether it applies (default true).</summary>
    public bool Enabled { get; set; } = true;

    /// <summary>On a central rule: tenants can't override or disable it, and it sorts before theirs.</summary>
    public bool Locked { get; set; }

    /// <summary>When it matches (null: always).</summary>
    public Condition? When { get; set; }

    /// <summary>What it does.</summary>
    public RuleAction Then { get; set; } = new();

    /// <summary>A shallow copy.</summary>
    public Rule Clone() => (Rule)MemberwiseClone();

    /// <summary>Runs the rule's structural checks; throws a config error.</summary>
    public void CheckShape()
    {
        if (!IsRuleId(Id))
        {
            throw Errors.Config($"routing rule id `{Id}` must match [a-z0-9][a-z0-9._-]{{0,63}}");
        }
        var then = Then;
        foreach (var name in then.Gateways.Select(e => e.Gateway).Concat(then.Deny).Concat(then.AllowOnly))
        {
            if (!IsGatewayName(name))
            {
                throw Errors.Config($"rule `{Id}`: `{name}` is not a gateway name");
            }
        }
        switch (Kind)
        {
            case RuleKind.Route:
                if (then.Gateways.Count == 0)
                {
                    throw Errors.Config($"route rule `{Id}` needs `then.gateways`");
                }
                if (then.Deny.Count > 0 || then.AllowOnly.Count > 0 || then.DenyMethods.Count > 0 || then.Surcharge is not null)
                {
                    throw Errors.Config($"route rule `{Id}` can't use deny, allow_only, deny_methods or surcharge (use a constrain rule)");
                }
                break;
            case RuleKind.Constrain:
                if (then.Gateways.Count > 0 || then.Fallback is not null || then.Picker is not null)
                {
                    throw Errors.Config($"constrain rule `{Id}` can't use gateways, fallback or picker (use a route rule)");
                }
                break;
        }
        When?.CheckShape();
    }

    private static bool IsLowerDigit(char c) => c is (>= 'a' and <= 'z') or (>= '0' and <= '9');

    /// <summary>Whether id is a rule id.</summary>
    public static bool IsRuleId(string id)
    {
        if (id.Length == 0 || Ascii.ByteLength(id) > 64 || !IsLowerDigit(id[0]))
        {
            return false;
        }
        for (var i = 1; i < id.Length; i++)
        {
            var c = id[i];
            if (!IsLowerDigit(c) && c != '.' && c != '_' && c != '-')
            {
                return false;
            }
        }
        return true;
    }

    /// <summary>Whether name is a gateway (config) name.</summary>
    public static bool IsGatewayName(string name)
    {
        if (name.Length == 0 || Ascii.ByteLength(name) > 64 || !IsLowerDigit(name[0]))
        {
            return false;
        }
        for (var i = 1; i < name.Length; i++)
        {
            var c = name[i];
            if (!IsLowerDigit(c) && c != '_' && c != '-')
            {
                return false;
            }
        }
        return true;
    }
}

/// <summary>A condition tree: all, any, not, or a leaf.</summary>
public sealed class Condition
{
    public ConditionKind Kind { get; set; }

    /// <summary>Children of all / any, or the one child of not.</summary>
    public List<Condition> Children { get; set; } = [];

    /// <summary>The comparison of a leaf node.</summary>
    public Leaf? Leaf { get; set; }

    /// <summary>A condition that holds when every child holds.</summary>
    public static Condition All(params Condition[] children) => new() { Kind = ConditionKind.All, Children = [.. children] };

    /// <summary>A condition that holds when one child holds.</summary>
    public static Condition AnyOf(params Condition[] children) => new() { Kind = ConditionKind.Any, Children = [.. children] };

    /// <summary>A condition that holds when child doesn't.</summary>
    public static Condition Not(Condition child) => new() { Kind = ConditionKind.Not, Children = [child] };

    /// <summary>A leaf condition.</summary>
    public static Condition Of(Leaf leaf) => new() { Kind = ConditionKind.Leaf, Leaf = leaf };

    internal void CheckShape()
    {
        if (Kind == ConditionKind.Leaf)
        {
            Leaf?.CheckShape();
            return;
        }
        foreach (var child in Children)
        {
            child.CheckShape();
        }
    }
}

/// <summary>
/// A comparison of one context attribute. Optional lists are null when absent (an empty list is
/// present and empty).
/// </summary>
public sealed class Leaf
{
    public Leaf(string attr, Op op)
    {
        Attr = attr;
        Op = op;
    }

    /// <summary>The attribute (customer.country, amount, metadata.&lt;key&gt;, …).</summary>
    public string Attr { get; set; }

    public Op Op { get; set; }

    /// <summary>For eq / ne: a string or a boolean (null: absent).</summary>
    public JsonNode? Value { get; set; }

    /// <summary>For in, not_in, intersects, disjoint, contains_all.</summary>
    public List<string>? Values { get; set; }

    /// <summary>For between (inclusive).</summary>
    public MoneySpec? Min { get; set; }

    /// <summary>For between (exclusive).</summary>
    public MoneySpec? Max { get; set; }

    /// <summary>For time: mon … sun.</summary>
    public List<string>? Days { get; set; }

    /// <summary>For time: HH:MM, inclusive.</summary>
    public string? From { get; set; }

    /// <summary>For time: HH:MM, exclusive (before from: the window spans midnight).</summary>
    public string? To { get; set; }

    /// <summary>For time: an IANA zone.</summary>
    public string? Tz { get; set; }

    internal string? StringValue => Json.AsString(Value);

    internal bool? BoolValue => Json.Kind(Value) switch
    {
        System.Text.Json.JsonValueKind.True => true,
        System.Text.Json.JsonValueKind.False => false,
        _ => null,
    };

    internal void CheckShape()
    {
        EgypayException Bad(string what) => Errors.Config($"condition on `{Attr}` with `{Op.Wire()}`: {what}");
        switch (Op)
        {
            case Op.Eq:
            case Op.Ne:
                if (StringValue is null && BoolValue is null)
                {
                    throw Bad("needs a string or boolean `value`");
                }
                break;
            case Op.In:
            case Op.NotIn:
            case Op.Intersects:
            case Op.Disjoint:
            case Op.ContainsAll:
                if (Values is null || Values.Count == 0)
                {
                    throw Bad("needs a non-empty `values`");
                }
                break;
            case Op.Between:
                if (Min is null && Max is null)
                {
                    throw Bad("needs `min` or `max`");
                }
                break;
            case Op.Time:
                if (Tz is null)
                {
                    throw Bad("needs `tz`");
                }
                if (Attr != "now")
                {
                    throw Bad("applies only to `now`");
                }
                break;
        }
    }
}

/// <summary>An amount in a rule: minor units as a decimal string, and the currency.</summary>
public sealed record MoneySpec(string Minor, string Currency)
{
    /// <summary>Minor units of currency.</summary>
    public static MoneySpec Of(long minor, string currency) => new(Ascii.Text(minor), currency);

    /// <summary>The amount, when well-formed (digits only).</summary>
    public long? MinorUnits
    {
        get
        {
            var text = Ascii.Trim(Minor);
            if (!Ascii.AllDigits(text))
            {
                return null;
            }
            return long.TryParse(text, System.Globalization.NumberStyles.None, System.Globalization.CultureInfo.InvariantCulture, out var v) ? v : null;
        }
    }
}

/// <summary>What a rule does. Optional lists are null when absent.</summary>
public sealed class RuleAction
{
    /// <summary>Route: the ordered gateways.</summary>
    public List<RouteEntry> Gateways { get; set; } = [];

    /// <summary>Route: when every listed gateway is unavailable, fail (none, default) or continue with the default route.</summary>
    public Fallback? Fallback { get; set; }

    /// <summary>Route: what the picker shows (listed, default for rules; listed_then_configured).</summary>
    public Picker? Picker { get; set; }

    /// <summary>Route (default for entries) or constrain (forces): base, local or an ISO code.</summary>
    public string? Currency { get; set; }

    /// <summary>Constrain: gateways removed.</summary>
    public List<string> Deny { get; set; } = [];

    /// <summary>Constrain: only these gateways remain.</summary>
    public List<string> AllowOnly { get; set; } = [];

    /// <summary>Constrain: method allow-list (intersected with the entries'); null: absent.</summary>
    public List<string>? Methods { get; set; }

    /// <summary>Constrain: methods removed.</summary>
    public List<string> DenyMethods { get; set; } = [];

    /// <summary>Constrain: replaces the fee schedule's surcharge rules (empty: no surcharge; null: absent).</summary>
    public List<SurchargeSpec>? Surcharge { get; set; }

    /// <summary>Route: the routed country decides the price, so a payer from another country is flagged for review.</summary>
    public bool CountrySensitive { get; set; }

    /// <summary>Route or constrain: an FX spread in basis points for conversions this rule causes.</summary>
    public string? MarkupBps { get; set; }

    /// <summary>Labels copied into the decision.</summary>
    public List<string> Tags { get; set; } = [];

    /// <summary>The markup, when set and well-formed.</summary>
    public uint? Markup => MarkupBps is null ? null : ParseU32(MarkupBps);

    /// <summary>Parses like Rust's u32 FromStr: an optional '+' and ASCII digits.</summary>
    public static uint? ParseU32(string input)
    {
        var text = input.StartsWith('+') ? input[1..] : input;
        return Ascii.ParseUint(text, 32) is { } v ? (uint)v : null;
    }
}

/// <summary>One gateway of a route.</summary>
public sealed record RouteEntry(string Gateway)
{
    /// <summary>The method kinds offered through it (null: the gateway's own).</summary>
    public IReadOnlyList<string>? Methods { get; init; }

    /// <summary>The presentment currency: base, local or an ISO code.</summary>
    public string? Currency { get; init; }

    /// <summary>With currency local: what to use when the gateway doesn't take the local currency.</summary>
    public string? CurrencyFallback { get; init; }

    /// <summary>The display name in the picker.</summary>
    public string? Label { get; init; }

    /// <summary>Offers only these method kinds.</summary>
    public RouteEntry WithMethods(params string[] methods) => this with { Methods = [.. methods] };

    /// <summary>Presents in currency (base, local, or an ISO code).</summary>
    public RouteEntry WithCurrency(string currency) => this with { Currency = CurrencyChoice.Parse(currency) };

    /// <summary>With local: the currency used when the gateway doesn't take the local one.</summary>
    public RouteEntry WithCurrencyFallback(string currency) => this with { CurrencyFallback = currency };

    /// <summary>Sets the picker label.</summary>
    public RouteEntry WithLabel(string label) => this with { Label = label };
}

/// <summary>A presentment currency choice: base, local or an ISO 4217 code (upper-cased).</summary>
public static class CurrencyChoice
{
    /// <summary>The intent's currency: no conversion.</summary>
    public const string Base = "base";

    /// <summary>The currency of the customer's country (falls back to currency_fallback).</summary>
    public const string Local = "local";

    /// <summary>Parses base, local or a code (trimmed and upper-cased).</summary>
    public static string Parse(string text) => text switch
    {
        Base => Base,
        Local => Local,
        _ => Ascii.Upper(Ascii.Trim(text)),
    };

    /// <summary>The ISO code, when the choice is one.</summary>
    public static string? Code(string choice) => choice is Base or Local ? null : choice;
}

/// <summary>A surcharge rule inside a constraint (amounts name their currency).</summary>
public sealed record SurchargeSpec
{
    public string? Name { get; init; }

    /// <summary>Basis points of the amount.</summary>
    public string? Bps { get; init; }

    public MoneySpec? Fixed { get; init; }

    public MoneySpec? Min { get; init; }

    public MoneySpec? Max { get; init; }

    /// <summary>Restricts it to this gateway.</summary>
    public string? Gateway { get; init; }

    /// <summary>Restricts it to this method kind.</summary>
    public string? Method { get; init; }

    /// <summary>Restricts it to this presentment currency.</summary>
    public string? Currency { get; init; }
}

/// <summary>The rule set's default route.</summary>
public sealed class DefaultRoute
{
    /// <summary>settings_route (0.2), gateways or none.</summary>
    public DefaultUse Use { get; set; } = DefaultUse.SettingsRoute;

    /// <summary>With use gateways.</summary>
    public List<RouteEntry> Gateways { get; set; } = [];

    /// <summary>What the picker shows (null: listed_then_configured).</summary>
    public Picker? Picker { get; set; }
}

// ---- builder ----------------------------------------------------------------------------------

/// <summary>Builds a leaf condition on one attribute.</summary>
public sealed class AttrBuilder(string attribute)
{
    private Condition Make(Op op, Action<Leaf>? fill = null)
    {
        var leaf = new Leaf(attribute, op);
        fill?.Invoke(leaf);
        return Condition.Of(leaf);
    }

    /// <summary>Equal to a string.</summary>
    public Condition Eq(string value) => Make(Op.Eq, l => l.Value = value);

    /// <summary>Equal to a boolean.</summary>
    public Condition Is(bool value) => Make(Op.Eq, l => l.Value = value);

    /// <summary>Present and not equal.</summary>
    public Condition Ne(string value) => Make(Op.Ne, l => l.Value = value);

    /// <summary>One of values.</summary>
    public Condition OneOf(params string[] values) => Make(Op.In, l => l.Values = [.. values]);

    /// <summary>Present and none of values.</summary>
    public Condition NotIn(params string[] values) => Make(Op.NotIn, l => l.Values = [.. values]);

    /// <summary>A set sharing an element with values.</summary>
    public Condition Intersects(params string[] values) => Make(Op.Intersects, l => l.Values = [.. values]);

    /// <summary>min ≤ amount &lt; max (either bound optional; same currency only).</summary>
    public Condition Between(MoneySpec? min, MoneySpec? max) => Make(Op.Between, l =>
    {
        l.Min = min;
        l.Max = max;
    });

    /// <summary>Has a value.</summary>
    public Condition Exists() => Make(Op.Exists);

    /// <summary>Has no value.</summary>
    public Condition Missing() => Make(Op.Missing);
}

/// <summary>Builds a <see cref="RuleSet"/> in code.</summary>
public sealed class RuleSetBuilder
{
    private readonly List<RuleEntry> _rules = [];
    private DefaultRoute? _default;

    /// <summary>Starts a leaf condition on attribute.</summary>
    public static AttrBuilder Attr(string attribute) => new(attribute);

    /// <summary>Adds a route rule.</summary>
    public RuleSetBuilder Route(string id, Action<RuleBuilder>? build = null) => Add(id, RuleKind.Route, build);

    /// <summary>Adds a constrain rule.</summary>
    public RuleSetBuilder Constrain(string id, Action<RuleBuilder>? build = null) => Add(id, RuleKind.Constrain, build);

    private RuleSetBuilder Add(string id, RuleKind kind, Action<RuleBuilder>? build)
    {
        var rule = new Rule(id, kind);
        build?.Invoke(new RuleBuilder(rule));
        _rules.Add(new RuleEntry(rule, null));
        return this;
    }

    /// <summary>Adds a rule as it is.</summary>
    public RuleSetBuilder Rule(Rule rule)
    {
        _rules.Add(new RuleEntry(rule, null));
        return this;
    }

    /// <summary>Sets the default route.</summary>
    public RuleSetBuilder DefaultRoute(DefaultRoute route)
    {
        _default = route;
        return this;
    }

    /// <summary>The rule set; throws a config error when a rule is malformed.</summary>
    public RuleSet Build()
    {
        var set = new RuleSet { Rules = [.. _rules], Default = _default };
        set.CheckShape();
        return set;
    }
}

/// <summary>Builds one rule.</summary>
public sealed class RuleBuilder(Rule target)
{
    /// <summary>Sets the priority (higher runs first).</summary>
    public RuleBuilder Priority(long priority)
    {
        target.Priority = priority;
        return this;
    }

    /// <summary>Sets the condition.</summary>
    public RuleBuilder When(Condition condition)
    {
        target.When = condition;
        return this;
    }

    /// <summary>Sets the description.</summary>
    public RuleBuilder Description(string text)
    {
        target.Description = text;
        return this;
    }

    /// <summary>Locks the rule (central rules only).</summary>
    public RuleBuilder Locked()
    {
        target.Locked = true;
        return this;
    }

    /// <summary>Adds a gateway to a route.</summary>
    public RuleBuilder Gateway(RouteEntry entry)
    {
        target.Then.Gateways.Add(entry);
        return this;
    }

    /// <summary>Adds a gateway with its defaults to a route.</summary>
    public RuleBuilder Gateway(string name) => Gateway(new RouteEntry(name));

    /// <summary>Sets the fallback of a route.</summary>
    public RuleBuilder Fallback(Fallback fallback)
    {
        target.Then.Fallback = fallback;
        return this;
    }

    /// <summary>Sets the picker of a route.</summary>
    public RuleBuilder Picker(Picker picker)
    {
        target.Then.Picker = picker;
        return this;
    }

    /// <summary>Sets the currency (route default, or forced by a constraint).</summary>
    public RuleBuilder Currency(string currency)
    {
        target.Then.Currency = CurrencyChoice.Parse(currency);
        return this;
    }

    /// <summary>Removes gateways.</summary>
    public RuleBuilder Deny(params string[] gateways)
    {
        target.Then.Deny = [.. gateways];
        return this;
    }

    /// <summary>Keeps only these gateways.</summary>
    public RuleBuilder AllowOnly(params string[] gateways)
    {
        target.Then.AllowOnly = [.. gateways];
        return this;
    }

    /// <summary>Removes methods.</summary>
    public RuleBuilder DenyMethods(params string[] methods)
    {
        target.Then.DenyMethods = [.. methods];
        return this;
    }

    /// <summary>Allows only these methods.</summary>
    public RuleBuilder Methods(params string[] methods)
    {
        target.Then.Methods = [.. methods];
        return this;
    }

    /// <summary>Sets an FX spread for this rule's conversions.</summary>
    public RuleBuilder MarkupBps(uint bps)
    {
        target.Then.MarkupBps = bps.ToString(System.Globalization.CultureInfo.InvariantCulture);
        return this;
    }

    /// <summary>Flags a payer from another country for review.</summary>
    public RuleBuilder CountrySensitive()
    {
        target.Then.CountrySensitive = true;
        return this;
    }

    /// <summary>Adds tags.</summary>
    public RuleBuilder Tags(params string[] tags)
    {
        target.Then.Tags = [.. tags];
        return this;
    }
}
