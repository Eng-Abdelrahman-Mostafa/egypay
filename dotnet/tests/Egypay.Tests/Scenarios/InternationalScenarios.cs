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
using static Egypay.Tests.Scenarios.PipelineHelpers;

namespace Egypay.Tests.Scenarios;

/// <summary>Stripe and PayPal: parallel webhooks, captures, saved cards and payers from another country.</summary>
[Collection(ScenarioCollection.Name)]
public sealed class InternationalScenarios
{
    /// <summary>The payment the recorded PayPal fixtures belong to (order 5O190127TN364715T, capture 2GG279541U471931P).</summary>
    private const string PaypalTestReference = "pay_ABCDEFGHJKMNPQRSTVWXYZ23";

    /// <summary>The certificate URL the recorded PayPal deliveries name.</summary>
    private const string PaypalCertUrl = "https://api.sandbox.paypal.com/v1/notifications/certs/CERT-egypay-test";

    private static readonly Dictionary<string, string> PaypalTolerance = new() { ["EGYPAY_PAYPAL_WEBHOOK_TOLERANCE"] = "0" };

    private static string WorldRule(string gateway) =>
        """{"version":"1","rules":[{"id":"world","kind":"route","when":{"all":[{"attr":"customer.country","op":"exists"}]},"then":{"gateways":[{"gateway":"GATEWAY"}],"country_sensitive":true}}]}"""
            .Replace("GATEWAY", gateway, StringComparison.Ordinal);

    private static Func<EgypayConfig> InternationalArea(string driver, Dictionary<string, string>? extra) => () =>
    {
        var env = Providers.TestEnv(driver);
        env["EGYPAY_DRIVERS"] = driver;
        return EgypayTest.Config(env, extra ?? []);
    };

    /// <summary>Stripe answered from its fixtures, with the test clock set to now (the signed webhook helper signs at the current time).</summary>
    private static Provider StripeProvider(Harness h)
    {
        h.Clock.Set(DateTimeOffset.UtcNow);
        var http = Providers.FakeProvider("stripe");
        h.Context = h.Context.WithTransport(http);
        return http;
    }

    private static string OutgoingHeader(OutgoingRequest r, string name) =>
        r.Headers.FirstOrDefault(x => string.Equals(x.Name, name, StringComparison.OrdinalIgnoreCase)).Value ?? "";

    private static List<OutgoingRequest> SentTo(Provider p, string suffix) => p.Sent().Where(r => r.Url.EndsWith(suffix, StringComparison.Ordinal)).ToList();

    private static string BodyText(OutgoingRequest r) => r.Body is null ? "" : Encoding.UTF8.GetString(r.Body);

    private static CheckoutRequest UsdRequest(long minor, string reference)
    {
        var request = new CheckoutRequest(Usd(minor));
        if (reference.Length > 0)
        {
            request.Reference = reference;
        }
        request.ReturnUrl = "https://shop.example/return";
        return request;
    }

    private static CheckoutRequest CountryRequest(long minor, string country, string key)
    {
        var request = UsdRequest(minor, "");
        request.IdempotencyKey = key;
        request.Customer.Country = country;
        return request;
    }

    private static Task<long> ReviewRowsAsync(Harness h, long id) =>
        h.Db.Table(PaymentStore.Outbox).Where("payment_transaction_id", id).Where("kind", "needs_review").CountAsync();

    /// <summary>A recorded, signed PayPal webhook delivery.</summary>
    private static IncomingRequest PaypalDelivery(string name)
    {
        var file = (JsonObject)Json.Decode(RawFixture("paypal/deliveries.json"))!;
        var delivery = file["deliveries"]?[name] as JsonObject ?? throw new InvalidOperationException("no PayPal delivery " + name);
        var request = IncomingRequest.Post(Json.AsString(delivery["body"]) ?? "").WithHeader("content-type", "application/json");
        foreach (var (header, value) in (JsonObject)delivery["headers"]!)
        {
            request.WithHeader(header, Json.AsString(value) ?? "");
        }
        return request;
    }

    /// <summary>The PayPal area setup: the key store serves the test certificate.</summary>
    private static Task PaypalHarnessesAsync(Dictionary<string, string> extra, Func<Harness, Provider, Task> fn) =>
        EgypayTest.EnginesAsync(InternationalArea("paypal", extra), async h =>
        {
            h.Manager.SetKeyStore(new StaticKeyStore().Set(PaypalCertUrl, Encoding.UTF8.GetBytes(RawFixture("paypal/test-cert.pem"))));
            var http = Providers.FakeProvider("paypal");
            h.Context = h.Context.WithTransport(http);
            await fn(h, http);
        });

