using System.Text.Json.Nodes;
using Egypay.Gateway;
using Egypay.Store;
using Egypay.Testing;
using Egypay.Tests.Conformance;
using Xunit;
using static Egypay.Tests.Scenarios.CardScenarioHelpers;
using static Egypay.Tests.Scenarios.Helpers;

namespace Egypay.Tests.Scenarios;

/// <summary>The Kashier saved-card pipeline scenarios (S-PIPE-015..019).</summary>
[Collection(ScenarioCollection.Name)]
public sealed class PipelineCardScenarios
{
    private const string Customer = "01000000000";

    /// <summary>Kashier's API from its fixtures, with the transaction record moved to reference, after the answers in first.</summary>
    private static Provider PipeKashier(string reference, params (string Pattern, int Status, string Body)[] first) =>
        ProviderWith("kashier", first, (path, body) =>
            path == "kashier/transactions.json" ? body.Replace("\"0000000000\"", "\"" + reference + "\"", StringComparison.Ordinal) : body);

    private static void PipeCustomer(CheckoutRequest request, string id, string phone)
    {
        request.Customer.Id = id;
        request.Customer.FirstName = "Test";
        request.Customer.LastName = "Customer";
        request.Customer.Email = "customer@example.com";
        request.Customer.Phone = phone;
    }

    /// <summary>A save-card checkout of 10000 with reference pay_fixture.</summary>
    private static CheckoutRequest PipeSaveCardCheckout(string id, string phone)
    {
        var request = new CheckoutRequest(Egp(10000), FixtureReference);
        PipeCustomer(request, id, phone);
        request.Options["save_card"] = true;
        return request;
    }

    private static CheckoutRequest PipeCharge(string reference, string id, string phone)
    {
        var request = new CheckoutRequest(Egp(10000), reference);
        PipeCustomer(request, id, phone);
        return request;
    }

    /// <summary>Run fn on every engine with kashier configured from its test config and an application key for card tokens.</summary>
    private static Task PipeKashierHarnessesAsync(Func<Harness, Task> fn) =>
        EgypayTest.EnginesAsync(
            () => EgypayTest.Config(Providers.TestEnv("kashier")),
            async h =>
            {
                WithAppKey(h);
                await fn(h);
            });

    /// <summary>Run the saved-card checkout for the customer and post the signed paid webhook (2xx), with provider answering.</summary>
    private static async Task<IncomingRequest> PipeSavedCardCheckoutAsync(Harness h, Provider provider, string id, string phone)
    {
        h.Context = h.Context.WithTransport(provider);
        await h.Payments().CheckoutAsync("kashier", PipeSaveCardCheckout(id, phone), h.Context);
        var hook = Providers.SignedWebhook(Providers.TestConfig("kashier"), Providers.Fixture("kashier/webhook_paid.json"));
        Expect2xx(await PostWebhookAsync(h, "kashier", hook), "saved-card webhook");
        Assert.Equal(PaymentStatus.Paid, (await FindAsync(h, FixtureReference)).Status);
        return hook;
    }

    /// <summary>Save the customer's card through the saved-card checkout and return its id.</summary>
    private static async Task<long> PipeSavedCardAsync(Harness h, string id, string phone)
    {
        await PipeSavedCardCheckoutAsync(h, PipeKashier(FixtureReference), id, phone);
        return Assert.Single(await h.Payments().SavedCardsAsync(Customer, h.Context)).Id;
    }

    private static string? CardTokenOf(OutgoingRequest r)
    {
        if (r.Url != KashierOrdersUrl || r.Body is null)
        {
            return null;
        }
        try
        {
            return Json.Text(Json.Decode(r.Body), "/paymentMethod/card/cardToken");
        }
        catch (Exception)
        {
            return null;
        }
    }

    [Fact]
    public async Task SPipe015KashierSavesTheCardThenChargesIt()
    {
        await PipeKashierHarnessesAsync(async h =>
        {
            var provider = PipeKashier(FixtureReference);
            var hook = await PipeSavedCardCheckoutAsync(h, provider, Customer, "01234567891");
            Assert.True(provider.Sent().Any(r => r.Url.Contains("/v3/cards/customer", StringComparison.Ordinal)), "the customer's cards were fetched");
            var card = Assert.Single(await h.Payments().SavedCardsAsync(Customer, h.Context));
            Assert.Equal("kashier", card.Provider);
            Assert.Equal("2346", card.LastFour);
            // The provider retries: one card.
            Expect2xx(await PostWebhookAsync(h, "kashier", hook), "repeated webhook");
            Assert.Single(await h.Payments().SavedCardsAsync(Customer, h.Context));

            // Charging it settles on creation, from what Kashier says it charged.
            var charged = await h.Payments().ChargeSavedCardAsync(card.Id, PipeCharge("pay_charge", Customer, "01234567891"), h.Context);
            Assert.Equal(PaymentStatus.Paid, charged.Payment.Status);
            Assert.Equal("00000000-0000-4000-8000-000000000008", charged.Payment.ProviderReference);
            Assert.Equal(1, provider.Sent().Count(r => CardTokenOf(r) == "00000000-0000-4000-8000-000000000001"));
        });
        Report.Scenario("S-PIPE-015");
    }

    [Fact]
    public async Task SPipe016KashierKeepsNoCardMissingFromTheCustomersList()
    {
        await PipeKashierHarnessesAsync(async h =>
        {
            await PipeSavedCardCheckoutAsync(h, PipeKashier(FixtureReference), "another-customer", "0123");
            Assert.Empty(await h.Payments().SavedCardsAsync("another-customer", h.Context));
        });
        Report.Scenario("S-PIPE-016");
    }

