using System.Globalization;
using System.Text;
using System.Text.Json.Nodes;
using Egypay.Commands;
using Egypay.Gateway;
using Egypay.Http;
using Egypay.Payments;

namespace Egypay.Routing;

/// <summary>
/// The routing admin: the opt-in admin routes (/{prefix}/routing/simulate, validate, rules,
/// rules/{id}) behind the admin gate, the routing commands (egypay:routing:simulate,
/// egypay:routing:validate, egypay:routing:export) and the JSON they answer with (the Go port's
/// encoding of the routing types).
/// </summary>
public static class RoutingAdmin
{
    private static int _registered;

    /// <summary>Register the routing admin routes and commands (once).</summary>
    internal static void EnsureRegistered()
    {
        if (Interlocked.Exchange(ref _registered, 1) == 1)
        {
            return;
        }
        Routes.RegisterRoutingAdmin((manager, request, args, ctx) => ServeAsync(manager, request, args, ctx));
        EgypayCommands.Register(m => new SimulateRoutingCommand(m));
        EgypayCommands.Register(m => new ValidateRoutingCommand(m));
        EgypayCommands.Register(m => new ExportRoutingCommand(m));
    }

    // ---- JSON ---------------------------------------------------------------------------------

    /// <summary>Objects with their keys sorted, recursively (Go marshals maps sorted).</summary>
    public static JsonNode? SortedMaps(JsonNode? value)
    {
        switch (value)
        {
            case JsonObject o:
                {
                    var sorted = new JsonObject();
                    foreach (var key in o.Select(kv => kv.Key).Order(StringComparer.Ordinal))
                    {
                        sorted[key] = SortedMaps(o[key]);
                    }
                    return sorted;
                }
            case JsonArray a:
                return Json.Array(a.Select(SortedMaps));
            default:
                return value?.DeepClone();
        }
    }

    /// <summary>A diagnostic as Go writes it (rule omitted when none).</summary>
    public static JsonObject DiagnosticJson(Diagnostic d)
    {
        var o = new JsonObject { ["code"] = d.Code };
        if (d.Rule is not null)
        {
            o["rule"] = d.Rule;
        }
        o["message"] = d.Message;
        return o;
    }

    private static JsonObject CandidateJson(Candidate c)
    {
        var o = new JsonObject
        {
            ["gateway"] = c.Gateway,
            ["role"] = c.RoleWire,
            ["methods"] = Json.StringArray(c.Methods),
            ["currency"] = c.Currency,
        };
        if (c.Amount is { } amount)
        {
            o["amount"] = amount.ToJsonNumber();
        }
        if (c.Rate is { } rate)
        {
            o["rate"] = rate.ToJson();
        }
        if (c.Quote is not null)
        {
            o["quote"] = c.Quote;
        }
        if (c.Label is not null)
        {
            o["label"] = c.Label;
        }
        o["available"] = c.Available;
        if (c.Reason is not null)
        {
            o["reason"] = c.Reason;
        }
        return o;
    }

    private static JsonObject CountryJson(CountryResolution c)
    {
        var o = c.ToJson();
        o["signals"] = SortedMaps(o["signals"]);
        return o;
    }

    private static JsonObject StepJson(TraceStep s)
    {
        var o = new JsonObject { ["rule"] = s.Rule, ["kind"] = s.Kind, ["matched"] = s.Matched };
        if (s.Skipped is not null)
        {
            o["skipped"] = s.Skipped;
        }
        if (s.Conditions.Count > 0)
        {
            o["conditions"] = Json.Array(s.Conditions.Select(c =>
            {
                var condition = new JsonObject { ["attr"] = c.Attr, ["op"] = c.Op };
                if (c.Actual is not null)
                {
                    condition["actual"] = SortedMaps(c.Actual);
                }
                condition["result"] = c.Result;
                return (JsonNode?)condition;
            }));
        }
        return o;
    }

    /// <summary>A decision as Go writes it (its fields in order, empty optional fields omitted).</summary>
    public static JsonObject DecisionJson(Decision d) => new()
    {
        ["rules_hash"] = d.RulesHash,
        ["route_rule"] = d.RouteRule,
        ["constraints"] = Json.StringArray(d.Constraints),
        ["candidates"] = Json.Array(d.Candidates.Select(c => (JsonNode?)CandidateJson(c))),
        ["dropped"] = Json.Array(d.Dropped.Select(c => (JsonNode?)CandidateJson(c))),
        ["fallback_used"] = d.FallbackUsed,
        ["error"] = d.Error,
        ["country_sensitive"] = d.CountrySensitive,
        ["tags"] = Json.StringArray(d.Tags),
        ["country"] = CountryJson(d.Country),
        ["context"] = SortedMaps(d.Context),
        ["steps"] = Json.Array(d.Steps.Select(s => (JsonNode?)StepJson(s))),
        ["legacy"] = d.Legacy,
    };

