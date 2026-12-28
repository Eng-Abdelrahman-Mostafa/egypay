using System.Text;
using System.Text.Json;
using System.Text.Json.Nodes;
using Egypay.Drivers;
using Egypay.Events;
using Egypay.Gateway;
using Egypay.Payouts;
using Egypay.Settings;
using Egypay.Store;
using Egypay.Testing;
using Egypay.Tests.Conformance;
using Xunit;
using static Egypay.Tests.Scenarios.Helpers;

namespace Egypay.Tests.Scenarios;

/// <summary>Helpers of the saved-card and payout scenarios.</summary>
internal static class CardScenarioHelpers
{
    /// <summary>The reference the Kashier fixtures' transaction records carry.</summary>
    public const string FixtureReference = "pay_fixture";

    /// <summary>Kashier's order (pay with token) URL.</summary>
    public const string KashierOrdersUrl = "https://test-fep.kashier.io/v3/orders";

    /// <summary>Give the harness's manager a fresh application key for card tokens and payout destinations.</summary>
    public static Crypt WithAppKey(Harness h)
    {
        var crypt = Crypt.Create(Crypt.GenerateKey(Cipher.Aes256Cbc), Cipher.Aes256Cbc);
        h.Manager.SetEncrypter(crypt);
        return crypt;
    }

    /// <summary>A recorded fixture's text.</summary>
    public static string RawFixture(string path) =>
        Encoding.UTF8.GetString(EmbeddedData.TryRead("fixtures/" + path) ?? throw new InvalidOperationException("no fixture " + path));

    /// <summary>A fixture parsed as an object (a fresh copy).</summary>
    public static JsonObject FixtureObject(string path) => (JsonObject)Json.Decode(RawFixture(path))!;

    /// <summary>driver's API from its fixtures (each body passed through edit), after the scripted answers in first.</summary>
    public static Provider ProviderWith(string driver, IEnumerable<(string Pattern, int Status, string Body)> first, Func<string, string, string>? edit)
    {
        var p = new Provider();
        foreach (var (pattern, status, body) in first)
        {
            p.RespondStatus(pattern, status, body);
        }
        foreach (var (path, pattern) in Providers.Fixtures)
        {
            if (pattern.Length == 0 || !path.StartsWith(driver + "/", StringComparison.Ordinal))
            {
                continue;
            }
            var body = RawFixture(path);
            if (edit is not null)
            {
                body = edit(path, body);
            }
            p.Respond(pattern, body);
        }
        return p;
    }

    /// <summary>Post a provider's webhook to the driver's route (its query sorted by key).</summary>
    public static Task<Egypay.Http.HttpResponse> PostWebhookAsync(Harness h, string driver, IncomingRequest request)
    {
        var path = "/egypay/webhooks/" + driver;
        if (request.Query.Count > 0)
        {
            var pairs = request.Query.OrderBy(q => q.Name, StringComparer.Ordinal)
                .Select(q => Uri.EscapeDataString(q.Name) + "=" + Uri.EscapeDataString(q.Value));
            path += "?" + string.Join("&", pairs);
        }
        return h.PostAsync(path, request);
    }

    public static void Expect2xx(Egypay.Http.HttpResponse response, string what) =>
        Assert.True(response.Status is >= 200 and <= 299, $"{what} answered {response.Status} {response.Body}");
}

/// <summary>The saved-card and payout scenarios (S-CARD-*) and the card races (S-CONC-011, S-CONC-013).</summary>
[Collection(ScenarioCollection.Name)]
public sealed class CardScenarios
{
    private const string FakeHook = "/egypay/webhooks/fake";
    private const int CardRaceTasks = 16;
    private const string CardRaceCustomer = "01000000000";

    private static CheckoutRequest CardCheckout(long minor, string customer, bool save)
    {
        var request = new CheckoutRequest(Egp(minor));
        request.Customer.Id = customer;
        request.Customer.FirstName = "Mona";
        request.Customer.LastName = "Adel";
        request.Customer.Email = "mona@example.test";
        request.Customer.Phone = "+201000000000";
        if (save)
        {
            request.Options["save_card"] = true;
        }
        return request;
    }

