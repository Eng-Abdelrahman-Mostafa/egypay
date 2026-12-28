package io.github.engabdelrahmanmostafa.egypay.scenarios;

import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.find;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.paidOnce;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.raceWebhooks;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.rawFixture;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.usd;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.engabdelrahmanmostafa.egypay.Config;
import io.github.engabdelrahmanmostafa.egypay.EgypayEvent.PaymentDisputed;
import io.github.engabdelrahmanmostafa.egypay.EgypayEvent.PaymentSucceeded;
import io.github.engabdelrahmanmostafa.egypay.Payments;
import io.github.engabdelrahmanmostafa.egypay.SavedCard;
import io.github.engabdelrahmanmostafa.egypay.StartedPayment;
import io.github.engabdelrahmanmostafa.egypay.conformance.Scenario;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.drivers.PaypalGateway;
import io.github.engabdelrahmanmostafa.egypay.drivers.StripeGateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Customer;
import io.github.engabdelrahmanmostafa.egypay.gateway.Header;
import io.github.engabdelrahmanmostafa.egypay.gateway.IncomingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.OutgoingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.RefundRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.StaticKeyStore;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentRefund;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentTransaction;
import io.github.engabdelrahmanmostafa.egypay.store.Store;
import io.github.engabdelrahmanmostafa.egypay.testing.EgypayTest;
import io.github.engabdelrahmanmostafa.egypay.testing.FakeProvider;
import io.github.engabdelrahmanmostafa.egypay.testing.Harness;
import io.github.engabdelrahmanmostafa.egypay.testing.TestConfigs;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Port of the international scenarios (go/scenarios_international_test.go). */
class InternationalScenariosTest {
  /**
   * The payment the recorded PayPal fixtures belong to (order 5O190127TN364715T, capture
   * 2GG279541U471931P).
   */
  static final String PAYPAL_TEST_REFERENCE = "pay_ABCDEFGHJKMNPQRSTVWXYZ23";

  /** The certificate URL the recorded PayPal deliveries name. */
  static final String PAYPAL_CERT_URL =
      "https://api.sandbox.paypal.com/v1/notifications/certs/CERT-egypay-test";

  static final Map<String, String> PAYPAL_TOLERANCE =
      Map.of("EGYPAY_PAYPAL_WEBHOOK_TOLERANCE", "0");

  static String worldRule(String gateway) {
    return "{\"version\":\"1\",\"rules\":[{\"id\":\"world\",\"kind\":\"route\","
        + "\"when\":{\"all\":[{\"attr\":\"customer.country\",\"op\":\"exists\"}]},"
        + "\"then\":{\"gateways\":[{\"gateway\":\""
        + gateway
        + "\"}],\"country_sensitive\":true}}]}";
  }

  static Supplier<Config> internationalArea(String driver, Map<String, String> extra) {
    return () -> {
      Map<String, String> env = new LinkedHashMap<>(TestConfigs.testEnv(driver, null));
      env.put("EGYPAY_DRIVERS", driver);
      if (extra != null) {
        env.putAll(extra);
      }
      return EgypayTest.config(env);
    };
  }

  /**
   * Stripe answered from its fixtures, with the test clock set to now: the signed webhook helper
   * signs at the current time, inside Stripe's replay window.
   */
  static FakeProvider stripeProvider(Harness h) {
    h.clock.set(Instant.now());
    FakeProvider http = FakeProvider.forDriver("stripe");
    h.context = h.context.withTransport(http);
    return http;
  }

  static String outgoingHeader(OutgoingRequest r, String name) {
    for (Header header : r.headers()) {
      if (header.name().equalsIgnoreCase(name)) {
        return header.value();
      }
    }
    return "";
  }

  static List<OutgoingRequest> sentTo(FakeProvider p, String suffix) {
    return p.sent().stream().filter(r -> r.url().endsWith(suffix)).toList();
  }

  static String bodyText(OutgoingRequest r) {
    return r.body() == null ? "" : new String(r.body(), StandardCharsets.UTF_8);
  }