    /// <summary>Merged rules as Go writes them.</summary>
    public static JsonObject MergedRulesJson(MergedRules m) => new()
    {
        ["rules"] = Json.Array(m.Rules.Select(r => (JsonNode?)new JsonObject
        {
            ["rule"] = SortedMaps(RulesJson.RuleJson(r.Rule)),
            ["layer_rank"] = r.LayerRank,
            ["source_order"] = r.SourceOrder,
            ["position"] = r.Position,
            ["source"] = r.Source,
        })),
        ["default"] = SortedMaps(RulesJson.DefaultRouteJson(m.Default)),
    };

    /// <summary>A validation report as the admin routes answer it: ok, errors and warnings.</summary>
    public static JsonObject ReportJson(ValidationReport report) => new()
    {
        ["ok"] = report.IsOk,
        ["errors"] = Json.Array(report.Errors.Select(d => (JsonNode?)DiagnosticJson(d))),
        ["warnings"] = Json.Array(report.Warnings.Select(d => (JsonNode?)DiagnosticJson(d))),
    };

    /// <summary>Go's json.Marshal text of value: object order kept, &lt;, &gt; and &amp; escaped.</summary>
    public static string Marshal(JsonNode? value) =>
        Json.Encode(value, sortKeys: false).Replace("<", "\\u003c", StringComparison.Ordinal)
            .Replace(">", "\\u003e", StringComparison.Ordinal).Replace("&", "\\u0026", StringComparison.Ordinal);

    /// <summary>Go's json.MarshalIndent(value, "", "  ") text.</summary>
    public static string MarshalIndent(JsonNode? value)
    {
        var text = Marshal(value);
        var sb = new StringBuilder();
        var depth = 0;
        var inString = false;
        void Newline() => sb.Append('\n').Append(' ', depth * 2);
        for (var i = 0; i < text.Length; i++)
        {
            var c = text[i];
            if (inString)
            {
                sb.Append(c);
                if (c == '\\')
                {
                    sb.Append(text[++i]);
                }
                else if (c == '"')
                {
                    inString = false;
                }
                continue;
            }
            switch (c)
            {
                case '"':
                    inString = true;
                    sb.Append(c);
                    break;
                case '{':
                case '[':
                    {
                        var close = c == '{' ? '}' : ']';
                        if (i + 1 < text.Length && text[i + 1] == close)
                        {
                            sb.Append(c).Append(close);
                            i++;
                            break;
                        }
                        depth++;
                        sb.Append(c);
                        Newline();
                        break;
                    }
                case '}':
                case ']':
                    depth--;
                    Newline();
                    sb.Append(c);
                    break;
                case ',':
                    sb.Append(c);
                    Newline();
                    break;
                case ':':
                    sb.Append(": ");
                    break;
                default:
                    sb.Append(c);
                    break;
            }
        }
        return sb.ToString();
    }

    // ---- routes -------------------------------------------------------------------------------

    private static HttpResponse AdminError(Exception error)
    {
        var status = 500;
        if (error is EgypayException e)
        {
            if (e.Code == ErrorCode.NotFound)
            {
                status = 404;
            }
            else if (e.Code is ErrorCode.InvalidRequest or ErrorCode.Config)
            {
                status = 422;
            }
        }
        var message = status != 500 ? error.Message : "request failed";
        return Routes.RespondJson(status, Marshal(new JsonObject { ["error"] = message }));
    }

    private static HttpResponse AdminJson(int status, JsonNode value) => Routes.RespondJson(status, Marshal(value));

    private static JsonNode? ParseBody(byte[] body)
    {
        try
        {
            return Json.Decode(body);
        }
        catch (Exception error) when (error is System.Text.Json.JsonException or ArgumentException or InvalidOperationException)
        {
            throw Errors.InvalidRequest($"the body is not JSON: {error.Message}");
        }
    }

