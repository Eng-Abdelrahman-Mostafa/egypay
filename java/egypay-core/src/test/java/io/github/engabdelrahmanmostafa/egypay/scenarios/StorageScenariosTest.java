package io.github.engabdelrahmanmostafa.egypay.scenarios;

import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.egp;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.expectCode;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.refundOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.engabdelrahmanmostafa.egypay.Config;
import io.github.engabdelrahmanmostafa.egypay.Egypay;
import io.github.engabdelrahmanmostafa.egypay.EgypayEvent;
import io.github.engabdelrahmanmostafa.egypay.EgypayEvent.PaymentSucceeded;
import io.github.engabdelrahmanmostafa.egypay.EgypayPackage;
import io.github.engabdelrahmanmostafa.egypay.EventDispatcher;
import io.github.engabdelrahmanmostafa.egypay.Logger;
import io.github.engabdelrahmanmostafa.egypay.Payments;
import io.github.engabdelrahmanmostafa.egypay.StartedPayment;
import io.github.engabdelrahmanmostafa.egypay.StaticTenants;
import io.github.engabdelrahmanmostafa.egypay.Tenancy;
import io.github.engabdelrahmanmostafa.egypay.TenantDatabases;
import io.github.engabdelrahmanmostafa.egypay.TenantResolver;
import io.github.engabdelrahmanmostafa.egypay.conformance.Scenario;
import io.github.engabdelrahmanmostafa.egypay.db.Database;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.drivers.FakeGateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.Scope;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.gateway.Storage;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.migrations.MigrateOptions;
import io.github.engabdelrahmanmostafa.egypay.migrations.Migrations;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentTransaction;
import io.github.engabdelrahmanmostafa.egypay.store.Store;
import io.github.engabdelrahmanmostafa.egypay.testing.EgypayTest;
import io.github.engabdelrahmanmostafa.egypay.testing.Harness;
import io.github.engabdelrahmanmostafa.egypay.testing.TestClock;
import io.github.engabdelrahmanmostafa.egypay.testing.TestDatabases;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Port of the storage scenarios (go/scenarios_storage_test.go). */
class StorageScenariosTest {
  /** A tenancy with a database per tenant: each tenant's egypay data and its own database. */
  record IsolatedTenants(Map<String, Json.Obj> data, Map<String, Database> databases)
      implements TenantResolver, TenantDatabases {
    @Override
    public Json.Obj tenant(Ctx ctx, String id) {
      return data.get(id);
    }

    @Override
    public List<String> tenants(Ctx ctx) {
      return new ArrayList<>(new TreeMap<>(data).keySet());
    }

    @Override
    public Database tenantDatabase(Ctx ctx, String id) {
      return databases.get(id);
    }
  }

  /** Who saw a PaymentSucceeded: the payment's owner and the tenant the listener ran in. */
  record Sighting(String owner, String scope) {}

  /** Records the owner and tenant scope of every PaymentSucceeded. */
  static final class ScopeListener implements EventDispatcher {
    private final List<String[]> seen = new ArrayList<>();

    @Override
    public synchronized void dispatch(EgypayEvent event, Ctx ctx) {
      if (event instanceof PaymentSucceeded s) {
        String scope = Tenancy.currentTenant(ctx);
        seen.add(
            new String[] {
              s.payment().reference(),
              s.payment().tenantId() == null ? "" : s.payment().tenantId(),
              scope == null ? "" : scope
            });
      }
    }

    /** Who saw reference succeed, sorted. */
    synchronized List<Sighting> of(String reference) {
      List<Sighting> out = new ArrayList<>();
      for (String[] s : seen) {
        if (s[0].equals(reference)) {
          out.add(new Sighting(s[1], s[2]));
        }
      }
      out.sort(Comparator.comparing(Sighting::owner).thenComparing(Sighting::scope));
      return out;
    }
  }

  static long tableRows(Database db, String table) {
    return db.table(table).count();
  }

  static boolean hasTable(Database db, String table) {
    return Migrations.hasTable(db, table);
  }

  /** A manager with a central database and tenant acme's own database (secret "tenant-secret"). */
  record DatabasePerTenant(
      Egypay e, Database central, Database acme, ScopeListener listener, Ctx ctx) {}

