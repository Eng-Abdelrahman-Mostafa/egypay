using System.Text.Json.Nodes;
using Egypay.Db;
using Egypay.Drivers;
using Egypay.Gateway;
using Egypay.Migrations;
using Egypay.Settings;
using Egypay.Tenancy;
using Egypay.Testing;
using Egypay.Tests.Conformance;
using Xunit;
using static Egypay.Tests.Scenarios.Helpers;

namespace Egypay.Tests.Scenarios;

/// <summary>Port of the settings scenarios: credentials read from the spatie/laravel-settings table.</summary>
[Collection(ScenarioCollection.Name)]
public sealed class SettingsScenarios
{
    private const string FakeSettingsGroup = "payment_gateway_fake";

    /// <summary>The application key of the Laravel encryption vectors (spec/fixtures/laravel-crypt.json), as the settings area specifies.</summary>
    private const string SettingsAppKey = "base64:KioqKioqKioqKioqKioqKhcXFxcXFxcXFxcXFxcXFxc=";

    /// <summary>
    /// Migrate the settings table next to egypay's and make the fake gateway's credentials come from
    /// settings group payment_gateway_fake (decrypted with the application's APP_KEY): the webhook
    /// secret (encrypted), the label, the mode and whether it is enabled.
    /// </summary>
    private static async Task SettingsAreaAsync(Harness h, DatabaseSettings provider)
    {
        await Migrator.MigrateAsync(h.Db, EgypayMigrations.SettingsTable());
        h.Manager.ResolveCredentialsWith(new SettingsCredentials(provider).Map(
            "fake",
            new CredentialMap(FakeSettingsGroup).Encrypted("secret", "webhook_secret").Field("label", "display_name").ModeField("environment").EnabledField("is_active")));
    }

    private static Task PutAsync(Ctx ctx, DatabaseSettings provider, string owner, string group, string name, JsonNode? value) =>
        provider.PutAsync(ctx, owner, group, name, value);

    /// <summary>
    /// Set the application key (APP_KEY) the settings reader decrypts with for the duration of fn,
    /// and give fn the same key for writing rows as Laravel would.
    /// </summary>
    private static async Task WithSettingsCryptAsync(Func<Crypt, Task> fn)
    {
        string[] names = ["APP_KEY", "APP_PREVIOUS_KEYS", "APP_CIPHER"];
        var saved = names.Select(Environment.GetEnvironmentVariable).ToArray();
        Environment.SetEnvironmentVariable("APP_KEY", SettingsAppKey);
        Environment.SetEnvironmentVariable("APP_PREVIOUS_KEYS", null);
        Environment.SetEnvironmentVariable("APP_CIPHER", null);
        try
        {
            await fn(Crypt.Create(SettingsAppKey));
        }
        finally
        {
            for (var i = 0; i < names.Length; i++)
            {
                Environment.SetEnvironmentVariable(names[i], saved[i]);
            }
        }
    }

    private static string Secret(Crypt crypt, string value) => crypt.Encrypt(JsonValue.Create(value));

