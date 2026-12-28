using System.Text.Json.Nodes;
using Egypay.Events;
using Egypay.Gateway;
using Egypay.Store;
using Egypay.Testing;
using Egypay.Tests.Conformance;
using Xunit;
using static Egypay.Tests.Scenarios.Helpers;
using static Egypay.Tests.Scenarios.PipelineHelpers;

namespace Egypay.Tests.Scenarios;

/// <summary>The provider pipelines: each driver's recorded checkout, webhook and inquiry flow.</summary>
[Collection(ScenarioCollection.Name)]
public sealed class PipelineScenarios
{
    private static Dictionary<string, string> Opts(params (string Key, string Value)[] pairs) =>
        pairs.ToDictionary(p => p.Key, p => p.Value, StringComparer.Ordinal);

    /// <summary>
    /// The inquiry fixture is edited so the payment isn't paid; the signed paid webhook answers 2xx
    /// and the payment stays pending.
    /// </summary>
    private static Task WaitsForTheInquiryAsync(string driver, string inquiry, string from, string to) =>
        EgypayTest.EnginesAsync(DriverArea(driver), async h =>
        {
            h.Context = h.Context.WithTransport(ProviderWith(driver, [], (path, body) =>
            {
                if (path != inquiry)
                {
                    return body;
                }
                Assert.True(body.Contains(from, StringComparison.Ordinal), $"`{from}` is not in {path}");
                return body.Replace(from, to, StringComparison.Ordinal);
            }));
            var reference = await StartPipelineAsync(h, driver);
            var webhook = Providers.SignedWebhook(Providers.TestConfig(driver), Providers.Fixture(driver + "/webhook_paid.json"));
            var (code, body) = await PostWebhookAsync(h, driver, webhook);
            Expect2xx(code, body, "webhook");
            Assert.Equal(PaymentStatus.Pending, (await FindAsync(h, reference)).Status);
        });

    [Fact]
    public async Task SPipe001Paymob()
    {
        await SettlesAsync("paymob", null);
        Report.Scenario("S-PIPE-001");
    }

    [Fact]
    public async Task SPipe002PaymobLegacy()
    {
        await SettlesAsync("paymob_legacy", Opts(("integration_ids", "card=4097558"), ("iframe_id", "830123")));
        Report.Scenario("S-PIPE-002");
    }

    [Fact]
    public async Task SPipe003Fawry()
    {
        await SettlesAsync("fawry", null);
        Report.Scenario("S-PIPE-003");
    }

    [Fact]
    public async Task SPipe004Kashier()
    {
        await SettlesAsync("kashier", null);
        Report.Scenario("S-PIPE-004");
    }

    [Fact]
    public async Task SPipe005GeideaSettlesByInquiry()
    {
        await SettlesAsync("geidea", null);
        await WaitsForTheInquiryAsync("geidea", "geidea/order.json", "\"detailedStatus\": \"Paid\"", "\"detailedStatus\": \"Pending\"");
        Report.Scenario("S-PIPE-005");
    }

    [Fact]
    public async Task SPipe006PayskySettlesByInquiry()
    {
        await SettlesAsync("paysky", Opts(("merchant_id", "45374"), ("terminal_id", "84949616")));
        Report.Scenario("S-PIPE-006");
    }

    [Fact]
    public async Task SPipe007PayskyWaitsForTheInquiry()
    {
        var options = Opts(("merchant_id", "45374"), ("terminal_id", "84949616"));
        await EgypayTest.EnginesAsync(DriverArea("paysky", options), async h =>
        {
            const string empty = "{\"Success\": true, \"Message\": \"\", \"TotalCountAllTransaction\": 0, \"Transactions\": []}";
            h.Context = h.Context.WithTransport(new Provider().Respond("*/FilterTransactions*", empty));
            var reference = await StartPipelineAsync(h, "paysky");
            var webhook = Providers.SignedWebhook(SigningConfig("paysky", options), Providers.Fixture("paysky/webhook_paid.json"));
            var (code, body) = await PostWebhookAsync(h, "paysky", webhook);
            Expect2xx(code, body, "webhook");
            Assert.Equal(PaymentStatus.Pending, (await FindAsync(h, reference)).Status);
        });
        Report.Scenario("S-PIPE-007");
    }

    [Fact]
    public async Task SPipe008OpaySettles()
    {
        await SettlesAsync("opay", null);
        Report.Scenario("S-PIPE-008");
    }

    [Fact]
    public async Task SPipe009FawaterakSettlesByInquiry()
    {
        await SettlesAsync("fawaterak", null);
        await WaitsForTheInquiryAsync("fawaterak", "fawaterak/invoice_data.json", "\"paid\": 1", "\"paid\": 0");
        Report.Scenario("S-PIPE-009");
    }

