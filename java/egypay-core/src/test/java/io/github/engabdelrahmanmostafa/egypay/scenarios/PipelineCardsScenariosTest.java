package io.github.engabdelrahmanmostafa.egypay.scenarios;

import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.PIPELINE_REFERENCE;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.egp;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.expect2xx;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.find;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.postWebhook;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.rawFixture;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.withAppKey;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.engabdelrahmanmostafa.egypay.SavedCard;
import io.github.engabdelrahmanmostafa.egypay.conformance.Scenario;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Customer;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.IncomingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.OutgoingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.json.JsonText;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentTransaction;
import io.github.engabdelrahmanmostafa.egypay.store.Store;
import io.github.engabdelrahmanmostafa.egypay.testing.FakeProvider;
import io.github.engabdelrahmanmostafa.egypay.testing.Harness;
import io.github.engabdelrahmanmostafa.egypay.testing.TestConfigs;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Predicate;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Port of the pipeline card scenarios (go/scenarios_pipeline_cards_test.go). */
class PipelineCardsScenariosTest {
  static final String PIPE_ORDERS_URL = "https://test-fep.kashier.io/v3/orders";

  /** A scripted provider answer that wins over the fixtures. */
  record PipeAnswer(String pattern, int status, String body) {}

  /**
   * Kashier's API from its fixtures, with the transaction record moved to reference, after the
   * answers in first.
   */
  static FakeProvider pipeKashier(String reference, PipeAnswer... first) {
    FakeProvider p = new FakeProvider();
    for (PipeAnswer a : first) {
      p.respondStatus(a.pattern(), a.status(), a.body().getBytes(StandardCharsets.UTF_8));
    }
    for (FakeProvider.Fixture f : FakeProvider.FIXTURES) {
      if (f.pattern().isEmpty() || !f.path().startsWith("kashier/")) {
        continue;
      }
      String body = rawFixture(f.path());
      if (f.path().equals("kashier/transactions.json")) {
        body = body.replace("\"0000000000\"", "\"" + reference + "\"");
      }
      p.respond(f.pattern(), body);
    }
    return p;
  }

  static Customer pipeCustomer(String id, String phone) {
    return new Customer()
        .id(id)
        .firstName("Test")
        .lastName("Customer")
        .email("customer@example.com")
        .phone(phone);
  }

  /** A save-card checkout of 10000 with reference pay_fixture. */
  static CheckoutRequest pipeSaveCardCheckout(String id, String phone) {
    return CheckoutRequest.of(egp(10000))
        .reference(PIPELINE_REFERENCE)
        .customer(pipeCustomer(id, phone))
        .option("save_card", true);
  }

  static CheckoutRequest pipeCharge(String reference, String id, String phone) {
    return CheckoutRequest.of(egp(10000)).reference(reference).customer(pipeCustomer(id, phone));
  }

  /** A harness on engine with kashier configured from its test config and an application key. */
  static Harness pipeKashierHarness(Engine engine) {
    Harness h = Helpers.harness(engine, Helpers.pipelineConfig("kashier", null));
    withAppKey(h);
    return h;
  }

  /** Run the saved-card checkout for the customer and post the signed paid webhook (2xx). */
  static IncomingRequest pipeSavedCardCheckout(
      Harness h, FakeProvider provider, String id, String phone) {
    h.context = h.context.withTransport(provider);
    h.payments().checkout("kashier", pipeSaveCardCheckout(id, phone), h.context);
    IncomingRequest hook =
        TestConfigs.signedWebhook(
            TestConfigs.testConfig("kashier"), FakeProvider.fixture("kashier/webhook_paid.json"));
    Helpers.Answer answer = postWebhook(h, "kashier", hook);
    expect2xx(answer.code(), answer.body(), "saved-card webhook");
    assertEquals(Status.PAID, find(h, PIPELINE_REFERENCE).status(), "saved-card checkout");
    return hook;
  }

  static long pipeSent(FakeProvider p, Predicate<OutgoingRequest> match) {
    return p.sent().stream().filter(match).count();
  }

