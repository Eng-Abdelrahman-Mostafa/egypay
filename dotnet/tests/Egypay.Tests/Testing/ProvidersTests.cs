using Egypay.Drivers;
using Egypay.Gateway;
using Egypay.Testing;
using Xunit;

namespace Egypay.Tests.Testing;

public sealed class ProvidersTests
{
    public static TheoryData<string> SignedDrivers() =>
        ["fake", "paymob", "fawry", "kashier", "geidea", "paysky", "opay", "fawaterak", "paytabs", "xpay", "stripe", "myfatoorah"];

    /// <summary>Every signing helper produces a webhook its own driver verifies.</summary>
    [Theory]
    [MemberData(nameof(SignedDrivers))]
    public async Task SignedWebhooksVerify(string driver)
    {
        var config = FixtureOwner(Providers.TestConfig(driver));
        var payload = driver == "fake"
            ? Json.Decode("""{"event_id":"e1","reference":"pay_1","status":"paid","amount_minor":100,"currency":"EGP"}""")
            : Providers.Fixture(driver + "/webhook_paid.json");
        Assert.NotNull(payload);
        var gateway = DriverRegistry.Lookup(driver)!;
        var request = Providers.SignedWebhook(config, payload);
        var verified = await gateway.VerifyWebhookAsync(Ctx.Background, config, request, new StaticKeyStore());
        Assert.NotNull(verified);

        // Signed with other credentials, it is refused.
        var other = FixtureOwner(Providers.TestConfig(driver));
        foreach (var key in DriverRegistry.ConfigKeysOf(driver).Secrets)
        {
            other.Credential(key, driver == "paysky" ? "6f74686572" : key == "webhook_secret" ? "whsec_other" : "other-" + key);
        }
        var forged = Providers.SignedWebhook(other, payload);
        await Assert.ThrowsAnyAsync<Exception>(() => gateway.VerifyWebhookAsync(Ctx.Background, config, forged, new StaticKeyStore()));
    }

    /// <summary>The recorded webhooks belong to the fixtures' merchant (PaySky) and profile (PayTabs).</summary>
    private static DriverConfig FixtureOwner(DriverConfig config) => config.Driver switch
    {
        "paysky" => config.Option("merchant_id", "45374").Option("terminal_id", "84949616"),
        "paytabs" => config.Option("profile_id", "12345"),
        _ => config,
    };

    [Fact]
    public async Task TheFakeProviderAnswersFromFixturesAndRefusesStrayRequests()
    {
        var provider = Providers.FakeProvider("paymob");
        var answer = await provider.SendAsync(Ctx.Background, new OutgoingRequest { Method = "POST", Url = "https://accept.paymob.com/api/auth/tokens" });
        Assert.Equal(200, answer.Status);
        Assert.NotEmpty(answer.Body);
        await Assert.ThrowsAsync<TransportException>(() => provider.SendAsync(Ctx.Background, new OutgoingRequest { Method = "GET", Url = "https://example.test/nothing" }));
        Assert.Equal(2, provider.Sent().Count);
        Assert.Contains("EGYPAY_FAWRY_SECURE_KEY", Providers.TestEnv("fawry").Keys);
    }
}
