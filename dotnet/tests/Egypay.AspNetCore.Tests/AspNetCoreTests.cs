using System.Net;
using System.Security.Claims;
using System.Text;
using System.Text.Json.Nodes;
using Egypay.Drivers;
using Egypay.Events;
using Egypay.Gateway;
using Egypay.Testing;
using Microsoft.AspNetCore.Authentication;
using Microsoft.AspNetCore.Builder;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.TestHost;
using Microsoft.Extensions.Configuration;
using Microsoft.Extensions.DependencyInjection;
using Microsoft.Extensions.Diagnostics.HealthChecks;
using Microsoft.Extensions.Logging;
using Microsoft.Extensions.Options;
using Xunit;

namespace Egypay.AspNetCore.Tests;

public sealed class Received : IEgypayEventHandler<PaymentSucceeded>, IEgypayEventHandler
{
    public static readonly List<string> Seen = [];

    public Task HandleAsync(PaymentSucceeded egypayEvent, Ctx ctx)
    {
        lock (Seen)
        {
            Seen.Add("succeeded:" + egypayEvent.Payment.Reference);
        }
        return Task.CompletedTask;
    }

    public Task HandleAsync(EgypayEvent egypayEvent, Ctx ctx)
    {
        lock (Seen)
        {
            Seen.Add("any:" + egypayEvent.GetType().Name);
        }
        return Task.CompletedTask;
    }
}

public sealed class AspNetCoreTests : IAsyncLifetime
{
    private readonly string _dir = Path.Combine(Path.GetTempPath(), "egypay-aspnet-" + Guid.NewGuid().ToString("N"));
    private WebApplication? _app;

    private HttpClient Client => _app!.GetTestClient();

    private EgypayManager Manager => _app!.Services.GetRequiredService<EgypayManager>();

    public ValueTask InitializeAsync() => StartAsync(definePolicy: false);

    private async ValueTask StartAsync(bool definePolicy)
    {
        Directory.CreateDirectory(_dir);
        var builder = WebApplication.CreateBuilder();
        builder.WebHost.UseTestServer();
        builder.Logging.ClearProviders();
        builder.Configuration.AddInMemoryCollection(new Dictionary<string, string?>
        {
            ["ConnectionStrings:Egypay"] = "sqlite:" + Path.Combine(_dir, "app.db"),
            ["Egypay:AppUrl"] = "https://shop.test",
            ["Egypay:Default"] = "fake",
            ["Egypay:Fake:Secret"] = FakeGateway.TestSecret,
            ["Egypay:StatusRoute"] = "true",
            ["Egypay:Return:SuccessUrl"] = "/paid",
            ["Egypay:Routing:AdminRoutes"] = "true",
        });
        builder.Services.AddEgypay(o =>
        {
            o.Migrate = true;
            o.TenantOf = http => ValueTask.FromResult<string?>(http.Request.Headers["X-Tenant"].FirstOrDefault());
        });
        builder.Services.AddScoped<IEgypayEventHandler<PaymentSucceeded>, Received>();
        builder.Services.AddScoped<IEgypayEventHandler, Received>();
        builder.Services.AddHealthChecks().AddEgypay();
        if (definePolicy)
        {
            builder.Services.AddAuthorizationBuilder().AddPolicy(EgypayDefaults.AdminPolicy, p => p.RequireAuthenticatedUser());
        }
        builder.Services.AddAuthentication("Test").AddScheme<AuthenticationSchemeOptions, HeaderAuth>("Test", null);
        _app = builder.Build();
        _app.UseAuthentication();
        _app.UseAuthorization();
        _app.MapEgypay();
        await _app.StartAsync();
    }

    public async ValueTask DisposeAsync()
    {
        if (_app is not null)
        {
            await _app.StopAsync();
            await _app.DisposeAsync();
        }
        Microsoft.Data.Sqlite.SqliteConnection.ClearAllPools();
        try
        {
            Directory.Delete(_dir, true);
        }
        catch (IOException)
        {
            // Left for the OS to clean.
        }
    }

    [Fact]
    public void OptionsComeFromTheConfigurationSection()
    {
        var config = Manager.Config;
        Assert.Equal("fake", config.Default);
        Assert.Equal("https://shop.test", config.AppUrl);
        Assert.True(config.StatusRoute);
        Assert.Equal("/paid", config.Returns.SuccessUrl);
        Assert.NotNull(Manager.Database);
    }

