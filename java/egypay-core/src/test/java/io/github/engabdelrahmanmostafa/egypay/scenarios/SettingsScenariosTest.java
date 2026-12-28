package io.github.engabdelrahmanmostafa.egypay.scenarios;

import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.egp;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.expectCode;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.engabdelrahmanmostafa.egypay.DatabaseSettings;
import io.github.engabdelrahmanmostafa.egypay.Payments;
import io.github.engabdelrahmanmostafa.egypay.SettingsCredentials;
import io.github.engabdelrahmanmostafa.egypay.StaticTenants;
import io.github.engabdelrahmanmostafa.egypay.TenantDatabases;
import io.github.engabdelrahmanmostafa.egypay.TenantResolver;
import io.github.engabdelrahmanmostafa.egypay.conformance.Scenario;
import io.github.engabdelrahmanmostafa.egypay.db.Database;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.drivers.FakeGateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.Mode;
import io.github.engabdelrahmanmostafa.egypay.gateway.Scope;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.migrations.MigrateOptions;
import io.github.engabdelrahmanmostafa.egypay.migrations.Migration;
import io.github.engabdelrahmanmostafa.egypay.migrations.Migrations;
import io.github.engabdelrahmanmostafa.egypay.settings.CredentialMap;
import io.github.engabdelrahmanmostafa.egypay.settings.Crypt;
import io.github.engabdelrahmanmostafa.egypay.settings.Value;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentTransaction;
import io.github.engabdelrahmanmostafa.egypay.testing.Harness;
import io.github.engabdelrahmanmostafa.egypay.testing.TestDatabases;
import io.github.engabdelrahmanmostafa.egypay.testing.TestDatabases.FreshDatabase;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Port of the settings scenarios (node test/scenarios/settings.test.ts). */
class SettingsScenariosTest {
  private static final String FAKE_GROUP = "payment_gateway_fake";

  /**
   * The application key of the Laravel encryption vectors (spec/fixtures/laravel-crypt.json), as
   * the settings area of the scenarios specifies.
   */
  private static final String APP_KEY = "base64:KioqKioqKioqKioqKioqKhcXFxcXFxcXFxcXFxcXFxc=";

  /** The Crypt the admin screens (Laravel) write with, and the reader decrypts with. */
  private static Crypt crypt() {
    return Crypt.of(APP_KEY);
  }

  /**
   * Migrate the settings table next to egypay's and make the fake gateway's credentials come from
   * settings group payment_gateway_fake (decrypted with the application key): the webhook secret
   * (encrypted), the label, the mode and whether it is enabled.
   */
  private static void settingsArea(Harness h, DatabaseSettings provider) {
    Migrations.migrate(h.db, Migrations.settingsTableMigrations());
    SettingsCredentials credentials =
        new SettingsCredentials(provider)
            .withCrypt(crypt())
            .map(
                "fake",
                new CredentialMap(FAKE_GROUP)
                    .encrypted("secret", "webhook_secret")
                    .field("label", "display_name")
                    .modeField("environment")
                    .enabledField("is_active"));
    h.egypay.resolveCredentialsWith(credentials);
  }

  private static void put(
      Ctx ctx, DatabaseSettings provider, String owner, String group, String name, Object value) {
    provider.put(ctx, owner, group, name, Json.of(value), false);
  }

  private static Json.Obj paid(String reference, long minor) {
    return Json.obj(
        "reference", reference, "status", "paid", "amount_minor", minor, "currency", "EGP");
  }

