package io.github.engabdelrahmanmostafa.egypay.scenarios;

import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.egp;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.find;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.engabdelrahmanmostafa.egypay.Intents;
import io.github.engabdelrahmanmostafa.egypay.Payments;
import io.github.engabdelrahmanmostafa.egypay.RulesSources;
import io.github.engabdelrahmanmostafa.egypay.StartedPayment;
import io.github.engabdelrahmanmostafa.egypay.conformance.Scenario;
import io.github.engabdelrahmanmostafa.egypay.db.Database;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.db.Row;
import io.github.engabdelrahmanmostafa.egypay.drivers.FakeGateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.Scope;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.migrations.Migration;
import io.github.engabdelrahmanmostafa.egypay.migrations.Migrations;
import io.github.engabdelrahmanmostafa.egypay.routing.RulesJson;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentIntent;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentTransaction;
import io.github.engabdelrahmanmostafa.egypay.store.Store;
import io.github.engabdelrahmanmostafa.egypay.testing.EgypayTest;
import io.github.engabdelrahmanmostafa.egypay.testing.Harness;
import io.github.engabdelrahmanmostafa.egypay.testing.TestDatabases;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Port of the upgrade scenarios (go/scenarios_upgrade_test.go). */
class UpgradeScenariosTest {
  /**
   * The schema an earlier release shipped: the migrations named before cutoff. The migrations of
   * each release are kept unchanged by name, so a release's schema is a prefix of the current list.
   */
  static List<Migration> migrationsBefore(String cutoff) {
    List<Migration> out = new ArrayList<>();
    for (Migration m : Migrations.allMigrations()) {
      if (m.name().compareTo(cutoff) < 0) {
        out.add(m);
      }
    }
    return out;
  }

  /** Run fn on a fresh database of engine, migrated as release cutoff left it. */
  static void releaseDatabase(Engine engine, String cutoff, Consumer<Database> fn) {
    try (TestDatabases.FreshDatabase database = TestDatabases.fresh(engine)) {
      Migrations.migrate(database.database(), migrationsBefore(cutoff));
      fn.accept(database.database());
    }
  }

  static long idOf(Database db, String table, String reference) {
    return db.table(table).where("reference", reference).first("id").longValue("id");
  }

  /**
   * Store a 25000 EGP fake payment and its checkout event as an earlier release wrote them
   * (ownerColumn is tenant_key before 0.2, tenant_id since).
   */
  static long insertOldPayment(
      Database db, String ownerColumn, String tenant, String reference, String status) {
    Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    Map<String, Object> row = new LinkedHashMap<>();
    row.put(ownerColumn, tenant);
    row.put("provider", "fake");
    row.put("driver", "fake");
    row.put("reference", reference);
    row.put("amount_minor", 25000);
    row.put("refunded_minor", 0);
    row.put("currency", "EGP");
    row.put("status", status);
    row.put("metadata", "{}");
    row.put("created_at", now);
    row.put("updated_at", now);
    db.insert(Store.TRANSACTIONS, row);
    long id = idOf(db, Store.TRANSACTIONS, reference);
    Map<String, Object> event = new LinkedHashMap<>();
    event.put("payment_transaction_id", id);
    event.put("to_status", "pending");
    event.put("source", "checkout");
    event.put("created_at", now);
    if (ownerColumn.equals("tenant_id")) {
      event.put("tenant_id", tenant);
    }
    db.insert(Store.EVENTS, event);
    return id;
  }

  /**
   * CheckoutRequest(100000 EGP) with customer country DE and an empty reference, serialized as the
   * reference implementation stores an intent's request template.
   */
  static final String OLD_INTENT_REQUEST =
      "{\"reference\":\"\",\"amount\":{\"minor\":100000,\"currency\":\"EGP\"},\"description\":null,"
          + "\"customer\":{\"id\":null,\"first_name\":\"\",\"last_name\":\"\",\"email\":\"\","
          + "\"phone\":\"\",\"city\":null,\"street\":null,\"country\":\"DE\"},"
          + "\"items\":[],\"methods\":[],\"return_url\":null,\"webhook_url\":null,"
          + "\"language\":\"ar\",\"expires_in\":null,"
          + "\"metadata\":{},\"options\":{},\"idempotency_key\":null,\"on_behalf_of\":null}";

  static final String OLD_INTENT_CUSTOMER =
      "{\"id\":null,\"first_name\":\"\",\"last_name\":\"\",\"email\":\"\",\"phone\":\"\","
          + "\"city\":null,\"street\":null,\"country\":\"DE\"}";