    [Fact]
    public void VariableNamesFollowTheEnvironmentConvention()
    {
        Assert.Equal("EGYPAY_WEBHOOK_QUEUE_NAME", ConfigurationEnv.VariableName("Webhook:QueueName"));
        Assert.Equal("EGYPAY_PAYMOB_API_KEY", ConfigurationEnv.VariableName("Paymob:ApiKey"));
        Assert.Equal("EGYPAY_MODE", ConfigurationEnv.VariableName("EGYPAY_MODE"));
        Assert.Equal("EGYPAY_HTTP_TIMEOUT", ConfigurationEnv.VariableName("http_timeout"));
        var read = ConfigurationEnv.Reader(
            new ConfigurationBuilder().AddInMemoryCollection(new Dictionary<string, string?> { ["Egypay:Mode"] = "sandbox", ["Egypay:Prefix"] = "pay" }).Build(),
            "Egypay",
            key => key == "EGYPAY_MODE" ? "live" : null);
        Assert.Equal("live", read("EGYPAY_MODE"));
        Assert.Equal("pay", read("EGYPAY_PREFIX"));
    }

    [Fact]
    public async Task CheckoutThenASignedWebhookMarksThePaymentPaid()
    {
        var payments = Manager.Payments();
        var started = await payments.CheckoutAsync("fake", new CheckoutRequest(new Money(15000, "EGP")) { Description = "Course" });
        var reference = started.Payment.Reference;
        Assert.Equal(PaymentStatus.Pending, started.Payment.Status);

        var webhook = FakeGateway.PaidWebhook(reference, new Money(15000, "EGP"));
        using var request = new HttpRequestMessage(HttpMethod.Post, "/egypay/webhooks/fake") { Content = new ByteArrayContent(webhook.Body) };
        request.Content.Headers.ContentType = new System.Net.Http.Headers.MediaTypeHeaderValue("application/json");
        request.Headers.TryAddWithoutValidation(FakeGateway.SignatureHeader, webhook.Header(FakeGateway.SignatureHeader));
        using var response = await Client.SendAsync(request, TestContext.Current.CancellationToken);
        Assert.Equal(HttpStatusCode.OK, response.StatusCode);

        var found = await payments.FindOrFailAsync(reference);
        Assert.Equal(PaymentStatus.Paid, found.Status);
        lock (Received.Seen)
        {
            Assert.Contains("succeeded:" + reference, Received.Seen);
            Assert.Contains("any:PaymentSucceeded", Received.Seen);
        }

        using var status = await Client.GetAsync("/egypay/transactions/" + reference, TestContext.Current.CancellationToken);
        Assert.Equal(HttpStatusCode.OK, status.StatusCode);
        var body = JsonNode.Parse(await status.Content.ReadAsStringAsync(TestContext.Current.CancellationToken))!;
        Assert.Equal("paid", body["status"]?.GetValue<string>());
    }

    [Fact]
    public async Task ATamperedWebhookIsRejected()
    {
        using var request = new HttpRequestMessage(HttpMethod.Post, "/egypay/webhooks/fake") { Content = new StringContent("{\"reference\":\"pay_x\",\"status\":\"paid\"}", Encoding.UTF8, "application/json") };
        request.Headers.TryAddWithoutValidation(FakeGateway.SignatureHeader, "00");
        using var response = await Client.SendAsync(request, TestContext.Current.CancellationToken);
        Assert.True((int)response.StatusCode >= 400);
    }

    [Fact]
    public async Task TheReturnPageRedirects()
    {
        var started = await Manager.Payments().CheckoutAsync("fake", new CheckoutRequest(new Money(1000, "EGP")));
        using var response = await Client.GetAsync("/egypay/return/fake?reference=" + started.Payment.Reference, TestContext.Current.CancellationToken);
        Assert.True((int)response.StatusCode is >= 300 and < 400, response.StatusCode.ToString());
    }

    [Fact]
    public async Task RoutingAdminRoutesNeedThePolicy()
    {
        using var anonymous = await Client.GetAsync("/egypay/routing/rules", TestContext.Current.CancellationToken);
        Assert.True(anonymous.StatusCode is HttpStatusCode.Unauthorized or HttpStatusCode.Forbidden, anonymous.StatusCode.ToString());
        using var request = new HttpRequestMessage(HttpMethod.Get, "/egypay/routing/rules");
        request.Headers.Add("X-User", "ops");
        using var signedIn = await Client.SendAsync(request, TestContext.Current.CancellationToken);
        // The default policy denies everyone until the application defines it.
        Assert.Equal(HttpStatusCode.Forbidden, signedIn.StatusCode);
    }