    private static async Task StartPaypalAsync(Harness h)
    {
        var started = await h.Payments().CheckoutAsync("paypal", UsdRequest(2073, PaypalTestReference), h.Context);
        Assert.Equal("https://www.sandbox.paypal.com/checkoutnow?token=5O190127TN364715T", started.Checkout.Action.Link);
    }

    [Fact]
    public async Task SIntl001ParallelStripeWebhooks()
    {
        await EgypayTest.EnginesAsync(InternationalArea("stripe", null), async h =>
        {
            var http = StripeProvider(h);
            var payments = h.Payments();
            var started = await payments.CheckoutAsync("stripe", UsdRequest(2073, "pay_fixture"), h.Context);
            Assert.Equal("https://checkout.stripe.com/c/pay/cs_test_fixture", started.Checkout.Action.Link);
            var create = http.Sent()[0];
            Assert.Equal("2026-12-16.endive", OutgoingHeader(create, "Stripe-Version"));
            Assert.Equal("egypay:pay_fixture:checkout", OutgoingHeader(create, "Idempotency-Key"));

            var signing = Providers.TestConfig("stripe");
            var paid = Providers.Fixture("stripe/webhook_paid.json");
            var request = Providers.SignedWebhook(signing, paid);
            await RaceWebhooksAsync(h, "stripe", request, "pay_fixture");
            await PaidOnceAsync(h, "pay_fixture");
            Assert.Equal(200, (await payments.HandleWebhookAsync("stripe", request, h.Context)).Status);
            var payment = await PaidOnceAsync(h, "pay_fixture");
            Assert.Equal(1, h.Events.Count<PaymentSucceeded>());
            Assert.Equal(Usd(2073), payment.Amount);

            // A dispute, delivered many times at once: one event.
            var dispute = Providers.SignedWebhook(signing, Providers.Fixture("stripe/webhook_dispute.json"));
            await DeliverConcurrentlyAsync(h, "stripe", dispute);
            Assert.Equal(1, h.Events.Count<PaymentDisputed>());

            // A forged delivery is refused before anything is looked up.
            var forged = IncomingRequest.Post(Json.Encode(paid)).WithHeader(
                StripeGateway.SignatureHeader, StripeGateway.SignatureHeaderValue("whsec_other", 1, Encoding.UTF8.GetBytes("{}")));
            Assert.Equal(401, (await payments.HandleWebhookAsync("stripe", forged, h.Context)).Status);

            var refund = await payments.RefundAsync("pay_fixture", new RefundRequest { Amount = Usd(500), RefundReference = "rf_stripe" }, h.Context);
            Assert.Equal("succeeded", refund.Status);
            var calls = SentTo(http, "/v1/refunds");
            Assert.Single(calls);
            Assert.Equal("egypay:rf_stripe:refund", OutgoingHeader(calls[0], "Idempotency-Key"));

            // Stripe's own refund event, delivered many times at once, counts nothing twice.
            var refunded = new JsonObject
            {
                ["id"] = "evt_test_fixture_refunded",
                ["object"] = "event",
                ["api_version"] = "2026-12-16.endive",
                ["type"] = "charge.refunded",
                ["data"] = new JsonObject
                {
                    ["object"] = new JsonObject
                    {
                        ["id"] = "ch_test_fixture",
                        ["object"] = "charge",
                        ["amount"] = 2073,
                        ["amount_refunded"] = 500,
                        ["currency"] = "usd",
                        ["payment_intent"] = "pi_test_fixture",
                        ["metadata"] = new JsonObject { ["egypay_reference"] = "pay_fixture" },
                    },
                },
            };
            await RaceWebhooksAsync(h, "stripe", Providers.SignedWebhook(signing, refunded), "pay_fixture");
            payment = await FindAsync(h, "pay_fixture");
            Assert.Equal(PaymentStatus.PartiallyRefunded, payment.Status);
            Assert.Equal(Usd(500), payment.Refunded);
        });
        Report.Scenario("S-INTL-001");
    }

