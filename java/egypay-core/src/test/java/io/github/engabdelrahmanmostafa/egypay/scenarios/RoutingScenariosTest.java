package io.github.engabdelrahmanmostafa.egypay.scenarios;

import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.egp;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.expectCode;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.find;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.engabdelrahmanmostafa.egypay.Config;
import io.github.engabdelrahmanmostafa.egypay.EgypayEvent.PaymentNeedsReview;
import io.github.engabdelrahmanmostafa.egypay.EgypayEvent.PaymentSucceeded;
import io.github.engabdelrahmanmostafa.egypay.Intents;
import io.github.engabdelrahmanmostafa.egypay.Payments;
import io.github.engabdelrahmanmostafa.egypay.StartedPayment;
import io.github.engabdelrahmanmostafa.egypay.conformance.Scenario;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.drivers.FakeGateway;
import io.github.engabdelrahmanmostafa.egypay.fees.Rule;
import io.github.engabdelrahmanmostafa.egypay.fees.Schedule;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Method;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.routing.Route;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentIntent;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentTransaction;
import io.github.engabdelrahmanmostafa.egypay.testing.EgypayTest;
import io.github.engabdelrahmanmostafa.egypay.testing.Harness;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Port of the routing scenarios (go/scenarios_routing_test.go; S-ROUTE-007 is a webhook test). */
class RoutingScenariosTest {

  /** The routing area setup with extra variables. */
  static Supplier<Config> routingWith(Map<String, String> extra) {
    return () -> Config.fromEnv(Helpers.mergeEnv(Helpers.routingEnv(), extra));
  }

  static Harness area(Engine engine) {
    return Helpers.harness(engine, Helpers::routingArea);
  }

  /** The area's three gateways' provider sides. */
  static FakeGateway[] routingFakes(Harness h) {
    h.fake = h.egypay.fake("fake");
    return new FakeGateway[] {h.fake, h.egypay.fake("backup"), h.egypay.fake("spare")};
  }

  static CheckoutRequest egpOrder(long minor) {
    return CheckoutRequest.of(egp(minor));
  }

  static CheckoutRequest keyed(CheckoutRequest request, String key) {
    return request.idempotencyKey(key);
  }

