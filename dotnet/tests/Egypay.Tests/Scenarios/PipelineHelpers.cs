using System.Text;
using Egypay.Gateway;
using Egypay.Store;
using Egypay.Testing;
using Xunit;
using static Egypay.Tests.Scenarios.Helpers;

namespace Egypay.Tests.Scenarios;

/// <summary>Helpers of the pipeline, race and international scenarios (the provider fixture flows).</summary>
internal static class PipelineHelpers
{
    public const string PipelineReference = "pay_fixture";

    /// <summary>How many tasks the race scenarios run at once.</summary>
    public const int RaceTasks = 16;

    public static Money Usd(long minor) => new(minor, "USD");

    /// <summary>A recorded fixture's text.</summary>
    public static string RawFixture(string path) => Encoding.UTF8.GetString(EmbeddedData.Read("fixtures/" + path));

    /// <summary>The config of driver's test account plus options (and the fake driver as the default).</summary>
    public static Func<EgypayConfig> DriverArea(string driver, IReadOnlyDictionary<string, string>? options = null) =>
        () => EgypayTest.Config(Providers.TestEnv(driver, options));

    /// <summary>Post a provider's webhook (its query, headers and body) to the driver's route.</summary>
    public static async Task<(int Code, string Body)> PostWebhookAsync(Harness h, string driver, IncomingRequest request)
    {
        var path = "/egypay/webhooks/" + driver;
        if (request.Query.Count > 0)
        {
            path += "?" + Form.Encode(request.Query.OrderBy(p => p.Name, StringComparer.Ordinal));
        }
        var response = await h.PostAsync(path, request);
        return (response.Status, response.Body);
    }

    public static void Expect2xx(int code, string body, string what) =>
        Assert.True(code is >= 200 and <= 299, $"{what} answered {code} {body}");

    /// <summary>Check out 10000 EGP on driver with reference pay_fixture.</summary>
    public static async Task<string> StartPipelineAsync(Harness h, string driver)
    {
        var request = new CheckoutRequest(Egp(10000), PipelineReference);
        request.Customer.FirstName = "Test";
        request.Customer.LastName = "Customer";
        request.Customer.Email = "customer@example.com";
        request.Customer.Phone = "01234567891";
        var started = await h.Payments().CheckoutAsync(driver, request, h.Context);
        Assert.Equal(PaymentStatus.Pending, started.Payment.Status);
        return started.Payment.Reference;
    }

    public static DriverConfig SigningConfig(string driver, IReadOnlyDictionary<string, string>? options)
    {
        var c = Providers.TestConfig(driver);
        foreach (var (k, v) in options ?? new Dictionary<string, string>())
        {
            c.Option(k, v);
        }
        return c;
    }

    /// <summary>
    /// Check out 10000 EGP on driver against its fixtures, then post the signed paid webhook twice:
    /// the payment is paid, and stays paid.
    /// </summary>
    public static Task SettlesAsync(string driver, IReadOnlyDictionary<string, string>? options) =>
        EgypayTest.EnginesAsync(DriverArea(driver, options), async h =>
        {
            h.Context = h.Context.WithTransport(Providers.FakeProvider(driver));
            await StartPipelineAsync(h, driver);
            var folder = driver == "paymob_legacy" ? "paymob" : driver;
            var webhook = Providers.SignedWebhook(SigningConfig(driver, options), Providers.Fixture(folder + "/webhook_paid.json"));
            for (var attempt = 0; attempt < 2; attempt++)
            {
                var (code, body) = await PostWebhookAsync(h, driver, webhook);
                if (code is < 200 or > 299)
                {
                    var errors = (await h.ReceiptsAsync()).Where(r => r.LastError is not null).Select(r => r.LastError);
                    Assert.Fail($"webhook {attempt} answered {code} {body}; receipt errors {string.Join("; ", errors)}");
                }
                Assert.Equal(PaymentStatus.Paid, (await FindAsync(h, PipelineReference)).Status);
            }
        });

    /// <summary>A Provider answering driver's API with its fixtures, after the answers in first (they win), with edit applied to each fixture's text.</summary>
    public static Provider ProviderWith(string driver, IReadOnlyList<(string Pattern, string Body)> first, Func<string, string, string>? edit)
    {
        var p = new Provider();
        foreach (var (pattern, body) in first)
        {
            p.Respond(pattern, body);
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

    /// <summary>
    /// Deliver request to driver RaceTasks times at once, one task in four running an inquiry
    /// instead; every delivery must answer 200.
    /// </summary>
    public static async Task RaceWebhooksAsync(Harness h, string driver, IncomingRequest request, string reference)
    {
        var statuses = new int[RaceTasks];
        await ParallelAsync(RaceTasks, async i =>
        {
            if (i % 4 == 3)
            {
                // An inquiry racing the webhooks may fail on a transient lock; the webhooks must
                // still settle exactly once.
                try
                {
                    await h.Payments().SyncAsync(reference, h.Context);
                }
                catch (Exception)
                {
                    // ignored
                }
                statuses[i] = 200;
                return;
            }
            statuses[i] = (await h.Payments().HandleWebhookAsync(driver, request, h.Context)).Status;
        });
        Assert.True(statuses.All(s => s == 200), $"{driver}: statuses {string.Join(",", statuses)}");
    }

    /// <summary>Deliver request RaceTasks times at once; every delivery must answer 200.</summary>
    public static async Task DeliverConcurrentlyAsync(Harness h, string driver, IncomingRequest request)
    {
        var statuses = new int[RaceTasks];
        await ParallelAsync(RaceTasks, async i => statuses[i] = (await h.Payments().HandleWebhookAsync(driver, request, h.Context)).Status);
        Assert.True(statuses.All(s => s == 200), $"{driver}: statuses {string.Join(",", statuses)}");
    }

    /// <summary>Check reference is paid with one transition to paid and one status_changed row.</summary>
    public static async Task<PaymentTransaction> PaidOnceAsync(Harness h, string reference)
    {
        var payment = await FindAsync(h, reference);
        Assert.Equal(PaymentStatus.Paid, payment.Status);
        Assert.Equal(1, await PaidTransitionsAsync(h, payment.Id));
        Assert.Equal(1, await StatusChangedRowsAsync(h, payment.Id));
        return payment;
    }
}
