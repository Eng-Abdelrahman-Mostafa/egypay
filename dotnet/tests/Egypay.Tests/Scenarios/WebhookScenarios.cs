using System.Text;
using System.Text.Json.Nodes;
using Egypay.Drivers;
using Egypay.Events;
using Egypay.Gateway;
using Egypay.Store;
using Egypay.Testing;
using Egypay.Tests.Conformance;
using Xunit;
using static Egypay.Tests.Scenarios.Helpers;

namespace Egypay.Tests.Scenarios;

[Collection(ScenarioCollection.Name)]
public sealed class WebhookScenarios
{
    private const string Hook = "/egypay/webhooks/fake";

    /// <summary>The routing area setup: fake (default), backup and spare, all on the fake driver with the test secret, routed in that order.</summary>
    internal static Dictionary<string, string> RoutingEnv() => MergeEnv(EgypayTest.Env(), new Dictionary<string, string>
    {
        ["EGYPAY_DRIVERS"] = "backup,spare",
        ["EGYPAY_BACKUP_DRIVER"] = "fake",
        ["EGYPAY_BACKUP_SECRET"] = FakeGateway.TestSecret,
        ["EGYPAY_BACKUP_LABEL"] = "Backup cards",
        ["EGYPAY_BACKUP_LOGO"] = "backup",
        ["EGYPAY_SPARE_DRIVER"] = "fake",
        ["EGYPAY_SPARE_SECRET"] = FakeGateway.TestSecret,
        ["EGYPAY_ROUTE"] = "fake,backup,spare",
    });

    internal static EgypayConfig RoutingArea() => EgypayConfig.FromEnv(EgypayConfig.MapEnv(RoutingEnv()));