    [Fact]
    public async Task SIntl002AStripeCardSavedFromTheWebhook()
    {
        await EgypayTest.EnginesAsync(InternationalArea("stripe", null), async h =>
        {
            CardScenarioHelpers.WithAppKey(h);
            var http = StripeProvider(h);
            var payments = h.Payments();
            Customer NewCustomer() => new() { Id = "cust-1", FirstName = "Test", LastName = "Customer", Email = "c@example.com", Phone = "0123" };
            var request = UsdRequest(2073, "pay_fixture");
            request.Customer = NewCustomer();
            request.Options["save_card"] = true;
            await payments.CheckoutAsync("stripe", request, h.Context);
            var form = BodyText(http.Sent()[0]);
            Assert.Contains("customer_creation=always", form, StringComparison.Ordinal);
            Assert.Contains("payment_intent_data%5Bsetup_future_usage%5D=off_session", form, StringComparison.Ordinal);

            // Only the signed webhook arrives: the card comes from the inquiry it triggers.
            var webhook = Providers.SignedWebhook(Providers.TestConfig("stripe"), Providers.Fixture("stripe/webhook_paid.json"));
            Assert.Equal(200, (await payments.HandleWebhookAsync("stripe", webhook, h.Context)).Status);
            var payment = await PaidOnceAsync(h, "pay_fixture");
            var inquiry = http.Sent().FirstOrDefault(r => r.Method == "GET");
            Assert.NotNull(inquiry);
            foreach (var expand in new[]
            {
                "expand%5B%5D=payment_intent&",
                "expand%5B%5D=payment_intent.latest_charge.balance_transaction",
                "expand%5B%5D=payment_intent.payment_method",
            })
            {
                Assert.Contains(expand, inquiry.Url + "&", StringComparison.Ordinal);
            }
            Assert.Equal("DE", payment.PayerCountry);
            Assert.Equal(Usd(1983), payment.Settled);
            var cards = await payments.SavedCardsAsync("cust-1", h.Context);
            Assert.Single(cards);
            var stored = await h.Db.Table("payment_saved_cards").Where("id", cards[0].Id).Select("provider_customer").FirstAsync();
            Assert.Equal("cus_test_fixture", stored!.TextOrNull("provider_customer"));
            Assert.Equal("4242", cards[0].LastFour);

            var charge = UsdRequest(2073, "pay_charge");
            charge.Customer = NewCustomer();
            var charged = await payments.ChargeSavedCardAsync(cards[0].Id, charge, h.Context);
            Assert.Equal(PaymentStatus.Paid, charged.Payment.Status);
            var calls = SentTo(http, "/v1/payment_intents");
            Assert.Single(calls);
            form = BodyText(calls[0]);
            foreach (var field in new[] { "customer=cus_test_fixture", "payment_method=pm_test_fixture", "off_session=true", "confirm=true" })
            {
                Assert.Contains(field, form, StringComparison.Ordinal);
            }
            Assert.Equal("egypay:pay_charge:charge", OutgoingHeader(calls[0], "Idempotency-Key"));
        });
        Report.Scenario("S-INTL-002");
    }

    [Fact]
    public async Task SIntl003AStripeCardFromAnotherCountry()
    {
        await EgypayTest.EnginesAsync(InternationalArea("stripe", new Dictionary<string, string> { ["EGYPAY_ROUTING_RULES"] = WorldRule("stripe") }), async h =>
        {
            StripeProvider(h);
            var started = await h.Payments().CheckoutRoutedAsync(CountryRequest(2073, "FR", "order-fr"), null, h.Context);
            var reference = started.Payment.Reference;
            Assert.Equal("world", started.Payment.RoutingRule);
            var paid = Json.Decode(RawFixture("stripe/webhook_paid.json").Replace("pay_fixture", reference, StringComparison.Ordinal));
            var request = Providers.SignedWebhook(Providers.TestConfig("stripe"), paid);
            // One delivery first, so the webhook (not a racing inquiry) settles it.
            Assert.Equal(200, (await h.Payments().HandleWebhookAsync("stripe", request, h.Context)).Status);
            await RaceWebhooksAsync(h, "stripe", request, reference);
            var payment = await PaidOnceAsync(h, reference);
            Assert.Equal("DE", payment.PayerCountry);
            Assert.True(payment.NeedsReview);
            Assert.Equal(1, await ReviewRowsAsync(h, payment.Id));
        });
        Report.Scenario("S-INTL-003");
    }

    [Fact]
    public async Task SIntl004ParallelPaypalWebhooks()
    {
        await PaypalHarnessesAsync(PaypalTolerance, async (h, _) =>
        {
            await StartPaypalAsync(h);
            var request = PaypalDelivery("capture_completed");
            await RaceWebhooksAsync(h, "paypal", request, PaypalTestReference);
            await PaidOnceAsync(h, PaypalTestReference);
            Assert.Equal(200, (await h.Payments().HandleWebhookAsync("paypal", request, h.Context)).Status);
            await PaidOnceAsync(h, PaypalTestReference);
            Assert.Equal(1, h.Events.Count<PaymentSucceeded>());

            // One changed byte and the signature no longer holds.
            var body = (byte[])request.Body.Clone();
            body[^10] ^= 1;
            var forged = IncomingRequest.Post(body);
            foreach (var name in PaypalGateway.TransmissionHeaders)
            {
                forged.WithHeader(name, request.Header(name) ?? "");
            }
            Assert.Equal(401, (await h.Payments().HandleWebhookAsync("paypal", forged, h.Context)).Status);
        });
        Report.Scenario("S-INTL-004");
    }

