using System.Text.Json.Nodes;
using Egypay.Db;
using Egypay.Drivers;
using Egypay.Events;
using Egypay.Gateway;
using Egypay.Store;
using Egypay.Testing;
using Egypay.Tests.Conformance;
using Xunit;
using static Egypay.Tests.Scenarios.Helpers;

namespace Egypay.Tests.Scenarios;

/// <summary>
/// The concurrency scenarios: every parallel task runs on the thread pool, so each query takes
/// its own pooled connection and the row locks are what keeps the payment consistent.
/// </summary>
[Collection(ScenarioCollection.Name)]
public sealed class ConcurrencyScenarios
{
    private const string Hook = "/egypay/webhooks/fake";

    private static IncomingRequest DistinctPaidWebhook(string reference, long minor, string eventId) =>
        FakeGateway.Webhook(FakeGateway.TestSecret, new JsonObject
        {
            ["event_id"] = eventId,
            ["reference"] = reference,
            ["transaction_id"] = "txn_" + reference,
            ["status"] = "paid",
            ["amount_minor"] = minor,
            ["currency"] = "EGP",
        });

    [Fact]
    public async Task SConc001IdenticalWebhooksSettleOnce()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            var payment = (await h.CheckoutAsync(12000)).Payment;
            var hook = FakeGateway.PaidWebhook(payment.Reference, Egp(12000));
            var codes = new int[12];
            await ParallelAsync(12, async i => codes[i] = (await h.PostAsync(Hook, hook)).Status);
            Assert.All(codes, c => Assert.Equal(200, c));
            Assert.Equal(PaymentStatus.Paid, (await FindAsync(h, payment.Reference)).Status);
            Assert.Equal(1, await PaidTransitionsAsync(h, payment.Id));
            Assert.Equal(1, await StatusChangedRowsAsync(h, payment.Id));
            Assert.Equal(1, h.Events.Count<PaymentSucceeded>());
            Assert.Equal(1, await h.CountAsync(PaymentStore.Receipts));
        });
        Report.Scenario("S-CONC-001");
    }

    [Fact]
    public async Task SConc002DistinctEventsAndAnInquirySettleOnce()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            var payment = (await h.CheckoutAsync(13000)).Payment;
            h.Fake.SetStatus(payment.Reference, PaymentStatus.Paid);
            var codes = new int[12];
            Exception? syncError = null;
            await ParallelAsync(13, async i =>
            {
                if (i == 12)
                {
                    try
                    {
                        await h.Payments().SyncAsync(payment.Reference, h.Context);
                    }
                    catch (Exception error)
                    {
                        syncError = error;
                    }
                    return;
                }
                codes[i] = (await h.PostAsync(Hook, DistinctPaidWebhook(payment.Reference, 13000, $"evt_{i}"))).Status;
            });
            Assert.Null(syncError);
            Assert.All(codes, c => Assert.Equal(200, c));
            Assert.Equal(PaymentStatus.Paid, (await FindAsync(h, payment.Reference)).Status);
            Assert.Equal(1, await PaidTransitionsAsync(h, payment.Id));
            Assert.Equal(1, await StatusChangedRowsAsync(h, payment.Id));
            Assert.Equal(1, h.Events.Count<PaymentSucceeded>());
        });
        Report.Scenario("S-CONC-002");
    }

    [Fact]
    public async Task SConc003OutOfOrderWebhooksNeverGoBackwards()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            var reference = (await h.CheckoutAsync(14000)).Payment.Reference;
            string[] statuses = ["paid", "pending", "failed"];
            for (var i = 0; i < statuses.Length; i++)
            {
                var hook = FakeGateway.Webhook(FakeGateway.TestSecret, new JsonObject
                {
                    ["event_id"] = $"evt_order_{i}",
                    ["reference"] = reference,
                    ["status"] = statuses[i],
                    ["amount_minor"] = 14000,
                    ["currency"] = "EGP",
                });
                Assert.Equal(200, (await h.PostAsync(Hook, hook)).Status);
            }
            Assert.Equal(PaymentStatus.Paid, (await FindAsync(h, reference)).Status);
            Assert.Equal(1, h.Events.Count<PaymentStatusChanged>());
        });
        Report.Scenario("S-CONC-003");
    }

    [Fact]
    public async Task SConc004ForgedWebhooksAreNeverStored()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            var reference = (await h.CheckoutAsync(15000)).Payment.Reference;
            var payload = new JsonObject { ["event_id"] = "evt_forged", ["reference"] = reference, ["status"] = "paid", ["amount_minor"] = 15000, ["currency"] = "EGP" };
            var other = new JsonObject { ["event_id"] = "evt_other", ["reference"] = "pay_other", ["status"] = "paid", ["amount_minor"] = 1, ["currency"] = "EGP" };
            var body = Json.Encode(payload);
            var foreign = FakeGateway.Webhook(FakeGateway.TestSecret, other);
            var borrowed = IncomingRequest.Post(body)
                .WithHeader("content-type", "application/json")
                .WithHeader(FakeGateway.SignatureHeader, foreign.Header(FakeGateway.SignatureHeader) ?? "");
            IncomingRequest[] requests =
            [
                FakeGateway.Webhook("another-secret", payload),
                borrowed,
                IncomingRequest.Post(body).WithHeader("content-type", "application/json"),
                IncomingRequest.Post(body).WithHeader(FakeGateway.SignatureHeader, "zz"),
            ];
            foreach (var request in requests)
            {
                Assert.Equal(401, (await h.PostAsync(Hook, request)).Status);
            }
            Assert.Equal(0, await h.CountAsync(PaymentStore.Receipts));
            Assert.Equal(PaymentStatus.Pending, (await FindAsync(h, reference)).Status);
            Assert.Equal(4, h.Events.Count<WebhookRejected>());
            Assert.Equal(0, h.Events.Count<PaymentSucceeded>());
        });
        Report.Scenario("S-CONC-004");
    }

    [Fact]
    public async Task SConc005AWebhookForAnotherGatewaysPaymentIsIgnored()
    {
        var config = EgypayTest.ConfigWith(new Dictionary<string, string>
        {
            ["EGYPAY_DRIVERS"] = "backup",
            ["EGYPAY_BACKUP_DRIVER"] = "fake",
            ["EGYPAY_BACKUP_SECRET"] = FakeGateway.TestSecret,
        });
        await EgypayTest.EnginesAsync(config, async h =>
        {
            var reference = (await h.CheckoutAsync(16000)).Payment.Reference;
            Assert.Equal(200, (await h.PostAsync("/egypay/webhooks/backup", FakeGateway.PaidWebhook(reference, Egp(16000)))).Status);
            Assert.Equal(PaymentStatus.Pending, (await FindAsync(h, reference)).Status);
        });
        Report.Scenario("S-CONC-005");
    }

    [Fact]
    public async Task SConc007ParallelWebhooksAndInquiriesSettleOnce()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            var payment = (await h.CheckoutAsync(50000)).Payment;
            h.Fake.SetStatus(payment.Reference, PaymentStatus.Paid);
            var identical = FakeGateway.PaidWebhook(payment.Reference, Egp(50000));
            var failures = new string[16];
            Array.Fill(failures, "");
            await ParallelAsync(16, async i =>
            {
                switch (i % 3)
                {
                    case 0:
                        {
                            var code = (await h.PostAsync(Hook, identical)).Status;
                            if (code != 200)
                            {
                                failures[i] = $"identical webhook answered {code}";
                            }
                            break;
                        }
                    case 1:
                        {
                            var code = (await h.PostAsync(Hook, DistinctPaidWebhook(payment.Reference, 50000, $"evt_race_{i}"))).Status;
                            if (code != 200)
                            {
                                failures[i] = $"distinct webhook answered {code}";
                            }
                            break;
                        }
                    default:
                        try
                        {
                            await h.Payments().SyncAsync(payment.Reference, h.Context);
                        }
                        catch (Exception error)
                        {
                            failures[i] = "inquiry: " + error;
                        }
                        break;
                }
            });
            Assert.All(failures, f => Assert.Equal("", f));
            Assert.Equal(PaymentStatus.Paid, (await FindAsync(h, payment.Reference)).Status);
            Assert.Equal(1, await PaidTransitionsAsync(h, payment.Id));
            Assert.Equal(1, await StatusChangedRowsAsync(h, payment.Id));
            Assert.Equal(1, h.Events.Count<PaymentSucceeded>());
        });
        Report.Scenario("S-CONC-007");
    }

    [Fact]
    public async Task SConc008ParallelRefundsNeverExceedThePayment()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            var payment = await PaidPaymentAsync(h, 10000);
            var errors = new Exception?[16];
            await ParallelAsync(16, async i =>
            {
                try
                {
                    await h.Payments().RefundAsync(payment.Reference, RefundOf(3000, $"race-{i}"), h.Context);
                }
                catch (Exception error)
                {
                    errors[i] = error;
                }
            });
            var succeeded = 0;
            foreach (var error in errors)
            {
                if (error is null)
                {
                    succeeded++;
                }
                else
                {
                    Assert.True(EgypayTest.CodeOf(error) == "refund_exceeds_paid", error.ToString());
                }
            }
            var p = await FindAsync(h, payment.Reference);
            Assert.Equal(3, succeeded);
            Assert.Equal(9000, p.Refunded.Minor);
            Assert.Equal(PaymentStatus.PartiallyRefunded, p.Status);
        });
        Report.Scenario("S-CONC-008");
    }

    /// <summary>S-DB-001/002's flow on one engine.</summary>
    private static async Task DatabaseFlowAsync(Harness h)
    {
        CheckoutRequest Request() => new(Egp(12000)) { IdempotencyKey = "pg-1" };
        var first = await h.Payments().CheckoutAsync("", Request(), h.Context);
        var second = await h.Payments().CheckoutAsync("", Request(), h.Context);
        Assert.True(second.Replayed);
        Assert.Equal(first.Payment.Reference, second.Payment.Reference);
        var reference = first.Payment.Reference;
        var hook = FakeGateway.PaidWebhook(reference, Egp(12000));
        Assert.Equal(200, (await h.PostAsync(Hook, hook)).Status);
        Assert.Equal(200, (await h.PostAsync(Hook, hook)).Status);
        Assert.Equal(PaymentStatus.Paid, (await FindAsync(h, reference)).Status);
        await h.Payments().RefundAsync(reference, RefundOf(10000, ""), h.Context);
        await ExpectCodeAsync(() => h.Payments().RefundAsync(reference, RefundOf(2001, ""), h.Context), "refund_exceeds_paid");
        var p = await FindAsync(h, reference);
        Assert.Equal(PaymentStatus.PartiallyRefunded, p.Status);
        Assert.Equal(10000, p.Refunded.Minor);
        Assert.Equal(3, (await h.Payments().HistoryAsync(reference, h.Context)).Count);
        h.Clock.Advance(TimeSpan.FromMinutes(30));
        var late = (await h.CheckoutAsync(500)).Payment.Reference;
        h.Fake.SetStatus(late, PaymentStatus.Expired);
        h.Clock.Advance(TimeSpan.FromMinutes(30));
        var report = await h.Payments().ReconcileAsync(TimeSpan.FromMinutes(15), 10, h.Context);
        Assert.Equal(1, report.Checked);
        Assert.Equal(1, report.Changed);
    }

    private static async Task EngineFlowAsync(Engine engine, string id)
    {
        await using var h = await EgypayTest.FreshAsync(engine);
        if (h is null)
        {
            Assert.Skip($"{TestDatabases.Name(engine)} is not configured");
        }
        await DatabaseFlowAsync(h);
        Report.Scenario(id);
    }

    [Fact]
    public Task SDb001PostgreSql() => EngineFlowAsync(Engine.Postgres, "S-DB-001");

    [Fact]
    public Task SDb002MySql() => EngineFlowAsync(Engine.MySql, "S-DB-002");
}
