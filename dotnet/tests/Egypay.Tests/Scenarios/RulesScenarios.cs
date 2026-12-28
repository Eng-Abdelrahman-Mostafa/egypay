using System.Text;
using System.Text.Json.Nodes;
using Egypay.Db;
using Egypay.Drivers;
using Egypay.Fx;
using Egypay.Gateway;
using Egypay.Http;
using Egypay.Intents;
using Egypay.Routing;
using Egypay.Store;
using Egypay.Testing;
using Egypay.Tests.Conformance;
using Xunit;
using static Egypay.Tests.Scenarios.Helpers;

namespace Egypay.Tests.Scenarios;

/// <summary>Routing rules: S-RULE-001..012 and the routing admin.</summary>
[Collection(ScenarioCollection.Name)]
public sealed class RulesScenarios
{
    /// <summary>twoRules: <c>fake</c> takes Egyptian customers in EGP; <c>intl</c> (a fake that only takes USD) everyone else.</summary>
    internal const string TwoRules = """
        {
          "version": "1",
          "rules": [
            { "id": "egypt", "kind": "route",
              "when": { "all": [ { "attr": "customer.country", "op": "eq", "value": "EG" } ] },
              "then": { "gateways": [ { "gateway": "fake" } ], "currency": "base" } },
            { "id": "world", "kind": "route", "priority": "-1",
              "when": { "all": [ { "attr": "customer.country", "op": "exists" } ] },
              "then": { "gateways": [ { "gateway": "intl", "currency": "USD" } ], "country_sensitive": true } }
          ],
          "default": { "use": "settings_route" }
        }
        """;

    internal static Dictionary<string, string> RulesEnv(Dictionary<string, string>? extra) => MergeEnv(MergeEnv(EgypayTest.Env(), new Dictionary<string, string>
    {
        ["EGYPAY_DRIVERS"] = "intl",
        ["EGYPAY_INTL_DRIVER"] = "fake",
        ["EGYPAY_INTL_SECRET"] = FakeGateway.TestSecret,
        ["EGYPAY_INTL_CURRENCIES"] = "USD",
        ["EGYPAY_FX_RATES"] = "USD:EGP=48.25",
    }), extra ?? []);

    internal static Func<EgypayConfig> RulesArea(Dictionary<string, string>? extra) => () => EgypayConfig.FromEnv(EgypayConfig.MapEnv(RulesEnv(extra)));

    internal static Func<EgypayConfig> WithTwoRules => RulesArea(new Dictionary<string, string> { ["EGYPAY_ROUTING_RULES"] = TwoRules });

    private static CheckoutRequest EgpOrder(long minor) => new(Egp(minor));

    internal static CheckoutRequest CountryOrder(long minor, string country)
    {
        var request = EgpOrder(minor);
        if (country.Length > 0)
        {
            request.Customer.Country = country;
        }
        return request;
    }

    private static void Checkouts(FakeGateway g, int want, string what) => Assert.True(g.Checkouts().Count == want, $"{what}: {g.Checkouts().Count} checkout calls, want {want}");

    internal static (FakeGateway Local, FakeGateway Intl) RulesFakes(Harness h)
    {
        h.Fake = h.Manager.Fake("fake");
        return (h.Fake, h.Manager.Fake("intl"));
    }

    private static GatewayOption? OptionOf(IEnumerable<GatewayOption> options, string gateway) => options.FirstOrDefault(o => o.Gateway == gateway);

    private static Task<HttpResponse> AdminRequestAsync(Harness h, string method, string path, string body, bool admin)
    {
        var request = new HttpRequest(method, path, Encoding.UTF8.GetBytes(body)).WithHeader("content-type", "application/json");
        if (admin)
        {
            request.WithHeader("x-admin", "yes");
        }
        return h.Manager.ServeAsync(request, h.Context);
    }

    private static JsonObject DecodeBody(HttpResponse response) => (JsonObject)JsonNode.Parse(response.Body)!;

