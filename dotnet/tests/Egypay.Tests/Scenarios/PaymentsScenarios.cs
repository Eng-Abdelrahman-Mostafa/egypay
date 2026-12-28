using System.Text.Json.Nodes;
using Egypay.Events;
using Egypay.Gateway;
using Egypay.Store;
using Egypay.Testing;
using Egypay.Tests.Conformance;
using Xunit;
using static Egypay.Tests.Scenarios.Helpers;

namespace Egypay.Tests.Scenarios;

[Collection(ScenarioCollection.Name)]
public sealed class PaymentsScenarios
{
    [Fact]
    public async Task SPay001CheckoutStoresAPendingPayment()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            var request = new CheckoutRequest(Egp(15000)) { Description = "Course", Metadata = new JsonObject { ["order_id"] = 42 } };
            var started = await h.Payments().CheckoutAsync("fake", request, h.Context);
            Assert.False(started.Replayed);
            var payment = started.Payment;
            Assert.Equal(PaymentStatus.Pending, payment.Status);
            Assert.StartsWith("pay_", payment.Reference, StringComparison.Ordinal);
            Assert.Equal("fake_" + payment.Reference, payment.ProviderReference);
            Assert.Equal("42", Json.NumberSource(payment.Metadata["order_id"]));
            Assert.Equal("https://fake.egypay.test/checkout/" + payment.Reference, Json.AsString(started.Frontend()["link"]));
            var sent = h.Fake.Checkouts();
            Assert.Single(sent);
            Assert.Equal("https://shop.test/egypay/webhooks/fake", sent[0].WebhookUrl);
            Assert.Equal("https://shop.test/egypay/return/fake", sent[0].ReturnUrl);
            var found = await FindAsync(h, payment.Reference);
            Assert.Equal(Egp(15000), found.Amount);
            var history = await h.Payments().HistoryAsync(payment.Reference, h.Context);
            Assert.Single(history);
            Assert.Equal("pending", history[0].ToStatus);
            Assert.Equal("checkout", history[0].Source);
            await ExpectCodeAsync(() => h.Payments().FindOrFailAsync("pay_missing", h.Context), "not_found");
        });
        Report.Scenario("S-PAY-001");
    }

    [Fact]
    public async Task SPay002IdempotencyKeys()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            Task<Payments.StartedPayment> Checkout(long minor, string key) =>
                h.Payments().CheckoutAsync("", new CheckoutRequest(Egp(minor)) { IdempotencyKey = key }, h.Context);
            var first = await Checkout(9900, "order-1");
            var second = await Checkout(9900, "order-1");
            Assert.True(second.Replayed);
            Assert.Equal(first.Payment.Reference, second.Payment.Reference);
            Assert.Equal(first.Checkout.Action.Link, second.Checkout.Action.Link);
            Assert.Single(h.Fake.Checkouts());
            var conflict = Assert.IsType<EgypayException>(await EgypayTest.RejectionAsync(() => Checkout(10000, "order-1")));
            Assert.Equal("idempotency_conflict", conflict.CodeString);
            Assert.Equal("order-1", conflict.Detail);

            h.Fake.FailNext(Errors.Provider("fake", 422, "refused", "refused"));
            await ExpectCodeAsync(() => Checkout(1000, "order-2"), "provider");
            var rows = await PaymentStore.FindByIdempotencyKeyAsync(h.Manager.Bind(h.Context), "", "order-2");
            Assert.Equal(PaymentStatus.Failed, rows?.Status);
            var retried = await Checkout(1000, "order-2");
            Assert.False(retried.Replayed);
            Assert.Equal(PaymentStatus.Pending, retried.Payment.Status);

            h.Fake.FailNext(Errors.Provider("fake", 502, "", "bad gateway"));
            await ExpectCodeAsync(() => Checkout(1000, "order-3"), "provider");
            var row = await PaymentStore.FindByIdempotencyKeyAsync(h.Manager.Bind(h.Context), "", "order-3");
            Assert.Equal(PaymentStatus.Pending, row?.Status);
            var calls = h.Fake.Checkouts().Count;
            await ExpectCodeAsync(() => Checkout(1000, "order-3"), "invalid_state");
            Assert.Equal(calls, h.Fake.Checkouts().Count);

            var again = new CheckoutRequest(Egp(500), first.Payment.Reference);
            await ExpectCodeAsync(() => h.Payments().CheckoutAsync("", again, h.Context), "invalid_request");
        });
        Report.Scenario("S-PAY-002");
    }

    [Fact]
    public async Task SPay003InquiriesSettleAndNeverGoBackwards()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            var reference = (await h.CheckoutAsync(5000)).Payment.Reference;
            h.Fake.SetStatus(reference, PaymentStatus.Paid);
            var payment = await h.Payments().SyncAsync(reference, h.Context);
            Assert.Equal(PaymentStatus.Paid, payment?.Status);
            Assert.NotNull(payment?.PaidAt);
            Assert.Equal(1, h.Events.Count<PaymentSucceeded>());
            var changes = h.Events.Of<PaymentStatusChanged>();
            Assert.Single(changes);
            Assert.Equal(PaymentStatus.Pending, changes[0].From);
            Assert.Equal(PaymentStatus.Paid, changes[0].To);
            h.Fake.SetStatus(reference, PaymentStatus.Failed);
            payment = await h.Payments().SyncAsync(reference, h.Context);
            Assert.Equal(PaymentStatus.Paid, payment?.Status);
            Assert.Equal(1, h.Events.Count<PaymentSucceeded>());
            Assert.Equal(2, (await h.Payments().HistoryAsync(reference, h.Context)).Count);
        });
        Report.Scenario("S-PAY-003");
    }

    [Fact]
    public async Task SPay004ADifferentAmountIsNeverSettled()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            var reference = (await h.CheckoutAsync(50000)).Payment.Reference;
            h.Fake.SetStatus(reference, PaymentStatus.Paid);
            h.Fake.SetAmount(reference, Egp(100));
            var payment = await h.Payments().SyncAsync(reference, h.Context);
            Assert.Equal(PaymentStatus.Pending, payment?.Status);
            Assert.Contains("amount mismatch", payment?.LastError ?? "", StringComparison.Ordinal);
            var mismatches = h.Events.Of<AmountMismatch>();
            Assert.Single(mismatches);
            Assert.Equal(Egp(50000), mismatches[0].Expected);
            Assert.Equal(Egp(100), mismatches[0].Received);
            Assert.Equal(0, h.Events.Count<PaymentSucceeded>());
            var history = await h.Payments().HistoryAsync(reference, h.Context);
            Assert.Contains("amount mismatch", history[^1].Note ?? "", StringComparison.Ordinal);
        });
        Report.Scenario("S-PAY-004");
    }

    [Fact]
    public async Task SPay005Refunds()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            var payment = await PaidPaymentAsync(h, 10000);
            var reference = payment.Reference;
            var payments = h.Payments();
            var refund = await payments.RefundAsync(reference, RefundOf(3000, "r-1"), h.Context);
            Assert.Equal("succeeded", refund.Status);
            payment = await FindAsync(h, reference);
            Assert.Equal(PaymentStatus.PartiallyRefunded, payment.Status);
            Assert.Equal(3000, payment.Refunded.Minor);
            Assert.Single(h.Fake.Refunds());
            Assert.Equal(3000, h.Fake.Refunds()[0].Amount.Minor);
            var again = await payments.RefundAsync(reference, RefundOf(3000, "r-1"), h.Context);
            Assert.Equal(refund.Id, again.Id);
            Assert.Single(h.Fake.Refunds());
            await ExpectCodeAsync(() => payments.RefundAsync(reference, RefundOf(3100, "r-1"), h.Context), "idempotency_conflict");
            await ExpectCodeAsync(() => payments.RefundAsync(reference, RefundOf(7001, ""), h.Context), "refund_exceeds_paid");
            await ExpectCodeAsync(() => payments.RefundAsync(reference, new RefundRequest { Amount = new Money(100, "USD") }, h.Context), "invalid_request");

            await payments.RefundAsync(reference, RefundOf(2000, ""), h.Context);
            payment = await FindAsync(h, reference);
            Assert.Equal(PaymentStatus.PartiallyRefunded, payment.Status);
            Assert.Equal(5000, payment.Refunded.Minor);
            await payments.RefundAsync(reference, RefundOf(5000, ""), h.Context);
            payment = await FindAsync(h, reference);
            Assert.Equal(PaymentStatus.Refunded, payment.Status);
            Assert.Equal(0, payment.Refundable.Minor);
            Assert.Equal(3, (await payments.RefundsAsync(reference, h.Context)).Count);
            Assert.Equal(3, h.Events.Count<PaymentRefunded>());
            await ExpectCodeAsync(() => payments.RefundAsync(reference, RefundOf(1, ""), h.Context), "invalid_state");
        });
        Report.Scenario("S-PAY-005");
    }

    [Fact]
    public async Task SPay006ARefusedRefundReleasesTheReservation()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            var payment = await PaidPaymentAsync(h, 10000);
            h.Fake.FailNext(Errors.Provider("fake", 400, "refund_rejected", "rejected"));
            await ExpectCodeAsync(() => h.Payments().RefundAsync(payment.Reference, RefundOf(10000, ""), h.Context), "provider");
            var refunds = await h.Payments().RefundsAsync(payment.Reference, h.Context);
            Assert.Single(refunds);
            Assert.Equal("failed", refunds[0].Status);
            await h.Payments().RefundAsync(payment.Reference, RefundOf(10000, ""), h.Context);
            Assert.Equal(PaymentStatus.Refunded, (await FindAsync(h, payment.Reference)).Status);
        });
        Report.Scenario("S-PAY-006");
    }

    [Fact]
    public async Task SPay007StatusMachineOperations()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            var payments = h.Payments();
            var pending = (await h.CheckoutAsync(1000)).Payment.Reference;
            await ExpectCodeAsync(() => payments.VoidAsync(pending, h.Context), "invalid_state");
            await ExpectCodeAsync(() => payments.CaptureAsync(pending, null, h.Context), "invalid_state");
            var cancelled = await payments.CancelAsync(pending, h.Context);
            Assert.Equal(PaymentStatus.Cancelled, cancelled.Status);
            Assert.NotNull(cancelled.CancelledAt);

            var authorized = (await h.CheckoutAsync(2000)).Payment.Reference;
            h.Fake.SetStatus(authorized, PaymentStatus.Authorized);
            await payments.SyncAsync(authorized, h.Context);
            var captured = await payments.CaptureAsync(authorized, null, h.Context);
            Assert.Equal(PaymentStatus.Paid, captured.Status);
            var voided = await payments.VoidAsync(authorized, h.Context);
            Assert.Equal(PaymentStatus.Voided, voided.Status);
            Assert.Equal([authorized], h.Fake.Voids());

            var manual = (await h.CheckoutAsync(3000)).Payment.Reference;
            var marked = await payments.MarkAsync(manual, PaymentStatus.Paid, "paid at the branch", h.Context);
            Assert.Equal(PaymentStatus.Paid, marked.Status);
            var history = await payments.HistoryAsync(manual, h.Context);
            Assert.Equal("paid at the branch", history[^1].Note);
            Assert.Equal("manual", history[^1].Source);
            await ExpectCodeAsync(() => payments.MarkAsync(manual, PaymentStatus.Pending, "back", h.Context), "invalid_state");
        });
        Report.Scenario("S-PAY-007");
    }

    [Fact]
    public async Task SPay008ReconcileStaleOpenPayments()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            var first = (await h.CheckoutAsync(1000)).Payment.Reference;
            var second = (await h.CheckoutAsync(2000)).Payment.Reference;
            h.Fake.SetStatus(first, PaymentStatus.Paid);
            h.Fake.SetStatus(second, PaymentStatus.Expired);
            var report = await h.Payments().ReconcileAsync(TimeSpan.FromMinutes(15), 100, h.Context);
            Assert.Equal(0, report.Checked);
            h.Clock.Advance(TimeSpan.FromMinutes(20));
            report = await h.Payments().ReconcileAsync(TimeSpan.FromMinutes(15), 100, h.Context);
            Assert.Equal(2, report.Checked);
            Assert.Equal(2, report.Changed);
            Assert.Equal(PaymentStatus.Paid, (await FindAsync(h, first)).Status);
            Assert.Equal(PaymentStatus.Expired, (await FindAsync(h, second)).Status);
        });
        Report.Scenario("S-PAY-008");
    }

    [Fact]
    public async Task SPay009AnAmbiguousRefundKeepsTheReservation()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            var payment = await PaidPaymentAsync(h, 10000);
            h.Fake.FailNext(Errors.TimedOut("fake"));
            await ExpectCodeAsync(() => h.Payments().RefundAsync(payment.Reference, RefundOf(10000, "r-timeout"), h.Context), "http");
            var refunds = await h.Payments().RefundsAsync(payment.Reference, h.Context);
            Assert.Single(refunds);
            Assert.Equal("pending", refunds[0].Status);
            await ExpectCodeAsync(() => h.Payments().RefundAsync(payment.Reference, RefundOf(100, ""), h.Context), "refund_exceeds_paid");
            var refund = await h.Payments().CompleteRefundAsync("r-timeout", OperationStatus.Succeeded, null, h.Context);
            Assert.Equal("succeeded", refund.Status);
            Assert.Equal(PaymentStatus.Refunded, (await FindAsync(h, payment.Reference)).Status);
        });
        Report.Scenario("S-PAY-009");
    }

    [Fact]
    public async Task SPay010ARefundIsCountedOnce()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            var payment = await PaidPaymentAsync(h, 10000);
            h.Fake.FailNext(Errors.TimedOut("fake"));
            await ExpectCodeAsync(() => h.Payments().RefundAsync(payment.Reference, RefundOf(3000, "r-late"), h.Context), "http");
            // The provider did refund it.
            h.Fake.RecordRefund(payment.Reference, Egp(3000));
            var synced = await h.Payments().SyncAsync(payment.Reference, h.Context);
            Assert.Equal(PaymentStatus.PartiallyRefunded, synced?.Status);
            Assert.Equal(3000, synced?.Refunded.Minor);
            await h.Payments().CompleteRefundAsync("r-late", OperationStatus.Succeeded, null, h.Context);
            var p = await FindAsync(h, payment.Reference);
            Assert.Equal(PaymentStatus.PartiallyRefunded, p.Status);
            Assert.Equal(3000, p.Refunded.Minor);
        });
        Report.Scenario("S-PAY-010");
    }

    [Fact]
    public async Task SPay011NoProviderCallsInsideTransactions()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            var ctx = h.Manager.Bind(h.Context);
            await ExpectCodeAsync(
                () => PaymentStore.TransactionAsync(ctx, () => h.Payments().CheckoutAsync("fake", new CheckoutRequest(Egp(10000)), ctx)),
                "framework");
            Assert.Empty(h.Fake.Checkouts());
            await h.CheckoutAsync(10000);
            Assert.Single(h.Fake.Checkouts());
        });
        Report.Scenario("S-PAY-011");
    }

    [Fact]
    public async Task EventsWaitForTheCallersTransaction()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            var rolledBack = (await h.CheckoutAsync(1000)).Payment.Reference;
            var ctx = h.Manager.Bind(h.Context);
            var early = false;
            var error = await EgypayTest.RejectionAsync(() => PaymentStore.TransactionAsync(ctx, async () =>
            {
                await h.Payments().MarkAsync(rolledBack, PaymentStatus.Paid, "at the branch", ctx);
                if (h.Events.Count<PaymentSucceeded>() != 0)
                {
                    early = true;
                }
                throw new InvalidOperationException("roll back");
            }));
            Assert.False(early);
            Assert.NotNull(error);
            Assert.Equal(0, h.Events.Count<PaymentSucceeded>());
            Assert.Equal(PaymentStatus.Pending, (await FindAsync(h, rolledBack)).Status);
            var committed = (await h.CheckoutAsync(1000)).Payment.Reference;
            await PaymentStore.TransactionAsync(ctx, async () => await h.Payments().MarkAsync(committed, PaymentStatus.Paid, "at the branch", ctx));
            Assert.Equal(1, h.Events.Count<PaymentSucceeded>());
            var rows = await h.OutboxRowsAsync();
            Assert.Single(rows);
            Assert.Equal("delivered", rows[0].Status);
        });
    }
}