    [Fact]
    public async Task ADefinedPolicyAdmitsTheUserToTheRoutingAdmin()
    {
        await _app!.StopAsync(TestContext.Current.CancellationToken);
        await _app.DisposeAsync();
        await StartAsync(definePolicy: true);
        using var anonymous = await Client.GetAsync("/egypay/routing/rules", TestContext.Current.CancellationToken);
        Assert.Equal(HttpStatusCode.Unauthorized, anonymous.StatusCode);
        using var request = new HttpRequestMessage(HttpMethod.Get, "/egypay/routing/rules");
        request.Headers.Add("X-User", "ops");
        using var admitted = await Client.SendAsync(request, TestContext.Current.CancellationToken);
        var text = await admitted.Content.ReadAsStringAsync(TestContext.Current.CancellationToken);
        Assert.True(admitted.StatusCode == HttpStatusCode.OK, admitted.StatusCode + " " + text);
        using var put = new HttpRequestMessage(HttpMethod.Put, "/egypay/routing/rules/r1") { Content = new StringContent("{\"rules\":[]}", Encoding.UTF8, "application/json") };
        put.Headers.Add("X-User", "ops");
        using var stored = await Client.SendAsync(put, TestContext.Current.CancellationToken);
        Assert.NotEqual(HttpStatusCode.Forbidden, stored.StatusCode);
        Assert.NotEqual(HttpStatusCode.NotFound, stored.StatusCode);
    }

    [Fact]
    public async Task WithoutAdminRoutesNoAuthenticationIsNeeded()
    {
        var builder = WebApplication.CreateBuilder();
        builder.WebHost.UseTestServer();
        builder.Logging.ClearProviders();
        builder.Services.AddEgypay(o => o.Config = EgypayTest.Config());
        await using var app = builder.Build();
        app.MapEgypay();
        await app.StartAsync(TestContext.Current.CancellationToken);
        using var admin = await app.GetTestClient().GetAsync("/egypay/routing/rules", TestContext.Current.CancellationToken);
        Assert.Equal(HttpStatusCode.NotFound, admin.StatusCode);
        await app.StopAsync(TestContext.Current.CancellationToken);
    }

    [Fact]
    public async Task TheHealthCheckReportsTheDatabase()
    {
        var health = await _app!.Services.GetRequiredService<HealthCheckService>().CheckHealthAsync(TestContext.Current.CancellationToken);
        Assert.Equal(HealthStatus.Healthy, health.Status);
    }

    [Fact]
    public async Task TheCliRunsCommandsAndMigrations()
    {
        using var output = new StringWriter();
        Assert.True(EgypayCli.IsCommand(["egypay:drivers"]));
        Assert.False(EgypayCli.IsCommand(["--urls", "x"]));
        Assert.Equal(0, await EgypayCli.RunAsync(_app!.Services, ["egypay:list"], output));
        Assert.Contains("egypay:migrate", output.ToString(), StringComparison.Ordinal);
        Assert.Contains("egypay:outbox", output.ToString(), StringComparison.Ordinal);
        Assert.Equal(0, await EgypayCli.RunAsync(_app.Services, ["egypay:migrate"], output));
        Assert.Contains("0 migrations ran", output.ToString(), StringComparison.Ordinal);
        Assert.Equal(0, await EgypayCli.RunAsync(_app.Services, ["egypay:drivers"], output));
        using var error = new StringWriter();
        Assert.Equal(2, await EgypayCli.RunAsync(_app.Services, ["egypay:nope"], output, error));
    }

    [Fact]
    public async Task TheOutboxWorkerRunsARound()
    {
        var worker = _app!.Services.GetServices<Microsoft.Extensions.Hosting.IHostedService>().OfType<EgypayOutboxWorker>().Single();
        await worker.RunOnceAsync(TestContext.Current.CancellationToken);
    }

    [Fact]
    public async Task TheTenantHookScopesTheRequest()
    {
        using var scope = _app!.Services.CreateScope();
        var http = new Microsoft.AspNetCore.Http.DefaultHttpContext { RequestServices = scope.ServiceProvider };
        http.Request.Headers["X-Tenant"] = "acme";
        scope.ServiceProvider.GetRequiredService<Microsoft.AspNetCore.Http.IHttpContextAccessor>().HttpContext = http;
        var ctx = await scope.ServiceProvider.GetRequiredService<EgypayContext>().CtxAsync();
        Assert.Equal("acme", ctx.Tenant);
    }
}

/// <summary>Signs in the user the X-User header names.</summary>
internal sealed class HeaderAuth(IOptionsMonitor<AuthenticationSchemeOptions> options, ILoggerFactory logger, System.Text.Encodings.Web.UrlEncoder encoder)
    : AuthenticationHandler<AuthenticationSchemeOptions>(options, logger, encoder)
{
    protected override Task<AuthenticateResult> HandleAuthenticateAsync()
    {
        if (Request.Headers["X-User"].FirstOrDefault() is not { Length: > 0 } user)
        {
            return Task.FromResult(AuthenticateResult.NoResult());
        }
        var identity = new ClaimsIdentity([new Claim(ClaimTypes.Name, user)], "Test");
        return Task.FromResult(AuthenticateResult.Success(new AuthenticationTicket(new ClaimsPrincipal(identity), "Test")));
    }
}
