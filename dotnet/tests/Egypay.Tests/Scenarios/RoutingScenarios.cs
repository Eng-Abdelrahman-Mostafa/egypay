using System.Text.Json.Nodes;
using Egypay.Drivers;
using Egypay.Events;
using Egypay.Fees;
using Egypay.Gateway;
using Egypay.Intents;
using Egypay.Payments;
using Egypay.Routing;
using Egypay.Migrations;
using Egypay.Settings;
using Egypay.Store;
using Egypay.Tenancy;
using Egypay.Testing;
using Egypay.Tests.Conformance;
using Xunit;
using static Egypay.Tests.Scenarios.Helpers;

namespace Egypay.Tests.Scenarios;

/// <summary>The routed checkout, failover and the gateway picker (S-ROUTE-007 is in the webhook scenarios).</summary>
[Collection(ScenarioCollection.Name)]
public sealed class RoutingScenarios
{
    private static Func<EgypayConfig> RoutingWith(Dictionary<string, string> extra) =>
        () => EgypayConfig.FromEnv(EgypayConfig.MapEnv(MergeEnv(WebhookScenarios.RoutingEnv(), extra)));

    private static (FakeGateway Primary, FakeGateway Backup, FakeGateway Spare) RoutingFakes(Harness h)
    {
        h.Fake = h.Manager.Fake("fake");
        return (h.Fake, h.Manager.Fake("backup"), h.Manager.Fake("spare"));
    }

    private static CheckoutRequest EgpOrder(long minor) => new(Egp(minor));

    private static CheckoutRequest Keyed(CheckoutRequest request, string key)
    {
        request.IdempotencyKey = key;
        return request;
    }

    private static void Checkouts(FakeGateway g, int want, string what) => Assert.True(g.Checkouts().Count == want, $"{what}: {g.Checkouts().Count} checkout calls, want {want}");

    [Fact]
    public async Task SRoute001ThePrimaryTakesThePayment()
    {
        await EgypayTest.EnginesAsync(WebhookScenarios.RoutingArea, async h =>
        {
            var (primary, backup, _) = RoutingFakes(h);
            var started = await h.Payments().CheckoutRoutedAsync(EgpOrder(10000), null, h.Context);
            Assert.Equal("fake", started.Payment.Provider);
            Assert.Empty(started.Skipped);
            Assert.NotNull(started.Intent);
            Checkouts(primary, 1, "fake");
            Checkouts(backup, 0, "backup");
        });
        Report.Scenario("S-ROUTE-001");
    }

    [Fact]
    public async Task SRoute002ARefusedConnectionFailsOver()
    {
        await EgypayTest.EnginesAsync(WebhookScenarios.RoutingArea, async h =>
        {
            var (primary, backup, spare) = RoutingFakes(h);
            primary.FailCheckouts(Errors.ConnectionRefused("fake"));
            var payments = h.Payments();
            var started = await payments.CheckoutRoutedAsync(EgpOrder(10000), null, h.Context);
            Assert.Equal("backup", started.Payment.Provider);
            Assert.Single(started.Skipped);
            Assert.Equal("fake", started.Skipped[0].Gateway);
            Assert.NotNull(started.Skipped[0].Reference);
            // The refused attempt is stored as failed: the provider never saw it.
            Assert.Equal(PaymentStatus.Failed, (await FindAsync(h, started.Skipped[0].Reference!)).Status);
            Checkouts(backup, 1, "backup");
            Checkouts(spare, 0, "spare");
            Assert.Equal(2, (await payments.AttemptsAsync(started.Intent!.Reference, h.Context)).Count);
        });
        Report.Scenario("S-ROUTE-002");
    }

    [Fact]
    public async Task SRoute003OnlyCertainRefusalsFailOver()
    {
        await EgypayTest.EnginesAsync(WebhookScenarios.RoutingArea, async h =>
        {
            var (primary, backup, _) = RoutingFakes(h);
            var payments = h.Payments();

            // A 4xx refusal proves the provider holds nothing.
            primary.FailCheckouts(Errors.Provider("fake", 422, "", "merchant disabled"));
            Assert.Equal("backup", (await payments.CheckoutRoutedAsync(EgpOrder(5000), null, h.Context)).Payment.Provider);

            // A timeout may hide a payment the provider created: routing stops.
            primary.FailCheckouts(Errors.TimedOut("fake"));
            var error = await EgypayTest.RejectionAsync(() => payments.CheckoutRoutedAsync(EgpOrder(6000), null, h.Context));
            var e = Assert.IsType<EgypayException>(error);
            Assert.Equal("http", e.CodeString);
            Assert.True(e.Timeout, "expected a timeout");
            Checkouts(backup, 1, "backup after a timeout");

            // So does a server error.
            primary.FailCheckouts(Errors.Provider("fake", 503, "", "unavailable"));
            await ExpectCodeAsync(() => payments.CheckoutRoutedAsync(EgpOrder(7000), null, h.Context), "provider");
            Checkouts(backup, 1, "backup after a 503");
        });
        Report.Scenario("S-ROUTE-003");
    }