  static void eachEngine(
      Engine engine,
      Map<String, String> extra,
      boolean migrateCentral,
      boolean migrateTenant,
      Consumer<DatabasePerTenant> fn) {
    Ctx ctx = new TestClock(EgypayTest.START).context();
    try (TestDatabases.FreshDatabase central = TestDatabases.fresh(engine);
        TestDatabases.FreshDatabase acme = TestDatabases.fresh(engine)) {
      if (migrateCentral) {
        Migrations.migrate(central.database(), Migrations.centralMigrations());
      }
      if (migrateTenant) {
        Migrations.migrate(
            acme.database(),
            Migrations.tenantMigrations(),
            MigrateOptions.defaults().tenant("acme"));
      }
      ScopeListener listener = new ScopeListener();
      IsolatedTenants tenants =
          new IsolatedTenants(
              Map.of(
                  "acme",
                  Json.obj(
                      "default",
                      "fake",
                      "drivers",
                      Json.obj("fake", Json.obj("secret", "tenant-secret")))),
              Map.of("acme", acme.database()));
      Egypay e =
          new Egypay(EgypayTest.config(extra))
              .setDatabase(central.database())
              .setEvents(listener)
              .setLogger(Logger.NOOP)
              .setTenancy(tenants);
      e.fake("fake");
      fn.accept(new DatabasePerTenant(e, central.database(), acme.database(), listener, ctx));
    }
  }

  /** Check out 40000 centrally on acme's behalf. */
  static String collectFor(Ctx ctx, Payments central) {
    StartedPayment started =
        central.checkout("fake", CheckoutRequest.of(egp(40000)).onBehalfOf("acme"), ctx);
    assertEquals("acme", started.payment().beneficiaryId());
    return started.payment().reference();
  }