  /** Store an open intent as 0.2 wrote it (no routing decision). */
  static long insertOldIntent(Database db, String reference) {
    Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    Map<String, Object> row = new LinkedHashMap<>();
    row.put("tenant_id", "");
    row.put("reference", reference);
    row.put("amount_minor", 100000);
    row.put("currency", "EGP");
    row.put("status", "open");
    row.put("customer", OLD_INTENT_CUSTOMER);
    row.put("items", "[]");
    row.put("metadata", "{}");
    row.put("options", OLD_INTENT_REQUEST);
    row.put("beneficiary_id", "");
    row.put("created_at", now);
    row.put("updated_at", now);
    db.insert(Store.INTENTS, row);
    return idOf(db, Store.INTENTS, reference);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-UPG-001")
  void a01DatabaseUpgradesWithItsPayments(Engine engine) {
    releaseDatabase(
        engine,
        "2026_12_18",
        db -> {
          long central = insertOldPayment(db, "tenant_key", "", "pay_old_central", "pending");
          long tenant = insertOldPayment(db, "tenant_key", "7", "pay_old_tenant", "paid");
          Instant now = Instant.now().truncatedTo(ChronoUnit.SECONDS);
          Map<String, Object> receipt = new LinkedHashMap<>();
          receipt.put("tenant_key", "");
          receipt.put("provider", "fake");
          receipt.put("event_key", "evt_old");
          receipt.put("status", "processed");
          receipt.put("attempts", 1);
          receipt.put("event", "{}");
          receipt.put("created_at", now);
          receipt.put("updated_at", now);
          db.insert(Store.RECEIPTS, receipt);

          // Upgrade: the harness runs the current migrations; only the newer ones are pending.
          Harness h = EgypayTest.newHarness(db, null);
          List<String> owners = new ArrayList<>();
          for (Row r : h.db.table(Store.EVENTS).orderBy("id").get()) {
            owners.add(r.text("tenant_id"));
          }
          assertEquals(List.of("", "7"), owners);

          Payments payments = h.payments();
          PaymentTransaction old = find(h, "pay_old_central");
          assertEquals(central, old.id());
          assertEquals("", old.tenantId());
          assertFalse(old.needsReview());
          PaymentTransaction theirs =
              payments.scope(Scope.tenant("7")).findOrFail("pay_old_tenant", h.context);
          assertEquals(tenant, theirs.id());
          assertEquals(Status.PAID, theirs.status());
          assertNull(
              payments.find("pay_old_tenant", h.context),
              "the central scope sees tenant 7's payment");

          // A 0.1 payment still settles through a webhook.
          var response =
              payments.handleWebhook(
                  "fake", FakeGateway.paidWebhook("pay_old_central", egp(25000)), h.context);
          assertEquals(200, response.status(), "webhook");
          PaymentTransaction settled = find(h, "pay_old_central");
          assertEquals(Status.PAID, settled.status());
          assertEquals(egp(25000), settled.paid());
          assertEquals(2, payments.history("pay_old_central", h.context).size());
          assertEquals(1, payments.outbox("pay_old_central", h.context).size());

          // A new payment works next to them.
          assertEquals("", h.checkout(1000).payment().tenantId());
          assertTrue(h.receipts().get(0).eventKey().startsWith("evt_old"));
        });
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-UPG-002")
  void a02DatabaseUpgradesWithItsOpenIntents(Engine engine) {
    releaseDatabase(
        engine,
        "2026_12_19",
        db -> {
          long id = insertOldIntent(db, "pi_old_open");
          insertOldPayment(db, "tenant_id", "", "pay_old_02", "pending");

          // Upgrade: the harness runs the current migrations; only the 0.3 ones are pending.
          Harness h = EgypayTest.newHarness(db, null);
          Payments payments = h.payments();
          PaymentIntent intent = payments.intent("pi_old_open", h.context);
          assertNotNull(intent);
          assertEquals(id, intent.id());
          assertNull(intent.rulesHash());
          PaymentTransaction old = find(h, "pay_old_02");
          assertNull(old.baseAmount());
          assertNull(old.routingRule());

          // With no rules, the old intent routes exactly as before.
          assertNull(payments.decision("pi_old_open", h.context));
          for (Intents.GatewayOption option : payments.options("pi_old_open", h.context)) {
            assertNull(option.role());
            assertNull(option.rate());
          }

          // With rules, it is decided the next time it is used (its stored snapshot was NULL).
          var rules =
              RulesJson.parseRuleSet(
                  "{ \"version\": \"1\", \"rules\": [\n"
                      + "  { \"id\": \"abroad\", \"kind\": \"route\",\n"
                      + "    \"when\": { \"all\": [ { \"attr\": \"customer.country\", \"op\":"
                      + " \"ne\", \"value\": \"EG\" } ] },\n"
                      + "    \"then\": { \"gateways\": [ { \"gateway\": \"fake\" } ] } } ] }");
          h.egypay.setRulesSources(RulesSources.staticRules().central(rules));
          StartedPayment started =
              payments.execute("pi_old_open", Intents.Selection.of("fake"), h.context);
          assertEquals("abroad", started.payment().routingRule());
          intent = payments.intent("pi_old_open", h.context);
          assertEquals("DE", intent.country());
          assertNotNull(intent.rulesHash());
        });
  }
}