    /// <summary>
    /// Serve /{prefix}/routing/...: simulate, validate, rules (list) and rules/{id} (put). Off
    /// unless EGYPAY_ROUTING_ADMIN_ROUTES; every request goes through the gate (none installed:
    /// 403) unless the framework already authenticated an admin (a non-empty
    /// <paramref name="actor"/>).
    /// </summary>
    public static async Task<HttpResponse> ServeAsync(EgypayManager manager, HttpRequest r, IReadOnlyList<string> segments, Ctx? ctx = null, string? actor = null)
    {
        var c = manager.Bind(ctx);
        if (!manager.Config.Routing.AdminRoutes || segments.Count == 0)
        {
            return Routes.JsonError(404, "not found");
        }
        var method = r.Method.ToUpperInvariant();
        var action = segments[0];
        var args = segments.Skip(1).ToList();
        string name;
        var id = "";
        var allowed = "POST";
        if (action == "simulate" && args.Count <= 1)
        {
            name = "simulate";
        }
        else if (action == "validate" && args.Count <= 1)
        {
            name = "validate";
        }
        else if (action == "rules" && method == "GET" && args.Count <= 1)
        {
            name = "rules.list";
            allowed = "GET";
        }
        else if (action == "rules" && method == "PUT" && args.Count is >= 1 and <= 2 && args[0].Length > 0)
        {
            name = "rules.put";
            allowed = "PUT";
            id = args[0];
            args = args.Skip(1).ToList();
        }
        else
        {
            return Routes.JsonError(404, "not found");
        }
        if (method != allowed)
        {
            return Routes.JsonError(405, "method not allowed");
        }
        var tenant = args.Count == 1 ? args[0] : "";
        var body = r.Body.Length > Routes.MaxBody ? r.Body[..Routes.MaxBody] : r.Body;
        var who = actor ?? "";
        var admitted = who.Length > 0;
        if (!admitted && manager.RoutingAdminGate is { } gate)
        {
            var headers = r.Headers.ToDictionary(kv => kv.Key.ToLowerInvariant(), kv => kv.Value, StringComparer.Ordinal);
            if (await gate(new AdminRequest(method, name, tenant, headers), c) is { } result)
            {
                who = result;
                admitted = true;
            }
        }
        if (!admitted)
        {
            return Routes.RespondJson(403, "{\"error\":\"forbidden\"}");
        }
        var (entered, refused) = await Routes.EnterAsync(manager, c, tenant);
        if (refused is not null)
        {
            return refused;
        }
        var (tctx, payments) = entered!.Value;
        try
        {
            switch (name)
            {
                case "simulate":
                    {
                        var value = ParseBody(body);
                        RoutingContext routingContext;
                        try
                        {
                            routingContext = RoutingContext.FromSpec(value);
                        }
                        catch (Exception error) when (error is not OperationCanceledException and not EgypayException)
                        {
                            throw Errors.InvalidRequest(error.Message);
                        }
                        return AdminJson(200, DecisionJson(await payments.SimulateAsync(routingContext, tctx)));
                    }
                case "validate":
                    {
                        var report = Encoding.UTF8.GetString(body).Trim().Length == 0
                            ? await payments.ValidateRoutingRulesAsync(tctx)
                            : await payments.ValidateRuleSetAsync(ParseBody(body), tctx);
                        return AdminJson(report.IsOk ? 200 : 422, ReportJson(report));
                    }
                case "rules.list":
                    return AdminJson(200, MergedRulesJson(await payments.RoutingRulesAsync(tctx)));
                default:
                    {
                        if (ParseBody(body) is not JsonObject value)
                        {
                            throw Errors.InvalidRequest($"rule `{id}`: expected an object");
                        }
                        long? position = null;
                        if (value.ContainsKey("position"))
                        {
                            if (value["position"] is JsonValue n && n.GetValueKind() == System.Text.Json.JsonValueKind.Number &&
                                long.TryParse(Json.ValueText(n), NumberStyles.AllowLeadingSign, CultureInfo.InvariantCulture, out var p))
                            {
                                position = p;
                            }
                            value.Remove("position");
                        }
                        value["id"] = id;
                        RuleEntry entry;
                        try
                        {
                            entry = RuleSources.RuleEntryFrom(value);
                        }
                        catch (Exception error) when (error is not OperationCanceledException)
                        {
                            throw Errors.InvalidRequest($"rule `{id}`: {error.Message}");
                        }
                        var report = await payments.PutRoutingRuleAsync(entry, position, who, tctx);
                        return AdminJson(report.IsOk ? 200 : 422, ReportJson(report));
                    }
            }
        }
        catch (Exception error) when (error is not OperationCanceledException)
        {
            return AdminError(error);
        }
    }
}

/// <summary>egypay:routing:simulate shows which gateways the routing rules pick for a payment, and why. It writes nothing.</summary>
public sealed class SimulateRoutingCommand(EgypayManager manager) : ICommand
{
    public string Name => "egypay:routing:simulate";

    public string Description => "Show which gateways the routing rules pick for a payment, and why";

    public IReadOnlyList<FlagSpec> Flags =>
    [
        new("amount", FlagKind.String),
        new("currency", FlagKind.String, "EGP"),
        new("country", FlagKind.String),
        new("billing-country", FlagKind.String),
        new("ip-country", FlagKind.String),
        new("group", FlagKind.List),
        new("channel", FlagKind.String),
        new("purpose", FlagKind.String),
        new("method", FlagKind.List),
        new("tenant", FlagKind.String),
        new("json", FlagKind.Bool),
    ];