    [Fact]
    public async Task SRule001AnEgyptianCustomerPaysLocally()
    {
        await EgypayTest.EnginesAsync(WithTwoRules, async h =>
        {
            var (local, intl) = RulesFakes(h);
            var started = await h.Payments().CheckoutRoutedAsync(CountryOrder(100000, "EG"), null, h.Context);
            var p = started.Payment;
            Assert.Equal("fake", p.Provider);
            Assert.Equal(Egp(100000), p.Amount);
            Assert.Null(p.BaseAmount);
            Assert.Equal("egypt", p.RoutingRule);
            Assert.Equal("EG", started.Intent?.Country);
            Assert.NotNull(started.Intent?.RulesHash);
            Checkouts(local, 1, "fake");
            Checkouts(intl, 0, "intl");
        });
        Report.Scenario("S-RULE-001");
    }

    [Fact]
    public async Task SRule002AForeignCustomerPaysInUsd()
    {
        await EgypayTest.EnginesAsync(WithTwoRules, async h =>
        {
            var (local, _) = RulesFakes(h);
            var payments = h.Payments();
            var p = (await payments.CheckoutRoutedAsync(CountryOrder(100000, "de"), null, h.Context)).Payment;
            // 1000.00 EGP at 48.25 EGP per USD is 20.7253… USD: 20.73, half-up to the cent.
            Assert.Equal("intl", p.Provider);
            Assert.Equal(PipelineHelpers.Usd(2073), p.Amount);
            Assert.Equal(Egp(100000), p.BaseAmount);
            Assert.NotNull(p.FxQuoteId);
            Assert.Equal("world", p.RoutingRule);
            Checkouts(local, 0, "fake");
            Assert.Equal(200, (await h.PostAsync("/egypay/webhooks/intl", FakeGateway.PaidWebhook(p.Reference, p.Amount))).Status);
            Assert.Equal(PaymentStatus.Paid, (await FindAsync(h, p.Reference)).Status);

            // Another foreign order, answered with the intent's EGP amount: a mismatch.
            var other = (await payments.CheckoutRoutedAsync(CountryOrder(50000, "FR"), null, h.Context)).Payment;
            await h.PostAsync("/egypay/webhooks/intl", FakeGateway.PaidWebhook(other.Reference, Egp(50000)));
            Assert.NotEqual(PaymentStatus.Paid, (await FindAsync(h, other.Reference)).Status);
        });
        Report.Scenario("S-RULE-002");
    }

    [Fact]
    public async Task SRule003TheRateStaysLockedOnTheIntent()
    {
        await EgypayTest.EnginesAsync(WithTwoRules, async h =>
        {
            RulesFakes(h);
            var payments = h.Payments();
            var request = CountryOrder(100000, "US");
            request.IdempotencyKey = "order-7";
            var intent = await payments.CreateIntentAsync(request, h.Context);
            var first = OptionOf(await payments.OptionsAsync(intent.Reference, h.Context), "intl");
            Assert.NotNull(first);
            Assert.Equal(2073, first.Total.Minor);
            Assert.Equal(Egp(100000), first.BaseAmount);
            Assert.NotNull(first.Rate);

            // The rate source moves; the intent keeps its quote.
            h.Manager.SetRates(StaticRates.Parse("USD:EGP=50"));
            var again = OptionOf(await payments.OptionsAsync(intent.Reference, h.Context), "intl");
            Assert.Equal(2073, again?.Total.Minor);
            var decision = await payments.DecisionAsync(intent.Reference, h.Context);
            Assert.NotNull(decision);
            Assert.Equal("world", decision.RouteRule);
            Assert.NotNull(decision.Candidate("intl"));
            Assert.NotNull(decision.Candidate("intl")!.Quote);

            // A fresh intent gets the new rate.
            var other = await payments.CreateIntentAsync(CountryOrder(100000, "US"), h.Context);
            var fresh = OptionOf(await payments.OptionsAsync(other.Reference, h.Context), "intl");
            Assert.Equal(2000, fresh?.Total.Minor);
        });
        Report.Scenario("S-RULE-003");
    }

    [Fact]
    public async Task SRule004AnUnknownCountryTakesTheDefaultRoute()
    {
        await EgypayTest.EnginesAsync(WithTwoRules, async h =>
        {
            var (local, intl) = RulesFakes(h);
            var payments = h.Payments();
            var started = await payments.CheckoutRoutedAsync(CountryOrder(100000, ""), null, h.Context);
            Assert.Equal("fake", started.Payment.Provider);
            Assert.Null(started.Payment.RoutingRule);
            Checkouts(local, 1, "fake");
            Checkouts(intl, 0, "intl");
            var decision = await payments.DecisionAsync(started.Intent!.Reference, h.Context);
            Assert.NotNull(decision);
            Assert.Null(decision.Country.Value);
            Assert.All(decision.Steps, step => Assert.False(step.Matched, $"matched step {step.Rule}"));
        });
        Report.Scenario("S-RULE-004");
    }