    [Fact]
    public async Task SRoute004ARetryAfterAnUnknownOutcome()
    {
        await EgypayTest.EnginesAsync(WebhookScenarios.RoutingArea, async h =>
        {
            var (primary, backup, _) = RoutingFakes(h);
            primary.FailCheckouts(Errors.TimedOut("fake"));
            var payments = h.Payments();
            CheckoutRequest Request() => Keyed(EgpOrder(8000), "order-80");
            Assert.NotNull(await EgypayTest.RejectionAsync(() => payments.CheckoutRoutedAsync(Request(), null, h.Context)));
            primary.ClearCheckoutFailures();

            // Same key again: the first attempt may still be paid at the provider.
            await ExpectCodeAsync(() => payments.CheckoutRoutedAsync(Request(), null, h.Context), "invalid_state");
            Checkouts(backup, 0, "backup");
            Checkouts(primary, 0, "fake");

            // Once reconciliation learns the provider never took it, a new attempt may start.
            var intent = await payments.CreateIntentAsync(Request(), h.Context);
            var stuck = (await payments.AttemptsAsync(intent.Reference, h.Context))[0].Reference;
            primary.SetStatus(stuck, PaymentStatus.Failed);
            await payments.SyncAsync(stuck, h.Context);
            var retried = await payments.CheckoutRoutedAsync(Request(), null, h.Context);
            Assert.False(retried.Replayed);
            Assert.Equal("fake", retried.Payment.Provider);
        });
        Report.Scenario("S-ROUTE-004");
    }

    [Fact]
    public async Task SRoute005ARepeatedRoutedCheckoutReturnsTheOpenAttempt()
    {
        await EgypayTest.EnginesAsync(WebhookScenarios.RoutingArea, async h =>
        {
            var (primary, _, _) = RoutingFakes(h);
            var payments = h.Payments();
            var first = await payments.CheckoutRoutedAsync(Keyed(EgpOrder(9000), "order-90"), null, h.Context);
            var again = await payments.CheckoutRoutedAsync(Keyed(EgpOrder(9000), "order-90"), null, h.Context);
            Assert.True(again.Replayed);
            Assert.Equal(first.Payment.Reference, again.Payment.Reference);
            Checkouts(primary, 1, "fake");
            await ExpectCodeAsync(() => payments.CheckoutRoutedAsync(Keyed(EgpOrder(9100), "order-90"), null, h.Context), "idempotency_conflict");
        });
        Report.Scenario("S-ROUTE-005");
    }

    [Fact]
    public async Task SRoute006UnavailableGatewaysAreSkipped()
    {
        var config = RoutingWith(new Dictionary<string, string> { ["EGYPAY_FAKE_ENABLED"] = "false", ["EGYPAY_BACKUP_MAX_MINOR"] = "10000" });
        await EgypayTest.EnginesAsync(config, async h =>
        {
            var (primary, backup, spare) = RoutingFakes(h);
            var payments = h.Payments();
            var started = await payments.CheckoutRoutedAsync(EgpOrder(15000), null, h.Context);
            Assert.Equal("spare", started.Payment.Provider);
            Assert.Equal(["fake", "backup"], started.Skipped.Select(s => s.Gateway));
            Checkouts(primary, 0, "fake");
            Checkouts(backup, 0, "backup");
            Checkouts(spare, 1, "spare");

            await ExpectCodeAsync(() => payments.CheckoutAsync("fake", EgpOrder(1000), h.Context), "unavailable");

            // An explicit route wins over the configured one.
            started = await payments.CheckoutRoutedAsync(EgpOrder(2000), Route.Of("backup"), h.Context);
            Assert.Equal("backup", started.Payment.Provider);
        });
        Report.Scenario("S-ROUTE-006");
    }