  static CheckoutRequest usdRequest(long minor, String reference) {
    CheckoutRequest request = CheckoutRequest.of(usd(minor));
    if (!reference.isEmpty()) {
      request.reference(reference);
    }
    return request.returnUrl("https://shop.example/return");
  }

  static CheckoutRequest countryRequest(long minor, String country, String key) {
    CheckoutRequest request = usdRequest(minor, "").idempotencyKey(key);
    return request.customer(request.customer().country(country));
  }

  static String link(StartedPayment started) {
    return started.checkout().action() == null ? null : started.checkout().action().link();
  }

  /** Deliver request RACE_TASKS times at once; every delivery must answer 200. */
  static void deliverConcurrently(Harness h, String driver, IncomingRequest request) {
    int[] statuses = new int[Helpers.RACE_TASKS];
    Helpers.parallel(
        Helpers.RACE_TASKS,
        i -> statuses[i] = h.payments().handleWebhook(driver, request, h.context).status());
    for (int status : statuses) {
      assertEquals(200, status, driver + ": statuses " + Arrays.toString(statuses));
    }
  }

  static long reviewRows(Harness h, long id) {
    return h.db
        .table(Store.OUTBOX)
        .where("payment_transaction_id", id)
        .where("kind", "needs_review")
        .count();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-INTL-001")
  void parallelStripeWebhooks(Engine engine) {
    try (Harness h = Helpers.harness(engine, internationalArea("stripe", null))) {
      FakeProvider http = stripeProvider(h);
      Payments payments = h.payments();
      StartedPayment started =
          payments.checkout("stripe", usdRequest(2073, "pay_fixture"), h.context);
      assertEquals("https://checkout.stripe.com/c/pay/cs_test_fixture", link(started));
      OutgoingRequest create = http.sent().get(0);
      assertEquals("2026-12-16.endive", outgoingHeader(create, "Stripe-Version"));
      assertEquals("egypay:pay_fixture:checkout", outgoingHeader(create, "Idempotency-Key"));

      var signing = TestConfigs.testConfig("stripe");
      Json paid = FakeProvider.fixture("stripe/webhook_paid.json");
      IncomingRequest request = TestConfigs.signedWebhook(signing, paid);
      raceWebhooks(h, "stripe", request, "pay_fixture");
      paidOnce(h, "pay_fixture");
      assertEquals(
          200, payments.handleWebhook("stripe", request, h.context).status(), "redelivery");
      PaymentTransaction payment = paidOnce(h, "pay_fixture");
      assertEquals(1, h.events.count(PaymentSucceeded.class));
      assertEquals(usd(2073), payment.amount());

      // A dispute, delivered many times at once: one event.
      IncomingRequest dispute =
          TestConfigs.signedWebhook(signing, FakeProvider.fixture("stripe/webhook_dispute.json"));
      deliverConcurrently(h, "stripe", dispute);
      assertEquals(1, h.events.count(PaymentDisputed.class));

      // A forged delivery is refused before anything is looked up.
      IncomingRequest forged =
          IncomingRequest.post(JsonCodec.encodeBytes(paid))
              .withHeader(
                  StripeGateway.SIGNATURE_HEADER,
                  StripeGateway.signatureHeaderValue(
                      "whsec_other", 1, "{}".getBytes(StandardCharsets.UTF_8)));
      assertEquals(401, payments.handleWebhook("stripe", forged, h.context).status(), "forged");

      PaymentRefund refund =
          payments.refund("pay_fixture", new RefundRequest(usd(500), null, "rf_stripe"), h.context);
      assertEquals("succeeded", refund.status());
      List<OutgoingRequest> calls = sentTo(http, "/v1/refunds");
      assertEquals(1, calls.size());
      assertEquals("egypay:rf_stripe:refund", outgoingHeader(calls.get(0), "Idempotency-Key"));

      // Stripe's own refund event, delivered many times at once, counts nothing twice.
      Json.Obj refunded =
          Json.obj(
              "id", "evt_test_fixture_refunded",
              "object", "event",
              "api_version", "2026-12-16.endive",
              "type", "charge.refunded",
              "data",
                  Json.obj(
                      "object",
                      Json.obj(
                          "id", "ch_test_fixture",
                          "object", "charge",
                          "amount", 2073,
                          "amount_refunded", 500,
                          "currency", "usd",
                          "payment_intent", "pi_test_fixture",
                          "metadata", Json.obj("egypay_reference", "pay_fixture"))));
      raceWebhooks(h, "stripe", TestConfigs.signedWebhook(signing, refunded), "pay_fixture");
      payment = find(h, "pay_fixture");
      assertEquals(Status.PARTIALLY_REFUNDED, payment.status());
      assertEquals(usd(500), payment.refunded());
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-INTL-002")
  void aStripeCardSavedFromTheWebhook(Engine engine) {
    try (Harness h = Helpers.harness(engine, internationalArea("stripe", null))) {
      Helpers.withAppKey(h);
      FakeProvider http = stripeProvider(h);
      Payments payments = h.payments();
      Supplier<Customer> customer =
          () ->
              new Customer()
                  .id("cust-1")
                  .firstName("Test")
                  .lastName("Customer")
                  .email("c@example.com")
                  .phone("0123");
      CheckoutRequest request =
          usdRequest(2073, "pay_fixture").customer(customer.get()).option("save_card", true);
      payments.checkout("stripe", request, h.context);
      String form = bodyText(http.sent().get(0));
      assertTrue(form.contains("customer_creation=always"), form);
      assertTrue(form.contains("payment_intent_data%5Bsetup_future_usage%5D=off_session"), form);

      // Only the signed webhook arrives: the card comes from the inquiry it triggers.
      IncomingRequest webhook =
          TestConfigs.signedWebhook(
              TestConfigs.testConfig("stripe"), FakeProvider.fixture("stripe/webhook_paid.json"));
      assertEquals(200, payments.handleWebhook("stripe", webhook, h.context).status(), "webhook");
      PaymentTransaction payment = paidOnce(h, "pay_fixture");
      Optional<OutgoingRequest> inquiry =
          http.sent().stream().filter(r -> r.method().equals("GET")).findFirst();
      assertTrue(inquiry.isPresent(), "no inquiry");
      for (String expand :
          List.of(
              "expand%5B%5D=payment_intent&",
              "expand%5B%5D=payment_intent.latest_charge.balance_transaction",
              "expand%5B%5D=payment_intent.payment_method")) {
        assertTrue((inquiry.get().url() + "&").contains(expand), "inquiry lacks " + expand);
      }
      assertEquals("DE", payment.payerCountry());
      assertEquals(usd(1983), payment.settled());
      List<SavedCard> cards = payments.savedCards("cust-1", h.context);
      assertEquals(1, cards.size());
      assertEquals("cus_test_fixture", cards.get(0).providerCustomer());
      assertEquals("4242", cards.get(0).lastFour());

      CheckoutRequest charge = usdRequest(2073, "pay_charge").customer(customer.get());
      StartedPayment charged = payments.chargeSavedCard(cards.get(0).id(), charge, h.context);
      assertEquals(Status.PAID, charged.payment().status());
      List<OutgoingRequest> calls = sentTo(http, "/v1/payment_intents");
      assertEquals(1, calls.size(), "off-session charges");
      form = bodyText(calls.get(0));
      for (String field :
          List.of(
              "customer=cus_test_fixture",
              "payment_method=pm_test_fixture",
              "off_session=true",
              "confirm=true")) {
        assertTrue(form.contains(field), "charge form lacks " + field);
      }
      assertEquals("egypay:pay_charge:charge", outgoingHeader(calls.get(0), "Idempotency-Key"));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-INTL-003")
  void aStripeCardFromAnotherCountry(Engine engine) {
    try (Harness h =
        Helpers.harness(
            engine,
            internationalArea("stripe", Map.of("EGYPAY_ROUTING_RULES", worldRule("stripe"))))) {
      stripeProvider(h);
      StartedPayment started =
          h.payments().checkoutRouted(countryRequest(2073, "FR", "order-fr"), null, h.context);
      String reference = started.payment().reference();
      assertEquals("world", started.payment().routingRule());
      Json paid =
          JsonCodec.decode(
              rawFixture("stripe/webhook_paid.json")
                  .replace("pay_fixture", reference)
                  .getBytes(StandardCharsets.UTF_8));
      IncomingRequest request = TestConfigs.signedWebhook(TestConfigs.testConfig("stripe"), paid);
      // One delivery first, so the webhook (not a racing inquiry) settles it.
      assertEquals(
          200, h.payments().handleWebhook("stripe", request, h.context).status(), "webhook");
      raceWebhooks(h, "stripe", request, reference);
      PaymentTransaction payment = paidOnce(h, reference);
      assertEquals("DE", payment.payerCountry());
      assertTrue(payment.needsReview());
      assertEquals(1, reviewRows(h, payment.id()));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-INTL-004")
  void parallelPaypalWebhooks(Engine engine) {
    paypalHarness(
        engine,
        PAYPAL_TOLERANCE,
        (h, http) -> {
          startPaypal(h);
          IncomingRequest request = paypalDelivery("capture_completed");
          raceWebhooks(h, "paypal", request, PAYPAL_TEST_REFERENCE);
          paidOnce(h, PAYPAL_TEST_REFERENCE);
          assertEquals(
              200, h.payments().handleWebhook("paypal", request, h.context).status(), "redelivery");
          paidOnce(h, PAYPAL_TEST_REFERENCE);
          assertEquals(1, h.events.count(PaymentSucceeded.class));

          // One changed byte and the signature no longer holds.
          byte[] body = request.body().clone();
          body[body.length - 10] ^= 1;
          IncomingRequest forged = IncomingRequest.post(body);
          for (String name : PaypalGateway.HEADERS) {
            String value = request.header(name);
            forged.withHeader(name, value == null ? "" : value);
          }
          assertEquals(
              401,
              h.payments().handleWebhook("paypal", forged, h.context).status(),
              "forged delivery");
        });
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-INTL-005")
  void anApprovedPaypalOrderIsCapturedOnce(Engine engine) {
    paypalHarness(
        engine,
        PAYPAL_TOLERANCE,
        (h, http) -> {
          startPaypal(h);
          // The return, the approval webhook and reconciliation all reach the order at once.
          Helpers.parallel(
              Helpers.RACE_TASKS,
              i -> {
                try {
                  h.payments().sync(PAYPAL_TEST_REFERENCE, h.context);
                } catch (RuntimeException ignored) {
                  // ignored
                }
              });
          paidOnce(h, PAYPAL_TEST_REFERENCE);
          List<OutgoingRequest> captures = sentTo(http, "/capture");
          assertEquals(1, captures.size(), "capture calls");
          assertEquals(
              "egypay:" + PAYPAL_TEST_REFERENCE + ":complete",
              outgoingHeader(captures.get(0), "PayPal-Request-Id"));
          assertEquals(1, h.events.count(PaymentSucceeded.class));
          PaymentTransaction payment = find(h, PAYPAL_TEST_REFERENCE);
          assertEquals("DE", payment.payerCountry());
          assertEquals(usd(1970), payment.settled());
          assertEquals("2GG279541U471931P", payment.transactionId());

          // From now on PayPal reports the captured order.
          String captured = rawFixture("paypal/order_capture.json");
          FakeProvider after =
              Helpers.providerWith(
                  "paypal",
                  List.of(
                      new String[] {"*/v2/checkout/orders/*/capture", captured},
                      new String[] {"*/v2/checkout/orders/*", captured}),
                  null);
          h.context = h.context.withTransport(after);
          PaymentRefund refund =
              h.payments()
                  .refund(
                      PAYPAL_TEST_REFERENCE,
                      new RefundRequest(usd(500), null, "rf_paypal"),
                      h.context);
          assertEquals("succeeded", refund.status());
          List<OutgoingRequest> calls =
              sentTo(after, "/v2/payments/captures/2GG279541U471931P/refund");
          assertEquals(1, calls.size());
          assertEquals(
              "egypay:rf_paypal:refund", outgoingHeader(calls.get(0), "PayPal-Request-Id"));

          // PayPal's own refund event, many times at once: the total stays 5.00.
          raceWebhooks(h, "paypal", paypalDelivery("capture_refunded"), PAYPAL_TEST_REFERENCE);
          payment = find(h, PAYPAL_TEST_REFERENCE);
          assertEquals(Status.PARTIALLY_REFUNDED, payment.status());
          assertEquals(usd(500), payment.refunded());

          // A reversal is a dispute: one event, however often it arrives.
          deliverConcurrently(h, "paypal", paypalDelivery("capture_reversed"));
          assertEquals(1, h.events.count(PaymentDisputed.class));
          // One token for everything.
          assertTrue(
              sentTo(http, "/v1/oauth2/token").size() + sentTo(after, "/v1/oauth2/token").size()
                  <= 1,
              "token requests");
        });
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-INTL-006")
  void parallelPaypalApprovalsCaptureOnce(Engine engine) {
    paypalHarness(
        engine,
        PAYPAL_TOLERANCE,
        (h, http) -> {
          startPaypal(h);
          raceWebhooks(h, "paypal", paypalDelivery("order_approved"), PAYPAL_TEST_REFERENCE);
          paidOnce(h, PAYPAL_TEST_REFERENCE);
          assertEquals(1, sentTo(http, "/capture").size(), "capture calls");
          assertEquals(1, h.events.count(PaymentSucceeded.class));
        });
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-INTL-007")
  void aPaypalPayerFromAnotherCountry(Engine engine) {
    paypalHarness(
        engine,
        Map.of("EGYPAY_ROUTING_RULES", worldRule("paypal")),
        (h, http) -> {
          StartedPayment started =
              h.payments().checkoutRouted(countryRequest(2073, "FR", "order-fr"), null, h.context);
          String reference = started.payment().reference();
          ConcurrentLinkedQueue<RuntimeException> failures = new ConcurrentLinkedQueue<>();
          Helpers.parallel(
              Helpers.RACE_TASKS,
              i -> {
                try {
                  h.payments().sync(reference, h.context);
                } catch (RuntimeException e) {
                  failures.add(e);
                }
              });
          if (!failures.isEmpty()) {
            fail("inquiries failed: " + failures.size() + ": " + failures.peek());
          }
          PaymentTransaction payment = paidOnce(h, reference);
          assertEquals(1, sentTo(http, "/capture").size(), "capture calls");
          assertEquals("DE", payment.payerCountry());
          assertTrue(payment.needsReview());
          assertEquals(1, reviewRows(h, payment.id()));
        });
  }

  /** A recorded, signed PayPal webhook delivery. */
  static IncomingRequest paypalDelivery(String name) {
    Json file =
        JsonCodec.decode(rawFixture("paypal/deliveries.json").getBytes(StandardCharsets.UTF_8));
    Json.Obj delivery = file.asObj().object("deliveries").object(name);
    assertNotNull(delivery, "no PayPal delivery " + name);
    IncomingRequest request =
        IncomingRequest.post(delivery.string("body"))
            .withHeader("content-type", "application/json");
    Json.Obj headers = delivery.object("headers");
    for (String header : headers.keys()) {
      request.withHeader(header, headers.string(header));
    }
    return request;
  }

  /** The PayPal area setup: the key store serves the test certificate. */
  static void paypalHarness(
      Engine engine, Map<String, String> extra, BiConsumer<Harness, FakeProvider> fn) {
    try (Harness h = Helpers.harness(engine, internationalArea("paypal", extra))) {
      byte[] cert = rawFixture("paypal/test-cert.pem").getBytes(StandardCharsets.UTF_8);
      h.egypay.setKeyStore(new StaticKeyStore().set(PAYPAL_CERT_URL, cert));
      FakeProvider http = FakeProvider.forDriver("paypal");
      h.context = h.context.withTransport(http);
      fn.accept(h, http);
    }
  }

  static void startPaypal(Harness h) {
    StartedPayment started =
        h.payments().checkout("paypal", usdRequest(2073, PAYPAL_TEST_REFERENCE), h.context);
    assertEquals(
        "https://www.sandbox.paypal.com/checkoutnow?token=5O190127TN364715T", link(started));
  }
}