  static void expectSightings(List<Sighting> got) {
    assertEquals(List.of(new Sighting("", ""), new Sighting("acme", "acme")), got);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-TEN-003")
  void aCheckoutInATenantUsesTheCentralTables(Engine engine) {
    eachEngine(
        engine,
        Map.of(),
        true,
        false,
        d -> {
          assertEquals(Storage.CENTRAL, d.e().config().storage);
          // Inside acme, whose context is bound to acme's own database.
          Ctx acme = Tenancy.withTenant(d.ctx().withDatabase(d.acme()), "acme");
          Payments payments = d.e().payments();
          StartedPayment started = payments.checkout("fake", CheckoutRequest.of(egp(7500)), acme);
          assertEquals("acme", started.payment().tenantId());
          PaymentTransaction found = payments.find(started.payment().reference(), acme);
          assertEquals(started.payment().id(), found.id());
          assertEquals(1, tableRows(d.central(), Store.TRANSACTIONS));
          assertFalse(hasTable(d.acme(), Store.TRANSACTIONS));
        });
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-TEN-004")
  void scopedStorageFollowsTheTenantConnection(Engine engine) {
    // Leaving the migrations out of the central ones selects scoped storage.
    EgypayPackage pkg =
        EgypayPackage.builder().withoutMigrations(true).env(EgypayTest.env()).build();
    assertEquals(Storage.SCOPED, pkg.egypay().config().storage);
    eachEngine(
        engine,
        Helpers.vars("EGYPAY_STORAGE", "scoped"),
        false,
        true,
        d -> {
          Ctx acme = Tenancy.withTenant(d.ctx(), "acme");
          StartedPayment started =
              d.e().payments().checkout("fake", CheckoutRequest.of(egp(7500)), acme);
          assertEquals("acme", started.payment().tenantId());
          assertEquals(1, tableRows(d.acme(), Store.TRANSACTIONS));
          assertFalse(hasTable(d.central(), Store.TRANSACTIONS));
          // Its webhook settles it in acme's database.
          var hook =
              FakeGateway.webhook(
                  "tenant-secret",
                  Json.obj(
                      "event_id",
                      "evt_" + started.payment().reference(),
                      "reference",
                      started.payment().reference(),
                      "status",
                      "paid",
                      "amount_minor",
                      7500,
                      "currency",
                      "EGP"));
          var response =
              d.e().payments().scope(Scope.tenant("acme")).handleWebhook("fake", hook, acme);
          assertEquals(200, response.status(), "tenant webhook");
          assertEquals(
              Status.PAID,
              d.e().payments().findOrFail(started.payment().reference(), acme).status());
          assertEquals(1, tableRows(d.acme(), Store.RECEIPTS));
        });
  }

  @Test
  @Scenario("S-TEN-005")
  void storageComesFromTheEnvironment() {
    assertEquals(Storage.SCOPED, Config.fromEnv(Map.of("EGYPAY_STORAGE", "scoped")).storage);
    // And through an application: the package reads the application's environment.
    EgypayPackage pkg =
        EgypayPackage.builder()
            .env(Helpers.mergeEnv(EgypayTest.env(), Helpers.vars("EGYPAY_STORAGE", "scoped")))
            .build();
    assertEquals(Storage.SCOPED, pkg.egypay().config().storage);
  }

  @Test
  @Scenario("S-TEN-006")
  void centralStorageIsTheDefault() {
    assertEquals(Storage.CENTRAL, Config.fromEnv(Map.of()).storage);
    assertEquals(Storage.CENTRAL, EgypayTest.config().storage);
    EgypayPackage pkg = EgypayPackage.builder().env(EgypayTest.env()).build();
    assertEquals(Storage.CENTRAL, pkg.egypay().config().storage);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-BEHALF-001")
  void mirroredAndAnnouncedInTheTenantScope(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      ScopeListener listener = new ScopeListener();
      h.egypay.setEvents(listener).setTenancy(new StaticTenants().put("acme", null));
      Payments central = h.payments().scope(Scope.CENTRAL);
      String reference = collectFor(h.context, central);
      Payments theirs = central.scope(Scope.tenant("acme"));
      PaymentTransaction mirror = theirs.findOrFail(reference, h.context);
      assertTrue(mirror.isMirror());
      assertEquals(Status.PENDING, mirror.status());
      assertEquals(reference, mirror.mirrorOf());

      var paid = FakeGateway.paidWebhook(reference, egp(40000));
      assertEquals(200, central.handleWebhook("fake", paid, h.context).status(), "central webhook");
      assertEquals(Status.PAID, central.findOrFail(reference, h.context).status());
      assertEquals(Status.PAID, theirs.findOrFail(reference, h.context).status());
      expectSightings(listener.of(reference));

      // The mirror can't be settled, refunded or marked on its own.
      assertEquals(
          401,
          theirs.handleWebhook("fake", paid, h.context).status(),
          "tenant webhook (no fake account)");
      expectCode("invalid_state", () -> theirs.refund(reference, refundOf(100, ""), h.context));
      expectCode("invalid_state", () -> theirs.mark(reference, Status.REFUNDED, "no", h.context));

      // A central refund reaches the mirror.
      central.refund(reference, refundOf(40000, ""), h.context);
      assertEquals(Status.REFUNDED, theirs.findOrFail(reference, h.context).status());
      expectSightings(listener.of(reference));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-BEHALF-002")
  void onlyTheCentralApplicationCollects(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      h.egypay.setTenancy(new StaticTenants().put("acme", null));
      Payments central = h.payments().scope(Scope.CENTRAL);
      expectCode(
          "not_found",
          () ->
              central.checkout(
                  "fake", CheckoutRequest.of(egp(1000)).onBehalfOf("999999"), h.context));
      expectCode(
          "invalid_request",
          () ->
              central
                  .scope(Scope.tenant("acme"))
                  .checkout(
                      "fake",
                      CheckoutRequest.of(egp(1000)).onBehalfOf("acme"),
                      Tenancy.withTenant(h.context, "acme")));
      assertEquals(0, h.count(Store.TRANSACTIONS));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-BEHALF-004")
  void theMirrorLivesInTheTenantDatabase(Engine engine) {
    eachEngine(
        engine,
        Helpers.vars("EGYPAY_STORAGE", "scoped"),
        true,
        true,
        d -> {
          Payments central = d.e().payments().scope(Scope.CENTRAL);
          String reference = collectFor(d.ctx(), central);
          Payments theirs = central.scope(Scope.tenant("acme"));
          assertTrue(theirs.findOrFail(reference, d.ctx()).isMirror());
          var response =
              central.handleWebhook(
                  "fake", FakeGateway.paidWebhook(reference, egp(40000)), d.ctx());
          assertEquals(200, response.status(), "central webhook");
          assertEquals(Status.PAID, theirs.findOrFail(reference, d.ctx()).status());
          // Two databases, one row each.
          assertEquals(1, tableRows(d.acme(), Store.TRANSACTIONS));
          assertEquals(1, tableRows(d.central(), Store.TRANSACTIONS));
          expectSightings(d.listener().of(reference));
        });
  }
}
