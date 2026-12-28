package io.github.engabdelrahmanmostafa.egypay.scenarios;

import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.egp;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.obj;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.engabdelrahmanmostafa.egypay.DatabaseSettings;
import io.github.engabdelrahmanmostafa.egypay.Intents;
import io.github.engabdelrahmanmostafa.egypay.Payments;
import io.github.engabdelrahmanmostafa.egypay.StartedPayment;
import io.github.engabdelrahmanmostafa.egypay.StaticTenants;
import io.github.engabdelrahmanmostafa.egypay.conformance.Scenario;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.drivers.FakeGateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.Scope;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.migrations.Migrations;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentIntent;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentTransaction;
import io.github.engabdelrahmanmostafa.egypay.testing.EgypayTest;
import io.github.engabdelrahmanmostafa.egypay.testing.Harness;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Port of the extended routing scenarios (go/scenarios_routing_ext_test.go). */
class RoutingExtScenariosTest {

  static CheckoutRequest egpOrder(long minor) {
    return CheckoutRequest.of(egp(minor));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-CONC-009")
  void twoPaidAttemptsOfOneIntentPayItOnce(Engine engine) {
    try (Harness h = Helpers.harness(engine, Helpers::routingArea)) {
      h.fake = h.egypay.fake("fake");
      h.egypay.fake("backup");
      h.egypay.fake("spare");
      Payments payments = h.payments();
      PaymentIntent intent = payments.createIntent(egpOrder(7000), h.context);
      StartedPayment first =
          payments.execute(intent.reference(), Intents.Selection.of("fake"), h.context);
      StartedPayment second =
          payments.execute(intent.reference(), Intents.Selection.of("backup"), h.context);
      List<StartedPayment> attempts = List.of(first, second);

      int[] statuses = new int[Helpers.RACE_TASKS];
      Helpers.parallel(
          Helpers.RACE_TASKS,
          i -> {
            StartedPayment attempt = attempts.get(i % 2);
            var webhook = FakeGateway.paidWebhook(attempt.payment().reference(), egp(7000));
            statuses[i] =
                h.payments()
                    .handleWebhook(attempt.payment().provider(), webhook, h.context)
                    .status();
          });
      for (int status : statuses) {
        assertEquals(200, status, "statuses " + Arrays.toString(statuses));
      }

      List<PaymentTransaction> stored = payments.attempts(intent.reference(), h.context);
      assertEquals(2, stored.size());
      PaymentIntent paid = payments.intent(intent.reference(), h.context);
      assertEquals("paid", paid.status());
      assertNotNull(paid.paidTransactionId());
      List<Long> flagged = new ArrayList<>();
      for (PaymentTransaction attempt : stored) {
        assertEquals(Status.PAID, attempt.status(), "attempt " + attempt.reference());
        if (attempt.needsReview()) {
          flagged.add(attempt.id());
        }
      }
      assertEquals(1, flagged.size(), "flagged " + flagged);
      assertNotEquals(paid.paidTransactionId(), flagged.get(0));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-SET-002")
  void theRoutingOrderIsASettingPerOwner(Engine engine) {
    String secret = FakeGateway.TEST_SECRET;
    try (Harness h =
        Helpers.harness(
            engine,
            () ->
                EgypayTest.config(
                    Helpers.vars(
                        "EGYPAY_DRIVERS", "backup",
                        "EGYPAY_BACKUP_DRIVER", "fake",
                        "EGYPAY_BACKUP_SECRET", secret,
                        "EGYPAY_ROUTE", "fake,backup")))) {
      h.egypay.fake("fake");
      h.egypay.fake("backup");
      // The tenant's own accounts for both gateways (its tenant data).
      h.egypay.setTenancy(
          new StaticTenants(
              Map.of(
                  "acme",
                  obj(
                      "drivers",
                      obj("fake", obj("secret", secret), "backup", obj("secret", secret))))));
      Migrations.migrate(h.db, Migrations.settingsTableMigrations());
      DatabaseSettings provider = new DatabaseSettings();
      h.egypay.setSettingsProviders(provider);
      Ctx ctx = h.dbContext();
      provider.put(ctx, "acme", "egypay", "route", Json.arr("backup", "fake"), false);
      // The central application caps the primary for everyone (a locked value).
      provider.put(
          ctx,
          Scope.CENTRAL_OWNER,
          "egypay",
          "gateways",
          obj("fake", obj("max_minor", 5000)),
          true);
      assertTrue(provider.load(ctx, "acme", "egypay").size() > 0, "the tenant's settings");

      Payments central = h.payments().scope(Scope.CENTRAL);
      assertEquals(
          "fake",
          central.checkoutRouted(egpOrder(1000), null, h.context).payment().provider(),
          "central 1000");
      Payments theirs = central.scope(Scope.tenant("acme"));
      PaymentTransaction p = theirs.checkoutRouted(egpOrder(1000), null, h.context).payment();
      assertEquals("backup", p.provider(), "acme 1000");
      assertEquals("acme", p.tenantId());
      // Over the central cap: the primary is skipped.
      assertEquals(
          "backup",
          central.checkoutRouted(egpOrder(6000), null, h.context).payment().provider(),
          "central 6000");
    }
  }
}