  static void checkouts(FakeGateway g, int want, String what) {
    assertEquals(want, g.checkouts().size(), what + ": checkout calls");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-ROUTE-001")
  void thePrimaryTakesThePayment(Engine engine) {
    try (Harness h = area(engine)) {
      FakeGateway[] f = routingFakes(h);
      StartedPayment started = h.payments().checkoutRouted(egpOrder(10000), null, h.context);
      assertEquals("fake", started.payment().provider());
      assertEquals(0, started.skipped().size());
      assertNotNull(started.intent());
      checkouts(f[0], 1, "fake");
      checkouts(f[1], 0, "backup");
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-ROUTE-002")
  void aRefusedConnectionFailsOver(Engine engine) {
    try (Harness h = area(engine)) {
      FakeGateway[] f = routingFakes(h);
      f[0].failCheckouts(EgypayException.connectionRefused("fake"));
      Payments payments = h.payments();
      StartedPayment started = payments.checkoutRouted(egpOrder(10000), null, h.context);
      assertEquals("backup", started.payment().provider());
      assertEquals(1, started.skipped().size());
      assertEquals("fake", started.skipped().get(0).gateway());
      assertNotNull(started.skipped().get(0).reference());
      // The refused attempt is stored as failed: the provider never saw it.
      assertEquals(
          Status.FAILED, find(h, started.skipped().get(0).reference()).status(), "refused attempt");
      checkouts(f[1], 1, "backup");
      checkouts(f[2], 0, "spare");
      assertEquals(2, payments.attempts(started.intent().reference(), h.context).size());
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-ROUTE-003")
  void onlyCertainRefusalsFailOver(Engine engine) {
    try (Harness h = area(engine)) {
      FakeGateway[] f = routingFakes(h);
      Payments payments = h.payments();

      // A 4xx refusal proves the provider holds nothing.
      f[0].failCheckouts(EgypayException.provider("fake", 422, "", "merchant disabled"));
      assertEquals(
          "backup", payments.checkoutRouted(egpOrder(5000), null, h.context).payment().provider());

      // A timeout may hide a payment the provider created: routing stops.
      f[0].failCheckouts(EgypayException.timedOut("fake"));
      RuntimeException error =
          EgypayTest.rejection(() -> payments.checkoutRouted(egpOrder(6000), null, h.context));
      EgypayException e = assertInstanceOf(EgypayException.class, error);
      assertEquals("http", EgypayTest.codeOf(e));
      assertTrue(e.timeout(), "expected a timeout");
      checkouts(f[1], 1, "backup after a timeout");

      // So does a server error.
      f[0].failCheckouts(EgypayException.provider("fake", 503, "", "unavailable"));
      expectCode("provider", () -> payments.checkoutRouted(egpOrder(7000), null, h.context));
      checkouts(f[1], 1, "backup after a 503");
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-ROUTE-004")
  void aRetryAfterAnUnknownOutcome(Engine engine) {
    try (Harness h = area(engine)) {
      FakeGateway[] f = routingFakes(h);
      f[0].failCheckouts(EgypayException.timedOut("fake"));
      Payments payments = h.payments();
      Supplier<CheckoutRequest> request = () -> keyed(egpOrder(8000), "order-80");
      assertNotNull(
          EgypayTest.rejection(() -> payments.checkoutRouted(request.get(), null, h.context)),
          "the timed-out checkout succeeded");
      f[0].clearCheckoutFailures();

      // Same key again: the first attempt may still be paid at the provider.
      expectCode("invalid_state", () -> payments.checkoutRouted(request.get(), null, h.context));
      checkouts(f[1], 0, "backup");
      checkouts(f[0], 0, "fake");

      // Once reconciliation learns the provider never took it, a new attempt may start.
      PaymentIntent intent = payments.createIntent(request.get(), h.context);
      List<PaymentTransaction> attempts = payments.attempts(intent.reference(), h.context);
      String stuck = attempts.get(0).reference();
      f[0].setStatus(stuck, Status.FAILED);
      payments.sync(stuck, h.context);
      StartedPayment retried = payments.checkoutRouted(request.get(), null, h.context);
      assertFalse(retried.replayed());
      assertEquals("fake", retried.payment().provider());
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-ROUTE-005")
  void aRepeatedRoutedCheckoutReturnsTheOpenAttempt(Engine engine) {
    try (Harness h = area(engine)) {
      FakeGateway[] f = routingFakes(h);
      Payments payments = h.payments();
      StartedPayment first =
          payments.checkoutRouted(keyed(egpOrder(9000), "order-90"), null, h.context);
      StartedPayment again =
          payments.checkoutRouted(keyed(egpOrder(9000), "order-90"), null, h.context);
      assertTrue(again.replayed());
      assertEquals(first.payment().reference(), again.payment().reference());
      checkouts(f[0], 1, "fake");
      expectCode(
          "idempotency_conflict",
          () -> payments.checkoutRouted(keyed(egpOrder(9100), "order-90"), null, h.context));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-ROUTE-006")
  void unavailableGatewaysAreSkipped(Engine engine) {
    try (Harness h =
        Helpers.harness(
            engine,
            routingWith(
                Helpers.vars(
                    "EGYPAY_FAKE_ENABLED", "false", "EGYPAY_BACKUP_MAX_MINOR", "10000")))) {
      FakeGateway[] f = routingFakes(h);
      Payments payments = h.payments();
      StartedPayment started = payments.checkoutRouted(egpOrder(15000), null, h.context);
      assertEquals("spare", started.payment().provider());
      assertEquals(
          List.of("fake", "backup"),
          started.skipped().stream().map(Route.SkippedGateway::gateway).toList());
      checkouts(f[0], 0, "fake");
      checkouts(f[1], 0, "backup");
      checkouts(f[2], 1, "spare");

      expectCode("unavailable", () -> payments.checkout("fake", egpOrder(1000), h.context));

      // An explicit route wins over the configured one.
      started = payments.checkoutRouted(egpOrder(2000), Route.newRoute("backup"), h.context);
      assertEquals("backup", started.payment().provider(), "explicit route");
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-ROUTE-008")
  void theCircuitOpensAndRoutingMovesOn(Engine engine) {
    try (Harness h =
        Helpers.harness(engine, routingWith(Helpers.vars("EGYPAY_CIRCUIT_THRESHOLD", "2")))) {
      FakeGateway[] f = routingFakes(h);
      f[0].failCheckouts(EgypayException.connectionRefused("fake"));
      Payments payments = h.payments();
      for (int i = 0; i < 2; i++) {
        StartedPayment started = payments.checkoutRouted(egpOrder(1000), null, h.context);
        assertFalse(started.skipped().isEmpty(), "checkout " + (i + 1));
        assertNotNull(started.skipped().get(0).reference(), "checkout " + (i + 1));
      }
      // Open: the primary isn't tried at all now (no attempt is stored for it).
      StartedPayment started = payments.checkoutRouted(egpOrder(1000), null, h.context);
      assertEquals("backup", started.payment().provider());
      assertTrue(started.skipped().get(0).reason().contains("circuit"));
      assertNull(started.skipped().get(0).reference());
      checkouts(f[1], 3, "backup");
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-ROUTE-009")
  void thePickerListsGatewaysAndMethods(Engine engine) {
    try (Harness h =
        Helpers.harness(engine, routingWith(Helpers.vars("EGYPAY_SPARE_ENABLED", "false")))) {
      routingFakes(h);
      h.egypay.setFees(
          new Schedule()
              .surcharge(Rule.fixed(500).forProvider("backup").forMethod("card"))
              .gateway(Rule.percentBps(200).named("card processing")));
      Payments payments = h.payments();
      PaymentIntent intent = payments.createIntent(egpOrder(20000), h.context);
      List<Intents.GatewayOption> options = payments.options(intent.reference(), h.context);
      Intents.GatewayOption cardOption = null;
      Intents.GatewayOption spare = null;
      for (Intents.GatewayOption o : options) {
        if (o.gateway().equals("backup") && "card".equals(o.method())) {
          cardOption = o;
        }
        if (o.gateway().equals("spare") && spare == null) {
          spare = o;
        }
        assertFalse(
            o.gateway().equals("paymob") || o.gateway().equals("kashier"),
            "unconfigured gateway " + o.gateway() + " listed");
      }
      assertNotNull(cardOption);
      assertTrue(cardOption.available());
      assertEquals("Backup cards", cardOption.label());
      assertEquals("backup", cardOption.logo());
      assertEquals(egp(500), cardOption.surcharge());
      assertEquals(egp(20500), cardOption.total());
      assertEquals(List.of("card processing"), cardOption.fees().rules());
      assertNotNull(spare);
      assertFalse(spare.available());
      assertTrue(spare.reason().contains("disabled"));

      Intents.Selection choice = Intents.Selection.of("backup").withMethod(Method.CARD);
      StartedPayment started = payments.execute(intent.reference(), choice, h.context);
      assertEquals("backup", started.payment().provider());
      assertEquals(egp(20500), started.payment().amount());
      StartedPayment again = payments.execute(intent.reference(), choice, h.context);
      assertTrue(again.replayed());
      assertEquals(started.payment().reference(), again.payment().reference());
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-ROUTE-010")
  void aSecondPaidAttemptIsFlagged(Engine engine) {
    try (Harness h = area(engine)) {
      routingFakes(h);
      Payments payments = h.payments();
      PaymentIntent intent = payments.createIntent(egpOrder(30000), h.context);
      StartedPayment first =
          payments.execute(intent.reference(), Intents.Selection.of("fake"), h.context);
      StartedPayment second =
          payments.execute(intent.reference(), Intents.Selection.of("backup"), h.context);
      for (StartedPayment attempt : List.of(first, second)) {
        var webhook = FakeGateway.paidWebhook(attempt.payment().reference(), egp(30000));
        assertEquals(
            200,
            h.post("/egypay/webhooks/" + attempt.payment().provider(), webhook).status(),
            attempt.payment().provider());
      }
      PaymentIntent paid = payments.intent(intent.reference(), h.context);
      assertEquals("paid", paid.status());
      assertEquals(first.payment().id(), paid.paidTransactionId());
      PaymentTransaction p = find(h, second.payment().reference());
      assertEquals(Status.PAID, p.status());
      assertTrue(p.needsReview());
      assertEquals(2, h.events.count(PaymentSucceeded.class));
      assertEquals(1, h.events.count(PaymentNeedsReview.class));
      expectCode(
          "invalid_state",
          () -> payments.execute(intent.reference(), Intents.Selection.of("spare"), h.context));
    }
  }
}