  /** Save the customer's card through the saved-card checkout and return its id. */
  static long pipeSavedCard(Harness h, String id, String phone) {
    pipeSavedCardCheckout(h, pipeKashier(PIPELINE_REFERENCE), id, phone);
    List<SavedCard> cards = h.payments().savedCards("01000000000", h.context);
    assertEquals(1, cards.size());
    return cards.get(0).id();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PIPE-015")
  void kashierSavesTheCardThenChargesIt(Engine engine) {
    try (Harness h = pipeKashierHarness(engine)) {
      FakeProvider provider = pipeKashier(PIPELINE_REFERENCE);
      IncomingRequest hook = pipeSavedCardCheckout(h, provider, "01000000000", "01234567891");
      assertTrue(
          pipeSent(provider, r -> r.url().contains("/v3/cards/customer")) > 0,
          "the customer's cards were fetched");
      List<SavedCard> cards = h.payments().savedCards("01000000000", h.context);
      assertEquals(1, cards.size());
      assertEquals("kashier", cards.get(0).provider());
      assertEquals("2346", cards.get(0).lastFour());
      // The provider retries: one card.
      Helpers.Answer answer = postWebhook(h, "kashier", hook);
      expect2xx(answer.code(), answer.body(), "repeated webhook");
      assertEquals(
          1, h.payments().savedCards("01000000000", h.context).size(), "cards after the retry");

      // Charging it settles on creation, from what Kashier says it charged.
      var charged =
          h.payments()
              .chargeSavedCard(
                  cards.get(0).id(),
                  pipeCharge("pay_charge", "01000000000", "01234567891"),
                  h.context);
      assertEquals(Status.PAID, charged.payment().status());
      assertEquals("00000000-0000-4000-8000-000000000008", charged.payment().providerReference());
      long tokenSent =
          pipeSent(
              provider,
              r -> {
                if (!r.url().equals(PIPE_ORDERS_URL) || r.body() == null) {
                  return false;
                }
                Json body = JsonCodec.tryDecode(r.body()).orElse(null);
                return body != null
                    && "00000000-0000-4000-8000-000000000001"
                        .equals(JsonText.text(body, "/paymentMethod/card/cardToken"));
              });
      assertEquals(1, tokenSent, "orders that carried the card token");
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PIPE-016")
  void kashierKeepsNoCardMissingFromTheCustomersList(Engine engine) {
    try (Harness h = pipeKashierHarness(engine)) {
      pipeSavedCardCheckout(h, pipeKashier(PIPELINE_REFERENCE), "another-customer", "0123");
      assertEquals(List.of(), h.payments().savedCards("another-customer", h.context));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PIPE-017")
  void kashierSettlesWhenTheCardLookupFails(Engine engine) {
    PipeAnswer[] answers = {
      new PipeAnswer("", 500, "{\"message\": \"down\"}"),
      // Kashier hasn't recorded the payment yet.
      new PipeAnswer("", 200, "{\"body\": []}"),
    };
    for (PipeAnswer answer : answers) {
      try (Harness h = pipeKashierHarness(engine)) {
        FakeProvider provider =
            pipeKashier(
                PIPELINE_REFERENCE,
                new PipeAnswer("*/v3/payment/sessions/*/payment", answer.status(), answer.body()),
                new PipeAnswer("*/v2/aggregator/transactions*", answer.status(), answer.body()));
        // The signed outcome settles it, exactly as without a saved card.
        pipeSavedCardCheckout(h, provider, "01000000000", "01234567891");
        assertEquals(List.of(), h.payments().savedCards("01000000000", h.context));
        assertEquals(
            0,
            pipeSent(provider, r -> r.url().contains("/v3/cards/customer")),
            "the customer's cards were requested");
      }
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PIPE-018")
  void anAmbiguousTokenChargeIsNeverSentTwice(Engine engine) {
    try (Harness h = pipeKashierHarness(engine)) {
      long card = pipeSavedCard(h, "01000000000", "01234567891");

      // The pay-with-token call breaks after it was sent: Kashier may have charged (its records
      // show the charge, for the amount asked).
      Json.Obj records = (Json.Obj) FakeProvider.fixture("kashier/transactions.json");
      Json.Obj record = (Json.Obj) records.array("body").get(0);
      record.put("merchantOrderId", "pay_charge");
      record.put("totalAuthorizedAmount", "100");
      record.put("totalCapturedAmount", "100");
      FakeProvider provider =
          pipeKashier(
              "pay_charge",
              new PipeAnswer("*/v3/orders", 502, "bad gateway"),
              new PipeAnswer("*/v2/aggregator/transactions*", 200, JsonCodec.encode(records)));
      h.context = h.context.withTransport(provider);
      RuntimeException failure = null;
      try {
        h.payments()
            .chargeSavedCard(
                card, pipeCharge("pay_charge", "01000000000", "01234567891"), h.context);
      } catch (RuntimeException e) {
        failure = e;
      }
      assertNotNull(failure, "the charge succeeded");
      EgypayException ge = EgypayException.of(failure);
      assertTrue(
          ge.isAmbiguous() && !ge.allowsFailover(),
          "charge error " + ge.codeString() + " (ambiguous and no failover expected)");
      PaymentTransaction payment = find(h, "pay_charge");
      assertEquals(Status.PENDING, payment.status());
      assertNull(payment.providerReference());
      // Retrying the same reference doesn't charge again.
      try {
        h.payments()
            .chargeSavedCard(
                card, pipeCharge("pay_charge", "01000000000", "01234567891"), h.context);
      } catch (RuntimeException ignored) {
        // ignored
      }
      assertEquals(1, pipeSent(provider, r -> r.url().equals(PIPE_ORDERS_URL)), "charges sent");

      // Kashier's records show it went through: the sync settles it by the reference.
      PaymentTransaction synced = h.payments().sync("pay_charge", h.context);
      assertEquals(Status.PAID, synced.status());
      assertEquals("00000000-0000-4000-8000-000000000002", synced.providerReference());
      assertTrue(
          pipeSent(
                  provider,
                  r ->
                      r.url().contains("/v2/aggregator/transactions")
                          && r.url().contains("search=pay_charge"))
              > 0,
          "the transaction search was made by the reference");
      assertEquals(
          0, pipeSent(provider, r -> r.url().contains("/v3/payment/sessions/")), "session lookups");
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PIPE-019")
  void aTokenChargeAwaiting3dsSettlesOnce(Engine engine) {
    try (Harness h = pipeKashierHarness(engine)) {
      long card = pipeSavedCard(h, "01000000000", "01234567891");

      Json.Obj pending = (Json.Obj) FakeProvider.fixture("kashier/pay_with_token.json");
      Json.Obj response = pending.object("response");
      response.put("status", "AUTHENTICATION_INITIATED");
      response.put(
          "authentication", Json.obj("redirectUrl", "https://test-fep.kashier.io/3ds/abc"));
      h.context =
          h.context.withTransport(
              pipeKashier(
                  "pay_3ds", new PipeAnswer("*/v3/orders", 200, JsonCodec.encode(pending))));
      var started =
          h.payments()
              .chargeSavedCard(card, pipeCharge("pay_3ds", "01000000000", "0123"), h.context);
      assertEquals(Status.REQUIRES_ACTION, started.payment().status());

      // The customer passes 3-D Secure; Kashier's signed webhook arrives, twice.
      Json.Obj paid = (Json.Obj) FakeProvider.fixture("kashier/webhook_paid.json");
      Json.Obj data = paid.object("data");
      data.put("merchantOrderId", "pay_3ds");
      data.put("kashierOrderId", "00000000-0000-4000-8000-000000000008");
      data.put("transactionId", "TX-3DS");
      IncomingRequest hook = TestConfigs.signedWebhook(TestConfigs.testConfig("kashier"), paid);
      for (int i = 0; i < 2; i++) {
        Helpers.Answer answer = postWebhook(h, "kashier", hook);
        expect2xx(answer.code(), answer.body(), "3-D Secure webhook");
      }
      assertEquals(Status.PAID, find(h, "pay_3ds").status());
      long rows =
          h.db
              .table(Store.EVENTS)
              .where("payment_transaction_id", started.payment().id())
              .where("to_status", "paid")
              .count();
      assertEquals(1, rows, "history rows to paid");
    }
  }
}