    public async Task<int> RunAsync(Ctx ctx, Flags flags, IConsole output)
    {
        var currency = Currencies.Parse(flags.Text("currency").ToUpperInvariant());
        var amount = Currencies.FromDecimal(flags.Text("amount"), currency);
        var routingContext = new RoutingContext(amount).WithMethods([.. flags.List("method")]);
        var signals = routingContext.CountrySignals;
        if (flags.Text("country").Length > 0)
        {
            signals = signals with { Explicit = flags.Text("country") };
        }
        if (flags.Text("billing-country").Length > 0)
        {
            signals = signals with { Billing = flags.Text("billing-country") };
        }
        if (flags.Text("ip-country").Length > 0)
        {
            signals = signals with { Ip = flags.Text("ip-country") };
        }
        routingContext.CountrySignals = signals;
        foreach (var group in flags.List("group"))
        {
            routingContext.WithGroup(group);
        }
        if (flags.Text("channel").Length > 0)
        {
            routingContext.WithChannel(flags.Text("channel"));
        }
        if (flags.Text("purpose").Length > 0)
        {
            routingContext.WithPurpose(flags.Text("purpose"));
        }
        var tenant = flags.Text("tenant");
        var (octx, payments) = EgypayCommands.InOwner(manager, ctx, tenant);
        var decision = await payments.SimulateAsync(routingContext, octx);
        if (flags.Bool("json"))
        {
            output.Line(RoutingAdmin.MarshalIndent(RoutingAdmin.DecisionJson(decision)));
            return decision.Error is not null ? 1 : 0;
        }
        var rule = decision.RouteRule ?? "(default route)";
        var hash = decision.RulesHash.Length > 12 ? decision.RulesHash[..12] : decision.RulesHash;
        var country = decision.Country.Value ?? "unknown";
        output.Line($"{EgypayCommands.ScopeLabel(tenant)}: rule {rule} (rules {hash}), country {country}");
        var rows = decision.Candidates.Select(candidate => (IReadOnlyList<string>)
        [
            candidate.Gateway,
            candidate.RoleWire,
            candidate.Amount is { } shown ? shown.Decimal + " " + shown.Currency : "",
        ]).ToList();
        output.Table(["Gateway", "Role", "Amount"], rows);
        foreach (var dropped in decision.Dropped)
        {
            output.Warn($"dropped {dropped.Gateway}: {dropped.Reason ?? ""}");
        }
        if (decision.Error is not null)
        {
            output.Error(decision.Error);
            return 1;
        }
        return 0;
    }
}

/// <summary>egypay:routing:validate validates the routing rules against each scope's live gateways.</summary>
public sealed class ValidateRoutingCommand(EgypayManager manager) : ICommand
{
    public string Name => "egypay:routing:validate";

    public string Description => "Validate the routing rules against each scope's live gateways";

    public IReadOnlyList<FlagSpec> Flags => EgypayCommands.ScopeFlags;

    public async Task<int> RunAsync(Ctx ctx, Flags flags, IConsole output)
    {
        var keys = await EgypayCommands.ScopeKeysAsync(manager, ctx, flags);
        var failures = 0;
        foreach (var key in keys)
        {
            var (octx, payments) = EgypayCommands.InOwner(manager, ctx, key);
            ValidationReport report;
            try
            {
                report = await payments.ValidateRoutingRulesAsync(octx);
            }
            catch (Exception error) when (error is not OperationCanceledException)
            {
                output.Error($"{EgypayCommands.ScopeLabel(key)}: {error.Message}");
                failures++;
                continue;
            }
            string Describe(Diagnostic d) => $"{EgypayCommands.ScopeLabel(key)}: {d.Code} {d.Rule ?? "-"}: {d.Message}";
            foreach (var d in report.Errors)
            {
                output.Error(Describe(d));
            }
            foreach (var d in report.Warnings)
            {
                output.Warn(Describe(d));
            }
            if (report.IsOk)
            {
                output.Line($"{EgypayCommands.ScopeLabel(key)}: ok ({report.Warnings.Count} warnings)");
            }
            else
            {
                failures++;
            }
        }
        return failures > 0 ? 1 : 0;
    }
}

/// <summary>egypay:routing:export prints the rule set that routes exactly as the current route does.</summary>
public sealed class ExportRoutingCommand(EgypayManager manager) : ICommand
{
    public string Name => "egypay:routing:export";

    public string Description => "Print the rule set that routes exactly as the current route does";

    public IReadOnlyList<FlagSpec> Flags => [new("tenant", FlagKind.String)];

    public async Task<int> RunAsync(Ctx ctx, Flags flags, IConsole output)
    {
        var (octx, payments) = EgypayCommands.InOwner(manager, ctx, flags.Text("tenant"));
        var rules = await payments.ExportRoutingRulesAsync(octx);
        output.Line(RoutingAdmin.MarshalIndent(RoutingAdmin.SortedMaps(RulesJson.RuleSetJson(rules))));
        return 0;
    }
}
