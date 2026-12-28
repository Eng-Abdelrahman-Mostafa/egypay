package io.github.engabdelrahmanmostafa.egypay.scenarios;

import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.expect2xx;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.find;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.postWebhook;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.settles;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.startPipeline;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.engabdelrahmanmostafa.egypay.Routes;
import io.github.engabdelrahmanmostafa.egypay.conformance.Scenario;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.gateway.IncomingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.testing.EgypayTest;
import io.github.engabdelrahmanmostafa.egypay.testing.FakeProvider;
import io.github.engabdelrahmanmostafa.egypay.testing.Harness;
import io.github.engabdelrahmanmostafa.egypay.testing.TestConfigs;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Port of the pipeline scenarios (go/scenarios_pipeline_test.go, scenarios_pipeline_ext_test.go).
 */
class PipelineScenariosTest {
  private static final Map<String, String> PAYSKY =
      Map.of("merchant_id", "45374", "terminal_id", "84949616");

  /**
   * The inquiry fixture is edited so the payment isn't paid; the signed paid webhook answers 2xx
   * and the payment stays pending.
   */
  private static void waitsForTheInquiry(
      Engine engine, String driver, String inquiry, String from, String to) {
    try (Harness h = Helpers.harness(engine, Helpers.pipelineConfig(driver, null))) {
      h.context =
          h.context.withTransport(
              Helpers.providerWith(
                  driver,
                  List.of(),
                  (path, body) -> {
                    if (!path.equals(inquiry)) {
                      return body;
                    }
                    assertTrue(body.contains(from), "`" + from + "` is not in " + path);
                    return body.replace(from, to);
                  }));
      String reference = startPipeline(h, driver);
      IncomingRequest webhook =
          TestConfigs.signedWebhook(
              TestConfigs.testConfig(driver), FakeProvider.fixture(driver + "/webhook_paid.json"));
      Helpers.Answer answer = postWebhook(h, driver, webhook);
      expect2xx(answer.code(), answer.body(), "webhook");
      assertEquals(
          Status.PENDING,
          find(h, reference).status(),
          driver + ": a webhook alone settled the payment");
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PIPE-001")
  void paymob(Engine engine) {
    settles(engine, "paymob", null);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PIPE-002")
  void paymobLegacy(Engine engine) {
    settles(
        engine, "paymob_legacy", Map.of("integration_ids", "card=4097558", "iframe_id", "830123"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PIPE-003")
  void fawry(Engine engine) {
    settles(engine, "fawry", null);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PIPE-004")
  void kashier(Engine engine) {
    settles(engine, "kashier", null);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PIPE-005")
  void geideaSettlesByInquiry(Engine engine) {
    settles(engine, "geidea", null);
    waitsForTheInquiry(
        engine,
        "geidea",
        "geidea/order.json",
        "\"detailedStatus\": \"Paid\"",
        "\"detailedStatus\": \"Pending\"");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PIPE-006")
  void payskySettlesByInquiry(Engine engine) {
    settles(engine, "paysky", PAYSKY);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PIPE-007")
  void payskyWaitsForTheInquiry(Engine engine) {
    try (Harness h = Helpers.harness(engine, Helpers.pipelineConfig("paysky", PAYSKY))) {
      String empty =
          "{\"Success\": true, \"Message\": \"\", \"TotalCountAllTransaction\": 0,"
              + " \"Transactions\": []}";
      h.context =
          h.context.withTransport(new FakeProvider().respond("*/FilterTransactions*", empty));
      String reference = startPipeline(h, "paysky");
      IncomingRequest webhook =
          TestConfigs.signedWebhook(
              Helpers.signingConfig("paysky", PAYSKY),
              FakeProvider.fixture("paysky/webhook_paid.json"));
      Helpers.Answer answer = postWebhook(h, "paysky", webhook);
      expect2xx(answer.code(), answer.body(), "webhook");
      assertEquals(Status.PENDING, find(h, reference).status());
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PIPE-008")
  void opay(Engine engine) {
    settles(engine, "opay", null);
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PIPE-009")
  void fawaterakSettlesByInquiry(Engine engine) {
    settles(engine, "fawaterak", null);
    waitsForTheInquiry(
        engine, "fawaterak", "fawaterak/invoice_data.json", "\"paid\": 1", "\"paid\": 0");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PIPE-010")
  void paytabs(Engine engine) {
    settles(engine, "paytabs", Map.of("profile_id", "12345"));
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PIPE-011")
  void xpaySettles(Engine engine) {
    try (Harness h = Helpers.harness(engine, Helpers.pipelineConfig("xpay", null))) {
      // XPay webhooks are signed now: the clock runs at the real time for the replay window.
      h.clock.set(Instant.now());
      h.context = h.context.withTransport(FakeProvider.forDriver("xpay"));
      String reference = startPipeline(h, "xpay");
      IncomingRequest webhook =
          TestConfigs.signedWebhook(
              TestConfigs.testConfig("xpay"), FakeProvider.fixture("xpay/webhook_paid.json"));
      for (int attempt = 0; attempt < 2; attempt++) {
        Helpers.Answer answer = postWebhook(h, "xpay", webhook);
        expect2xx(answer.code(), answer.body(), "webhook");
        assertEquals(Status.PAID, find(h, reference).status(), "after webhook " + attempt);
      }
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PIPE-012")
  void xpayReturnsAndRefundWebhooks(Engine engine) {
    try (Harness h = Helpers.harness(engine, Helpers.pipelineConfig("xpay", null))) {
      h.clock.set(Instant.now());
      h.context = h.context.withTransport(FakeProvider.forDriver("xpay"));
      String reference = startPipeline(h, "xpay");
      Routes.Response response = h.get("/egypay/return/xpay?session_id=cs_test_a1b2c3d4e5f6");
      assertEquals(303, response.status(), "return: " + response.bodyText());
      assertEquals(Status.PAID, find(h, reference).status(), "after the return");
      Json refund =
          Json.obj(
              "id",
              "evt_test_refund_1",
              "object",
              "event",
              "api_version",
              "2026-12-10",
              "created",
              "2026-12-17T11:00:00.000Z",
              "type",
              "charge.refunded",
              "livemode",
              false,
              "data",
              Json.obj(
                  "object",
                  Json.obj(
                      "id",
                      "ch_test_1a2b3c4d",
                      "object",
                      "charge",
                      "amount",
                      10000L,
                      "amountRefunded",
                      2500L,
                      "currency",
                      "EGP",
                      "refunded",
                      false,
                      "paymentIntentId",
                      "pi_test_9f8e7d6c5b4a")),
              "request",
              Json.NULL);
      IncomingRequest webhook = TestConfigs.signedWebhook(TestConfigs.testConfig("xpay"), refund);
      Helpers.Answer answer = postWebhook(h, "xpay", webhook);
      expect2xx(answer.code(), answer.body(), "refund webhook");
      assertEquals(Status.PAID, find(h, reference).status(), "after the refund webhook");
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PIPE-013")
  void myfatoorahSettlesByInquiry(Engine engine) {
    settles(engine, "myfatoorah", null);
    waitsForTheInquiry(
        engine,
        "myfatoorah",
        "myfatoorah/invoice.json",
        "\"Status\": \"SUCCESS\"",
        "\"Status\": \"INPROGRESS\"");
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PIPE-014")
  void myfatoorahReturnsAndRefundWebhooks(Engine engine) {
    try (Harness h = Helpers.harness(engine, Helpers.pipelineConfig("myfatoorah", null))) {
      h.context = h.context.withTransport(FakeProvider.forDriver("myfatoorah"));
      String reference = startPipeline(h, "myfatoorah");
      Routes.Response response =
          h.get("/egypay/return/myfatoorah?reference=pay_fixture&paymentId=07077323798392274173");
      assertEquals(303, response.status(), "return: " + response.bodyText());
      assertEquals(Status.PAID, find(h, reference).status(), "after the return");
      IncomingRequest webhook =
          TestConfigs.signedWebhook(
              TestConfigs.testConfig("myfatoorah"),
              FakeProvider.fixture("myfatoorah/webhook_refund.json"));
      Helpers.Answer answer = postWebhook(h, "myfatoorah", webhook);
      expect2xx(answer.code(), answer.body(), "refund webhook");
      assertEquals(Status.PAID, find(h, reference).status(), "after the refund webhook");
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PIPE-020")
  void singleCallbackTellsMyfatoorahFromKashier(Engine engine) {
    Map<String, String> env =
        Helpers.mergeEnv(
            TestConfigs.testEnv("kashier", null), TestConfigs.testEnv("myfatoorah", null));
    env.put("EGYPAY_CALLBACK_GATEWAYS", "kashier,myfatoorah");
    try (Harness h = Helpers.harness(engine, EgypayTest.configWith(env))) {
      h.context = h.context.withTransport(FakeProvider.forDriver("myfatoorah"));
      String reference = startPipeline(h, "myfatoorah");
      Json payload = FakeProvider.fixture("myfatoorah/webhook_paid.json");
      IncomingRequest webhook =
          TestConfigs.signedWebhook(TestConfigs.testConfig("myfatoorah"), payload);
      assertEquals(
          200, h.payments().handleAnyWebhook(webhook, h.context).status(), "shared callback");
      assertEquals(Status.PAID, find(h, reference).status());
      IncomingRequest forged =
          TestConfigs.signedWebhook(
              TestConfigs.testConfig("myfatoorah").credential("webhook_secret", "not-the-secret"),
              payload);
      assertEquals(401, h.payments().handleAnyWebhook(forged, h.context).status(), "forged");
    }
  }
}
