using System.Text.Json.Nodes;
using Egypay.Db;
using Egypay.Drivers;
using Egypay.Events;
using Egypay.Gateway;
using Egypay.Migrations;
using Egypay.Payments;
using Egypay.Store;
using Egypay.Tenancy;
using Egypay.Testing;
using Egypay.Tests.Conformance;
using Xunit;
using static Egypay.Tests.Scenarios.Helpers;

namespace Egypay.Tests.Scenarios;

/// <summary>A tenancy with a database per tenant: each tenant's egypay data and its own database.</summary>
internal sealed class IsolatedTenants(Dictionary<string, JsonObject?> data, Dictionary<string, Database> databases) : ITenantResolver, ITenantDatabases
{
    public Task<TenantRecord?> TenantAsync(Ctx ctx, string id) =>
        Task.FromResult(data.TryGetValue(id, out var d) ? new TenantRecord(id, d) : null);

    public Task<IReadOnlyList<string>> TenantsAsync(Ctx ctx) => Task.FromResult<IReadOnlyList<string>>([.. data.Keys.Order(StringComparer.Ordinal)]);

    public Database? TenantDatabase(Ctx ctx, string id) => databases.GetValueOrDefault(id);
}

/// <summary>Who saw a PaymentSucceeded: the payment's owner and the tenant the listener ran in ('' outside any tenant).</summary>
internal sealed record Sighting(string Owner, string Scope);

/// <summary>Records the owner and tenant scope of every PaymentSucceeded.</summary>
internal sealed class ScopeListener : IEventDispatcher
{
    private readonly object _lock = new();
    private readonly Dictionary<string, List<Sighting>> _seen = new(StringComparer.Ordinal);

    public Task DispatchAsync(EgypayEvent egypayEvent, Ctx ctx)
    {
        if (egypayEvent is PaymentSucceeded e)
        {
            lock (_lock)
            {
                if (!_seen.TryGetValue(e.Payment.Reference, out var list))
                {
                    _seen[e.Payment.Reference] = list = [];
                }
                list.Add(new Sighting(e.Payment.TenantId, Owners.CurrentTenant(ctx) ?? ""));
            }
        }
        return Task.CompletedTask;
    }

    /// <summary>Who saw reference succeed, sorted.</summary>
    public List<Sighting> Of(string reference)
    {
        lock (_lock)
        {
            return [.. (_seen.GetValueOrDefault(reference) ?? []).OrderBy(s => s.Owner, StringComparer.Ordinal).ThenBy(s => s.Scope, StringComparer.Ordinal)];
        }
    }
}

/// <summary>A manager with a central database and tenant acme's own database (fake secret "tenant-secret").</summary>
internal sealed class DatabasePerTenant : IAsyncDisposable
{
    public required EgypayManager Manager { get; init; }
    public required FreshDatabase Central { get; init; }
    public required FreshDatabase Acme { get; init; }
    public required ScopeListener Listener { get; init; }
    public required Ctx Ctx { get; init; }

    public async ValueTask DisposeAsync()
    {
        await Central.DisposeAsync();
        await Acme.DisposeAsync();
    }
}

[Collection(ScenarioCollection.Name)]
public sealed class StorageScenarios
{
    private static Task<long> TableRowsAsync(Database db, string table) => db.Table(table).CountAsync();

    private static async Task<bool> HasTableAsync(Database db, string table)
    {
        try
        {
            await db.Table(table).CountAsync();
            return true;
        }
        catch (Exception)
        {
            return false;
        }
    }

    private static async Task<DatabasePerTenant> NewDatabasePerTenantAsync(Engine engine, Dictionary<string, string> extra, bool migrateCentral, bool migrateTenant)
    {
        var ctx = new TestClock(EgypayTest.Start).Context();
        var central = await TestDatabases.FreshAsync(engine);
        var acme = await TestDatabases.FreshAsync(engine);
        try
        {
            if (migrateCentral)
            {
                await Migrator.MigrateAsync(central.Db, EgypayMigrations.Central());
            }
            if (migrateTenant)
            {
                await Migrator.MigrateAsync(acme.Db, EgypayMigrations.Tenant(), new MigrateOptions { Tenant = "acme" });
            }
        }
        catch
        {
            await central.DisposeAsync();
            await acme.DisposeAsync();
            throw;
        }
        var listener = new ScopeListener();
        var tenants = new IsolatedTenants(
            new Dictionary<string, JsonObject?>(StringComparer.Ordinal)
            {
                ["acme"] = new JsonObject { ["default"] = "fake", ["drivers"] = new JsonObject { ["fake"] = new JsonObject { ["secret"] = "tenant-secret" } } },
            },
            new Dictionary<string, Database>(StringComparer.Ordinal) { ["acme"] = acme.Db });
        var manager = new EgypayManager(EgypayTest.Config(extra))
            .SetDatabase(central.Db).SetEvents(listener).SetLogger(NoopLogger.Instance).SetTenancy(tenants);
        manager.Fake("fake");
        return new DatabasePerTenant { Manager = manager, Central = central, Acme = acme, Listener = listener, Ctx = ctx };
    }

