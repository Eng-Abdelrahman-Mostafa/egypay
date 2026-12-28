package io.github.engabdelrahmanmostafa.egypay.scenarios;

import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.egp;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.expectCode;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.find;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.refundOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.engabdelrahmanmostafa.egypay.Config;
import io.github.engabdelrahmanmostafa.egypay.Egypay;
import io.github.engabdelrahmanmostafa.egypay.EgypayEvent.AmountMismatch;
import io.github.engabdelrahmanmostafa.egypay.EgypayEvent.PaymentNeedsReview;
import io.github.engabdelrahmanmostafa.egypay.EgypayEvent.PaymentRefunded;
import io.github.engabdelrahmanmostafa.egypay.EgypayEvent.PaymentSucceeded;
import io.github.engabdelrahmanmostafa.egypay.EgypayEvent.WebhookReceived;
import io.github.engabdelrahmanmostafa.egypay.EgypayEvent.WebhookRejected;
import io.github.engabdelrahmanmostafa.egypay.Logger;
import io.github.engabdelrahmanmostafa.egypay.Routes;
import io.github.engabdelrahmanmostafa.egypay.StartedPayment;
import io.github.engabdelrahmanmostafa.egypay.conformance.Scenario;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.drivers.FakeGateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.IncomingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentTransaction;
import io.github.engabdelrahmanmostafa.egypay.store.Store;
import io.github.engabdelrahmanmostafa.egypay.store.WebhookReceipt;
import io.github.engabdelrahmanmostafa.egypay.testing.Harness;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Port of the webhook scenarios (go/scenarios_webhooks_test.go). */
class WebhooksScenariosTest {
  private static final String SECRET = FakeGateway.TEST_SECRET;

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-WH-001")
  void aSignedWebhookSettlesOnce(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      String reference = h.checkout(25000).payment().reference();
      IncomingRequest hook = FakeGateway.paidWebhook(reference, egp(25000));
      assertEquals(200, h.post("/egypay/webhooks/fake", hook).status(), "first webhook");
      assertEquals(Status.PAID, find(h, reference).status());
      assertEquals(1, h.events.count(PaymentSucceeded.class));
      assertEquals(200, h.post("/egypay/webhooks/fake", hook).status(), "replay");
      assertEquals(1, h.events.count(PaymentSucceeded.class));
      assertTrue(h.events.of(WebhookReceived.class).stream().anyMatch(WebhookReceived::duplicate));
      List<WebhookReceipt> receipts = h.receipts();
      assertEquals(1, receipts.size());
      assertEquals("processed", receipts.get(0).status());
      assertEquals(1, receipts.get(0).attempts());
      assertEquals(200, h.send("GET", "/egypay/webhooks/fake", hook).status(), "GET webhook");
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-WH-002")
  void forgedWebhooksAreRefused(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      String reference = h.checkout(10000).payment().reference();
      Json.Obj payload =
          Json.obj(
              "event_id",
              "evt_" + reference + "_paid",
              "reference",
              reference,
              "transaction_id",
              "txn_" + reference,
              "status",
              "paid",
              "amount_minor",
              10000,
              "currency",
              "EGP");
      IncomingRequest unsigned =
          IncomingRequest.post(JsonCodec.encodeBytes(payload))
              .withHeader("content-type", "application/json");
      assertEquals(401, h.post("/egypay/webhooks/fake", unsigned).status(), "unsigned");
      assertEquals(
          401,
          h.post("/egypay/webhooks/fake", FakeGateway.webhook("another-secret", payload)).status(),
          "other secret");
      IncomingRequest tampered = FakeGateway.webhook(SECRET, payload);
      payload.put("amount_minor", 1);
      tampered.body(JsonCodec.encodeBytes(payload));
      assertEquals(401, h.post("/egypay/webhooks/fake", tampered).status(), "tampered");
      IncomingRequest valid = FakeGateway.paidWebhook(reference, egp(10000));
      assertEquals(404, h.post("/egypay/webhooks/nope", valid).status(), "unknown driver");
      assertEquals(401, h.post("/egypay/webhooks/paymob", valid).status(), "unconfigured driver");

      assertEquals(Status.PENDING, find(h, reference).status());
      assertEquals(0, h.count(Store.RECEIPTS));
      List<WebhookRejected> rejected = h.events.of(WebhookRejected.class);
      assertEquals(5, rejected.size());
      assertTrue(
          rejected.stream()
              .anyMatch(r -> r.reason().equals("invalid signature") && r.status() == 401));
      assertEquals(0, h.events.count(PaymentSucceeded.class));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-WH-003")
  void amountsMustMatch(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      String reference = h.checkout(30000).payment().reference();
      assertEquals(
          200,
          h.post("/egypay/webhooks/fake", FakeGateway.paidWebhook(reference, egp(300))).status(),
          "short amount");
      assertEquals(Status.PENDING, find(h, reference).status());
      assertEquals(1, h.events.count(AmountMismatch.class));
      IncomingRequest noAmount =
          FakeGateway.webhook(
              SECRET,
              Json.obj("event_id", "evt_no_amount", "reference", reference, "status", "paid"));
      assertEquals(200, h.post("/egypay/webhooks/fake", noAmount).status(), "no amount");
      assertEquals(Status.PENDING, find(h, reference).status());
      List<AmountMismatch> mismatches = h.events.of(AmountMismatch.class);
      assertEquals(2, mismatches.size());
      assertNull(mismatches.get(1).received());
      IncomingRequest unknown = FakeGateway.paidWebhook("pay_unknown", egp(100));
      assertEquals(200, h.post("/egypay/webhooks/fake", unknown).status(), "unknown payment");
      assertTrue(
          h.receipts().stream()
              .anyMatch(
                  r ->
                      r.status().equals("ignored") && r.eventKey().equals("evt_pay_unknown_paid")));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-WH-004")
  void refundWebhooksTakeTheProviderTotal(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      String reference = h.checkout(10000).payment().reference();
      assertEquals(
          200,
          h.post("/egypay/webhooks/fake", FakeGateway.paidWebhook(reference, egp(10000))).status(),
          "paid");
      h.payments().refund(reference, refundOf(3000, ""), h.context);
      IncomingRequest refund =
          FakeGateway.webhook(
              SECRET,
              Json.obj(
                  "event_id", "r1",
                  "kind", "refund",
                  "reference", reference,
                  "status", "refunded",
                  "amount_minor", 3000,
                  "currency", "EGP"));
      assertEquals(200, h.post("/egypay/webhooks/fake", refund).status(), "refund webhook");
      PaymentTransaction p = find(h, reference);
      assertEquals(Status.PARTIALLY_REFUNDED, p.status());
      assertEquals(3000, p.refunded().minor());
      assertEquals(1, h.events.count(PaymentRefunded.class));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-WH-006")
  void theReturnRouteInquires(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      String reference = h.checkout(6000).payment().reference();
      String url = "/egypay/return/fake?reference=" + reference + "&status=paid";
      Routes.Response response = h.get(url);
      assertEquals(303, response.status(), "pending return");
      assertEquals(
          "/pending?reference=" + reference + "&status=pending", response.header("location"));
      assertEquals(Status.PENDING, find(h, reference).status());
      assertEquals(1, h.fake.inquiries().size());
      h.fake.setStatus(reference, Status.PAID);
      response = h.get(url);
      assertEquals("/paid?reference=" + reference + "&status=paid", response.header("location"));
      assertEquals(Status.PAID, find(h, reference).status());
      String failed = h.checkout(6000).payment().reference();
      h.fake.setStatus(failed, Status.FAILED);
      assertEquals(
          "/failed?reference=" + failed + "&status=failed",
          h.get("/egypay/return/fake?reference=" + failed).header("location"));
      assertEquals(
          "/pending?status=unknown",
          h.get("/egypay/return/fake?reference=pay_nope").header("location"));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-ROUTE-007")
  void aDisabledGatewayStillSettles(Engine engine) {
    try (Harness h = Helpers.harness(engine, Helpers::routingArea)) {
      h.egypay.fake("backup");
      StartedPayment started =
          h.payments().checkout("backup", CheckoutRequest.of(egp(4000)), h.context);

      // The application restarts with EGYPAY_BACKUP_ENABLED=false, on the same database.
      Config disabled =
          Config.fromEnv(
              Helpers.mergeEnv(
                  Helpers.routingEnv(), Helpers.vars("EGYPAY_BACKUP_ENABLED", "false")));
      h.egypay = new Egypay(disabled).setDatabase(h.db).setEvents(h.events).setLogger(Logger.NOOP);
      h.egypay.fake("backup");
      expectCode(
          "unavailable",
          () -> h.payments().checkout("backup", CheckoutRequest.of(egp(4000)), h.context));
      assertEquals(
          200,
          h.post(
                  "/egypay/webhooks/backup",
                  FakeGateway.paidWebhook(started.payment().reference(), egp(4000)))
              .status(),
          "webhook");
      assertEquals(Status.PAID, find(h, started.payment().reference()).status());
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-ROUTE-011")
  void aPaymentAfterAFailureNeedsReview(Engine engine) {
    try (Harness h = Helpers.harness(engine, Helpers::routingArea)) {
      String reference = h.checkout(2500).payment().reference();
      h.fake.setStatus(reference, Status.EXPIRED);
      h.payments().sync(reference, h.context);
      assertEquals(
          200,
          h.post("/egypay/webhooks/fake", FakeGateway.paidWebhook(reference, egp(2500))).status(),
          "webhook");
      PaymentTransaction p = find(h, reference);
      assertEquals(Status.PAID, p.status());
      assertTrue(p.needsReview());
      assertEquals(1, h.events.count(PaymentNeedsReview.class));
    }
  }
}
