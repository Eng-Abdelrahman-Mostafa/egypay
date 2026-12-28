package io.github.engabdelrahmanmostafa.egypay.scenarios;

import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.egp;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.expectCode;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.github.engabdelrahmanmostafa.egypay.CredentialsResolver.TenantCredentials;
import io.github.engabdelrahmanmostafa.egypay.Driver;
import io.github.engabdelrahmanmostafa.egypay.EgypayEvent.PaymentSucceeded;
import io.github.engabdelrahmanmostafa.egypay.EgypayEvent.WebhookRejected;
import io.github.engabdelrahmanmostafa.egypay.Outbox;
import io.github.engabdelrahmanmostafa.egypay.StartedPayment;
import io.github.engabdelrahmanmostafa.egypay.StaticTenants;
import io.github.engabdelrahmanmostafa.egypay.Tenancy;
import io.github.engabdelrahmanmostafa.egypay.conformance.Scenario;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.drivers.FakeGateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.store.OutboxEntry;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentTransaction;
import io.github.engabdelrahmanmostafa.egypay.testing.Harness;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Port of the tenancy scenarios (go/scenarios_tenancy_test.go). */
class TenancyScenariosTest {
  private static final String SECRET = FakeGateway.TEST_SECRET;

  /** A tenant's egypay data with its own fake secret. */
  static Json.Obj tenantData(String secret) {
    return Json.obj("default", "fake", "drivers", Json.obj("fake", Json.obj("secret", secret)));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-TEN-001")
  void eachTenantIsVerifiedWithItsOwnSecret(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      StaticTenants tenants =
          new StaticTenants()
              .put("acme", tenantData("acme-secret"))
              .put("globex", tenantData("globex-secret"));
      h.egypay.setTenancy(tenants);
      Ctx acme = Tenancy.withTenant(h.context, "acme");
      StartedPayment started = h.payments().checkout("", CheckoutRequest.of(egp(9000)), acme);
      String reference = started.payment().reference();
      assertEquals("acme", started.payment().tenantId());
      assertEquals(
          "https://shop.test/egypay/webhooks/fake/acme", h.payments().webhookUrl("fake", acme));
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
              9000,
              "currency",
              "EGP");
      assertEquals(
          401,
          h.post("/egypay/webhooks/fake/acme", FakeGateway.webhook(SECRET, payload)).status(),
          "central secret to acme");
      assertEquals(
          401,
          h.post("/egypay/webhooks/fake/acme", FakeGateway.webhook("globex-secret", payload))
              .status(),
          "globex secret to acme");
      assertEquals(2, h.events.count(WebhookRejected.class));
      assertEquals(
          200,
          h.post("/egypay/webhooks/fake/globex", FakeGateway.webhook("globex-secret", payload))
              .status(),
          "globex");
      assertEquals(
          200,
          h.post("/egypay/webhooks/fake", FakeGateway.webhook(SECRET, payload)).status(),
          "central");
      assertEquals(
          0,
          h.events.count(PaymentSucceeded.class),
          "a tenant that does not own the payment settled it");
      assertEquals(
          200,
          h.post("/egypay/webhooks/fake/acme", FakeGateway.webhook("acme-secret", payload))
              .status(),
          "acme");
      assertEquals(1, h.events.count(PaymentSucceeded.class));
      assertEquals(Status.PAID, h.payments().findOrFail(reference, acme).status());
      assertNull(
          h.payments().find(reference, h.context), "the central application sees acme's payment");
      assertEquals(
          404,
          h.post("/egypay/webhooks/fake/999999", FakeGateway.webhook("acme-secret", payload))
              .status(),
          "unknown tenant");
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-TEN-002")
  void noFallbackToTheCentralAccount(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      StaticTenants tenants = new StaticTenants().put("bare", null);
      h.egypay.setTenancy(tenants);
      Driver driver = h.egypay.driverFor("bare", "fake", h.context);
      expectCode("not_configured", () -> driver.config().secret("secret"));

      TenantCredentials fallback = new TenantCredentials(tenants, true);
      DriverConfig config = fallback.resolve(h.context, "bare", "fake", h.egypay.config());
      assertEquals(SECRET, config.secret("secret"));

      Ctx bare = Tenancy.withTenant(h.context, "bare");
      h.egypay.resolveCredentialsWith(fallback);
      String reference =
          h.payments().checkout("fake", CheckoutRequest.of(egp(1000)), bare).payment().reference();
      h.egypay.resolveCredentialsWith(new TenantCredentials(tenants));
      assertEquals(
          401,
          h.post("/egypay/webhooks/fake/bare", FakeGateway.paidWebhook(reference, egp(1000)))
              .status(),
          "central secret to the bare tenant");
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-BEHALF-003")
  void aFailingListenerIsRetriedFromTheOutbox(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      h.egypay.setTenancy(new StaticTenants().put("acme", null));
      String reference = h.checkout(6000).payment().reference();
      h.fake.setStatus(reference, Status.PAID);
      h.events.failOn(PaymentSucceeded.class, new IllegalStateException("listener down"));
      PaymentTransaction payment = h.payments().sync(reference, h.context);
      assertEquals(Status.PAID, payment.status());
      List<OutboxEntry> rows = h.outboxRows();
      assertEquals(1, rows.size());
      assertEquals("pending", rows.get(0).status());
      assertNotNull(rows.get(0).lastError());
      assertEquals(
          0, h.events.count(PaymentSucceeded.class), "the failing listener recorded the event");
      h.events.failOn(PaymentSucceeded.class, null);
      Outbox.Delivery result = h.payments().deliverOutbox(-60_000, 10, h.context);
      assertEquals(new Outbox.Delivery(1, 1), result);
      assertEquals(1, h.events.count(PaymentSucceeded.class));
      rows = h.outboxRows();
      assertEquals("delivered", rows.get(0).status());
      result = h.payments().deliverOutbox(-60_000, 10, h.context);
      assertEquals(0, result.tried());
      assertEquals(1, h.events.count(PaymentSucceeded.class));
    }
  }
}
