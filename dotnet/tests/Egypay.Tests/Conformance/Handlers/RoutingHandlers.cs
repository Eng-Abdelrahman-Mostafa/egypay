using System.Globalization;
using System.Text.Json.Nodes;
using Egypay.Gateway;
using Egypay.Routing;
using static Egypay.Tests.Conformance.Vectors;

namespace Egypay.Tests.Conformance.Handlers;

/// <summary>The routing operations: evaluate, refilter, merge, validate, resolve_country.</summary>
public sealed class RoutingHandlers : IHandlerSet
{
    /// <summary>input.layers, else input.rules as the one central config layer.</summary>
    private static List<RuleLayer> Layers(JsonObject input)
    {
        JsonNode? raw = input.ContainsKey("layers")
            ? input["layers"]
            : new JsonArray(new JsonObject { ["owner"] = "central", ["source"] = "config", ["rules"] = input["rules"]?.DeepClone() });
        if (raw is null)
        {
            return [];
        }
        if (raw is not JsonArray a)
        {
            throw new InvalidOperationException("layers must be an array");
        }
        return a.Select(RuleLayer.FromJson).ToList();
    }

    private static DateTimeOffset NowOf(JsonObject input) =>
        DateTimeOffset.Parse(Str(input, "now"), CultureInfo.InvariantCulture, DateTimeStyles.AssumeUniversal);

    private static bool SameMultiset(JsonArray a, JsonArray b)
    {
        if (a.Count != b.Count)
        {
            return false;
        }
        var ka = a.Select(x => Json.Encode(x)).Order(StringComparer.Ordinal).ToList();
        var kb = b.Select(x => Json.Encode(x)).Order(StringComparer.Ordinal).ToList();
        return ka.SequenceEqual(kb, StringComparer.Ordinal);
    }

    /// <summary>
    /// The decision as the vectors record it. methods appear only for gateways whose expected
    /// candidate has them; constraints, fallback_used, legacy and diagnostics only when the case
    /// pins them; dropped compares as a multiset.
    /// </summary>
    private static JsonObject Summary(Decision decision, JsonObject expected, List<string>? diagnostics)
    {
        var wantsMethods = new HashSet<string>(StringComparer.Ordinal);
        foreach (var c in expected["candidates"] as JsonArray ?? [])
        {
            if (c is JsonObject o && o.ContainsKey("methods") && Json.AsString(o["gateway"]) is { } g)
            {
                wantsMethods.Add(g);
            }
        }
        var candidates = new JsonArray();
        foreach (var c in decision.Candidates)
        {
            var o = new JsonObject
            {
                ["gateway"] = c.Gateway,
                ["role"] = c.RoleWire,
                ["currency"] = c.Currency,
                ["amount"] = c.Amount?.Minor.ToString(CultureInfo.InvariantCulture),
            };
            if (wantsMethods.Contains(c.Gateway))
            {
                o["methods"] = Json.StringArray(c.Methods);
            }
            candidates.Add(o);
        }
        var dropped = Json.Array(decision.Dropped.Select(c => (JsonNode?)new JsonObject { ["gateway"] = c.Gateway, ["reason"] = c.Reason }));
        if (expected["dropped"] is JsonArray want && SameMultiset(dropped, want))
        {
            dropped = (JsonArray)want.DeepClone();
        }
        var got = new JsonObject
        {
            ["route_rule"] = decision.RouteRule,
            ["error"] = decision.Error,
            ["candidates"] = candidates,
            ["dropped"] = dropped,
        };
        if (expected.ContainsKey("constraints"))
        {
            got["constraints"] = Json.StringArray(decision.Constraints);
        }
        if (expected.ContainsKey("fallback_used"))
        {
            got["fallback_used"] = decision.FallbackUsed;
        }
        if (expected.ContainsKey("legacy"))
        {
            got["legacy"] = decision.Legacy;
        }
        if (expected.ContainsKey("diagnostics"))
        {
            got["diagnostics"] = diagnostics is null ? null : Json.StringArray(diagnostics);
        }
        return got;
    }

    private static List<string> Codes(IEnumerable<Diagnostic> list) => list.Select(d => d.Code).ToList();