    [Fact]
    public async Task SRule005ExecuteRefusesAGatewayTheDecisionDoesNotOffer()
    {
        const string rules = """
            { "version": "1", "rules": [
                { "id": "no-intl-for-egypt", "kind": "constrain",
                  "when": { "all": [ { "attr": "customer.country", "op": "eq", "value": "EG" } ] },
                  "then": { "deny": ["intl"] } } ] }
            """;
        await EgypayTest.EnginesAsync(RulesArea(new Dictionary<string, string> { ["EGYPAY_ROUTING_RULES"] = rules }), async h =>
        {
            var (_, intl) = RulesFakes(h);
            var payments = h.Payments();
            var intent = await payments.CreateIntentAsync(CountryOrder(10000, "EG"), h.Context);
            var error = await EgypayTest.RejectionAsync(() => payments.ExecuteAsync(intent.Reference, Selection.Of("intl"), h.Context));
            var e = Assert.IsType<EgypayException>(error);
            Assert.Equal("not_allowed", e.CodeString);
            Assert.Equal(403, e.WebhookStatus);
            Checkouts(intl, 0, "intl");
            var denied = OptionOf(await payments.OptionsAsync(intent.Reference, h.Context), "intl");
            Assert.NotNull(denied);
            Assert.False(denied.Available);
            Assert.Equal("denied_by:no-intl-for-egypt", denied.Reason);
            Assert.Equal("fake", (await payments.ExecuteAsync(intent.Reference, Selection.Of("fake"), h.Context)).Payment.Provider);
        });
        Report.Scenario("S-RULE-005");
    }

    [Fact]
    public async Task SRule006ALockedCentralRuleBeatsTheTenants()
    {
        await EgypayTest.EnginesAsync(RulesArea(null), async h =>
        {
            var (local, intl) = RulesFakes(h);
            var central = RuleSet.Parse("""
                { "version": "1", "rules": [
                    { "id": "sanctions", "kind": "constrain", "locked": true,
                      "when": { "all": [ { "attr": "customer.country", "op": "eq", "value": "US" } ] },
                      "then": { "deny": ["intl"] } },
                    { "id": "world", "kind": "route",
                      "when": { "all": [ { "attr": "customer.country", "op": "exists" } ] },
                      "then": { "gateways": [ { "gateway": "fake" } ] } } ] }
                """);
            // The tenant replaces both: the unlocked route is theirs, the locked rule stays.
            var tenant = RuleSet.Parse("""
                { "version": "1", "rules": [
                    { "id": "sanctions", "enabled": false },
                    { "id": "world", "kind": "route",
                      "when": { "all": [ { "attr": "customer.country", "op": "exists" } ] },
                      "then": { "gateways": [ { "gateway": "intl", "currency": "USD" }, { "gateway": "fake" } ] } } ] }
                """);
            h.Manager.SetRulesSources(new StaticRules().Central(central).Tenant("7", tenant));
            // The tenant's own merchant accounts.
            h.Manager.ResolveCredentialsWith(new Tenancy.CredentialsFunc((_, _, name, config) =>
                Task.FromResult(config.DriverConfigOf(name).Credential("secret", FakeGateway.TestSecret))));
            var payments = h.Payments().Scope(Scope.ForTenant("7"));

            var german = await payments.CheckoutRoutedAsync(CountryOrder(50000, "DE"), null, h.Context);
            Assert.Equal("intl", german.Payment.Provider);
            Assert.Equal("USD", german.Payment.Amount.Currency);
            var american = await payments.CheckoutRoutedAsync(CountryOrder(50000, "US"), null, h.Context);
            Assert.Equal("fake", american.Payment.Provider);
            var decision = await payments.DecisionAsync(american.Intent!.Reference, h.Context);
            Assert.Equal(["sanctions"], decision!.Constraints);
            Assert.Contains(decision.Dropped, c => c.Gateway == "intl" && c.Reason == "denied_by:sanctions");
            Checkouts(intl, 1, "intl");
            Checkouts(local, 1, "fake");
            var report = await payments.ValidateRoutingRulesAsync(h.Context);
            Assert.Contains(report.Warnings, d => d.Code == "locked_override_ignored" && d.Rule == "sanctions");
        });
        Report.Scenario("S-RULE-006");
    }