    [Fact]
    public async Task SSet001CentralAndTenantAccountsComeFromTheirOwnRows()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            h.Manager.SetTenancy(new StaticTenants(new Dictionary<string, JsonObject?> { ["acme"] = null }));
            await WithSettingsCryptAsync(async crypt =>
            {
                var provider = new DatabaseSettings();
                await SettingsAreaAsync(h, provider);
                var ctx = h.DbContext();
                const string acme = "acme";

                // The admin screens wrote these (secrets encrypted with the application key).
                await PutAsync(ctx, provider, Owners.Central, FakeSettingsGroup, "webhook_secret", Secret(crypt, FakeGateway.TestSecret));
                await PutAsync(ctx, provider, Owners.Central, FakeSettingsGroup, "environment", "sandbox");
                await PutAsync(ctx, provider, Owners.Central, FakeSettingsGroup, "is_active", true);
                // Written with Crypt::encryptString (no PHP serialization): read as is.
                await PutAsync(ctx, provider, acme, FakeSettingsGroup, "webhook_secret", crypt.EncryptString("acme-secret"));
                await PutAsync(ctx, provider, acme, FakeSettingsGroup, "environment", "production");
                await PutAsync(ctx, provider, acme, FakeSettingsGroup, "is_active", "1");
                await PutAsync(ctx, provider, acme, FakeSettingsGroup, "display_name", "Acme cards");

                var central = h.Payments().Scope(Scope.Central);
                var theirs = h.Payments().Scope(Scope.ForTenant(acme));
                var driver = await theirs.DriverForAsync(acme, "fake", h.Context);
                Assert.Equal(Mode.Live, driver.Config.Mode);
                Assert.Equal("Acme cards", driver.Config.Label);
                Assert.NotEqual(Mode.Live, (await central.DriverForAsync(Owners.Central, "fake", h.Context)).Config.Mode);

                var mine = (await central.CheckoutAsync("fake", new CheckoutRequest(Egp(1000)), h.Context)).Payment.Reference;
                var theirPayment = (await theirs.CheckoutAsync("fake", new CheckoutRequest(Egp(2000)), h.Context)).Payment;
                Assert.Equal(acme, theirPayment.TenantId);
                var reference = theirPayment.Reference;

                // Each webhook verifies with its owner's secret only.
                Assert.Equal(401, (await h.PostAsync("/egypay/webhooks/fake/acme", FakeGateway.PaidWebhook(reference, Egp(2000)))).Status);
                var signed = FakeGateway.Webhook("acme-secret", new JsonObject
                {
                    ["reference"] = reference,
                    ["status"] = "paid",
                    ["amount_minor"] = 2000,
                    ["currency"] = "EGP",
                });
                Assert.Equal(200, (await h.PostAsync("/egypay/webhooks/fake/acme", signed)).Status);
                Assert.Equal(PaymentStatus.Paid, (await theirs.FindOrFailAsync(reference, h.Context)).Status);
                Assert.Equal(200, (await h.PostAsync("/egypay/webhooks/fake", FakeGateway.PaidWebhook(mine, Egp(1000)))).Status);
                Assert.Equal(PaymentStatus.Paid, (await central.FindOrFailAsync(mine, h.Context)).Status);

                // Switched off in the admin: no new checkouts.
                await PutAsync(ctx, provider, acme, FakeSettingsGroup, "is_active", false);
                await ExpectCodeAsync(() => theirs.CheckoutAsync("fake", new CheckoutRequest(Egp(3000)), h.Context), "unavailable");

                // A plaintext value where a ciphertext belongs is a configuration error, not a key.
                await PutAsync(ctx, provider, acme, FakeSettingsGroup, "webhook_secret", "not-encrypted");
                await ExpectCodeAsync(() => theirs.DriverForAsync(acme, "fake", h.Context), "config");
            });
        });
        Report.Scenario("S-SET-001");
    }

    [Fact]
    public async Task SSet003ATenantAccountInItsOwnDatabaseSettingsTable()
    {
        // Database-per-tenant isolation with SQLite files, as the scenario states.
        await using var h = (await EgypayTest.FreshAsync(Engine.Sqlite))!;
        await using var own = await TestDatabases.FreshAsync(Engine.Sqlite);
        // egypay's tenant migrations plus the settings table, in the tenant's database.
        await Migrator.MigrateAsync(own.Db, [.. EgypayMigrations.Tenant(), .. EgypayMigrations.SettingsTable()], new MigrateOptions { Tenant = "acme" });
        var tenants = new IsolatedTenants(
            new Dictionary<string, JsonObject?>(StringComparer.Ordinal) { ["acme"] = null },
            new Dictionary<string, Database>(StringComparer.Ordinal) { ["acme"] = own.Db });
        h.Manager.SetTenancy(tenants);
        await WithSettingsCryptAsync(async crypt =>
        {
            var provider = new DatabaseSettings().TenantDatabases(tenants);
            await SettingsAreaAsync(h, provider);
            const string acme = "acme";
            await PutAsync(h.DbContext(), provider, acme, FakeSettingsGroup, "webhook_secret", Secret(crypt, "acme-own-db"));
            await PutAsync(h.DbContext(), provider, acme, FakeSettingsGroup, "environment", "test");
            await PutAsync(h.DbContext(), provider, acme, FakeSettingsGroup, "is_active", true);

            // The rows are in the tenant's database.
            Assert.Equal(3, await own.Db.Table("settings").CountAsync());
            Assert.Equal(0, await h.CountAsync("settings"));

            var theirs = h.Payments().Scope(Scope.ForTenant(acme));
            var reference = (await theirs.CheckoutAsync("fake", new CheckoutRequest(Egp(2500)), h.Context)).Payment.Reference;
            Assert.Equal(401, (await h.PostAsync("/egypay/webhooks/fake/acme", FakeGateway.PaidWebhook(reference, Egp(2500)))).Status);
            var signed = FakeGateway.Webhook("acme-own-db", new JsonObject
            {
                ["reference"] = reference,
                ["status"] = "paid",
                ["amount_minor"] = 2500,
                ["currency"] = "EGP",
            });
            Assert.Equal(200, (await h.PostAsync("/egypay/webhooks/fake/acme", signed)).Status);
            Assert.Equal(PaymentStatus.Paid, (await theirs.FindOrFailAsync(reference, h.Context)).Status);
        });
        Report.Scenario("S-SET-003");
    }

    [Fact]
    public async Task SSet004MyFatoorahCredentialsComeFromTheSettingsTable()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            const string group = "payment_gateway_myfatoorah";
            await WithSettingsCryptAsync(async crypt =>
            {
                var provider = new DatabaseSettings();
                await Migrator.MigrateAsync(h.Db, EgypayMigrations.SettingsTable());
                h.Manager.ResolveCredentialsWith(new SettingsCredentials(provider).Map(
                    "myfatoorah",
                    new CredentialMap(group)
                        .Encrypted("api_key", "token")
                        .Encrypted("webhook_secret", "webhook_secret")
                        .Field("country", "country")
                        .ModeField("environment")
                        .EnabledField("is_active")));
                var ctx = h.DbContext();
                (string Name, JsonNode? Value)[] rows =
                [
                    ("token", Secret(crypt, "mf-token")),
                    ("webhook_secret", Secret(crypt, "mf-secret")),
                    ("country", "SAU"),
                    ("environment", "production"),
                    ("is_active", true),
                ];
                foreach (var (name, value) in rows)
                {
                    await PutAsync(ctx, provider, Owners.Central, group, name, value);
                }
                var config = (await h.Payments().Scope(Scope.Central).DriverForAsync(Owners.Central, "myfatoorah", h.Context)).Config;
                Assert.Equal(Mode.Live, config.Mode);
                Assert.True(config.IsEnabled);
                Assert.Equal("SAU", config.Get("country"));
                Assert.Equal("mf-token", config.Secret("api_key"));
                Assert.Equal("mf-secret", config.Secret("webhook_secret"));
            });
        });
        Report.Scenario("S-SET-004");
    }

    [Fact]
    public async Task DatabaseSettingsKeepLocksAndTenantRowsApart()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            await Migrator.MigrateAsync(h.Db, EgypayMigrations.SettingsTable());
            var provider = new DatabaseSettings().Connection(h.Db);
            var ctx = h.Context;
            await provider.PutAsync(ctx, Owners.Central, "egypay", "gateways", new JsonObject { ["fake"] = new JsonObject { ["max_minor"] = 5000 } }, true);
            await PutAsync(ctx, provider, "acme", "egypay", "route", new JsonArray("backup", "fake"));
            await PutAsync(ctx, provider, "acme", "egypay", "route", new JsonArray("fake"));
            await PutAsync(ctx, provider, "acme", "egypay", "route", new JsonArray("fake"));
            var central = await provider.LoadAsync(ctx, Owners.Central, "egypay");
            var gateways = central["gateways"];
            Assert.True(gateways.Locked);
            Assert.Equal("{\"fake\":{\"max_minor\":5000}}", Json.Encode(gateways.Value));
            Assert.Single(central);
            var acme = await provider.LoadAsync(ctx, "acme", "egypay");
            var route = acme["route"];
            Assert.False(route.Locked);
            Assert.Equal("[\"fake\"]", Json.Encode(route.Value));
            Assert.Single(acme);
            Assert.Equal(1, await h.Db.Table("settings").Where("group", "tenant:acme:egypay").CountAsync());
            await provider.ForgetAsync(ctx, "acme", "egypay", "route");
            Assert.Empty(await provider.LoadAsync(ctx, "acme", "egypay"));
        });
    }

    [Fact]
    public async Task DatabaseSettingsFindTenantRowsWhereTheyAreConfigured()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            await Migrator.MigrateAsync(h.Db, EgypayMigrations.SettingsTable());
            var ctx = h.DbContext();
            var none = new IsolatedTenants([], []);
            // Tenant rows required in a tenant database that doesn't exist.
            await ExpectCodeAsync(
                () => new DatabaseSettings().TenantDatabases(none).TenantRowsIn(TenantRows.TenantDatabase).LoadAsync(ctx, "acme", "egypay").AsTask(),
                "not_found");
            // Another template and table name.
            var provider = new DatabaseSettings().Table("settings").TenantGroup("{group}@{tenant}");
            await provider.PutAsync(ctx, "acme", "egypay", "mode", "live");
            Assert.Equal(1, await h.Db.Table("settings").Where("group", "egypay@acme").CountAsync());
            Assert.Throws<ArgumentException>(() => new DatabaseSettings().Table("settings; drop"));
            // Without any connection.
            await ExpectCodeAsync(() => new DatabaseSettings().LoadAsync(Ctx.Background, Owners.Central, "egypay").AsTask(), "config");
        });
    }

    [Fact]
    public async Task SettingsProvidersLayerLockedCentralOverTenantOverCentral()
    {
        await EgypayTest.EnginesAsync(null, async h =>
        {
            await Migrator.MigrateAsync(h.Db, EgypayMigrations.SettingsTable());
            var provider = new DatabaseSettings();
            h.Manager.SetSettingsProviders(provider);
            var ctx = h.DbContext();
            await provider.PutAsync(ctx, Owners.Central, "egypay", "gateways", new JsonObject { ["fake"] = new JsonObject { ["max_minor"] = 5000, ["label"] = "Cards" } }, true);
            await provider.PutAsync(ctx, Owners.Central, "egypay", "route", new JsonArray("fake", "backup"));
            await provider.PutAsync(ctx, "acme", "egypay", "route", "backup, fake");
            await provider.PutAsync(ctx, "acme", "egypay", "gateways", new JsonObject { ["fake"] = new JsonObject { ["max_minor"] = 99999 } });

            var central = (await h.Manager.OwnerSettingsAsync(Owners.Central, h.Context))!;
            Assert.Equal(["fake", "backup"], central.RouteOrder().Gateways);
            var acme = (await h.Manager.OwnerSettingsAsync("acme", h.Context))!;
            Assert.Equal(["backup", "fake"], acme.RouteOrder().Gateways);
            // The locked central cap wins over the tenant's.
            Assert.Equal("5000", acme.Gateways["fake"]["max_minor"]);

            // Applied to every resolved driver: the cap makes a larger checkout unavailable.
            var driver = await h.Payments().DriverForAsync("acme", "fake", h.Context);
            Assert.Equal(5000, driver.Config.MaxMinor);
            Assert.Equal("Cards", driver.Config.Label);
            await ExpectCodeAsync(() => h.Payments().CheckoutAsync("fake", new CheckoutRequest(Egp(6000)), h.Context), "unavailable");

            var values = await EgypaySettings.SettingValuesAsync(ctx, h.Manager.SettingsProviders(), "acme", "egypay", "route");
            Assert.Equal("backup, fake", Json.AsString(Assert.Single(values).Value));
        });
    }
}