    private static async Task EachEngineAsync(Dictionary<string, string> extra, bool migrateCentral, bool migrateTenant, Func<DatabasePerTenant, Task> fn)
    {
        foreach (var engine in TestDatabases.Configured())
        {
            await using var d = await NewDatabasePerTenantAsync(engine, extra, migrateCentral, migrateTenant);
            try
            {
                await fn(d);
            }
            catch (Exception error)
            {
                throw new EngineFailedException(engine, error);
            }
        }
    }

    /// <summary>Check out 40000 centrally on acme's behalf.</summary>
    private static async Task<string> CollectForAsync(Ctx ctx, PaymentService central)
    {
        var started = await central.CheckoutAsync("fake", new CheckoutRequest(Egp(40000)) { OnBehalfOf = "acme" }, ctx);
        Assert.Equal("acme", started.Payment.BeneficiaryId);
        return started.Payment.Reference;
    }

    private static void ExpectSightings(List<Sighting> got) =>
        Assert.Equal([new Sighting("", ""), new Sighting("acme", "acme")], got);

    [Fact]
    public async Task STen003ACheckoutInATenantUsesTheCentralTables()
    {
        await EachEngineAsync([], true, false, async d =>
        {
            Assert.Equal(StorageMode.Central, d.Manager.Config.Storage);
            // Inside acme, whose context is bound to acme's own database.
            var acme = Owners.WithTenant(d.Ctx.WithDatabase(d.Acme.Db), "acme");
            var payments = d.Manager.Payments();
            var started = await payments.CheckoutAsync("fake", new CheckoutRequest(Egp(7500)), acme);
            Assert.Equal("acme", started.Payment.TenantId);
            Assert.Equal(started.Payment.Id, (await payments.FindAsync(started.Payment.Reference, acme))?.Id);
            Assert.Equal(1, await TableRowsAsync(d.Central.Db, PaymentStore.Transactions));
            Assert.False(await HasTableAsync(d.Acme.Db, PaymentStore.Transactions));
        });
        Report.Scenario("S-TEN-003");
    }

    [Fact]
    public async Task STen004ScopedStorageFollowsTheTenantConnection()
    {
        // Leaving the migrations out of the central ones selects scoped storage.
        var pkg = new Package(new PackageOptions { WithoutMigrations = true, Env = EgypayConfig.MapEnv(EgypayTest.Env()) });
        Assert.Equal(StorageMode.Scoped, pkg.Manager.Config.Storage);
        await EachEngineAsync(new() { ["EGYPAY_STORAGE"] = "scoped" }, false, true, async d =>
        {
            var acme = Owners.WithTenant(d.Ctx, "acme");
            var started = await d.Manager.Payments().CheckoutAsync("fake", new CheckoutRequest(Egp(7500)), acme);
            Assert.Equal("acme", started.Payment.TenantId);
            Assert.Equal(1, await TableRowsAsync(d.Acme.Db, PaymentStore.Transactions));
            Assert.False(await HasTableAsync(d.Central.Db, PaymentStore.Transactions));
            // Its webhook settles it in acme's database.
            var hook = FakeGateway.Webhook("tenant-secret", new JsonObject
            {
                ["event_id"] = "evt_" + started.Payment.Reference,
                ["reference"] = started.Payment.Reference,
                ["status"] = "paid",
                ["amount_minor"] = 7500,
                ["currency"] = "EGP",
            });
            var response = await d.Manager.Payments().Scope(Scope.ForTenant("acme")).HandleWebhookAsync("fake", hook, acme);
            Assert.Equal(200, response.Status);
            Assert.Equal(PaymentStatus.Paid, (await d.Manager.Payments().FindOrFailAsync(started.Payment.Reference, acme)).Status);
            Assert.Equal(1, await TableRowsAsync(d.Acme.Db, PaymentStore.Receipts));
        });
        Report.Scenario("S-TEN-004");
    }

    [Fact]
    public void STen005StorageComesFromTheEnvironment()
    {
        Assert.Equal(StorageMode.Scoped, EgypayConfig.FromEnv(EgypayConfig.MapEnv(new Dictionary<string, string> { ["EGYPAY_STORAGE"] = "scoped" })).Storage);
        Assert.Equal(StorageMode.Scoped, EgypayTest.Config(new Dictionary<string, string> { ["EGYPAY_STORAGE"] = "scoped" }).Storage);
        // And through an application: the package reads the application's environment.
        var pkg = new Package(new PackageOptions { Env = EgypayConfig.MapEnv(MergeEnv(EgypayTest.Env(), new Dictionary<string, string> { ["EGYPAY_STORAGE"] = "scoped" })) });
        Assert.Equal(StorageMode.Scoped, pkg.Manager.Config.Storage);
        Report.Scenario("S-TEN-005");
    }