    [Fact]
    public async Task SRule007AnIntentOpenedBeforeAnyRuleIsDecidedWhenUsed()
    {
        await EgypayTest.EnginesAsync(RulesArea(null), async h =>
        {
            RulesFakes(h);
            var payments = h.Payments();
            var intent = await payments.CreateIntentAsync(CountryOrder(100000, "FR"), h.Context);
            Assert.Null(intent.RulesHash);
            Assert.Null(await payments.DecisionAsync(intent.Reference, h.Context));

            // Rules arrive; the open intent is decided the next time it is used.
            h.Manager.SetRulesSources(new StaticRules().Central(RuleSet.Parse(TwoRules)));
            var option = OptionOf(await payments.OptionsAsync(intent.Reference, h.Context), "intl");
            Assert.True(option?.Available);
            var stored = await payments.IntentAsync(intent.Reference, h.Context);
            Assert.Equal("FR", stored?.Country);
            Assert.NotNull(stored?.RulesHash);
            var started = await payments.ExecuteAsync(intent.Reference, Selection.Of("intl"), h.Context);
            Assert.Equal(PipelineHelpers.Usd(2073), started.Payment.Amount);
        });
        Report.Scenario("S-RULE-007");
    }

    [Fact]
    public async Task SRule008SimulateExplainsWithoutStoring()
    {
        await EgypayTest.EnginesAsync(WithTwoRules, async h =>
        {
            RulesFakes(h);
            var quotes = await h.CountAsync(IntentStore.Quotes);
            var intents = await h.CountAsync(PaymentStore.Intents);
            var decision = await h.Payments().SimulateAsync(new RoutingContext(Egp(100000)).WithCountry("SA"), h.Context);
            Assert.Equal("world", decision.RouteRule);
            var candidate = decision.Candidate("intl");
            Assert.NotNull(candidate);
            Assert.Equal(PipelineHelpers.Usd(2073), candidate.Amount);
            Assert.Null(candidate.Quote);
            Assert.Equal("world", Json.AsString(decision.Trace()["route"]!["rule"]));
            Assert.Equal(quotes, await h.CountAsync(IntentStore.Quotes));
            Assert.Equal(intents, await h.CountAsync(PaymentStore.Intents));
        });
        Report.Scenario("S-RULE-008");
    }

    [Fact]
    public async Task SRule009UnreadableConfiguredRulesFailClosed()
    {
        await EgypayTest.EnginesAsync(RulesArea(new Dictionary<string, string> { ["EGYPAY_ROUTING_RULES"] = "{ not json" }), async h =>
        {
            var (local, intl) = RulesFakes(h);
            await ExpectCodeAsync(() => h.Payments().CheckoutRoutedAsync(CountryOrder(10000, "EG"), null, h.Context), "config");
            Checkouts(local, 0, "fake");
            Checkouts(intl, 0, "intl");
        });
        Report.Scenario("S-RULE-009");
    }

    [Fact]
    public async Task SRule010ABaseCurrencyRefundTakesTheProportionalShare()
    {
        await EgypayTest.EnginesAsync(WithTwoRules, async h =>
        {
            RulesFakes(h);
            var payments = h.Payments();
            var p = (await payments.CheckoutRoutedAsync(CountryOrder(100000, "GB"), null, h.Context)).Payment;
            Assert.Equal(200, (await h.PostAsync("/egypay/webhooks/intl", FakeGateway.PaidWebhook(p.Reference, p.Amount))).Status);
            Assert.Equal(PipelineHelpers.Usd(2073), p.Amount);
            // A third of the order (333.33 EGP) is 6.91 USD of 20.73; the rest takes 13.82.
            var first = await payments.RefundInBaseAsync(p.Reference, Egp(33333), new RefundRequest { Amount = Egp(0) }, h.Context);
            Assert.Equal(691, first.AmountMinor);
            Assert.Equal("USD", first.Currency);
            Assert.Equal(33333, first.BaseAmountMinor);
            var rest = await payments.RefundInBaseAsync(p.Reference, Egp(66667), new RefundRequest { Amount = Egp(0) }, h.Context);
            Assert.Equal(1382, rest.AmountMinor);
            var rows = await h.Db.Table(PaymentStore.Refunds).OrderBy("id").GetAsync();
            Assert.Equal(2, rows.Count);
            Assert.Equal(2073, rows[0].Long("amount_minor") + rows[1].Long("amount_minor"));
            Assert.Equal(33333, rows[0].LongOrNull("base_amount_minor"));
        });
        Report.Scenario("S-RULE-010");
    }