    [Fact]
    public async Task SPipe010PaytabsSettles()
    {
        await SettlesAsync("paytabs", Opts(("profile_id", "12345")));
        Report.Scenario("S-PIPE-010");
    }

    [Fact]
    public async Task SPipe011XpaySettles()
    {
        await EgypayTest.EnginesAsync(DriverArea("xpay"), async h =>
        {
            // XPay webhooks are signed now: the clock runs at the real time for the replay window.
            h.Clock.Set(DateTimeOffset.UtcNow);
            h.Context = h.Context.WithTransport(Providers.FakeProvider("xpay"));
            var reference = await StartPipelineAsync(h, "xpay");
            var webhook = Providers.SignedWebhook(Providers.TestConfig("xpay"), Providers.Fixture("xpay/webhook_paid.json"));
            for (var attempt = 0; attempt < 2; attempt++)
            {
                var (code, body) = await PostWebhookAsync(h, "xpay", webhook);
                Expect2xx(code, body, "webhook");
                Assert.Equal(PaymentStatus.Paid, (await FindAsync(h, reference)).Status);
            }
        });
        Report.Scenario("S-PIPE-011");
    }

    [Fact]
    public async Task SPipe012XpayReturnsAndRefundWebhooks()
    {
        await EgypayTest.EnginesAsync(DriverArea("xpay"), async h =>
        {
            h.Clock.Set(DateTimeOffset.UtcNow);
            h.Context = h.Context.WithTransport(Providers.FakeProvider("xpay"));
            var reference = await StartPipelineAsync(h, "xpay");
            var response = await h.GetAsync("/egypay/return/xpay?session_id=cs_test_a1b2c3d4e5f6");
            Assert.Equal(303, response.Status);
            Assert.Equal(PaymentStatus.Paid, (await FindAsync(h, reference)).Status);
            var refund = new JsonObject
            {
                ["id"] = "evt_test_refund_1",
                ["object"] = "event",
                ["api_version"] = "2026-12-10",
                ["created"] = "2026-12-17T11:00:00.000Z",
                ["type"] = "charge.refunded",
                ["livemode"] = false,
                ["data"] = new JsonObject
                {
                    ["object"] = new JsonObject
                    {
                        ["id"] = "ch_test_1a2b3c4d",
                        ["object"] = "charge",
                        ["amount"] = 10000,
                        ["amountRefunded"] = 2500,
                        ["currency"] = "EGP",
                        ["refunded"] = false,
                        ["paymentIntentId"] = "pi_test_9f8e7d6c5b4a",
                    },
                },
                ["request"] = null,
            };
            var webhook = Providers.SignedWebhook(Providers.TestConfig("xpay"), refund);
            var (code, body) = await PostWebhookAsync(h, "xpay", webhook);
            Expect2xx(code, body, "refund webhook");
            Assert.Equal(PaymentStatus.Paid, (await FindAsync(h, reference)).Status);
        });
        Report.Scenario("S-PIPE-012");
    }

    [Fact]
    public async Task SPipe013MyfatoorahSettlesByInquiry()
    {
        await SettlesAsync("myfatoorah", null);
        await WaitsForTheInquiryAsync("myfatoorah", "myfatoorah/invoice.json", "\"Status\": \"SUCCESS\"", "\"Status\": \"INPROGRESS\"");
        Report.Scenario("S-PIPE-013");
    }

    [Fact]
    public async Task SPipe014MyfatoorahReturnsAndRefundWebhooks()
    {
        await EgypayTest.EnginesAsync(DriverArea("myfatoorah"), async h =>
        {
            h.Context = h.Context.WithTransport(Providers.FakeProvider("myfatoorah"));
            var reference = await StartPipelineAsync(h, "myfatoorah");
            var response = await h.GetAsync("/egypay/return/myfatoorah?reference=pay_fixture&paymentId=07077323798392274173");
            Assert.Equal(303, response.Status);
            Assert.Equal(PaymentStatus.Paid, (await FindAsync(h, reference)).Status);
            var webhook = Providers.SignedWebhook(Providers.TestConfig("myfatoorah"), Providers.Fixture("myfatoorah/webhook_refund.json"));
            var (code, body) = await PostWebhookAsync(h, "myfatoorah", webhook);
            Expect2xx(code, body, "refund webhook");
            Assert.Equal(PaymentStatus.Paid, (await FindAsync(h, reference)).Status);
        });
        Report.Scenario("S-PIPE-014");
    }

