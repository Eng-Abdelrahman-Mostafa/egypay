using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using Egypay.Gateway;

namespace Egypay.Routing;

/// <summary>A rules decode error (the message names the field).</summary>
public sealed class RulesDecodeException : Exception
{
    public RulesDecodeException()
    {
    }

    public RulesDecodeException(string message)
        : base(message)
    {
    }

    public RulesDecodeException(string message, Exception innerException)
        : base(message, innerException)
    {
    }
}

/// <summary>A JSON object with the name used in error messages.</summary>
internal sealed class JsonFields(JsonObject m, string what)
{
    public JsonObject M { get; } = m;

    public string What { get; set; } = what;

    private static RulesDecodeException Fail(string message) => new(message);

    /// <summary>Rejects keys outside allowed.</summary>
    public void Only(params string[] allowed)
    {
        foreach (var (key, _) in M)
        {
            if (!allowed.Contains(key, StringComparer.Ordinal))
            {
                throw Fail($"{What}: unknown field `{key}`");
            }
        }
    }

    public bool Has(string key) => M.ContainsKey(key);

    /// <summary>The value of an optional field (absent or null: null).</summary>
    public JsonNode? Present(string key) => M.TryGetPropertyValue(key, out var v) ? v : null;

    public JsonNode? Raw(string key) => M.TryGetPropertyValue(key, out var v) ? v : null;

    public string Str(string key)
    {
        if (!Has(key))
        {
            throw Fail($"{What}: missing field `{key}`");
        }
        return Json.AsString(M[key]) ?? throw Fail($"{What}: `{key}` must be a string");
    }

    public string? OptStr(string key)
    {
        var v = Present(key);
        if (v is null)
        {
            return null;
        }
        return Json.AsString(v) ?? throw Fail($"{What}: `{key}` must be a string");
    }

    public bool BoolOr(string key, bool def)
    {
        if (!Has(key))
        {
            return def;
        }
        return Json.Kind(M[key]) switch
        {
            JsonValueKind.True => true,
            JsonValueKind.False => false,
            _ => throw Fail($"{What}: `{key}` must be a boolean"),
        };
    }

    /// <summary>A defaulted list: absent is empty, null is an error.</summary>
    public List<string> Strs(string key) => !Has(key) ? [] : RulesJson.StringList(M[key], $"{What}.{key}");

    /// <summary>An optional list: absent or null is null, otherwise a list.</summary>
    public List<string>? OptStrs(string key)
    {
        var v = Present(key);
        return v is null ? null : RulesJson.StringList(v, $"{What}.{key}");
    }
}

/// <summary>
/// The rule model's JSON. It is decoded by hand so it is exactly as strict as the schema: unknown
/// fields, missing required fields, null where a value is required, wrong types and unknown enum
/// values are all errors. Optional fields accept null as absent.
/// </summary>
public static class RulesJson
{
    private static RulesDecodeException Fail(string message) => new(message);

    /// <summary>value as an object, or an error naming what.</summary>
    internal static JsonFields AsObject(JsonNode? value, string what) =>
        value is JsonObject o ? new JsonFields(o, what) : throw Fail($"{what} must be an object");

    internal static List<string> StringList(JsonNode? v, string what)
    {
        if (v is not JsonArray a)
        {
            throw Fail($"{what} must be an array");
        }
        return a.Select(item => Json.AsString(item) ?? throw Fail($"{what} must hold strings")).ToList();
    }

    /// <summary>A required enum field.</summary>
    internal static int EnumOf(JsonFields o, string key, string[] allowed)
    {
        var s = o.Str(key);
        var i = Array.IndexOf(allowed, s);
        return i >= 0 ? i : throw Fail($"{o.What}: unknown variant `{s}` for `{key}`");
    }

    /// <summary>An optional enum field.</summary>
    internal static int? OptEnum(JsonFields o, string key, string[] allowed) =>
        o.Present(key) is null ? null : EnumOf(o, key, allowed);

