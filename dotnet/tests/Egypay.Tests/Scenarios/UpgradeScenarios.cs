using Egypay.Db;
using Egypay.Drivers;
using Egypay.Gateway;
using Egypay.Intents;
using Egypay.Migrations;
using Egypay.Routing;
using Egypay.Store;
using Egypay.Testing;
using Egypay.Tests.Conformance;
using Xunit;
using static Egypay.Tests.Scenarios.Helpers;

namespace Egypay.Tests.Scenarios;

/// <summary>The upgrade scenarios: 0.1 and 0.2 databases upgraded in place.</summary>
[Collection(ScenarioCollection.Name)]
public sealed class UpgradeScenarios
{
    /// <summary>
    /// The schema an earlier release shipped: the migrations named before cutoff. The migrations
    /// of each release are kept unchanged by name, so a release's schema is a prefix of the current list.
    /// </summary>
    private static List<Migration> MigrationsBefore(string cutoff) =>
        [.. EgypayMigrations.AllMigrations().Where(m => string.CompareOrdinal(m.Name, cutoff) < 0)];

    /// <summary>Run fn on a fresh database of every configured engine, migrated as release cutoff left it.</summary>
    private static async Task ReleaseDatabasesAsync(string cutoff, Func<Database, Task> fn)
    {
        foreach (var engine in TestDatabases.Configured())
        {
            await using var database = await TestDatabases.FreshAsync(engine);
            try
            {
                await Migrator.MigrateAsync(database.Db, MigrationsBefore(cutoff));
                await fn(database.Db);
            }
            catch (Exception error)
            {
                throw new EngineFailedException(engine, error);
            }
        }
    }

    private static async Task<long> IdOfAsync(Database db, string table, string reference) =>
        (await db.Table(table).Select("id").Where("reference", reference).FirstAsync())!.Long("id");

    /// <summary>
    /// Store a 25000 EGP fake payment and its checkout event as an earlier release wrote them
    /// (ownerColumn is tenant_key before 0.2, tenant_id since).
    /// </summary>
    private static async Task<long> InsertOldPaymentAsync(Database db, string ownerColumn, string tenant, string reference, string status)
    {
        var now = DateTimeOffset.UtcNow;
        await db.InsertAsync(PaymentStore.Transactions, new Values
        {
            [ownerColumn] = tenant,
            ["provider"] = "fake",
            ["driver"] = "fake",
            ["reference"] = reference,
            ["amount_minor"] = 25000L,
            ["refunded_minor"] = 0L,
            ["currency"] = "EGP",
            ["status"] = status,
            ["metadata"] = "{}",
            ["created_at"] = now,
            ["updated_at"] = now,
        });
        var id = await IdOfAsync(db, PaymentStore.Transactions, reference);
        var e = new Values { ["payment_transaction_id"] = id, ["to_status"] = "pending", ["source"] = "checkout", ["created_at"] = now };
        if (ownerColumn == "tenant_id")
        {
            e["tenant_id"] = tenant;
        }
        await db.InsertAsync(PaymentStore.Events, e);
        return id;
    }

    /// <summary>
    /// CheckoutRequest(100000 EGP) with customer country DE and an empty reference, serialized as
    /// the reference implementation stores an intent's request template.
    /// </summary>
    private const string OldIntentRequest = """
        {"reference":"","amount":{"minor":100000,"currency":"EGP"},"description":null,"customer":{"id":null,"first_name":"","last_name":"","email":"","phone":"","city":null,"street":null,"country":"DE"},"items":[],"methods":[],"return_url":null,"webhook_url":null,"language":"ar","expires_in":null,"metadata":{},"options":{},"idempotency_key":null,"on_behalf_of":null}
        """;

    private const string OldIntentCustomer = """{"id":null,"first_name":"","last_name":"","email":"","phone":"","city":null,"street":null,"country":"DE"}""";

    /// <summary>Store an open intent as 0.2 wrote it (no routing decision).</summary>
    private static async Task<long> InsertOldIntentAsync(Database db, string reference)
    {
        var now = DateTimeOffset.UtcNow;
        await db.InsertAsync(PaymentStore.Intents, new Values
        {
            ["tenant_id"] = "",
            ["reference"] = reference,
            ["amount_minor"] = 100000L,
            ["currency"] = "EGP",
            ["status"] = "open",
            ["customer"] = OldIntentCustomer,
            ["items"] = "[]",
            ["metadata"] = "{}",
            ["options"] = OldIntentRequest,
            ["beneficiary_id"] = "",
            ["created_at"] = now,
            ["updated_at"] = now,
        });
        return await IdOfAsync(db, PaymentStore.Intents, reference);
    }