    [Fact]
    public async Task SPipe017KashierSettlesWhenTheCardLookupFails()
    {
        (int Status, string Body)[] answers =
        [
            (500, """{"message": "down"}"""),
            // Kashier hasn't recorded the payment yet.
            (200, """{"body": []}"""),
        ];
        foreach (var (status, body) in answers)
        {
            await PipeKashierHarnessesAsync(async h =>
            {
                var provider = PipeKashier(
                    FixtureReference,
                    ("*/v3/payment/sessions/*/payment", status, body),
                    ("*/v2/aggregator/transactions*", status, body));
                // The signed outcome settles it, exactly as without a saved card.
                await PipeSavedCardCheckoutAsync(h, provider, Customer, "01234567891");
                Assert.Empty(await h.Payments().SavedCardsAsync(Customer, h.Context));
                Assert.Equal(0, provider.Sent().Count(r => r.Url.Contains("/v3/cards/customer", StringComparison.Ordinal)));
            });
        }
        Report.Scenario("S-PIPE-017");
    }

    [Fact]
    public async Task SPipe018AnAmbiguousTokenChargeIsNeverSentTwice()
    {
        await PipeKashierHarnessesAsync(async h =>
        {
            var card = await PipeSavedCardAsync(h, Customer, "01234567891");

            // The pay-with-token call breaks after it was sent: Kashier may have charged (its
            // records show the charge, for the amount asked).
            var records = FixtureObject("kashier/transactions.json");
            var record = (JsonObject)records["body"]![0]!;
            record["merchantOrderId"] = "pay_charge";
            record["totalAuthorizedAmount"] = "100";
            record["totalCapturedAmount"] = "100";
            var provider = PipeKashier(
                "pay_charge",
                ("*/v3/orders", 502, "bad gateway"),
                ("*/v2/aggregator/transactions*", 200, Json.Encode(records)));
            h.Context = h.Context.WithTransport(provider);
            var failure = await EgypayTest.RejectionAsync(() => h.Payments().ChargeSavedCardAsync(card, PipeCharge("pay_charge", Customer, "01234567891"), h.Context));
            var ge = EgypayException.From(failure);
            Assert.True(ge.IsAmbiguous && !ge.AllowsFailover, $"charge error {ge.Code} (ambiguous and no failover expected)");
            var payment = await FindAsync(h, "pay_charge");
            Assert.Equal(PaymentStatus.Pending, payment.Status);
            Assert.Null(payment.ProviderReference);
            // Retrying the same reference doesn't charge again.
            try
            {
                await h.Payments().ChargeSavedCardAsync(card, PipeCharge("pay_charge", Customer, "01234567891"), h.Context);
            }
            catch (Exception)
            {
                // the reference is taken
            }
            Assert.Equal(1, provider.Sent().Count(r => r.Url == KashierOrdersUrl));

            // Kashier's records show it went through: the sync settles it by the reference.
            var synced = await h.Payments().SyncAsync("pay_charge", h.Context);
            Assert.Equal(PaymentStatus.Paid, synced?.Status);
            Assert.Equal("00000000-0000-4000-8000-000000000002", synced?.ProviderReference);
            Assert.True(
                provider.Sent().Any(r => r.Url.Contains("/v2/aggregator/transactions", StringComparison.Ordinal) && r.Url.Contains("search=pay_charge", StringComparison.Ordinal)),
                "the transaction search was made by the reference");
            Assert.Equal(0, provider.Sent().Count(r => r.Url.Contains("/v3/payment/sessions/", StringComparison.Ordinal)));
        });
        Report.Scenario("S-PIPE-018");
    }

    [Fact]
    public async Task SPipe019ATokenChargeAwaiting3DSecureSettlesOnce()
    {
        await PipeKashierHarnessesAsync(async h =>
        {
            var card = await PipeSavedCardAsync(h, Customer, "01234567891");

            var pending = FixtureObject("kashier/pay_with_token.json");
            var response = (JsonObject)pending["response"]!;
            response["status"] = "AUTHENTICATION_INITIATED";
            response["authentication"] = new JsonObject { ["redirectUrl"] = "https://test-fep.kashier.io/3ds/abc" };
            h.Context = h.Context.WithTransport(PipeKashier("pay_3ds", ("*/v3/orders", 200, Json.Encode(pending))));
            var started = await h.Payments().ChargeSavedCardAsync(card, PipeCharge("pay_3ds", Customer, "0123"), h.Context);
            Assert.Equal(PaymentStatus.RequiresAction, started.Payment.Status);

            // The customer passes 3-D Secure; Kashier's signed webhook arrives, twice.
            var paid = FixtureObject("kashier/webhook_paid.json");
            var data = (JsonObject)paid["data"]!;
            data["merchantOrderId"] = "pay_3ds";
            data["kashierOrderId"] = "00000000-0000-4000-8000-000000000008";
            data["transactionId"] = "TX-3DS";
            var hook = Providers.SignedWebhook(Providers.TestConfig("kashier"), paid);
            for (var i = 0; i < 2; i++)
            {
                Expect2xx(await PostWebhookAsync(h, "kashier", hook), "3-D Secure webhook");
            }
            Assert.Equal(PaymentStatus.Paid, (await FindAsync(h, "pay_3ds")).Status);
            Assert.Equal(1, await h.Db.Table(PaymentStore.Events).Where("payment_transaction_id", started.Payment.Id).Where("to_status", "paid").CountAsync());
        });
        Report.Scenario("S-PIPE-019");
    }
}
