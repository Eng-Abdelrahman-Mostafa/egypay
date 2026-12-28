using System.Text.Json.Nodes;
using Egypay.Db;
using Egypay.Drivers;
using Egypay.Events;
using Egypay.Gateway;
using Egypay.Http;
using Egypay.Store;
using Egypay.Tenancy;
using Egypay.Testing;
using Egypay.Webhooks;
using Xunit;
using static Egypay.Tests.Scenarios.Helpers;

namespace Egypay.Tests.Scenarios;

/// <summary>Port of the package tests: egypay installed in an application (its database, routes, events, queue and commands).</summary>
[Collection(ScenarioCollection.Name)]
public sealed class PackageScenarios
{
    /// <summary>Runs queued webhook processing at once, like a synchronous queue connection.</summary>
    private sealed class SyncQueue : IJobDispatcher
    {
        public EgypayManager? Manager { get; set; }

        public Task DispatchWebhookAsync(Ctx ctx, ProcessWebhook job, string queue) => job.RunAsync(Manager!, ctx);
    }

    /// <summary>Counts the PaymentSucceeded events the application's listener received.</summary>
    private sealed class SuccessListener : IEventDispatcher
    {
        private int _succeeded;

        public int Succeeded => Volatile.Read(ref _succeeded);

        public Task DispatchAsync(EgypayEvent egypayEvent, Ctx ctx)
        {
            if (egypayEvent is PaymentSucceeded)
            {
                Interlocked.Increment(ref _succeeded);
            }
            return Task.CompletedTask;
        }
    }

    /// <summary>An application on a fresh SQLite database with egypay installed and migrated.</summary>
    private static async Task<(Package Pkg, FreshDatabase Db)> NewAppAsync(Func<Database, Func<string, string?>, PackageOptions> options, Dictionary<string, string>? extraEnv = null)
    {
        var db = await TestDatabases.FreshAsync(Engine.Sqlite);
        try
        {
            var pkg = new Package(options(db.Db, EgypayConfig.MapEnv(MergeEnv(EgypayTest.Env(), extraEnv ?? []))));
            Assert.True(await pkg.MigrateAsync() > 0);
            return (pkg, db);
        }
        catch
        {
            await db.DisposeAsync();
            throw;
        }
    }

    private static async Task PostSignedAsync(Package pkg, string path, IncomingRequest request)
    {
        var r = new HttpRequest("POST", path, request.Body).WithHeader("content-type", "application/json");
        r.WithHeader(FakeGateway.SignatureHeader, request.Header(FakeGateway.SignatureHeader) ?? "");
        Assert.Equal(200, (await pkg.ServeAsync(r)).Status);
    }

    private static JsonObject TenantData(string secret) =>
        new() { ["default"] = "fake", ["drivers"] = new JsonObject { ["fake"] = new JsonObject { ["secret"] = secret } } };

    [Fact]
    public async Task RunsTenantsReturnsListenersAndTheQueue()
    {
        var listener = new SuccessListener();
        var queue = new SyncQueue();
        var (pkg, db) = await NewAppAsync(
            (database, env) => new PackageOptions
            {
                Env = env,
                Database = database,
                Tenancy = new StaticTenants(new Dictionary<string, JsonObject?> { ["acme"] = TenantData("acme-secret") }),
                Events = listener,
                Queue = queue,
                Configure = m => queue.Manager = m,
            },
            new() { ["EGYPAY_WEBHOOK_QUEUE"] = "true" });
        await using var _ = db;
        var ctx = Ctx.Background;
        var e = pkg.Manager;
        var provider = e.Fake("fake");
        Assert.True(e.Config.Webhook.Queue, "EGYPAY_WEBHOOK_QUEUE was not read");

        // A tenant's webhook on the raw route with the optional tenant segment, processed through
        // the (sync) queue, reaching the application's listener.
        var acme = Owners.WithTenant(ctx, "acme");
        var started = await e.Payments().CheckoutAsync("", new CheckoutRequest(Egp(4100)), acme);
        var reference = started.Payment.Reference;
        var payload = new JsonObject
        {
            ["event_id"] = "evt_" + reference,
            ["reference"] = reference,
            ["status"] = "paid",
            ["amount_minor"] = 4100,
            ["currency"] = "EGP",
        };
        await PostSignedAsync(pkg, "/egypay/webhooks/fake/acme", FakeGateway.Webhook("acme-secret", payload));
        Assert.Equal(PaymentStatus.Paid, (await e.Payments().FindOrFailAsync(reference, acme)).Status);
        Assert.Equal(1, listener.Succeeded);
        var nobody = await pkg.ServeAsync(HttpRequest.Post("/egypay/webhooks/fake/nobody", "{}").WithHeader("content-type", "application/json"));
        Assert.Equal(404, nobody.Status);

        // The return page inquires and redirects.
        var central = await e.Payments().CheckoutAsync("", new CheckoutRequest(Egp(900)), ctx);
        provider.SetStatus(central.Payment.Reference, PaymentStatus.Paid);
        var response = await pkg.ServeAsync(HttpRequest.Get("/egypay/return/fake?reference=" + central.Payment.Reference));
        Assert.Equal(303, response.Status);
        Assert.Equal("/paid?reference=" + central.Payment.Reference + "&status=paid", response.Header("location"));
        Assert.Equal(2, listener.Succeeded);
    }