  /** Tenants each with a database of their own. */
  private record OwnDatabaseTenants(StaticTenants tenants, Map<String, Database> databases)
      implements TenantResolver, TenantDatabases {
    @Override
    public Json.Obj tenant(Ctx ctx, String id) {
      return tenants.tenant(ctx, id);
    }

    @Override
    public List<String> tenants(Ctx ctx) {
      return tenants.tenants(ctx);
    }

    @Override
    public Database tenantDatabase(Ctx ctx, String id) {
      return databases.get(id);
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-SET-001")
  void centralAndTenantAccountsComeFromTheirOwnRows(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      h.egypay.setTenancy(new StaticTenants().put("acme", null));
      Crypt crypt = crypt();
      DatabaseSettings provider = new DatabaseSettings();
      settingsArea(h, provider);
      Ctx ctx = h.dbContext();
      String acme = "acme";

      // The admin screens wrote these (secrets encrypted with the application key).
      put(
          ctx,
          provider,
          Scope.CENTRAL_OWNER,
          FAKE_GROUP,
          "webhook_secret",
          crypt.encrypt(FakeGateway.TEST_SECRET));
      put(ctx, provider, Scope.CENTRAL_OWNER, FAKE_GROUP, "environment", "sandbox");
      put(ctx, provider, Scope.CENTRAL_OWNER, FAKE_GROUP, "is_active", true);
      // Written with Crypt::encryptString (no PHP serialization): read as is.
      put(ctx, provider, acme, FAKE_GROUP, "webhook_secret", crypt.encryptString("acme-secret"));
      put(ctx, provider, acme, FAKE_GROUP, "environment", "production");
      put(ctx, provider, acme, FAKE_GROUP, "is_active", "1");
      put(ctx, provider, acme, FAKE_GROUP, "display_name", "Acme cards");

      Payments central = h.payments().scope(Scope.CENTRAL);
      Payments theirs = h.payments().scope(Scope.tenant("acme"));
      DriverConfig acmeConfig = theirs.driverFor(acme, "fake", h.context).config();
      assertEquals(Mode.LIVE, acmeConfig.mode(), "acme's driver mode");
      assertEquals("Acme cards", acmeConfig.label());
      DriverConfig centralConfig =
          central.driverFor(Scope.CENTRAL_OWNER, "fake", h.context).config();
      assertNotEquals(Mode.LIVE, centralConfig.mode(), "the central driver is live");

      String mine =
          central.checkout("fake", CheckoutRequest.of(egp(1000)), h.context).payment().reference();
      PaymentTransaction theirPayment =
          theirs.checkout("fake", CheckoutRequest.of(egp(2000)), h.context).payment();
      assertEquals("acme", theirPayment.tenantId());
      String reference = theirPayment.reference();

      // Each webhook verifies with its owner's secret only.
      assertEquals(
          401,
          h.post("/egypay/webhooks/fake/acme", FakeGateway.paidWebhook(reference, egp(2000)))
              .status(),
          "central secret to acme");
      assertEquals(
          200,
          h.post(
                  "/egypay/webhooks/fake/acme",
                  FakeGateway.webhook("acme-secret", paid(reference, 2000)))
              .status(),
          "acme's secret");
      assertEquals(Status.PAID, theirs.findOrFail(reference, h.context).status());
      assertEquals(
          200,
          h.post("/egypay/webhooks/fake", FakeGateway.paidWebhook(mine, egp(1000))).status(),
          "central");
      assertEquals(Status.PAID, central.findOrFail(mine, h.context).status());

      // Switched off in the admin: no new checkouts.
      put(ctx, provider, acme, FAKE_GROUP, "is_active", false);
      expectCode(
          "unavailable", () -> theirs.checkout("fake", CheckoutRequest.of(egp(3000)), h.context));

      // A plaintext value where a ciphertext belongs is a configuration error, not a key.
      put(ctx, provider, acme, FAKE_GROUP, "webhook_secret", "not-encrypted");
      expectCode("config", () -> theirs.driverFor(acme, "fake", h.context));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-SET-002")
  void theRoutingOrderIsASettingPerOwner(Engine engine) {
    Map<String, String> extra =
        Map.of(
            "EGYPAY_DRIVERS", "backup",
            "EGYPAY_BACKUP_DRIVER", "fake",
            "EGYPAY_BACKUP_SECRET", FakeGateway.TEST_SECRET,
            "EGYPAY_ROUTE", "fake,backup");
    try (Harness h = Helpers.harness(engine, extra)) {
      h.egypay.fake("fake");
      h.egypay.fake("backup");
      // The tenant's own accounts for both gateways (its tenant data).
      Json.Obj secret = Json.obj("secret", FakeGateway.TEST_SECRET);
      h.egypay.setTenancy(
          new StaticTenants()
              .put("acme", Json.obj("drivers", Json.obj("fake", secret, "backup", secret.copy()))));
      Migrations.migrate(h.db, Migrations.settingsTableMigrations());
      DatabaseSettings provider = new DatabaseSettings();
      h.egypay.setSettingsProviders(provider);
      Ctx ctx = h.dbContext();
      provider.put(ctx, "acme", "egypay", "route", Json.of(List.of("backup", "fake")), false);
      // The central application caps the primary for everyone (a locked value).
      provider.put(
          ctx,
          Scope.CENTRAL_OWNER,
          "egypay",
          "gateways",
          Json.obj("fake", Json.obj("max_minor", 5000)),
          true);
      assertTrue(provider.load(ctx, "acme", "egypay").size() > 0, "the tenant's settings");

      Payments central = h.payments().scope(Scope.CENTRAL);
      assertEquals(
          "fake",
          central
              .checkoutRouted(CheckoutRequest.of(egp(1000)), null, h.context)
              .payment()
              .provider(),
          "central 1000");
      Payments theirs = central.scope(Scope.tenant("acme"));
      PaymentTransaction p =
          theirs.checkoutRouted(CheckoutRequest.of(egp(1000)), null, h.context).payment();
      assertEquals("backup", p.provider(), "acme 1000");
      assertEquals("acme", p.tenantId());
      // Over the central cap: the primary is skipped.
      assertEquals(
          "backup",
          central
              .checkoutRouted(CheckoutRequest.of(egp(6000)), null, h.context)
              .payment()
              .provider(),
          "central 6000");
    }
  }

  @Test
  @Scenario("S-SET-003")
  void aTenantAccountInItsOwnDatabaseSettingsTable() {
    // Database-per-tenant isolation with SQLite files, as the scenario states.
    try (Harness h = Helpers.harness(Engine.SQLITE);
        FreshDatabase own = TestDatabases.fresh(Engine.SQLITE)) {
      // egypay's tenant migrations plus the settings table, in the tenant's database.
      List<Migration> list = new ArrayList<>(Migrations.tenantMigrations());
      list.addAll(Migrations.settingsTableMigrations());
      Migrations.migrate(own.database(), list, MigrateOptions.defaults().tenant("acme"));
      OwnDatabaseTenants tenants =
          new OwnDatabaseTenants(
              new StaticTenants().put("acme", null), Map.of("acme", own.database()));
      h.egypay.setTenancy(tenants);
      Crypt crypt = crypt();
      DatabaseSettings provider = new DatabaseSettings().tenantDatabases(tenants);
      settingsArea(h, provider);
      String acme = "acme";
      put(
          h.dbContext(),
          provider,
          acme,
          FAKE_GROUP,
          "webhook_secret",
          crypt.encrypt("acme-own-db"));
      put(h.dbContext(), provider, acme, FAKE_GROUP, "environment", "test");
      put(h.dbContext(), provider, acme, FAKE_GROUP, "is_active", true);

      // The rows are in the tenant's database.
      assertEquals(3, own.database().table("settings").count(), "settings rows in acme's database");
      assertEquals(0, h.count("settings"), "settings rows in the central database");

      Payments theirs = h.payments().scope(Scope.tenant("acme"));
      String reference =
          theirs.checkout("fake", CheckoutRequest.of(egp(2500)), h.context).payment().reference();
      assertEquals(
          401,
          h.post("/egypay/webhooks/fake/acme", FakeGateway.paidWebhook(reference, egp(2500)))
              .status(),
          "the test secret");
      assertEquals(
          200,
          h.post(
                  "/egypay/webhooks/fake/acme",
                  FakeGateway.webhook("acme-own-db", paid(reference, 2500)))
              .status(),
          "acme's own secret");
      assertEquals(Status.PAID, theirs.findOrFail(reference, h.context).status());
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-SET-004")
  void myFatoorahCredentialsComeFromTheSettingsTable(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      String group = "payment_gateway_myfatoorah";
      Crypt crypt = crypt();
      DatabaseSettings provider = new DatabaseSettings();
      Migrations.migrate(h.db, Migrations.settingsTableMigrations());
      h.egypay.resolveCredentialsWith(
          new SettingsCredentials(provider)
              .withCrypt(crypt)
              .map(
                  "myfatoorah",
                  new CredentialMap(group)
                      .encrypted("api_key", "token")
                      .encrypted("webhook_secret", "webhook_secret")
                      .field("country", "country")
                      .modeField("environment")
                      .enabledField("is_active")));
      Ctx ctx = h.dbContext();
      put(ctx, provider, Scope.CENTRAL_OWNER, group, "token", crypt.encrypt("mf-token"));
      put(ctx, provider, Scope.CENTRAL_OWNER, group, "webhook_secret", crypt.encrypt("mf-secret"));
      put(ctx, provider, Scope.CENTRAL_OWNER, group, "country", "SAU");
      put(ctx, provider, Scope.CENTRAL_OWNER, group, "environment", "production");
      put(ctx, provider, Scope.CENTRAL_OWNER, group, "is_active", true);
      DriverConfig config =
          h.payments()
              .scope(Scope.CENTRAL)
              .driverFor(Scope.CENTRAL_OWNER, "myfatoorah", h.context)
              .config();
      assertEquals(Mode.LIVE, config.mode());
      assertTrue(config.isEnabled());
      assertEquals("SAU", config.get("country"));
      assertEquals("mf-token", config.secret("api_key"));
      assertEquals("mf-secret", config.secret("webhook_secret"));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  void databaseSettingsKeepLocksAndTenantRowsApart(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      Migrations.migrate(h.db, Migrations.settingsTableMigrations());
      DatabaseSettings provider = new DatabaseSettings().connection(h.db);
      Ctx ctx = h.context;
      provider.put(
          ctx,
          Scope.CENTRAL_OWNER,
          "egypay",
          "gateways",
          Json.obj("fake", Json.obj("max_minor", 5000)),
          true);
      put(ctx, provider, "acme", "egypay", "route", List.of("backup", "fake"));
      put(ctx, provider, "acme", "egypay", "route", List.of("fake"));
      put(ctx, provider, "acme", "egypay", "route", List.of("fake"));
      Map<String, Value> central = provider.load(ctx, Scope.CENTRAL_OWNER, "egypay");
      Value gateways = central.get("gateways");
      assertTrue(gateways.locked());
      assertEquals("{\"fake\":{\"max_minor\":5000}}", JsonCodec.encode(gateways.value()));
      assertEquals(1, central.size());
      Map<String, Value> acme = provider.load(ctx, "acme", "egypay");
      Value route = acme.get("route");
      assertEquals(false, route.locked());
      assertEquals("[\"fake\"]", JsonCodec.encode(route.value()));
      assertEquals(1, acme.size());
      assertEquals(
          1,
          h.db.table("settings").where("group", "tenant:acme:egypay").count(),
          "acme's rows in the central table");
      provider.forget(ctx, "acme", "egypay", "route");
      assertEquals(0, provider.load(ctx, "acme", "egypay").size(), "after forgetting");
    }
  }
}