    /// <summary>
    /// Check out 1000 for customer with save_card and settle it with a signed webhook carrying the
    /// fake's token for the reference.
    /// </summary>
    private static async Task<string> SaveACardAsync(Harness h, string customer)
    {
        var reference = (await h.Payments().CheckoutAsync("fake", CardCheckout(1000, customer, true), h.Context)).Payment.Reference;
        var hook = FakeGateway.Webhook(FakeGateway.TestSecret, new JsonObject
        {
            ["reference"] = reference,
            ["status"] = "paid",
            ["amount_minor"] = 1000,
            ["currency"] = "EGP",
            ["card_token"] = FakeGateway.TokenFor(reference),
            ["card_last_four"] = "4242",
            ["card_brand"] = "visa",
        });
        Assert.Equal(200, (await h.PostAsync(FakeHook, hook)).Status);
        return reference;
    }

    [Fact]
    public async Task SCard001ASavedCardIsChargedOnItsGatewayForItsCustomerOnly()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            CardScenarioHelpers.WithAppKey(h);
            var payments = h.Payments();
            var first = await SaveACardAsync(h, "cust-1");

            var cards = await payments.SavedCardsAsync("cust-1", h.Context);
            var card = Assert.Single(cards);
            Assert.Equal("4242", card.LastFour);
            Assert.Equal("fake", card.Provider);
            Assert.Equal(first, card.Reference);
            Assert.NotNull(card.Token);
            Assert.NotEqual(FakeGateway.TokenFor(first), card.Token);
            Assert.DoesNotContain(FakeGateway.TokenFor(first), card.Token, StringComparison.Ordinal);
            Assert.False(card.ToJson().ContainsKey("token"), "the serialized card has its token");
            Assert.DoesNotContain(card.Token!, JsonSerializer.Serialize(card), StringComparison.Ordinal);
            Assert.DoesNotContain(card.Token!, card.ToString(), StringComparison.Ordinal);

            var again = FakeGateway.Webhook(FakeGateway.TestSecret, new JsonObject
            {
                ["event_id"] = "evt_again",
                ["reference"] = first,
                ["status"] = "paid",
                ["amount_minor"] = 1000,
                ["currency"] = "EGP",
                ["card_token"] = FakeGateway.TokenFor(first),
            });
            Assert.Equal(200, (await h.PostAsync(FakeHook, again)).Status);
            Assert.Single(await payments.SavedCardsAsync("cust-1", h.Context));

            var charged = await payments.ChargeSavedCardAsync(card.Id, CardCheckout(7500, "cust-1", false), h.Context);
            Assert.Equal(PaymentStatus.Paid, charged.Payment.Status);
            Assert.Equal("fake", charged.Payment.Provider);
            var charge = Assert.Single(h.Fake.SavedCardCharges());
            Assert.Equal(charged.Payment.Reference, charge.Reference);
            Assert.Equal(FakeGateway.TokenFor(first), charge.Token);
            Assert.Equal(2, h.Events.Count<PaymentSucceeded>());

            await ExpectCodeAsync(() => payments.ChargeSavedCardAsync(card.Id, CardCheckout(7500, "cust-2", false), h.Context), "invalid_request");

