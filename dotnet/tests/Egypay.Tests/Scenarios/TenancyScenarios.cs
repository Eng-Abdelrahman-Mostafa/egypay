using System.Text.Json.Nodes;
using Egypay.Drivers;
using Egypay.Events;
using Egypay.Gateway;
using Egypay.Tenancy;
using Egypay.Testing;
using Egypay.Tests.Conformance;
using Xunit;
using static Egypay.Tests.Scenarios.Helpers;

namespace Egypay.Tests.Scenarios;

[Collection(ScenarioCollection.Name)]
public sealed class TenancyScenarios
{
    /// <summary>A tenant's egypay data with its own fake secret.</summary>
    private static JsonObject TenantData(string secret) =>
        new() { ["default"] = "fake", ["drivers"] = new JsonObject { ["fake"] = new JsonObject { ["secret"] = secret } } };

    [Fact]
    public async Task STen001EachTenantIsVerifiedWithItsOwnSecret()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            h.Manager.SetTenancy(new StaticTenants(new Dictionary<string, JsonObject?>
            {
                ["acme"] = TenantData("acme-secret"),
                ["globex"] = TenantData("globex-secret"),
            }));
            var acme = Owners.WithTenant(h.Context, "acme");
            var started = await h.Payments().CheckoutAsync("", new CheckoutRequest(Egp(9000)), acme);
            var reference = started.Payment.Reference;
            Assert.Equal("acme", started.Payment.TenantId);
            Assert.Equal("https://shop.test/egypay/webhooks/fake/acme", h.Payments().WebhookUrl("fake", acme));
            var payload = new JsonObject
            {
                ["event_id"] = "evt_" + reference + "_paid",
                ["reference"] = reference,
                ["transaction_id"] = "txn_" + reference,
                ["status"] = "paid",
                ["amount_minor"] = 9000,
                ["currency"] = "EGP",
            };
            IncomingRequest Signed(string secret) => FakeGateway.Webhook(secret, payload);
            Assert.Equal(401, (await h.PostAsync("/egypay/webhooks/fake/acme", Signed(FakeGateway.TestSecret))).Status);
            Assert.Equal(401, (await h.PostAsync("/egypay/webhooks/fake/acme", Signed("globex-secret"))).Status);
            Assert.Equal(2, h.Events.Count<WebhookRejected>());
            Assert.Equal(200, (await h.PostAsync("/egypay/webhooks/fake/globex", Signed("globex-secret"))).Status);
            Assert.Equal(200, (await h.PostAsync("/egypay/webhooks/fake", Signed(FakeGateway.TestSecret))).Status);
            Assert.Equal(0, h.Events.Count<PaymentSucceeded>());
            Assert.Equal(200, (await h.PostAsync("/egypay/webhooks/fake/acme", Signed("acme-secret"))).Status);
            Assert.Equal(1, h.Events.Count<PaymentSucceeded>());
            Assert.Equal(PaymentStatus.Paid, (await h.Payments().FindOrFailAsync(reference, acme)).Status);
            Assert.Null(await h.Payments().FindAsync(reference, h.Context));
            Assert.Equal(404, (await h.PostAsync("/egypay/webhooks/fake/999999", Signed("acme-secret"))).Status);
        });
        Report.Scenario("S-TEN-001");
    }

    [Fact]
    public async Task STen002NoFallbackToTheCentralAccount()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            var tenants = new StaticTenants(new Dictionary<string, JsonObject?> { ["bare"] = null });
            h.Manager.SetTenancy(tenants);
            var driver = await h.Manager.DriverForAsync("bare", "fake", h.Context);
            await ExpectCodeAsync(() => Task.FromResult(driver.Config.Secret("secret")), "not_configured");

            var fallback = new TenantCredentials(tenants, true);
            var config = await fallback.ResolveAsync(h.Context, "bare", "fake", h.Manager.Config);
            Assert.Equal(FakeGateway.TestSecret, config.Secret("secret"));

            var bare = Owners.WithTenant(h.Context, "bare");
            h.Manager.ResolveCredentialsWith(fallback);
            var reference = (await h.Payments().CheckoutAsync("fake", new CheckoutRequest(Egp(1000)), bare)).Payment.Reference;
            h.Manager.ResolveCredentialsWith(new TenantCredentials(tenants));
            Assert.Equal(401, (await h.PostAsync("/egypay/webhooks/fake/bare", FakeGateway.PaidWebhook(reference, Egp(1000)))).Status);
        });
        Report.Scenario("S-TEN-002");
    }

    [Fact]
    public async Task SBehalf003AFailingListenerIsRetriedFromTheOutbox()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            h.Manager.SetTenancy(new StaticTenants(new Dictionary<string, JsonObject?> { ["acme"] = null }));
            var reference = (await h.CheckoutAsync(6000)).Payment.Reference;
            h.Fake.SetStatus(reference, PaymentStatus.Paid);
            h.Events.FailOn<PaymentSucceeded>(new InvalidOperationException("listener down"));
            var payment = await h.Payments().SyncAsync(reference, h.Context);
            Assert.Equal(PaymentStatus.Paid, payment?.Status);
            var rows = await h.OutboxRowsAsync();
            Assert.Single(rows);
            Assert.Equal("pending", rows[0].Status);
            Assert.NotNull(rows[0].LastError);
            Assert.Equal(0, h.Events.Count<PaymentSucceeded>());
            h.Events.FailOn<PaymentSucceeded>(null);
            var result = await h.Payments().DeliverOutboxAsync(TimeSpan.FromMinutes(-1), 10, h.Context);
            Assert.Equal(new Payments.RetryReport(1, 1), result);
            Assert.Equal(1, h.Events.Count<PaymentSucceeded>());
            rows = await h.OutboxRowsAsync();
            Assert.Equal("delivered", rows[0].Status);
            result = await h.Payments().DeliverOutboxAsync(TimeSpan.FromMinutes(-1), 10, h.Context);
            Assert.Equal(0, result.Tried);
            Assert.Equal(1, h.Events.Count<PaymentSucceeded>());
        });
        Report.Scenario("S-BEHALF-003");
    }
}
