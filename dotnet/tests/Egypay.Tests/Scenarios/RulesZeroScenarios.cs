using System.Text.Json.Nodes;
using Egypay.Drivers;
using Egypay.Fees;
using Egypay.Gateway;
using Egypay.Intents;
using Egypay.Payments;
using Egypay.Testing;
using Egypay.Tests.Conformance;
using Xunit;
using static Egypay.Tests.Scenarios.Helpers;

namespace Egypay.Tests.Scenarios;

/// <summary>S-RULE-013: with no rules, routing is exactly 0.2's.</summary>
[Collection(ScenarioCollection.Name)]
public sealed class RulesZeroScenarios
{
    /// <summary>The record of the 0.2 routing code (before routing rules existed), shared with the Rust test that wrote it.</summary>
    private static string ZeroRulesPin => Path.Combine(Vectors.Repo, "rust", "tests", "fixtures", "zero_rules_0_2.json");

    private static EgypayConfig ZeroRulesArea() => EgypayConfig.FromEnv(EgypayConfig.MapEnv(MergeEnv(EgypayTest.Env(), new Dictionary<string, string>
    {
        ["EGYPAY_DRIVERS"] = "backup,spare,extra",
        ["EGYPAY_BACKUP_DRIVER"] = "fake",
        ["EGYPAY_BACKUP_SECRET"] = FakeGateway.TestSecret,
        ["EGYPAY_BACKUP_LABEL"] = "Backup cards",
        ["EGYPAY_BACKUP_MAX_MINOR"] = "30000",
        ["EGYPAY_SPARE_DRIVER"] = "fake",
        ["EGYPAY_SPARE_SECRET"] = FakeGateway.TestSecret,
        ["EGYPAY_SPARE_ENABLED"] = "false",
        ["EGYPAY_EXTRA_DRIVER"] = "fake",
        ["EGYPAY_EXTRA_SECRET"] = FakeGateway.TestSecret,
        ["EGYPAY_EXTRA_METHODS"] = "card",
        ["EGYPAY_ROUTE"] = "fake,backup",
    })));

    private static readonly string[] OptionKeys =
    [
        "gateway", "driver", "label", "logo", "method", "total", "surcharge", "fees", "min", "max", "available", "reason",
        "provider_method", "provider_charge", "provider_label",
    ];

    private static JsonObject OptionRecord(GatewayOption o)
    {
        var all = o.ToJson();
        var record = new JsonObject();
        foreach (var key in OptionKeys)
        {
            record[key] = all[key]?.DeepClone();
        }
        return record;
    }

    private static async Task<JsonObject> StartedRecordAsync(Func<Task<StartedPayment>> start)
    {
        StartedPayment started;
        try
        {
            started = await start();
        }
        catch (EgypayException error)
        {
            return new JsonObject { ["error"] = error.Message };
        }
        return new JsonObject
        {
            ["provider"] = started.Payment.Provider,
            ["amount"] = started.Payment.Amount.ToJsonNumber(),
            ["method"] = started.Payment.Method?.ToJson(),
            ["replayed"] = started.Replayed,
            ["skipped"] = Json.Array(started.Skipped.Select(s => (JsonNode?)new JsonObject
            {
                ["gateway"] = s.Gateway,
                ["reason"] = s.Reason,
                ["stored"] = s.Reference is not null,
            })),
        };
    }

    [Fact]
    public async Task SRule013ZeroRulesReproduce02()
    {
        var expected = (JsonObject)JsonNode.Parse(File.ReadAllText(ZeroRulesPin))!;
        await EgypayTest.EnginesAsync(ZeroRulesArea, async h =>
        {
            h.Fake = h.Manager.Fake("fake");
            var primary = h.Fake;
            foreach (var name in new[] { "backup", "spare", "extra" })
            {
                h.Manager.Fake(name);
            }
            h.Manager.SetFees(new FeeSchedule()
                .Surcharge(FeeRule.Fixed(500).ForProvider("backup").ForMethod("card"))
                .Gateway(FeeRule.PercentBps(200).Named("card processing")));
            var payments = h.Payments();
            var record = new JsonObject();

            async Task<JsonArray> Picker(Money amount)
            {
                var intent = await payments.CreateIntentAsync(new CheckoutRequest(amount), h.Context);
                return Json.Array((await payments.OptionsAsync(intent.Reference, h.Context)).Select(o => (JsonNode?)OptionRecord(o)));
            }
            record["picker_200"] = await Picker(Egp(20000));
            record["picker_500"] = await Picker(Egp(50000));
            record["picker_usd"] = await Picker(PipelineHelpers.Usd(1000));

            Task<JsonObject> Routed(Money amount) => StartedRecordAsync(() => payments.CheckoutRoutedAsync(new CheckoutRequest(amount), null, h.Context));
            record["routed"] = await Routed(Egp(10000));
            record["routed_usd"] = await Routed(PipelineHelpers.Usd(1000));
            primary.FailCheckouts(Errors.ConnectionRefused("fake"));
            record["routed_failover"] = await Routed(Egp(12000));
            record["routed_over_max"] = await Routed(Egp(40000));

            Selection[] choices =
            [
                Selection.Of("backup").WithMethod(PaymentMethod.Card),
                Selection.Of("extra"),
                Selection.Of("extra").WithMethod(PaymentMethod.Card),
                Selection.Of("spare"),
                Selection.Of("paymob"),
                Selection.Of("nope"),
            ];
            var executed = new JsonArray();
            foreach (var choice in choices)
            {
                var intent = await payments.CreateIntentAsync(new CheckoutRequest(Egp(20000)), h.Context);
                executed.Add(await StartedRecordAsync(() => payments.ExecuteAsync(intent.Reference, choice, h.Context)));
            }
            record["execute"] = executed;

            var actual = (JsonObject)JsonNode.Parse(Json.Encode(record))!;
            foreach (var (key, want) in expected)
            {
                Assert.True(JsonNode.DeepEquals(want, actual[key]), $"{key} differs from 0.2:\nwant {want?.ToJsonString()}\ngot  {actual[key]?.ToJsonString()}");
            }
            Assert.Equal(expected.Count, actual.Count);
        });
        Report.Scenario("S-RULE-013");
    }
}