    /// <summary>Parses a rule set from a JSON value strictly (without the shape checks).</summary>
    public static RuleSet DecodeRuleSet(JsonNode? value)
    {
        var o = AsObject(value, "rule set");
        o.Only("version", "rules", "default");
        var version = o.Str("version");
        if (!o.Has("rules"))
        {
            throw Fail("rule set: missing field `rules`");
        }
        if (o.M["rules"] is not JsonArray items)
        {
            throw Fail("rule set: `rules` must be an array");
        }
        var rules = items.Select(DecodeRuleEntry).ToList();
        var d = o.Present("default");
        return new RuleSet { Version = version, Rules = rules, Default = d is null ? null : DecodeDefaultRoute(d) };
    }

    /// <summary>Parses a rule or a patch.</summary>
    public static RuleEntry DecodeRuleEntry(JsonNode? value)
    {
        var patch = value is JsonObject;
        if (value is JsonObject obj)
        {
            foreach (var (key, _) in obj)
            {
                if (key != "id" && key != "enabled")
                {
                    patch = false;
                }
            }
        }
        if (patch)
        {
            var o = new JsonFields((JsonObject)value!, "rule patch");
            var id = o.Str("id");
            if (!o.Has("enabled"))
            {
                throw Fail("rule patch: missing field `enabled`");
            }
            return new RuleEntry(null, new RulePatch(id, o.BoolOr("enabled", false)));
        }
        return new RuleEntry(DecodeRule(value), null);
    }

    /// <summary>Parses a rule strictly.</summary>
    public static Rule DecodeRule(JsonNode? value)
    {
        var o = AsObject(value, "rule");
        o.Only("id", "description", "kind", "priority", "enabled", "locked", "when", "then");
        var id = o.Str("id");
        o.What = "rule `" + id + "`";
        var description = o.OptStr("description");
        var kind = (RuleKind)EnumOf(o, "kind", RoutingWire.Kinds);
        var r = new Rule(id, kind) { Description = description };
        if (o.Has("priority"))
        {
            try
            {
                r.Priority = DecodeIntString(o.M["priority"]);
            }
            catch (RulesDecodeException e)
            {
                throw Fail($"{o.What}: {e.Message}");
            }
        }
        r.Enabled = o.BoolOr("enabled", true);
        r.Locked = o.BoolOr("locked", false);
        if (o.Present("when") is { } when)
        {
            r.When = DecodeCondition(when);
        }
        if (!o.Has("then"))
        {
            throw Fail($"{o.What}: missing field `then`");
        }
        r.Then = DecodeAction(o.M["then"]);
        return r;
    }

    /// <summary>An integer written as a decimal string (numbers accepted).</summary>
    private static long DecodeIntString(JsonNode? v)
    {
        if (Json.AsString(v) is { } s)
        {
            return Ascii.ParseInt64(s) ?? throw Fail($"`{s}` is not an integer");
        }
        if (Json.NumberSource(v) is { } n)
        {
            return Ascii.ParseInt64(n) ?? throw Fail("priority must be an integer");
        }
        throw Fail("priority must be an integer string");
    }

    /// <summary>Parses a condition strictly.</summary>
    public static Condition DecodeCondition(JsonNode? value)
    {
        if (value is not JsonObject m)
        {
            throw Fail("a condition must be an object");
        }
        bool Only(string key) => m.Count == 1 && m.ContainsKey(key);
        if (Only("all") || Only("any"))
        {
            var isAny = m.ContainsKey("any");
            var key = isAny ? "any" : "all";
            if (m[key] is not JsonArray items)
            {
                throw Fail($"`{key}` must be an array of conditions");
            }
            return new Condition { Kind = isAny ? ConditionKind.Any : ConditionKind.All, Children = items.Select(DecodeCondition).ToList() };
        }
        if (Only("not"))
        {
            return Condition.Not(DecodeCondition(m["not"]));
        }
        return Condition.Of(DecodeLeaf(m));
    }