/// <summary>Port of the settings sources tests: environment, tenant data and the cache.</summary>
public sealed class SettingsSourcesTests
{
    [Fact]
    public async Task EnvSettingsReadCentralLockedAndTenantValues()
    {
        var env = new EnvSettings(new Dictionary<string, string>(StringComparer.Ordinal)
        {
            ["EGYPAY__CURRENCY"] = "SAR",
            ["EGYPAY__LOCKED__MODE"] = "live",
            ["EGYPAY__MODE"] = "sandbox",
            ["EGYPAY__ROUTE"] = "[\"paymob\",\"kashier\"]",
            ["EGYPAY__TENANT_ACME__FEE"] = "15",
            ["EGYPAY_DEFAULT"] = "paymob",
            ["OTHER__CURRENCY"] = "USD",
        });
        var ctx = Ctx.Background;
        var central = await env.LoadAsync(ctx, Owners.Central, "egypay");
        Assert.Equal("SAR", Json.AsString(central["currency"].Value));
        Assert.False(central["currency"].Locked);
        // A locked value wins over the plain one.
        Assert.Equal("live", Json.AsString(central["mode"].Value));
        Assert.True(central["mode"].Locked);
        // JSON values are parsed.
        Assert.Equal(2, Assert.IsType<JsonArray>(central["route"].Value).Count);
        // Tenant values and configuration variables stay out of central values.
        Assert.False(central.ContainsKey("tenant_acme__fee"));
        Assert.Equal(3, central.Count);
        var acme = await env.LoadAsync(ctx, "acme", "egypay");
        Assert.Single(acme);
        Assert.Equal("15", Json.ValueText(acme["fee"].Value));
    }