    [Fact]
    public async Task SIntl005AnApprovedPaypalOrderIsCapturedOnce()
    {
        await PaypalHarnessesAsync(PaypalTolerance, async (h, http) =>
        {
            await StartPaypalAsync(h);
            // The return, the approval webhook and reconciliation all reach the order at once.
            await ParallelAsync(RaceTasks, async _ =>
            {
                try
                {
                    await h.Payments().SyncAsync(PaypalTestReference, h.Context);
                }
                catch (EgypayException)
                {
                    // ignored
                }
            });
            await PaidOnceAsync(h, PaypalTestReference);
            var captures = SentTo(http, "/capture");
            Assert.Single(captures);
            Assert.Equal("egypay:" + PaypalTestReference + ":complete", OutgoingHeader(captures[0], "PayPal-Request-Id"));
            Assert.Equal(1, h.Events.Count<PaymentSucceeded>());
            var payment = await FindAsync(h, PaypalTestReference);
            Assert.Equal("DE", payment.PayerCountry);
            Assert.Equal(Usd(1970), payment.Settled);
            Assert.Equal("2GG279541U471931P", payment.TransactionId);

            // From now on PayPal reports the captured order.
            var captured = RawFixture("paypal/order_capture.json");
            var after = ProviderWith("paypal", [("*/v2/checkout/orders/*/capture", captured), ("*/v2/checkout/orders/*", captured)], null);
            h.Context = h.Context.WithTransport(after);
            var refund = await h.Payments().RefundAsync(PaypalTestReference, new RefundRequest { Amount = Usd(500), RefundReference = "rf_paypal" }, h.Context);
            Assert.Equal("succeeded", refund.Status);
            var calls = SentTo(after, "/v2/payments/captures/2GG279541U471931P/refund");
            Assert.Single(calls);
            Assert.Equal("egypay:rf_paypal:refund", OutgoingHeader(calls[0], "PayPal-Request-Id"));

            // PayPal's own refund event, many times at once: the total stays 5.00.
            await RaceWebhooksAsync(h, "paypal", PaypalDelivery("capture_refunded"), PaypalTestReference);
            payment = await FindAsync(h, PaypalTestReference);
            Assert.Equal(PaymentStatus.PartiallyRefunded, payment.Status);
            Assert.Equal(Usd(500), payment.Refunded);

            // A reversal is a dispute: one event, however often it arrives.
            await DeliverConcurrentlyAsync(h, "paypal", PaypalDelivery("capture_reversed"));
            Assert.Equal(1, h.Events.Count<PaymentDisputed>());
            // One token for everything.
            Assert.True(SentTo(http, "/v1/oauth2/token").Count + SentTo(after, "/v1/oauth2/token").Count <= 1, "token requests");
        });
        Report.Scenario("S-INTL-005");
    }

    [Fact]
    public async Task SIntl006ParallelPaypalApprovalsCaptureOnce()
    {
        await PaypalHarnessesAsync(PaypalTolerance, async (h, http) =>
        {
            await StartPaypalAsync(h);
            await RaceWebhooksAsync(h, "paypal", PaypalDelivery("order_approved"), PaypalTestReference);
            await PaidOnceAsync(h, PaypalTestReference);
            Assert.Single(SentTo(http, "/capture"));
            Assert.Equal(1, h.Events.Count<PaymentSucceeded>());
        });
        Report.Scenario("S-INTL-006");
    }

    [Fact]
    public async Task SIntl007APaypalPayerFromAnotherCountry()
    {
        await PaypalHarnessesAsync(new Dictionary<string, string> { ["EGYPAY_ROUTING_RULES"] = WorldRule("paypal") }, async (h, http) =>
        {
            var started = await h.Payments().CheckoutRoutedAsync(CountryRequest(2073, "FR", "order-fr"), null, h.Context);
            var reference = started.Payment.Reference;
            var failures = new System.Collections.Concurrent.ConcurrentBag<Exception>();
            await ParallelAsync(RaceTasks, async _ =>
            {
                try
                {
                    await h.Payments().SyncAsync(reference, h.Context);
                }
                catch (Exception error) when (error is EgypayException)
                {
                    failures.Add(error);
                }
            });
            Assert.True(failures.IsEmpty, $"inquiries failed: {failures.FirstOrDefault()?.Message}");
            var payment = await PaidOnceAsync(h, reference);
            Assert.Single(SentTo(http, "/capture"));
            Assert.Equal("DE", payment.PayerCountry);
            Assert.True(payment.NeedsReview);
            Assert.Equal(1, await ReviewRowsAsync(h, payment.Id));
        });
        Report.Scenario("S-INTL-007");
    }
}