    [Fact]
    public async Task SWh001ASignedWebhookSettlesOnce()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            var reference = (await h.CheckoutAsync(25000)).Payment.Reference;
            var hook = FakeGateway.PaidWebhook(reference, Egp(25000));
            Assert.Equal(200, (await h.PostAsync(Hook, hook)).Status);
            Assert.Equal(PaymentStatus.Paid, (await FindAsync(h, reference)).Status);
            Assert.Equal(1, h.Events.Count<PaymentSucceeded>());
            Assert.Equal(200, (await h.PostAsync(Hook, hook)).Status);
            Assert.Equal(1, h.Events.Count<PaymentSucceeded>());
            Assert.Contains(h.Events.Of<WebhookReceived>(), e => e.Duplicate);
            var receipts = await h.ReceiptsAsync();
            Assert.Single(receipts);
            Assert.Equal("processed", receipts[0].Status);
            Assert.Equal(1, receipts[0].Attempts);
            Assert.Equal(200, (await h.SendAsync("GET", Hook, hook)).Status);
        });
        Report.Scenario("S-WH-001");
    }

    [Fact]
    public async Task SWh002ForgedWebhooksAreRefused()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            var reference = (await h.CheckoutAsync(10000)).Payment.Reference;
            var payload = new JsonObject
            {
                ["event_id"] = "evt_" + reference + "_paid",
                ["reference"] = reference,
                ["transaction_id"] = "txn_" + reference,
                ["status"] = "paid",
                ["amount_minor"] = 10000,
                ["currency"] = "EGP",
            };
            var unsigned = IncomingRequest.Post(Json.Encode(payload)).WithHeader("content-type", "application/json");
            Assert.Equal(401, (await h.PostAsync(Hook, unsigned)).Status);
            Assert.Equal(401, (await h.PostAsync(Hook, FakeGateway.Webhook("another-secret", payload))).Status);
            var tampered = FakeGateway.Webhook(FakeGateway.TestSecret, payload);
            payload["amount_minor"] = 1;
            tampered.Body = Encoding.UTF8.GetBytes(Json.Encode(payload));
            Assert.Equal(401, (await h.PostAsync(Hook, tampered)).Status);
            var valid = FakeGateway.PaidWebhook(reference, Egp(10000));
            Assert.Equal(404, (await h.PostAsync("/egypay/webhooks/nope", valid)).Status);
            Assert.Equal(401, (await h.PostAsync("/egypay/webhooks/paymob", valid)).Status);

            Assert.Equal(PaymentStatus.Pending, (await FindAsync(h, reference)).Status);
            Assert.Equal(0, await h.CountAsync(PaymentStore.Receipts));
            var rejected = h.Events.Of<WebhookRejected>();
            Assert.Equal(5, rejected.Count);
            Assert.Contains(rejected, r => r.Reason == "invalid signature" && r.Status == 401);
            Assert.Equal(0, h.Events.Count<PaymentSucceeded>());
        });
        Report.Scenario("S-WH-002");
    }

    [Fact]
    public async Task SWh003AmountsMustMatch()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            var reference = (await h.CheckoutAsync(30000)).Payment.Reference;
            Assert.Equal(200, (await h.PostAsync(Hook, FakeGateway.PaidWebhook(reference, Egp(300)))).Status);
            Assert.Equal(PaymentStatus.Pending, (await FindAsync(h, reference)).Status);
            Assert.Equal(1, h.Events.Count<AmountMismatch>());
            var noAmount = FakeGateway.Webhook(FakeGateway.TestSecret, new JsonObject { ["event_id"] = "evt_no_amount", ["reference"] = reference, ["status"] = "paid" });
            Assert.Equal(200, (await h.PostAsync(Hook, noAmount)).Status);
            Assert.Equal(PaymentStatus.Pending, (await FindAsync(h, reference)).Status);
            var mismatches = h.Events.Of<AmountMismatch>();
            Assert.Equal(2, mismatches.Count);
            Assert.Null(mismatches[1].Received);
            Assert.Equal(200, (await h.PostAsync(Hook, FakeGateway.PaidWebhook("pay_unknown", Egp(100)))).Status);
            Assert.Contains(await h.ReceiptsAsync(), r => r.Status == "ignored" && r.EventKey == "evt_pay_unknown_paid");
        });
        Report.Scenario("S-WH-003");
    }

    [Fact]
    public async Task SWh004RefundWebhooksTakeTheProviderTotal()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            var reference = (await h.CheckoutAsync(10000)).Payment.Reference;
            Assert.Equal(200, (await h.PostAsync(Hook, FakeGateway.PaidWebhook(reference, Egp(10000)))).Status);
            await h.Payments().RefundAsync(reference, RefundOf(3000, ""), h.Context);
            var refund = FakeGateway.Webhook(FakeGateway.TestSecret, new JsonObject
            {
                ["event_id"] = "r1",
                ["kind"] = "refund",
                ["reference"] = reference,
                ["status"] = "refunded",
                ["amount_minor"] = 3000,
                ["currency"] = "EGP",
            });
            Assert.Equal(200, (await h.PostAsync(Hook, refund)).Status);
            var p = await FindAsync(h, reference);
            Assert.Equal(PaymentStatus.PartiallyRefunded, p.Status);
            Assert.Equal(3000, p.Refunded.Minor);
            Assert.Equal(1, h.Events.Count<PaymentRefunded>());
        });
        Report.Scenario("S-WH-004");
    }

    [Fact]
    public async Task SWh006TheReturnRouteInquires()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            var reference = (await h.CheckoutAsync(6000)).Payment.Reference;
            var url = "/egypay/return/fake?reference=" + reference + "&status=paid";
            var response = await h.GetAsync(url);
            Assert.Equal(303, response.Status);
            Assert.Equal("/pending?reference=" + reference + "&status=pending", response.Header("location"));
            Assert.Equal(PaymentStatus.Pending, (await FindAsync(h, reference)).Status);
            Assert.Single(h.Fake.Inquiries());
            h.Fake.SetStatus(reference, PaymentStatus.Paid);
            response = await h.GetAsync(url);
            Assert.Equal("/paid?reference=" + reference + "&status=paid", response.Header("location"));
            Assert.Equal(PaymentStatus.Paid, (await FindAsync(h, reference)).Status);
            var failed = (await h.CheckoutAsync(6000)).Payment.Reference;
            h.Fake.SetStatus(failed, PaymentStatus.Failed);
            Assert.Equal("/failed?reference=" + failed + "&status=failed", (await h.GetAsync("/egypay/return/fake?reference=" + failed)).Header("location"));
            Assert.Equal("/pending?status=unknown", (await h.GetAsync("/egypay/return/fake?reference=pay_nope")).Header("location"));
        });
        Report.Scenario("S-WH-006");
    }

    [Fact]
    public async Task SRoute007ADisabledGatewayStillSettles()
    {
        await EgypayTest.EnginesAsync(RoutingArea, async h =>
        {
            h.Manager.Fake("backup");
            var started = await h.Payments().CheckoutAsync("backup", new CheckoutRequest(Egp(4000)), h.Context);

            // The application restarts with EGYPAY_BACKUP_ENABLED=false, on the same database.
            var disabled = EgypayConfig.FromEnv(EgypayConfig.MapEnv(MergeEnv(RoutingEnv(), new Dictionary<string, string> { ["EGYPAY_BACKUP_ENABLED"] = "false" })));
            h.Manager = new EgypayManager(disabled).SetDatabase(h.Db).SetEvents(h.Events).SetLogger(NoopLogger.Instance);
            h.Manager.Fake("backup");
            await ExpectCodeAsync(() => h.Payments().CheckoutAsync("backup", new CheckoutRequest(Egp(4000)), h.Context), "unavailable");
            Assert.Equal(200, (await h.PostAsync("/egypay/webhooks/backup", FakeGateway.PaidWebhook(started.Payment.Reference, Egp(4000)))).Status);
            Assert.Equal(PaymentStatus.Paid, (await FindAsync(h, started.Payment.Reference)).Status);
        });
        Report.Scenario("S-ROUTE-007");
    }

    [Fact]
    public async Task SRoute011APaymentAfterAFailureNeedsReview()
    {
        await EgypayTest.EnginesAsync(RoutingArea, async h =>
        {
            var reference = (await h.CheckoutAsync(2500)).Payment.Reference;
            h.Fake.SetStatus(reference, PaymentStatus.Expired);
            await h.Payments().SyncAsync(reference, h.Context);
            Assert.Equal(200, (await h.PostAsync(Hook, FakeGateway.PaidWebhook(reference, Egp(2500)))).Status);
            var p = await FindAsync(h, reference);
            Assert.Equal(PaymentStatus.Paid, p.Status);
            Assert.True(p.NeedsReview);
            Assert.Equal(1, h.Events.Count<PaymentNeedsReview>());
        });
        Report.Scenario("S-ROUTE-011");
    }
}