    [Fact]
    public async Task TenantDataIsTheDefaultSettingsProviderUnderTenancy()
    {
        var e = new EgypayManager(EgypayConfig.Defaults());
        Assert.Empty(e.SettingsProviders());
        Assert.Null(await e.OwnerSettingsAsync(Owners.Central));
        e.SetTenancy(new StaticTenants(new Dictionary<string, JsonObject?> { ["acme"] = new JsonObject { ["default"] = "kashier" } }));
        var provider = Assert.Single(e.SettingsProviders());
        var ctx = Ctx.Background;
        Assert.Equal("kashier", Json.AsString((await provider.LoadAsync(ctx, "acme", EgypaySettings.Group))["default"].Value));
        Assert.Empty(await provider.LoadAsync(ctx, Owners.Central, EgypaySettings.Group));
        Assert.Empty(await provider.LoadAsync(ctx, "nobody", EgypaySettings.Group));
        Assert.Empty(await provider.LoadAsync(ctx, "acme", "shop"));
        Assert.Equal("kashier", (await e.OwnerSettingsAsync("acme"))!.DefaultGateway);
        e.SetSettingsProviders(new MemorySettingsProvider());
        Assert.IsType<MemorySettingsProvider>(Assert.Single(e.SettingsProviders()));
    }