    [Fact]
    public async Task SRule011TheRoutingCommands()
    {
        async Task<(Package Pkg, FreshDatabase Db)> NewAppAsync(Dictionary<string, string> extra)
        {
            var db = await TestDatabases.FreshAsync(Engine.Sqlite);
            var pkg = new Package(new PackageOptions { Env = EgypayConfig.MapEnv(RulesEnv(extra)), Database = db.Db });
            await pkg.MigrateAsync();
            return (pkg, db);
        }
        static async Task SucceedsAsync(Package pkg, string line, params string[] contains)
        {
            var result = await pkg.CommandAsync(line);
            Assert.True(result.ExitCode == 0, result.Output);
            foreach (var text in contains)
            {
                Assert.Contains(text, result.Output, StringComparison.Ordinal);
            }
        }

        var (app, db) = await NewAppAsync(new Dictionary<string, string> { ["EGYPAY_ROUTING_RULES"] = TwoRules });
        await using (db)
        {
            app.Manager.Fake("fake");
            app.Manager.Fake("intl");
            await SucceedsAsync(app, "egypay:routing:simulate --amount 1000.00 --country DE", "rule world", "intl", "20.73 USD");
            await SucceedsAsync(app, "egypay:routing:simulate --amount 1000.00 --country EG --json", "\"route_rule\": \"egypt\"");
            await SucceedsAsync(app, "egypay:routing:validate", "central: ok");
            await SucceedsAsync(app, "egypay:routing:export", "current-route", "listed_then_configured");
        }

        // A rule naming a gateway that doesn't exist fails validation.
        const string broken = """
            {"version": "1", "rules": [{"id": "x", "kind": "route",
                "then": {"gateways": [{"gateway": "nowhere"}]}}]}
            """;
        (app, db) = await NewAppAsync(new Dictionary<string, string> { ["EGYPAY_ROUTING_RULES"] = broken });
        await using (db)
        {
            app.Manager.Fake("fake");
            var result = await app.CommandAsync("egypay:routing:validate");
            Assert.True(result.ExitCode != 0, result.Output);
            Assert.Contains("unknown_gateway", result.Output, StringComparison.Ordinal);
        }
        Report.Scenario("S-RULE-011");
    }