    private static JsonObject ExpectedOf(VectorCase c) => c.Expected as JsonObject ?? [];

    public void Register(HandlerRegistry r)
    {
        r.Add("routing.evaluate", c =>
        {
            var input = c.Input;
            var (merged, diagnostics) = RuleMerge.Merge(Layers(input));
            var rc = RoutingContext.FromSpec(input["context"]);
            var facts = GatewayFacts.FromJson(input["facts"]);
            var plan = Evaluator.PlanFor(merged, rc, NowOf(input));
            return Summary(Evaluator.Refilter(plan, rc, facts), ExpectedOf(c), Codes(diagnostics));
        });
        r.Add("routing.refilter", c =>
        {
            var input = c.Input;
            var (merged, _) = RuleMerge.Merge(Layers(input));
            var rc = RoutingContext.FromSpec(input["context"]);
            var snapshot = Evaluator.PlanFor(merged, rc, NowOf(input));
            // The snapshot is stored as JSON and read back.
            var stored = Plan.FromJson(Json.Decode(Json.Encode(snapshot.ToJson())));
            var expected = ExpectedOf(c);
            var o = new JsonObject();
            foreach (var (from, to) in new[] { ("facts_at_snapshot", "at_snapshot"), ("facts", "after") })
            {
                var facts = GatewayFacts.FromJson(input[from]);
                o[to] = Summary(Evaluator.Refilter(stored, rc, facts), expected[to] as JsonObject ?? [], null);
            }
            return o;
        });
        r.Add("routing.merge", c =>
        {
            var (merged, diagnostics) = RuleMerge.Merge(Layers(c.Input));
            var expected = ExpectedOf(c);
            var o = new JsonObject();
            if (expected.ContainsKey("order"))
            {
                o["order"] = Json.StringArray(merged.Rules.Select(m => m.Rule.Id));
            }
            if (expected["gateways"] is JsonObject gateways)
            {
                var g = new JsonObject();
                foreach (var (id, _) in gateways)
                {
                    var found = merged.Rules.FirstOrDefault(m => m.Rule.Id == id);
                    g[id] = Json.StringArray(found is null ? [] : found.Rule.Then.Gateways.Select(e => e.Gateway));
                }
                o["gateways"] = g;
            }
            if (expected.ContainsKey("diagnostics"))
            {
                o["diagnostics"] = Json.StringArray(Codes(diagnostics));
            }
            if (expected.ContainsKey("canonical"))
            {
                o["canonical"] = merged.CanonicalJson();
            }
            if (expected.ContainsKey("rules_hash"))
            {
                o["rules_hash"] = merged.Hash();
            }
            return o;
        });
        r.Add("routing.validate", c =>
        {
            var input = c.Input;
            var facts = GatewayFacts.FromJson(input["facts"]);
            var fxAvailable = Json.IsTrue(input["fx_available"]);
            ValidationReport report;
            if (input.ContainsKey("document"))
            {
                report = RuleValidator.ValidateJson(input["document"], facts, fxAvailable);
            }
            else
            {
                var (merged, diagnostics) = RuleMerge.Merge(Layers(input));
                report = RuleValidator.Validate(merged, facts, fxAvailable);
                report.Warnings.AddRange(diagnostics);
            }
            return new JsonObject { ["errors"] = Json.StringArray(report.ErrorCodes()), ["warnings"] = Json.StringArray(report.WarningCodes()) };
        });
        r.Add("routing.resolve_country", c =>
        {
            var input = c.Input;
            var spec = new JsonObject
            {
                ["amount"] = new JsonObject { ["minor"] = "100", ["currency"] = "EGP" },
                ["country_signals"] = input["signals"]?.DeepClone(),
            };
            if (input.ContainsKey("precedence"))
            {
                spec["country_precedence"] = input["precedence"]?.DeepClone();
            }
            var resolution = RoutingContext.FromSpec(spec).ResolveCountry();
            return new JsonObject { ["value"] = resolution.Value, ["source"] = resolution.Source?.Wire(), ["ip_anonymous"] = resolution.IpAnonymous };
        });
    }
}
