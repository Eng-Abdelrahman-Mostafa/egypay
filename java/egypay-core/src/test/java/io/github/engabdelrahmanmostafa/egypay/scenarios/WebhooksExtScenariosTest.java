package io.github.engabdelrahmanmostafa.egypay.scenarios;

import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.egp;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.find;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.engabdelrahmanmostafa.egypay.Commands;
import io.github.engabdelrahmanmostafa.egypay.Egypay;
import io.github.engabdelrahmanmostafa.egypay.JobDispatcher;
import io.github.engabdelrahmanmostafa.egypay.Payments;
import io.github.engabdelrahmanmostafa.egypay.Routes;
import io.github.engabdelrahmanmostafa.egypay.conformance.Scenario;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.drivers.FakeGateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.store.WebhookReceipt;
import io.github.engabdelrahmanmostafa.egypay.testing.Harness;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Port of the extended webhook scenarios (go/scenarios_webhooks_ext_test.go). */
class WebhooksExtScenariosTest {
  private static final String SECRET = FakeGateway.TEST_SECRET;

  /** Runs queued webhook processing at once, like a synchronous queue. */
  static final class SyncWebhookQueue implements JobDispatcher {
    int queued;
    private final Egypay e;

    SyncWebhookQueue(Egypay e) {
      this.e = e;
    }

    @Override
    public void dispatchWebhook(Ctx ctx, ProcessWebhook job, String queue) {
      queued++;
      // A failing job leaves its receipt failed for the retry command, as a failed queued job
      // does.
      try {
        job.run(e, ctx);
      } catch (RuntimeException ignored) {
        // left failed
      }
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-WH-005")
  void queuedProcessingAndRetries(Engine engine) {
    try (Harness h = Helpers.harness(engine, Helpers.vars("EGYPAY_WEBHOOK_QUEUE", "true"))) {
      SyncWebhookQueue queue = new SyncWebhookQueue(h.egypay);
      h.egypay.setQueue(queue);
      String reference = h.checkout(4000).payment().reference();
      assertEquals(
          200,
          h.post("/egypay/webhooks/fake", FakeGateway.paidWebhook(reference, egp(4000))).status(),
          "paid webhook");
      assertEquals(Status.PAID, find(h, reference).status());
      assertEquals(1, queue.queued);

      // A refund event needs an inquiry; the provider is down, so processing fails.
      h.fake.failNext(EgypayException.http("fake", "connection reset", false, true));
      h.post(
          "/egypay/webhooks/fake",
          FakeGateway.webhook(
              SECRET,
              Json.obj(
                  "event_id",
                  "r-down",
                  "kind",
                  "refund",
                  "reference",
                  reference,
                  "status",
                  "refunded")));
      List<WebhookReceipt> receipts = h.receipts();
      WebhookReceipt last = receipts.get(receipts.size() - 1);
      assertEquals("failed", last.status());
      assertEquals("r-down", last.eventKey());

      // The retry command picks it up once it's old enough.
      h.clock.advance(Duration.ofMinutes(5));
      Commands.Result result = h.command("egypay:webhooks:retry --older-than 1");
      assertEquals(0, result.exitCode(), result.output());
      assertTrue(result.output().contains("1 retried, 1 processed"), result.output());
      receipts = h.receipts();
      assertEquals("processed", receipts.get(receipts.size() - 1).status());
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-WH-007")
  void theStatusRoute(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      String reference = h.checkout(7000).payment().reference();
      Routes.Response response = h.get("/egypay/transactions/" + reference);
      assertEquals(200, response.status(), "status route");
      Json.Obj body = (Json.Obj) JsonCodec.decode(response.bodyText());
      assertEquals("pending", body.string("status", ""));
      assertEquals("70.00", body.string("amount", ""));
      assertEquals("https://fake.egypay.test/checkout/" + reference, body.string("link", ""));
      assertEquals("no-store", response.header("cache-control"));
      assertEquals(404, h.get("/egypay/transactions/pay_missing").status(), "missing payment");
    }
    try (Harness h = Helpers.harness(engine, Helpers.vars("EGYPAY_STATUS_ROUTE", "false"))) {
      String reference = h.checkout(7000).payment().reference();
      assertEquals(404, h.get("/egypay/transactions/" + reference).status(), "switched off");
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-WH-008")
  void tenantUrlsWithoutTenancyAreNotFound(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      assertNull(h.egypay.tenancy());
      String reference = h.checkout(1000).payment().reference();
      assertEquals(
          404,
          h.post("/egypay/webhooks/fake/acme", FakeGateway.paidWebhook(reference, egp(1000)))
              .status(),
          "tenant URL");
      assertEquals(Status.PENDING, find(h, reference).status());
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-WH-009")
  void driversAndReconcileCommands(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      Commands.Result result = h.command("egypay:drivers");
      assertEquals(0, result.exitCode());
      assertTrue(result.output().contains("fake"), result.output());
      assertTrue(result.output().contains("paymob"), result.output());
      String reference = h.checkout(8000).payment().reference();
      h.fake.setStatus(reference, Status.PAID);
      h.clock.advance(Duration.ofMinutes(30));
      result = h.command("egypay:reconcile");
      assertEquals(0, result.exitCode(), result.output());
      assertTrue(result.output().contains("1 checked, 1 changed"), result.output());
      assertEquals(Status.PAID, find(h, reference).status());
      result = h.command("egypay:reconcile");
      assertEquals(0, result.exitCode(), result.output());
      assertTrue(result.output().contains("0 checked"), result.output());
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-CONC-006")
  void theSingleCallbackIdentifiesTheGatewayBySignature(Engine engine) {
    try (Harness h =
        Helpers.harness(
            engine,
            Helpers.vars(
                "EGYPAY_DRIVERS", "backup",
                "EGYPAY_BACKUP_DRIVER", "fake",
                "EGYPAY_BACKUP_SECRET", "backup-secret",
                "EGYPAY_CALLBACK_GATEWAYS", "fake,backup"))) {
      h.egypay.fake("backup");
      Payments payments = h.payments();
      String reference =
          payments
              .checkout("backup", CheckoutRequest.of(egp(17000)), h.context)
              .payment()
              .reference();
      Json.Obj body =
          Json.obj(
              "reference", reference, "status", "paid", "amount_minor", 17000, "currency", "EGP");

      // Signed with the primary's secret: it verifies as `fake`, which doesn't own the payment.
      assertEquals(
          200,
          payments.handleAnyWebhook(FakeGateway.webhook(SECRET, body), h.context).status(),
          "fake's secret");
      assertEquals(Status.PENDING, find(h, reference).status());
      assertEquals(
          401,
          payments.handleAnyWebhook(FakeGateway.webhook("nobody", body), h.context).status(),
          "nobody's secret");
      assertEquals(
          200,
          payments.handleAnyWebhook(FakeGateway.webhook("backup-secret", body), h.context).status(),
          "backup's secret");
      assertEquals(Status.PAID, find(h, reference).status());
    }
  }
}