    /// <summary>Parses a leaf condition strictly.</summary>
    public static Leaf DecodeLeaf(JsonObject m)
    {
        var o = new JsonFields(m, "condition");
        o.Only("attr", "op", "value", "values", "min", "max", "days", "from", "to", "tz");
        var l = new Leaf(o.Str("attr"), (Op)EnumOf(o, "op", RoutingWire.Ops));
        if (o.Present("value") is { } value)
        {
            l.Value = value.DeepClone();
        }
        l.Values = o.OptStrs("values");
        l.Min = DecodeOptMoneySpec(o, "min");
        l.Max = DecodeOptMoneySpec(o, "max");
        l.Days = o.OptStrs("days");
        l.From = o.OptStr("from");
        l.To = o.OptStr("to");
        l.Tz = o.OptStr("tz");
        return l;
    }

    private static MoneySpec? DecodeOptMoneySpec(JsonFields o, string key)
    {
        var v = o.Present(key);
        if (v is null)
        {
            return null;
        }
        var m = AsObject(v, $"{o.What}.{key}");
        m.Only("minor", "currency");
        return new MoneySpec(m.Str("minor"), m.Str("currency"));
    }

    /// <summary>Parses an amount strictly (<c>{"minor", "currency"}</c>, both strings).</summary>
    public static MoneySpec DecodeMoneySpec(JsonNode? value) =>
        DecodeOptMoneySpec(new JsonFields(new JsonObject { ["amount"] = value?.DeepClone() }, "money"), "amount")
        ?? throw Fail("money: expected an object");

    /// <summary>An optional currency choice field (base, local or a three-letter code).</summary>
    internal static string? DecodeCurrencyChoice(JsonFields o, string key)
    {
        var text = o.OptStr(key);
        if (text is null)
        {
            return null;
        }
        var choice = CurrencyChoice.Parse(text);
        if (CurrencyChoice.Code(choice) is { } code && !IsAlpha3(code))
        {
            throw Fail($"`{text}` is not `base`, `local` or a currency code");
        }
        return choice;
    }

    /// <summary>Whether code is three ASCII letters.</summary>
    public static bool IsAlpha3(string code) => code.Length == 3 && code.All(char.IsAsciiLetter);

    /// <summary>Parses an action strictly.</summary>
    public static RuleAction DecodeAction(JsonNode? value)
    {
        var o = AsObject(value, "then");
        o.Only("gateways", "fallback", "picker", "currency", "deny", "allow_only", "methods", "deny_methods", "surcharge", "country_sensitive", "markup_bps", "tags");
        var a = new RuleAction();
        if (o.Has("gateways"))
        {
            a.Gateways = DecodeRouteEntries(o.M["gateways"]);
        }
        a.Fallback = OptEnum(o, "fallback", RoutingWire.Fallbacks) is { } f ? (Fallback)f : null;
        a.Picker = OptEnum(o, "picker", RoutingWire.Pickers) is { } p ? (Picker)p : null;
        a.Currency = DecodeCurrencyChoice(o, "currency");
        a.Deny = o.Strs("deny");
        a.AllowOnly = o.Strs("allow_only");
        a.Methods = o.OptStrs("methods");
        a.DenyMethods = o.Strs("deny_methods");
        if (o.Present("surcharge") is { } surcharge)
        {
            if (surcharge is not JsonArray items)
            {
                throw Fail("`surcharge` must be an array");
            }
            a.Surcharge = items.Select(DecodeSurcharge).ToList();
        }
        a.CountrySensitive = o.BoolOr("country_sensitive", false);
        a.MarkupBps = o.OptStr("markup_bps");
        a.Tags = o.Strs("tags");
        return a;
    }