    [Fact]
    public async Task SPipe020TheSingleCallbackTellsMyfatoorahFromKashier()
    {
        var env = MergeEnv(Providers.TestEnv("kashier"), Providers.TestEnv("myfatoorah"));
        env["EGYPAY_CALLBACK_GATEWAYS"] = "kashier,myfatoorah";
        await EgypayTest.EnginesAsync(EgypayTest.ConfigWith(env), async h =>
        {
            h.Context = h.Context.WithTransport(Providers.FakeProvider("myfatoorah"));
            var reference = await StartPipelineAsync(h, "myfatoorah");
            var payload = Providers.Fixture("myfatoorah/webhook_paid.json");
            var webhook = Providers.SignedWebhook(Providers.TestConfig("myfatoorah"), payload);
            Assert.Equal(200, (await h.Payments().HandleAnyWebhookAsync(webhook, h.Context)).Status);
            Assert.Equal(PaymentStatus.Paid, (await FindAsync(h, reference)).Status);
            var forged = Providers.SignedWebhook(Providers.TestConfig("myfatoorah").Credential("webhook_secret", "not-the-secret"), payload);
            Assert.Equal(401, (await h.Payments().HandleAnyWebhookAsync(forged, h.Context)).Status);
        });
        Report.Scenario("S-PIPE-020");
    }

    // ---- race scenarios (extended): MyFatoorah ----------------------------------------------

    /// <summary>MyFatoorah's API from its fixtures, with the refund-status endpoint answering refundStatus.</summary>
    private static Provider MyFatoorahRefundStatus(string refundStatus) =>
        ProviderWith("myfatoorah", [("*/v2/GetRefundStatus", refundStatus)], null);

    [Fact]
    public async Task SConc010ParallelMyfatoorahWebhooksSettleOnce()
    {
        await EgypayTest.EnginesAsync(DriverArea("myfatoorah"), async h =>
        {
            h.Context = h.Context.WithTransport(Providers.FakeProvider("myfatoorah"));
            var request = new CheckoutRequest(Egp(10000), PipelineReference);
            var reference = (await h.Payments().CheckoutAsync("myfatoorah", request, h.Context)).Payment.Reference;
            var webhook = Providers.SignedWebhook(Providers.TestConfig("myfatoorah"), Providers.Fixture("myfatoorah/webhook_paid.json"));
            await RaceWebhooksAsync(h, "myfatoorah", webhook, reference);
            await PaidOnceAsync(h, reference);
            Assert.Equal(1, h.Events.Count<PaymentSucceeded>());
        });
        Report.Scenario("S-CONC-010");
    }

    [Fact]
    public async Task SConc012ParallelMyfatoorahRefundWebhooksCountOnce()
    {
        await EgypayTest.EnginesAsync(DriverArea("myfatoorah"), async h =>
        {
            var baseCtx = h.Context;
            var config = Providers.TestConfig("myfatoorah");
            h.Context = baseCtx.WithTransport(MyFatoorahRefundStatus("{\"IsSuccess\": true, \"Data\": {\"RefundStatusResult\": []}}"));
            var request = new CheckoutRequest(Egp(10000), PipelineReference);
            await h.Payments().CheckoutAsync("myfatoorah", request, h.Context);
            var paid = Providers.SignedWebhook(config, Providers.Fixture("myfatoorah/webhook_paid.json"));
            Assert.Equal(200, (await h.Payments().HandleWebhookAsync("myfatoorah", paid, h.Context)).Status);
            // MyFatoorah takes the refund for review.
            var refund = await h.Payments().RefundAsync(PipelineReference, RefundOf(2500, "rf_mf"), h.Context);
            Assert.Equal("pending", refund.Status);

            // Approved: the signed refund webhook, delivered many times at once, and the refund
            // status now listing it.
            h.Context = baseCtx.WithTransport(MyFatoorahRefundStatus("""
                {"IsSuccess": true, "Data": {"RefundStatusResult": [
                {"RefundId": 309963, "RefundStatus": "Refunded", "RefundAmount": 25, "BaseCurrency": "EGP"}]}}
                """));
            var webhook = Providers.SignedWebhook(config, Providers.Fixture("myfatoorah/webhook_refund.json"));
            await RaceWebhooksAsync(h, "myfatoorah", webhook, PipelineReference);
            var payment = await FindAsync(h, PipelineReference);
            Assert.Equal(PaymentStatus.PartiallyRefunded, payment.Status);
            Assert.Equal(2500, payment.Refunded.Minor);
            var rows = await h.Db.Table(PaymentStore.Events)
                .Where("payment_transaction_id", payment.Id)
                .Where("to_status", "partially_refunded")
                .CountAsync();
            Assert.Equal(1, rows);

            // The application records its own refund's outcome: the total stays 2500, not 5000.
            await h.Payments().CompleteRefundAsync("rf_mf", OperationStatus.Succeeded, "309963", h.Context);
            payment = await FindAsync(h, PipelineReference);
            Assert.Equal(2500, payment.Refunded.Minor);
            Assert.Equal(7500, payment.Refundable.Minor);
            await ExpectCodeAsync(() => h.Payments().RefundAsync(PipelineReference, RefundOf(7501, ""), h.Context), "refund_exceeds_paid");
        });
        Report.Scenario("S-CONC-012");
    }
}
