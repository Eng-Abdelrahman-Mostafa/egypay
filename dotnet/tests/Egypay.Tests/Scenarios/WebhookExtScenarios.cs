using System.Text.Json.Nodes;
using Egypay.Drivers;
using Egypay.Gateway;
using Egypay.Testing;
using Egypay.Tests.Conformance;
using Egypay.Webhooks;
using Xunit;
using static Egypay.Tests.Scenarios.Helpers;

namespace Egypay.Tests.Scenarios;

/// <summary>Runs queued webhook processing at once, like a synchronous queue.</summary>
internal sealed class SyncWebhookQueue(EgypayManager manager) : IJobDispatcher
{
    public int Queued { get; private set; }

    public async Task DispatchWebhookAsync(Ctx ctx, ProcessWebhook job, string queue)
    {
        Queued++;
        // A failing job leaves its receipt failed for the retry command, as a failed queued job does.
        try
        {
            await job.RunAsync(manager, ctx);
        }
        catch (Exception)
        {
            // left failed
        }
    }
}

[Collection(ScenarioCollection.Name)]
public sealed class WebhookExtScenarios
{
    private const string Hook = "/egypay/webhooks/fake";

    [Fact]
    public async Task SWh005QueuedProcessingAndRetries()
    {
        await EgypayTest.EnginesAsync(EgypayTest.ConfigWith(new Dictionary<string, string> { ["EGYPAY_WEBHOOK_QUEUE"] = "true" }), async h =>
        {
            var queue = new SyncWebhookQueue(h.Manager);
            h.Manager.SetQueue(queue);
            var reference = (await h.CheckoutAsync(4000)).Payment.Reference;
            Assert.Equal(200, (await h.PostAsync(Hook, FakeGateway.PaidWebhook(reference, Egp(4000)))).Status);
            Assert.Equal(PaymentStatus.Paid, (await FindAsync(h, reference)).Status);
            Assert.Equal(1, queue.Queued);

            // A refund event needs an inquiry; the provider is down, so processing fails.
            h.Fake.FailNext(Errors.Http("fake", "connection reset", false, true));
            var refund = FakeGateway.Webhook(FakeGateway.TestSecret, new JsonObject { ["event_id"] = "r-down", ["kind"] = "refund", ["reference"] = reference, ["status"] = "refunded" });
            await h.PostAsync(Hook, refund);
            var last = (await h.ReceiptsAsync())[^1];
            Assert.Equal("failed", last.Status);
            Assert.Equal("r-down", last.EventKey);

            // The retry command picks it up once it's old enough.
            h.Clock.Advance(TimeSpan.FromMinutes(5));
            var result = await h.CommandAsync("egypay:webhooks:retry --older-than 1");
            Assert.True(result.ExitCode == 0, result.Output);
            Assert.Contains("1 retried, 1 processed", result.Output, StringComparison.Ordinal);
            Assert.Equal("processed", (await h.ReceiptsAsync())[^1].Status);
        });
        Report.Scenario("S-WH-005");
    }

    [Fact]
    public async Task SWh007TheStatusRoute()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            var reference = (await h.CheckoutAsync(7000)).Payment.Reference;
            var response = await h.GetAsync("/egypay/transactions/" + reference);
            Assert.Equal(200, response.Status);
            var body = Json.Decode(response.Body)!;
            Assert.Equal("pending", Json.AsString(body["status"]));
            Assert.Equal("70.00", Json.AsString(body["amount"]));
            Assert.Equal("https://fake.egypay.test/checkout/" + reference, Json.AsString(body["link"]));
            Assert.Equal("no-store", response.Header("cache-control"));
            Assert.Equal(404, (await h.GetAsync("/egypay/transactions/pay_missing")).Status);
        });
        await EgypayTest.EnginesAsync(EgypayTest.ConfigWith(new Dictionary<string, string> { ["EGYPAY_STATUS_ROUTE"] = "false" }), async h =>
        {
            var reference = (await h.CheckoutAsync(7000)).Payment.Reference;
            Assert.Equal(404, (await h.GetAsync("/egypay/transactions/" + reference)).Status);
        });
        Report.Scenario("S-WH-007");
    }

    [Fact]
    public async Task SWh008TenantUrlsWithoutTenancyAreNotFound()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            Assert.Null(h.Manager.Tenancy);
            var reference = (await h.CheckoutAsync(1000)).Payment.Reference;
            Assert.Equal(404, (await h.PostAsync("/egypay/webhooks/fake/acme", FakeGateway.PaidWebhook(reference, Egp(1000)))).Status);
            Assert.Equal(PaymentStatus.Pending, (await FindAsync(h, reference)).Status);
        });
        Report.Scenario("S-WH-008");
    }

    [Fact]
    public async Task SWh009DriversAndReconcileCommands()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            var result = await h.CommandAsync("egypay:drivers");
            Assert.Equal(0, result.ExitCode);
            Assert.Contains("fake", result.Output, StringComparison.Ordinal);
            Assert.Contains("paymob", result.Output, StringComparison.Ordinal);
            var reference = (await h.CheckoutAsync(8000)).Payment.Reference;
            h.Fake.SetStatus(reference, PaymentStatus.Paid);
            h.Clock.Advance(TimeSpan.FromMinutes(30));
            result = await h.CommandAsync("egypay:reconcile");
            Assert.True(result.ExitCode == 0, result.Output);
            Assert.Contains("1 checked, 1 changed", result.Output, StringComparison.Ordinal);
            Assert.Equal(PaymentStatus.Paid, (await FindAsync(h, reference)).Status);
            result = await h.CommandAsync("egypay:reconcile");
            Assert.True(result.ExitCode == 0, result.Output);
            Assert.Contains("0 checked", result.Output, StringComparison.Ordinal);
        });
        Report.Scenario("S-WH-009");
    }

    [Fact]
    public async Task SConc006TheSingleCallbackIdentifiesTheGatewayBySignature()
    {
        var config = EgypayTest.ConfigWith(new Dictionary<string, string>
        {
            ["EGYPAY_DRIVERS"] = "backup",
            ["EGYPAY_BACKUP_DRIVER"] = "fake",
            ["EGYPAY_BACKUP_SECRET"] = "backup-secret",
            ["EGYPAY_CALLBACK_GATEWAYS"] = "fake,backup",
        });
        await EgypayTest.EnginesAsync(config, async h =>
        {
            h.Manager.Fake("backup");
            var payments = h.Payments();
            var reference = (await payments.CheckoutAsync("backup", new CheckoutRequest(Egp(17000)), h.Context)).Payment.Reference;
            JsonObject Body() => new() { ["reference"] = reference, ["status"] = "paid", ["amount_minor"] = 17000, ["currency"] = "EGP" };

            // Signed with the primary's secret: it verifies as `fake`, which doesn't own the payment.
            Assert.Equal(200, (await payments.HandleAnyWebhookAsync(FakeGateway.Webhook(FakeGateway.TestSecret, Body()), h.Context)).Status);
            Assert.Equal(PaymentStatus.Pending, (await FindAsync(h, reference)).Status);
            Assert.Equal(401, (await payments.HandleAnyWebhookAsync(FakeGateway.Webhook("nobody", Body()), h.Context)).Status);
            Assert.Equal(200, (await payments.HandleAnyWebhookAsync(FakeGateway.Webhook("backup-secret", Body()), h.Context)).Status);
            Assert.Equal(PaymentStatus.Paid, (await FindAsync(h, reference)).Status);
        });
        Report.Scenario("S-CONC-006");
    }
}