    /// <summary>Parses a list of route entries strictly.</summary>
    public static List<RouteEntry> DecodeRouteEntries(JsonNode? v)
    {
        if (v is not JsonArray items)
        {
            throw Fail("`gateways` must be an array");
        }
        return items.Select(item =>
        {
            var o = AsObject(item, "route entry");
            o.Only("gateway", "methods", "currency", "currency_fallback", "label");
            return new RouteEntry(o.Str("gateway"))
            {
                Methods = o.OptStrs("methods"),
                Currency = DecodeCurrencyChoice(o, "currency"),
                CurrencyFallback = o.OptStr("currency_fallback"),
                Label = o.OptStr("label"),
            };
        }).ToList();
    }

    /// <summary>Parses a surcharge rule strictly.</summary>
    public static SurchargeSpec DecodeSurcharge(JsonNode? v)
    {
        var o = AsObject(v, "surcharge");
        o.Only("name", "bps", "fixed", "min", "max", "gateway", "method", "currency");
        return new SurchargeSpec
        {
            Name = o.OptStr("name"),
            Bps = o.OptStr("bps"),
            Gateway = o.OptStr("gateway"),
            Method = o.OptStr("method"),
            Currency = o.OptStr("currency"),
            Fixed = DecodeOptMoneySpec(o, "fixed"),
            Min = DecodeOptMoneySpec(o, "min"),
            Max = DecodeOptMoneySpec(o, "max"),
        };
    }

    /// <summary>Parses a default route strictly.</summary>
    public static DefaultRoute DecodeDefaultRoute(JsonNode? v)
    {
        var o = AsObject(v, "default");
        o.Only("use", "gateways", "picker");
        var d = new DefaultRoute();
        if (o.Has("use"))
        {
            d.Use = (DefaultUse)EnumOf(o, "use", RoutingWire.Uses);
        }
        if (o.Has("gateways"))
        {
            d.Gateways = DecodeRouteEntries(o.M["gateways"]);
        }
        d.Picker = OptEnum(o, "picker", RoutingWire.Pickers) is { } p ? (Picker)p : null;
        return d;
    }

    // ---- encoding ---------------------------------------------------------------------------

    private static JsonArray Strings(IEnumerable<string> items) => Json.StringArray(items);

    /// <summary>The rule set as a JSON value (optional fields omitted when absent, priority as a string).</summary>
    public static JsonObject RuleSetJson(RuleSet s)
    {
        var o = new JsonObject { ["version"] = s.Version, ["rules"] = Json.Array(s.Rules.Select(e => (JsonNode?)RuleEntryJson(e))) };
        if (s.Default is not null)
        {
            o["default"] = DefaultRouteJson(s.Default);
        }
        return o;
    }

    /// <summary>The entry as a JSON value.</summary>
    public static JsonObject RuleEntryJson(RuleEntry e)
    {
        if (e.Patch is not null)
        {
            return new JsonObject { ["id"] = e.Patch.Id, ["enabled"] = e.Patch.Enabled };
        }
        return e.Rule is not null ? RuleJson(e.Rule) : [];
    }

    /// <summary>The rule as a JSON value.</summary>
    public static JsonObject RuleJson(Rule r)
    {
        var o = new JsonObject
        {
            ["id"] = r.Id,
            ["kind"] = r.Kind.Wire(),
            ["priority"] = Ascii.Text(r.Priority),
            ["enabled"] = r.Enabled,
            ["locked"] = r.Locked,
            ["then"] = ActionJson(r.Then),
        };
        if (r.Description is not null)
        {
            o["description"] = r.Description;
        }
        if (r.When is not null)
        {
            o["when"] = ConditionJson(r.When);
        }
        return o;
    }