    [Fact]
    public async Task SRoute008TheCircuitOpensAndRoutingMovesOn()
    {
        await EgypayTest.EnginesAsync(RoutingWith(new Dictionary<string, string> { ["EGYPAY_CIRCUIT_THRESHOLD"] = "2" }), async h =>
        {
            var (primary, backup, _) = RoutingFakes(h);
            primary.FailCheckouts(Errors.ConnectionRefused("fake"));
            var payments = h.Payments();
            for (var i = 0; i < 2; i++)
            {
                var s = await payments.CheckoutRoutedAsync(EgpOrder(1000), null, h.Context);
                Assert.NotEmpty(s.Skipped);
                Assert.NotNull(s.Skipped[0].Reference);
            }
            // Open: the primary isn't tried at all now (no attempt is stored for it).
            var started = await payments.CheckoutRoutedAsync(EgpOrder(1000), null, h.Context);
            Assert.Equal("backup", started.Payment.Provider);
            Assert.Contains("circuit", started.Skipped[0].Reason, StringComparison.Ordinal);
            Assert.Null(started.Skipped[0].Reference);
            Checkouts(backup, 3, "backup");
        });
        Report.Scenario("S-ROUTE-008");
    }

    [Fact]
    public async Task SRoute009ThePickerListsGatewaysAndMethods()
    {
        await EgypayTest.EnginesAsync(RoutingWith(new Dictionary<string, string> { ["EGYPAY_SPARE_ENABLED"] = "false" }), async h =>
        {
            RoutingFakes(h);
            h.Manager.SetFees(new FeeSchedule()
                .Surcharge(FeeRule.Fixed(500).ForProvider("backup").ForMethod("card"))
                .Gateway(FeeRule.PercentBps(200).Named("card processing")));
            var payments = h.Payments();
            var intent = await payments.CreateIntentAsync(EgpOrder(20000), h.Context);
            var options = await payments.OptionsAsync(intent.Reference, h.Context);
            GatewayOption? cardOption = null;
            GatewayOption? spare = null;
            foreach (var o in options)
            {
                if (o.Gateway == "backup" && o.Method == "card")
                {
                    cardOption = o;
                }
                if (o.Gateway == "spare" && spare is null)
                {
                    spare = o;
                }
                Assert.False(o.Gateway is "paymob" or "kashier", $"unconfigured gateway {o.Gateway} listed");
            }
            Assert.NotNull(cardOption);
            Assert.True(cardOption.Available);
            Assert.Equal("Backup cards", cardOption.Label);
            Assert.Equal("backup", cardOption.Logo);
            Assert.Equal(Egp(500), cardOption.Surcharge);
            Assert.Equal(Egp(20500), cardOption.Total);
            Assert.Equal(["card processing"], cardOption.Fees.Rules);
            Assert.NotNull(spare);
            Assert.False(spare.Available);
            Assert.Contains("disabled", spare.Reason, StringComparison.Ordinal);

            var choice = Selection.Of("backup").WithMethod(PaymentMethod.Card);
            var started = await payments.ExecuteAsync(intent.Reference, choice, h.Context);
            Assert.Equal("backup", started.Payment.Provider);
            Assert.Equal(Egp(20500), started.Payment.Amount);
            var again = await payments.ExecuteAsync(intent.Reference, choice, h.Context);
            Assert.True(again.Replayed);
            Assert.Equal(started.Payment.Reference, again.Payment.Reference);
        });
        Report.Scenario("S-ROUTE-009");
    }

    [Fact]
    public async Task SRoute010ASecondPaidAttemptIsFlagged()
    {
        await EgypayTest.EnginesAsync(WebhookScenarios.RoutingArea, async h =>
        {
            RoutingFakes(h);
            var payments = h.Payments();
            var intent = await payments.CreateIntentAsync(EgpOrder(30000), h.Context);
            var first = await payments.ExecuteAsync(intent.Reference, Selection.Of("fake"), h.Context);
            var second = await payments.ExecuteAsync(intent.Reference, Selection.Of("backup"), h.Context);
            foreach (var attempt in new[] { first, second })
            {
                var webhook = FakeGateway.PaidWebhook(attempt.Payment.Reference, Egp(30000));
                Assert.Equal(200, (await h.PostAsync("/egypay/webhooks/" + attempt.Payment.Provider, webhook)).Status);
            }
            var paid = await payments.IntentAsync(intent.Reference, h.Context);
            Assert.Equal("paid", paid!.Status);
            Assert.Equal(first.Payment.Id, paid.PaidTransactionId);
            var p = await FindAsync(h, second.Payment.Reference);
            Assert.Equal(PaymentStatus.Paid, p.Status);
            Assert.True(p.NeedsReview);
            Assert.Equal(2, h.Events.Count<PaymentSucceeded>());
            Assert.Equal(1, h.Events.Count<PaymentNeedsReview>());
            await ExpectCodeAsync(() => payments.ExecuteAsync(intent.Reference, Selection.Of("spare"), h.Context), "invalid_state");
        });
        Report.Scenario("S-ROUTE-010");
    }