    [Fact]
    public async Task SRule012TheRoutingAdminRoutesAreOptInAndGated()
    {
        const string body = """{"amount": {"minor": "100000", "currency": "EGP"}, "country_signals": {"explicit": "DE"}}""";
        await EgypayTest.EnginesAsync(WithTwoRules, async h =>
        {
            // Off by default.
            var off = await AdminRequestAsync(h, "POST", "/egypay/routing/simulate", """{"amount": {"minor": "100000", "currency": "EGP"}}""", true);
            Assert.Equal(404, off.Status);
        });
        var on = RulesArea(new Dictionary<string, string>
        {
            ["EGYPAY_ROUTING_RULES"] = TwoRules,
            ["EGYPAY_ROUTING_ADMIN_ROUTES"] = "true",
            ["EGYPAY_ROUTING_RULES_TABLE"] = "true",
        });
        await EgypayTest.EnginesAsync(on, async h =>
        {
            RulesFakes(h);
            // On, but no gate: refused.
            Assert.Equal(403, (await AdminRequestAsync(h, "POST", "/egypay/routing/simulate", body, true)).Status);

            h.Manager.SetRoutingAdminGate((request, _) => Task.FromResult(request.Header("x-admin") == "yes" ? "ops" : null));
            Assert.Equal(403, (await AdminRequestAsync(h, "POST", "/egypay/routing/simulate", body, false)).Status);
            var response = await AdminRequestAsync(h, "POST", "/egypay/routing/simulate", body, true);
            Assert.True(response.Status == 200, response.Body);
            var decision = DecodeBody(response);
            Assert.Equal("world", Json.AsString(decision["route_rule"]));
            Assert.Equal("intl", Json.AsString(decision["candidates"]![0]!["gateway"]));

            response = await AdminRequestAsync(h, "GET", "/egypay/routing/rules", "", true);
            Assert.Equal(200, response.Status);
            Assert.Equal(2, ((JsonArray)DecodeBody(response)["rules"]!).Count);

            // A rule with errors is refused and not stored.
            response = await AdminRequestAsync(h, "PUT", "/egypay/routing/rules/promo", """{"kind": "route", "then": {"gateways": [{"gateway": "nowhere"}]}}""", true);
            Assert.True(response.Status == 422, response.Body);
            var errors = (JsonArray)DecodeBody(response)["errors"]!;
            Assert.NotEmpty(errors);
            Assert.Equal("unknown_gateway", Json.AsString(errors[0]!["code"]));
            Assert.Equal(0, await h.CountAsync(IntentStore.RoutingRules));

            // A good one is stored, with the gate's actor, and routes from then on.
            const string vip = """
                {"kind": "route", "priority": "10",
                    "when": {"all": [{"attr": "customer.groups", "op": "intersects", "values": ["vip"]}]},
                    "then": {"gateways": [{"gateway": "fake"}]}}
                """;
            response = await AdminRequestAsync(h, "PUT", "/egypay/routing/rules/vip", vip, true);
            Assert.True(response.Status == 200, $"the vip rule: {response.Body}");
            var actors = await h.Db.Table(IntentStore.RoutingRules).Where("rule_id", "vip").Select("updated_by").GetAsync();
            Assert.Single(actors);
            Assert.Equal("ops", actors[0].TextOrNull("updated_by"));
            var chosen = await h.Payments().SimulateAsync(new RoutingContext(Egp(100000)).WithCountry("DE").WithGroup("vip"), h.Context);
            Assert.Equal("vip", chosen.RouteRule);
            Assert.Equal(200, (await AdminRequestAsync(h, "POST", "/egypay/routing/validate", "", true)).Status);
        });
        Report.Scenario("S-RULE-012");
    }

    [Fact]
    public async Task TheRoutingAdminStoresReplacesListsValidatesExportsAndDeletesRules()
    {
        await EgypayTest.EnginesAsync(RulesArea(new Dictionary<string, string> { ["EGYPAY_ROUTING_RULES_TABLE"] = "true" }), async h =>
        {
            RulesFakes(h);
            var payments = h.Payments();
            var entry = RuleSet.Parse("""
                {"version": "1", "rules": [{"id": "vip", "kind": "route", "priority": "5",
                    "then": {"gateways": [{"gateway": "fake"}]}}]}
                """).Rules[0];
            Assert.True((await payments.PutRoutingRuleAsync(entry, null, "ops", h.Context)).IsOk);
            entry.Rule!.Priority = 7;
            Assert.True((await payments.PutRoutingRuleAsync(entry, null, null, h.Context)).IsOk);
            var rows = await h.Db.Table(IntentStore.RoutingRules).Select("priority", "version", "updated_by").GetAsync();
            Assert.Single(rows);
            Assert.Equal(7, rows[0].Long("priority"));
            Assert.Equal(2, rows[0].Long("version"));
            Assert.Null(rows[0].TextOrNull("updated_by"));
            var merged = await payments.RoutingRulesAsync(h.Context);
            Assert.Equal([("vip", "database", 7L)], merged.Rules.Select(r => (r.Rule.Id, r.Source, r.Rule.Priority)));
            Assert.True((await payments.ValidateRoutingRulesAsync(h.Context)).IsOk);
            var exported = await payments.ExportRoutingRulesAsync(h.Context);
            Assert.Equal("current-route", exported.Rules[0].Rule!.Id);
            Assert.Equal(["fake"], exported.Rules[0].Rule!.Then.Gateways.Select(g => g.Gateway));
            Assert.True(await payments.DeleteRoutingRuleAsync("vip", h.Context));
            Assert.False(await payments.DeleteRoutingRuleAsync("vip", h.Context));
            Assert.Empty((await payments.RoutingRulesAsync(h.Context)).Rules);
        });
    }
}