    /// <summary>The condition as a JSON value.</summary>
    public static JsonObject ConditionJson(Condition c) => c.Kind switch
    {
        ConditionKind.All => new JsonObject { ["all"] = Json.Array(c.Children.Select(x => (JsonNode?)ConditionJson(x))) },
        ConditionKind.Any => new JsonObject { ["any"] = Json.Array(c.Children.Select(x => (JsonNode?)ConditionJson(x))) },
        ConditionKind.Not => new JsonObject { ["not"] = c.Children.Count == 0 ? null : ConditionJson(c.Children[0]) },
        _ => c.Leaf is not null ? LeafJson(c.Leaf) : [],
    };

    /// <summary>The leaf as a JSON value.</summary>
    public static JsonObject LeafJson(Leaf l)
    {
        var o = new JsonObject { ["attr"] = l.Attr, ["op"] = l.Op.Wire() };
        if (l.Value is not null)
        {
            o["value"] = l.Value.DeepClone();
        }
        if (l.Values is not null)
        {
            o["values"] = Strings(l.Values);
        }
        if (l.Min is not null)
        {
            o["min"] = MoneySpecJson(l.Min);
        }
        if (l.Max is not null)
        {
            o["max"] = MoneySpecJson(l.Max);
        }
        if (l.Days is not null)
        {
            o["days"] = Strings(l.Days);
        }
        if (l.From is not null)
        {
            o["from"] = l.From;
        }
        if (l.To is not null)
        {
            o["to"] = l.To;
        }
        if (l.Tz is not null)
        {
            o["tz"] = l.Tz;
        }
        return o;
    }

    /// <summary>The amount as a JSON value.</summary>
    public static JsonObject MoneySpecJson(MoneySpec m) => new() { ["minor"] = m.Minor, ["currency"] = m.Currency };

    /// <summary>The action as a JSON value.</summary>
    public static JsonObject ActionJson(RuleAction a)
    {
        var o = new JsonObject();
        if (a.Gateways.Count > 0)
        {
            o["gateways"] = EntriesJson(a.Gateways);
        }
        if (a.Fallback is { } f)
        {
            o["fallback"] = f.Wire();
        }
        if (a.Picker is { } p)
        {
            o["picker"] = p.Wire();
        }
        if (a.Currency is not null)
        {
            o["currency"] = a.Currency;
        }
        if (a.Deny.Count > 0)
        {
            o["deny"] = Strings(a.Deny);
        }
        if (a.AllowOnly.Count > 0)
        {
            o["allow_only"] = Strings(a.AllowOnly);
        }
        if (a.DenyMethods.Count > 0)
        {
            o["deny_methods"] = Strings(a.DenyMethods);
        }
        if (a.Tags.Count > 0)
        {
            o["tags"] = Strings(a.Tags);
        }
        if (a.Methods is not null)
        {
            o["methods"] = Strings(a.Methods);
        }
        if (a.Surcharge is not null)
        {
            o["surcharge"] = Json.Array(a.Surcharge.Select(s => (JsonNode?)SurchargeJson(s)));
        }
        if (a.CountrySensitive)
        {
            o["country_sensitive"] = true;
        }
        if (a.MarkupBps is not null)
        {
            o["markup_bps"] = a.MarkupBps;
        }
        return o;
    }

    /// <summary>Route entries as JSON values.</summary>
    public static JsonArray EntriesJson(IEnumerable<RouteEntry> entries) => Json.Array(entries.Select(e => (JsonNode?)RouteEntryJson(e)));

    /// <summary>The route entry as a JSON value.</summary>
    public static JsonObject RouteEntryJson(RouteEntry e)
    {
        var o = new JsonObject { ["gateway"] = e.Gateway };
        if (e.Methods is not null)
        {
            o["methods"] = Strings(e.Methods);
        }
        if (e.Currency is not null)
        {
            o["currency"] = e.Currency;
        }
        if (e.CurrencyFallback is not null)
        {
            o["currency_fallback"] = e.CurrencyFallback;
        }
        if (e.Label is not null)
        {
            o["label"] = e.Label;
        }
        return o;
    }