    private sealed class CountingProvider : ISettingsProvider
    {
        public int Loads { get; private set; }

        public ValueTask<IReadOnlyDictionary<string, SettingValue>> LoadAsync(Ctx ctx, string owner, string group)
        {
            Loads++;
            return ValueTask.FromResult<IReadOnlyDictionary<string, SettingValue>>(
                new Dictionary<string, SettingValue>(StringComparer.Ordinal) { ["mode"] = new(JsonValue.Create("live")) });
        }
    }

    [Fact]
    public async Task CachedSettingsReuseAnswersUntilForgotten()
    {
        var inner = new CountingProvider();
        var cached = new CachedSettings(inner);
        var ctx = Ctx.Background;
        for (var i = 0; i < 3; i++)
        {
            Assert.Equal("live", Json.AsString((await cached.LoadAsync(ctx, "acme", "egypay"))["mode"].Value));
        }
        Assert.Equal(1, inner.Loads);
        await cached.LoadAsync(ctx, Owners.Central, "egypay");
        cached.Forget("acme");
        await cached.LoadAsync(ctx, "acme", "egypay");
        await cached.LoadAsync(ctx, Owners.Central, "egypay");
        // Forgetting one owner keeps the others.
        Assert.Equal(3, inner.Loads);
        cached.Ttl(TimeSpan.FromMilliseconds(1));
        await Task.Delay(5, TestContext.Current.CancellationToken);
        await cached.LoadAsync(ctx, Owners.Central, "egypay");
        // An expired answer is reloaded.
        Assert.Equal(4, inner.Loads);
        cached.ForgetAll();
    }
}