    [Fact]
    public async Task InstallsRoutesCommandsAndMigrations()
    {
        var (pkg, db) = await NewAppAsync((database, env) => new PackageOptions { Env = env, Database = database });
        await using var _ = db;
        var ctx = Ctx.Background;
        var e = pkg.Manager;
        e.Fake("fake");
        Assert.Equal(EgypayInfo.SpecVersion, Package.SpecVersion);
        Assert.NotEmpty(pkg.Migrations());
        Assert.True(pkg.Handles("/egypay/webhooks/fake"));
        Assert.False(pkg.Handles("/shop/cart"));
        var started = await e.Payments().CheckoutAsync("", new CheckoutRequest(Egp(7000)), ctx);
        var reference = started.Payment.Reference;
        Assert.Equal("fake", started.Checkout.Provider);
        await PostSignedAsync(pkg, "/egypay/webhooks/fake", FakeGateway.PaidWebhook(reference, Egp(7000)));
        Assert.Equal(PaymentStatus.Paid, (await e.Payments().FindOrFailAsync(reference, ctx)).Status);
        var status = await pkg.ServeAsync(HttpRequest.Get("/egypay/transactions/" + reference).WithHeader("accept", "application/json"));
        Assert.Equal(200, status.Status);
        Assert.Equal(1, await db.Db.Table(PaymentStore.Receipts).CountAsync(TestContext.Current.CancellationToken));
        async Task ExpectCommandAsync(string line, string contains)
        {
            var result = await pkg.CommandAsync(line, ctx);
            Assert.True(result.ExitCode == 0, result.Output);
            Assert.Contains(contains, result.Output, StringComparison.Ordinal);
        }
        await ExpectCommandAsync("egypay:drivers", "fake");
        await ExpectCommandAsync("egypay:reconcile --older-than 1", "central: 0 checked");
        await ExpectCommandAsync("egypay:outbox", "central: 0 pending");
        await ExpectCommandAsync("egypay:webhooks:retry", "central: 0 retried");
        // A second migration runs nothing.
        Assert.Equal(0, await pkg.MigrateAsync());
    }

    [Fact]
    public async Task WithoutMigrationsOrRoutesThePackageInstallsNeither()
    {
        await using var db = await TestDatabases.FreshAsync(Engine.Sqlite);
        var env = EgypayConfig.MapEnv(MergeEnv(EgypayTest.Env(), new Dictionary<string, string> { ["EGYPAY_ROUTES"] = "false" }));
        var pkg = new Package(new PackageOptions { Env = env, Database = db.Db, WithoutMigrations = true });
        Assert.Equal(0, await pkg.MigrateAsync());
        Assert.Empty(pkg.Migrations());
        Assert.False(await Migrations.Migrator.HasTableAsync(db.Db, PaymentStore.Transactions));
        Assert.False(pkg.Handles("/egypay/webhooks/fake"));
        Assert.Equal(404, (await pkg.ServeAsync(HttpRequest.Get("/egypay/transactions/x"))).Status);
        // An explicit storage wins over the one leaving the migrations out selects.
        var central = new Package(new PackageOptions
        {
            Env = EgypayConfig.MapEnv(MergeEnv(EgypayTest.Env(), new Dictionary<string, string> { ["EGYPAY_STORAGE"] = "central" })),
            WithoutMigrations = true,
        });
        Assert.Equal(StorageMode.Central, central.Manager.Config.Storage);
        // A given configuration is used as it is.
        var config = EgypayTest.Config();
        Assert.Same(config, new Package(new PackageOptions { Config = config, WithoutMigrations = true }).Manager.Config);
    }
}