    /// <summary>The surcharge as a JSON value.</summary>
    public static JsonObject SurchargeJson(SurchargeSpec s)
    {
        var o = new JsonObject();
        foreach (var (key, value) in new[] { ("name", s.Name), ("bps", s.Bps), ("gateway", s.Gateway), ("method", s.Method), ("currency", s.Currency) })
        {
            if (value is not null)
            {
                o[key] = value;
            }
        }
        foreach (var (key, value) in new[] { ("fixed", s.Fixed), ("min", s.Min), ("max", s.Max) })
        {
            if (value is not null)
            {
                o[key] = MoneySpecJson(value);
            }
        }
        return o;
    }

    /// <summary>The default route as a JSON value.</summary>
    public static JsonObject DefaultRouteJson(DefaultRoute d)
    {
        var o = new JsonObject { ["use"] = d.Use.Wire() };
        if (d.Gateways.Count > 0)
        {
            o["gateways"] = EntriesJson(d.Gateways);
        }
        if (d.Picker is { } p)
        {
            o["picker"] = p.Wire();
        }
        return o;
    }

    // ---- canonical JSON ---------------------------------------------------------------------

    /// <summary>
    /// The canonical JSON text of a value: object keys sorted by their UTF-8 bytes, no white
    /// space, numbers written as strings, strings escaped like serde_json.
    /// </summary>
    public static string Canonical(JsonNode? value)
    {
        var sb = new StringBuilder();
        WriteCanonical(sb, value);
        return sb.ToString();
    }

    private static void WriteCanonical(StringBuilder sb, JsonNode? value)
    {
        switch (value)
        {
            case null:
                sb.Append("null");
                return;
            case JsonArray a:
                sb.Append('[');
                for (var i = 0; i < a.Count; i++)
                {
                    if (i > 0)
                    {
                        sb.Append(',');
                    }
                    WriteCanonical(sb, a[i]);
                }
                sb.Append(']');
                return;
            case JsonObject o:
                var keys = o.Select(kv => kv.Key).ToList();
                keys.Sort(Json.Utf8Comparer.Instance);
                sb.Append('{');
                for (var i = 0; i < keys.Count; i++)
                {
                    if (i > 0)
                    {
                        sb.Append(',');
                    }
                    WriteString(sb, keys[i]);
                    sb.Append(':');
                    WriteCanonical(sb, o[keys[i]]);
                }
                sb.Append('}');
                return;
        }
        switch (Json.Kind(value))
        {
            case JsonValueKind.True:
                sb.Append("true");
                break;
            case JsonValueKind.False:
                sb.Append("false");
                break;
            case JsonValueKind.Null:
                sb.Append("null");
                break;
            case JsonValueKind.Number:
                WriteString(sb, Json.NumberSource(value)!);
                break;
            default:
                WriteString(sb, Json.AsString(value) ?? "");
                break;
        }
    }

    /// <summary>Escapes like serde_json: quote, backslash and control characters only.</summary>
    private static void WriteString(StringBuilder sb, string s)
    {
        const string hex = "0123456789abcdef";
        sb.Append('"');
        foreach (var ch in s)
        {
            switch (ch)
            {
                case '"':
                    sb.Append("\\\"");
                    break;
                case '\\':
                    sb.Append("\\\\");
                    break;
                case '\b':
                    sb.Append("\\b");
                    break;
                case '\f':
                    sb.Append("\\f");
                    break;
                case '\n':
                    sb.Append("\\n");
                    break;
                case '\r':
                    sb.Append("\\r");
                    break;
                case '\t':
                    sb.Append("\\t");
                    break;
                default:
                    if (ch < 0x20)
                    {
                        sb.Append("\\u00").Append(hex[ch >> 4]).Append(hex[ch & 0xf]);
                    }
                    else
                    {
                        sb.Append(ch);
                    }
                    break;
            }
        }
        sb.Append('"');
    }
}