    [Fact]
    public async Task SUpg001A01DatabaseUpgradesWithItsPayments()
    {
        await ReleaseDatabasesAsync("2026_12_18", async db =>
        {
            var central = await InsertOldPaymentAsync(db, "tenant_key", "", "pay_old_central", "pending");
            var tenant = await InsertOldPaymentAsync(db, "tenant_key", "7", "pay_old_tenant", "paid");
            var now = DateTimeOffset.UtcNow;
            await db.InsertAsync(PaymentStore.Receipts, new Values
            {
                ["tenant_key"] = "",
                ["provider"] = "fake",
                ["event_key"] = "evt_old",
                ["status"] = "processed",
                ["attempts"] = 1L,
                ["event"] = "{}",
                ["created_at"] = now,
                ["updated_at"] = now,
            });

            // Upgrade: the harness runs the current migrations; only the newer ones are pending.
            await using var h = await EgypayTest.NewHarnessAsync(db);
            var owners = await db.Table(PaymentStore.Events).OrderBy("id").PluckAsync("tenant_id");
            Assert.Equal(["", "7"], owners.Select(Row.ToText).ToList());

            var payments = h.Payments();
            var old = await FindAsync(h, "pay_old_central");
            Assert.Equal(central, old.Id);
            Assert.Equal("", old.TenantId);
            Assert.False(old.NeedsReview);
            var theirs = await payments.Scope(Scope.ForTenant("7")).FindOrFailAsync("pay_old_tenant", h.Context);
            Assert.Equal(tenant, theirs.Id);
            Assert.Equal(PaymentStatus.Paid, theirs.Status);
            Assert.Null(await payments.FindAsync("pay_old_tenant", h.Context));

            // A 0.1 payment still settles through a webhook.
            var response = await payments.HandleWebhookAsync("fake", FakeGateway.PaidWebhook("pay_old_central", Egp(25000)), h.Context);
            Assert.Equal(200, response.Status);
            var settled = await FindAsync(h, "pay_old_central");
            Assert.Equal(PaymentStatus.Paid, settled.Status);
            Assert.Equal(Egp(25000), settled.Paid);
            Assert.Equal(2, (await payments.HistoryAsync("pay_old_central", h.Context)).Count);
            Assert.Single(await payments.OutboxAsync("pay_old_central", h.Context));

            // A new payment works next to them.
            Assert.Equal("", (await h.CheckoutAsync(1000)).Payment.TenantId);
            Assert.StartsWith("evt_old", (await h.ReceiptsAsync())[0].EventKey, StringComparison.Ordinal);
        });
        Report.Scenario("S-UPG-001");
    }

    [Fact]
    public async Task SUpg002A02DatabaseUpgradesWithItsOpenIntents()
    {
        await ReleaseDatabasesAsync("2026_12_19", async db =>
        {
            var id = await InsertOldIntentAsync(db, "pi_old_open");
            await InsertOldPaymentAsync(db, "tenant_id", "", "pay_old_02", "pending");

            // Upgrade: the harness runs the current migrations; only the 0.3 ones are pending.
            await using var h = await EgypayTest.NewHarnessAsync(db);
            var payments = h.Payments();
            var intent = await payments.IntentAsync("pi_old_open", h.Context);
            Assert.NotNull(intent);
            Assert.Equal(id, intent.Id);
            Assert.Null(intent.RulesHash);
            var old = await FindAsync(h, "pay_old_02");
            Assert.Null(old.BaseAmount);
            Assert.Null(old.RoutingRule);

            // With no rules, the old intent routes exactly as before.
            Assert.Null(await payments.DecisionAsync("pi_old_open", h.Context));
            foreach (var option in await payments.OptionsAsync("pi_old_open", h.Context))
            {
                Assert.Null(option.Role);
                Assert.Null(option.Rate);
            }

            // With rules, it is decided the next time it is used (its stored snapshot was NULL).
            var rules = RuleSet.Parse("""
                { "version": "1", "rules": [
                  { "id": "abroad", "kind": "route",
                    "when": { "all": [ { "attr": "customer.country", "op": "ne", "value": "EG" } ] },
                    "then": { "gateways": [ { "gateway": "fake" } ] } } ] }
                """);
            h.Manager.SetRulesSources(new StaticRules().Central(rules));
            var started = await payments.ExecuteAsync("pi_old_open", Selection.Of("fake"), h.Context);
            Assert.Equal("abroad", started.Payment.RoutingRule);
            intent = await payments.IntentAsync("pi_old_open", h.Context);
            Assert.Equal("DE", intent!.Country);
            Assert.NotNull(intent.RulesHash);
        });
        Report.Scenario("S-UPG-002");
    }
}