    [Fact]
    public async Task SConc009TwoPaidAttemptsOfOneIntentPayItOnce()
    {
        await EgypayTest.EnginesAsync(WebhookScenarios.RoutingArea, async h =>
        {
            RoutingFakes(h);
            var payments = h.Payments();
            var intent = await payments.CreateIntentAsync(EgpOrder(7000), h.Context);
            var first = await payments.ExecuteAsync(intent.Reference, Selection.Of("fake"), h.Context);
            var second = await payments.ExecuteAsync(intent.Reference, Selection.Of("backup"), h.Context);
            StartedPayment[] attempts = [first, second];
            var statuses = new int[PipelineHelpers.RaceTasks];
            await ParallelAsync(PipelineHelpers.RaceTasks, async i =>
            {
                var attempt = attempts[i % 2];
                var webhook = FakeGateway.PaidWebhook(attempt.Payment.Reference, Egp(7000));
                statuses[i] = (await h.Payments().HandleWebhookAsync(attempt.Payment.Provider, webhook, h.Context)).Status;
            });
            Assert.All(statuses, s => Assert.Equal(200, s));

            var stored = await payments.AttemptsAsync(intent.Reference, h.Context);
            Assert.Equal(2, stored.Count);
            var paid = await payments.IntentAsync(intent.Reference, h.Context);
            Assert.Equal("paid", paid!.Status);
            Assert.NotNull(paid.PaidTransactionId);
            var flagged = new List<long>();
            foreach (var attempt in stored)
            {
                Assert.Equal(PaymentStatus.Paid, attempt.Status);
                if (attempt.NeedsReview)
                {
                    flagged.Add(attempt.Id);
                }
            }
            Assert.Single(flagged);
            Assert.NotEqual(paid.PaidTransactionId, flagged[0]);
        });
        Report.Scenario("S-CONC-009");
    }

    [Fact]
    public async Task SSet002TheRoutingOrderIsASettingPerOwner()
    {
        static EgypayConfig SettingsConfig() => EgypayTest.Config(new Dictionary<string, string>
        {
            ["EGYPAY_DRIVERS"] = "backup",
            ["EGYPAY_BACKUP_DRIVER"] = "fake",
            ["EGYPAY_BACKUP_SECRET"] = FakeGateway.TestSecret,
            ["EGYPAY_ROUTE"] = "fake,backup",
        });
        await EgypayTest.EnginesAsync(SettingsConfig, async h =>
        {
            h.Manager.Fake("fake");
            h.Manager.Fake("backup");
            // The tenant's own accounts for both gateways (its tenant data).
            var accounts = new JsonObject
            {
                ["drivers"] = new JsonObject
                {
                    ["fake"] = new JsonObject { ["secret"] = FakeGateway.TestSecret },
                    ["backup"] = new JsonObject { ["secret"] = FakeGateway.TestSecret },
                },
            };
            h.Manager.SetTenancy(new StaticTenants(new Dictionary<string, JsonObject?> { ["acme"] = accounts }));
            await Migrator.MigrateAsync(h.Db, EgypayMigrations.SettingsTable());
            var provider = new DatabaseSettings();
            h.Manager.SetSettingsProviders(provider);
            var ctx = h.DbContext();
            await provider.PutAsync(ctx, "acme", "egypay", "route", new JsonArray("backup", "fake"));
            // The central application caps the primary for everyone (a locked value).
            await provider.PutAsync(ctx, Owners.Central, "egypay", "gateways", new JsonObject { ["fake"] = new JsonObject { ["max_minor"] = 5000 } }, true);
            Assert.NotEmpty(await provider.LoadAsync(ctx, "acme", "egypay"));

            var central = h.Payments().Scope(Scope.Central);
            Assert.Equal("fake", (await central.CheckoutRoutedAsync(EgpOrder(1000), null, h.Context)).Payment.Provider);
            var theirs = central.Scope(Scope.ForTenant("acme"));
            var p = (await theirs.CheckoutRoutedAsync(EgpOrder(1000), null, h.Context)).Payment;
            Assert.Equal("backup", p.Provider);
            Assert.Equal("acme", p.TenantId);
            // Over the central cap: the primary is skipped.
            Assert.Equal("backup", (await central.CheckoutRoutedAsync(EgpOrder(6000), null, h.Context)).Payment.Provider);
        });
        Report.Scenario("S-SET-002");
    }
}