    [Fact]
    public void STen006CentralStorageIsTheDefault()
    {
        Assert.Equal(StorageMode.Central, EgypayConfig.FromEnv(EgypayConfig.MapEnv(new Dictionary<string, string>())).Storage);
        Assert.Equal(StorageMode.Central, EgypayTest.Config().Storage);
        Assert.Equal(StorageMode.Central, new Package(new PackageOptions { Env = EgypayConfig.MapEnv(EgypayTest.Env()) }).Manager.Config.Storage);
        Report.Scenario("S-TEN-006");
    }

    [Fact]
    public async Task SBehalf001MirroredAndAnnouncedInTheTenantScope()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            var listener = new ScopeListener();
            h.Manager.SetEvents(listener).SetTenancy(new StaticTenants(new Dictionary<string, JsonObject?> { ["acme"] = null }));
            var central = h.Payments().Scope(Scope.Central);
            var reference = await CollectForAsync(h.Context, central);
            var theirs = central.Scope(Scope.ForTenant("acme"));
            var mirror = await theirs.FindOrFailAsync(reference, h.Context);
            Assert.True(mirror.IsMirror);
            Assert.Equal(PaymentStatus.Pending, mirror.Status);
            Assert.Equal(reference, mirror.MirrorOf);

            var paid = FakeGateway.PaidWebhook(reference, Egp(40000));
            Assert.Equal(200, (await central.HandleWebhookAsync("fake", paid, h.Context)).Status);
            Assert.Equal(PaymentStatus.Paid, (await central.FindOrFailAsync(reference, h.Context)).Status);
            Assert.Equal(PaymentStatus.Paid, (await theirs.FindOrFailAsync(reference, h.Context)).Status);
            ExpectSightings(listener.Of(reference));

            // The mirror can't be settled, refunded or marked on its own.
            Assert.Equal(401, (await theirs.HandleWebhookAsync("fake", paid, h.Context)).Status);
            await ExpectCodeAsync(() => theirs.RefundAsync(reference, RefundOf(100, ""), h.Context), "invalid_state");
            await ExpectCodeAsync(() => theirs.MarkAsync(reference, PaymentStatus.Refunded, "no", h.Context), "invalid_state");

            // A central refund reaches the mirror.
            await central.RefundAsync(reference, RefundOf(40000, ""), h.Context);
            Assert.Equal(PaymentStatus.Refunded, (await theirs.FindOrFailAsync(reference, h.Context)).Status);
            ExpectSightings(listener.Of(reference));
        });
        Report.Scenario("S-BEHALF-001");
    }

    [Fact]
    public async Task SBehalf002OnlyTheCentralApplicationCollects()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            h.Manager.SetTenancy(new StaticTenants(new Dictionary<string, JsonObject?> { ["acme"] = null }));
            var central = h.Payments().Scope(Scope.Central);
            await ExpectCodeAsync(() => central.CheckoutAsync("fake", new CheckoutRequest(Egp(1000)) { OnBehalfOf = "999999" }, h.Context), "not_found");
            await ExpectCodeAsync(
                () => central.Scope(Scope.ForTenant("acme")).CheckoutAsync("fake", new CheckoutRequest(Egp(1000)) { OnBehalfOf = "acme" }, Owners.WithTenant(h.Context, "acme")),
                "invalid_request");
            Assert.Equal(0, await h.CountAsync(PaymentStore.Transactions));
        });
        Report.Scenario("S-BEHALF-002");
    }

    [Fact]
    public async Task SBehalf004TheMirrorLivesInTheTenantDatabase()
    {
        await EachEngineAsync(new() { ["EGYPAY_STORAGE"] = "scoped" }, true, true, async d =>
        {
            var central = d.Manager.Payments().Scope(Scope.Central);
            var reference = await CollectForAsync(d.Ctx, central);
            var theirs = central.Scope(Scope.ForTenant("acme"));
            Assert.True((await theirs.FindOrFailAsync(reference, d.Ctx)).IsMirror);
            var response = await central.HandleWebhookAsync("fake", FakeGateway.PaidWebhook(reference, Egp(40000)), d.Ctx);
            Assert.Equal(200, response.Status);
            Assert.Equal(PaymentStatus.Paid, (await theirs.FindOrFailAsync(reference, d.Ctx)).Status);
            // Two databases, one row each.
            Assert.Equal(1, await TableRowsAsync(d.Acme.Db, PaymentStore.Transactions));
            Assert.Equal(1, await TableRowsAsync(d.Central.Db, PaymentStore.Transactions));
            ExpectSightings(d.Listener.Of(reference));
        });
        Report.Scenario("S-BEHALF-004");
    }
}