            await payments.DeleteSavedCardAsync(card.Id, h.Context);
            Assert.Empty(await payments.SavedCardsAsync("cust-1", h.Context));
            await ExpectCodeAsync(() => payments.ChargeSavedCardAsync(card.Id, CardCheckout(7500, "cust-1", false), h.Context), "not_found");
        });
        Report.Scenario("S-CARD-001");
    }

    [Fact]
    public async Task SCard002CardsAreKeptOnlyWhenAskedAndForAPaymentThatSucceeded()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            CardScenarioHelpers.WithAppKey(h);
            var payments = h.Payments();
            var reference = (await payments.CheckoutAsync("fake", CardCheckout(1000, "cust-3", false), h.Context)).Payment.Reference;
            var hook = FakeGateway.Webhook(FakeGateway.TestSecret, new JsonObject
            {
                ["reference"] = reference,
                ["status"] = "paid",
                ["amount_minor"] = 1000,
                ["currency"] = "EGP",
                ["card_token"] = "tok_x",
            });
            Assert.Equal(200, (await h.PostAsync(FakeHook, hook)).Status);
            Assert.Equal(PaymentStatus.Paid, (await FindAsync(h, reference)).Status);
            Assert.Empty(await payments.SavedCardsAsync("cust-3", h.Context));

            reference = (await payments.CheckoutAsync("fake", CardCheckout(1000, "cust-3", true), h.Context)).Payment.Reference;
            hook = FakeGateway.Webhook(FakeGateway.TestSecret, new JsonObject
            {
                ["reference"] = reference,
                ["status"] = "failed",
                ["card_token"] = "tok_y",
            });
            Assert.Equal(200, (await h.PostAsync(FakeHook, hook)).Status);
            Assert.Equal(PaymentStatus.Failed, (await FindAsync(h, reference)).Status);
            Assert.Empty(await payments.SavedCardsAsync("cust-3", h.Context));
            Assert.Equal(0, await h.CountAsync(PaymentStore.SavedCards));
        });
        Report.Scenario("S-CARD-002");
    }

    [Fact]
    public async Task SCard003PayoutsAreIdempotentAndNeverResentWhenTheOutcomeIsUnknown()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            var crypt = CardScenarioHelpers.WithAppKey(h);
            var payouts = new FakePayouts();
            h.Manager.ExtendPayouts(payouts);
            var service = h.Payments().Payouts();
            static PayoutRequest Request() => new PayoutRequest(Egp(25000), "wallet", "01012345678", "payout-1").WithRecipientName("Mona Adel");

            var sent = await service.SendAsync("fake", Request(), h.Context);
            Assert.Equal("…5678", sent.DestinationHint);
            Assert.False(sent.Destination == "01012345678" || sent.Destination.Contains("5678", StringComparison.Ordinal), "the destination is stored in plain text");
            Assert.Equal("01012345678", crypt.DecryptString(sent.Destination));
            Assert.False(sent.ToJson().ContainsKey("destination"), "the serialized payout has its destination");
            Assert.DoesNotContain(sent.Destination, JsonSerializer.Serialize(sent), StringComparison.Ordinal);
            var printed = Request().ToString();
            Assert.False(printed.Contains("01012345678", StringComparison.Ordinal), $"the request prints its destination: {printed}");

            var again = await service.SendAsync("fake", Request(), h.Context);
            Assert.Equal(sent.Reference, again.Reference);
            Assert.Single(payouts.Sent());

            await ExpectCodeAsync(() => service.SendAsync("fake", new PayoutRequest(Egp(25000), "wallet", "01099999999", "payout-1"), h.Context), "idempotency_conflict");

            payouts.FailNext(Errors.TimedOut("fake"));
            static PayoutRequest Second() => new(Egp(1000), "wallet", "01011111111", "payout-2");
            Assert.NotEqual("", await EgypayTest.CodeAsync(() => service.SendAsync("fake", Second(), h.Context)));
            var pending = await service.SendAsync("fake", Second(), h.Context);
            Assert.Equal(PayoutStatus.Pending, pending.PayoutStatus);
            Assert.NotNull(pending.LastError);
            Assert.Single(payouts.Sent());

            payouts.SetStatus(pending.Reference, PayoutStatus.Succeeded);
            var done = await service.SyncAsync(pending.Reference, h.Context);
            Assert.Equal(PayoutStatus.Succeeded, done.PayoutStatus);
            Assert.NotNull(done.CompletedAt);
            Assert.Equal(2, await h.CountAsync(PaymentStore.Payouts));
        });
        Report.Scenario("S-CARD-003");
    }

    [Fact]
    public async Task SCard004PayoutProviderCallsAreRefusedInsideADatabaseTransaction()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            CardScenarioHelpers.WithAppKey(h);
            var payouts = new FakePayouts();
            h.Manager.ExtendPayouts(payouts);
            var service = h.Payments().Payouts();
            static PayoutRequest Request() => new(Egp(5000), "wallet", "01012345678", "payout-tx");

            // The refusal is kept and the transaction commits, so a row written before the check
            // would stay.
            var refused = "";
            await PaymentStore.TransactionAsync(h.Manager.Bind(h.Context), async () =>
            {
                refused = await EgypayTest.CodeAsync(() => service.SendAsync("fake", Request(), h.Context));
            });
            Assert.Equal("framework", refused);
            Assert.Empty(payouts.Sent());
            Assert.Equal(0, await h.CountAsync(PaymentStore.Payouts));

            var sent = await service.SendAsync("fake", Request(), h.Context);
            Assert.Single(payouts.Sent());
            Assert.Equal(PayoutStatus.Pending, sent.PayoutStatus);

            payouts.SetStatus(sent.Reference, PayoutStatus.Succeeded);
            refused = "";
            await PaymentStore.TransactionAsync(h.Manager.Bind(h.Context), async () =>
            {
                refused = await EgypayTest.CodeAsync(() => service.SyncAsync(sent.Reference, h.Context));
            });
            Assert.Equal("framework", refused);
            var still = await service.FindAsync(sent.Reference, h.Context);
            Assert.NotNull(still);
            Assert.Equal(PayoutStatus.Pending, still.PayoutStatus);

            var done = await service.SyncAsync(sent.Reference, h.Context);
            Assert.Equal(PayoutStatus.Succeeded, done.PayoutStatus);
        });
        Report.Scenario("S-CARD-004");
    }

    // The card races.

    /// <summary>Run fn on every engine with kashier configured from its test config.</summary>
    private static Task KashierCardHarnessesAsync(Func<Harness, Task> fn) =>
        EgypayTest.EnginesAsync(
            () => EgypayTest.Config(Providers.TestEnv("kashier"), new Dictionary<string, string> { ["EGYPAY_DRIVERS"] = "backup,kashier" }),
            async h =>
            {
                CardScenarioHelpers.WithAppKey(h);
                await fn(h);
            });

    /// <summary>Kashier's API from its fixtures with the transaction record of reference, after the answers in first.</summary>
    private static Provider KashierCardProvider(string reference, bool amount100, params (string Pattern, int Status, string Body)[] first) =>
        CardScenarioHelpers.ProviderWith("kashier", first, (_, body) =>
        {
            body = body.Replace("\"0000000000\"", "\"" + reference + "\"", StringComparison.Ordinal);
            if (amount100)
            {
                body = body.Replace("\"105\"", "\"100\"", StringComparison.Ordinal);
            }
            return body;
        });

    private static CheckoutRequest KashierRequest(string reference, bool save)
    {
        var request = new CheckoutRequest(Egp(10000), reference);
        request.Customer.Id = CardRaceCustomer;
        request.Customer.FirstName = "Test";
        request.Customer.LastName = "Customer";
        request.Customer.Email = "c@example.com";
        request.Customer.Phone = "0123";
        if (save)
        {
            request.Options["save_card"] = true;
        }
        return request;
    }

    /// <summary>
    /// Deliver request to kashier CardRaceTasks times at once, with inquiries mixed in (an inquiry
    /// may fail on a transient lock; the webhooks must still settle once).
    /// </summary>
    private static async Task RaceKashierWebhooksAsync(Harness h, IncomingRequest request, string reference)
    {
        var codes = new int[CardRaceTasks];
        await ParallelAsync(CardRaceTasks, async i =>
        {
            if (i % 4 == 3)
            {
                try
                {
                    await h.Payments().SyncAsync(reference, h.Context);
                }
                catch (Exception)
                {
                    // a transient lock
                }
                codes[i] = 200;
                return;
            }
            codes[i] = (await h.PostAsync("/egypay/webhooks/kashier", request)).Status;
        });
        for (var i = 0; i < codes.Length; i++)
        {
            Assert.True(codes[i] == 200, $"task {i} answered {codes[i]} ({string.Join(",", codes)})");
        }
    }

    /// <summary>reference is paid with one transition to paid and one status_changed row.</summary>
    private static async Task SettledOnceAsync(Harness h, string reference)
    {
        var payment = await FindAsync(h, reference);
        Assert.Equal(PaymentStatus.Paid, payment.Status);
        Assert.Equal(1, await PaidTransitionsAsync(h, payment.Id));
        Assert.Equal(1, await StatusChangedRowsAsync(h, payment.Id));
    }

    [Fact]
    public async Task SConc011ParallelKashierWebhooksSaveOneCardAndSettleOnce()
    {
        await KashierCardHarnessesAsync(async h =>
        {
            var provider = KashierCardProvider(CardScenarioHelpers.FixtureReference, false);
            h.Context = h.Context.WithTransport(provider);
            var payments = h.Payments();
            var reference = (await payments.CheckoutAsync("kashier", KashierRequest(CardScenarioHelpers.FixtureReference, true), h.Context)).Payment.Reference;
            var hook = Providers.SignedWebhook(Providers.TestConfig("kashier"), Providers.Fixture("kashier/webhook_paid.json"));
            await RaceKashierWebhooksAsync(h, hook, reference);
            await SettledOnceAsync(h, reference);
            Assert.Equal(1, await h.Db.Table(PaymentStore.SavedCards).Where("customer", CardRaceCustomer).CountAsync());

            var cards = await payments.SavedCardsAsync(CardRaceCustomer, h.Context);
            var card = Assert.Single(cards);
            var ok = new bool[CardRaceTasks];
            await ParallelAsync(CardRaceTasks, async i =>
            {
                try
                {
                    await payments.ChargeSavedCardAsync(card.Id, KashierRequest("pay_charge", false), h.Context);
                    ok[i] = true;
                }
                catch (Exception)
                {
                    ok[i] = false;
                }
            });
            Assert.True(ok.Any(v => v), "no charge succeeded");
            await SettledOnceAsync(h, "pay_charge");
            Assert.Equal(1, provider.Sent().Count(r => r.Url == CardScenarioHelpers.KashierOrdersUrl));
            Assert.Equal(2, h.Events.Count<PaymentSucceeded>());
        });
        Report.Scenario("S-CONC-011");
    }

    [Fact]
    public async Task SConc013ParallelWebhooksSettleA3DSecureTokenChargeOnce()
    {
        await KashierCardHarnessesAsync(async h =>
        {
            var signing = Providers.TestConfig("kashier");
            var payments = h.Payments();
            var start = h.Context;

            // A card saved by an earlier payment.
            h.Context = start.WithTransport(KashierCardProvider(CardScenarioHelpers.FixtureReference, true));
            await payments.CheckoutAsync("kashier", KashierRequest(CardScenarioHelpers.FixtureReference, true), h.Context);
            var paid = Providers.SignedWebhook(signing, Providers.Fixture("kashier/webhook_paid.json"));
            Assert.Equal(200, (await h.PostAsync("/egypay/webhooks/kashier", paid)).Status);
            var card = Assert.Single(await payments.SavedCardsAsync(CardRaceCustomer, h.Context));

            // The charge waits for 3-D Secure.
            var pending = CardScenarioHelpers.FixtureObject("kashier/pay_with_token.json");
            var response = (JsonObject)pending["response"]!;
            response["status"] = "AUTHENTICATION_INITIATED";
            response["authentication"] = new JsonObject { ["redirectUrl"] = "https://test-fep.kashier.io/3ds/abc" };
            h.Context = start.WithTransport(KashierCardProvider("pay_3ds", true, ("*/v3/orders", 200, Json.Encode(pending))));
            var started = await payments.ChargeSavedCardAsync(card.Id, KashierRequest("pay_3ds", false), h.Context);
            Assert.Equal(PaymentStatus.RequiresAction, started.Payment.Status);

            var hook = CardScenarioHelpers.FixtureObject("kashier/webhook_paid.json");
            var data = (JsonObject)hook["data"]!;
            data["merchantOrderId"] = "pay_3ds";
            data["kashierOrderId"] = "00000000-0000-4000-8000-000000000008";
            data["transactionId"] = "TX-3DS";
            var signed = Providers.SignedWebhook(signing, hook);
            await RaceKashierWebhooksAsync(h, signed, "pay_3ds");
            await SettledOnceAsync(h, "pay_3ds");
            Assert.Equal(2, h.Events.Count<PaymentSucceeded>());
        });
        Report.Scenario("S-CONC-013");
    }
}
