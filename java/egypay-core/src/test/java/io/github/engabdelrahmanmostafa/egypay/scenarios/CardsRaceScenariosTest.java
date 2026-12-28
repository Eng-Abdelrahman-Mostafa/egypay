package io.github.engabdelrahmanmostafa.egypay.scenarios;

import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.PIPELINE_REFERENCE;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.egp;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.paidOnce;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.parallel;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.withAppKey;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.engabdelrahmanmostafa.egypay.EgypayEvent.PaymentSucceeded;
import io.github.engabdelrahmanmostafa.egypay.SavedCard;
import io.github.engabdelrahmanmostafa.egypay.conformance.Scenario;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.Customer;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.IncomingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.store.Store;
import io.github.engabdelrahmanmostafa.egypay.testing.EgypayTest;
import io.github.engabdelrahmanmostafa.egypay.testing.FakeProvider;
import io.github.engabdelrahmanmostafa.egypay.testing.Harness;
import io.github.engabdelrahmanmostafa.egypay.testing.TestConfigs;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Port of the card race scenarios (go/scenarios_cards_race_test.go). */
class CardsRaceScenariosTest {
  static final int CARD_RACE_TASKS = 16;
  static final String CARD_RACE_CUSTOMER = "01000000000";
  static final String KASHIER_ORDERS_URL = "https://test-fep.kashier.io/v3/orders";

  /** A harness on engine with kashier configured from its test config and an application key. */
  static Harness kashierCardHarness(Engine engine) {
    Harness h =
        Helpers.harness(
            engine,
            () ->
                EgypayTest.config(
                    TestConfigs.testEnv("kashier", null),
                    Helpers.vars("EGYPAY_DRIVERS", "backup,kashier")));
    withAppKey(h);
    return h;
  }

  /**
   * Kashier's API from its fixtures with the transaction record of reference, after the answers in
   * first.
   */
  static FakeProvider kashierCardProvider(
      String reference, boolean amount100, List<String[]> first) {
    return Helpers.providerWith(
        "kashier",
        first,
        (path, body) -> {
          body = body.replace("\"0000000000\"", "\"" + reference + "\"");
          if (amount100) {
            body = body.replace("\"105\"", "\"100\"");
          }
          return body;
        });
  }

  static CheckoutRequest kashierRequest(String reference, boolean save) {
    CheckoutRequest request =
        CheckoutRequest.of(egp(10000))
            .reference(reference)
            .customer(
                new Customer()
                    .id(CARD_RACE_CUSTOMER)
                    .firstName("Test")
                    .lastName("Customer")
                    .email("c@example.com")
                    .phone("0123"));
    if (save) {
      request.option("save_card", true);
    }
    return request;
  }

  /**
   * Deliver request to kashier CARD_RACE_TASKS times at once through the route, with inquiries
   * mixed in (an inquiry may fail on a transient lock; the webhooks must still settle once).
   */
  static void raceKashierWebhooks(Harness h, IncomingRequest request, String reference) {
    int[] codes = new int[CARD_RACE_TASKS];
    parallel(
        CARD_RACE_TASKS,
        i -> {
          if (i % 4 == 3) {
            try {
              h.payments().sync(reference, h.context);
            } catch (RuntimeException ignored) {
              // ignored
            }
            codes[i] = 200;
            return;
          }
          codes[i] = h.post("/egypay/webhooks/kashier", request).status();
        });
    for (int i = 0; i < CARD_RACE_TASKS; i++) {
      assertEquals(
          200, codes[i], "task " + i + " answered " + codes[i] + " " + Arrays.toString(codes));
    }
  }

  static long cardsOf(Harness h, String customer) {
    return h.db.table(Store.SAVED_CARDS).where("customer", customer).count();
  }

  static long ordersSent(FakeProvider p) {
    return p.sent().stream().filter(r -> r.url().equals(KASHIER_ORDERS_URL)).count();
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-CONC-011")
  void parallelKashierWebhooksSaveOneCardAndSettleOnce(Engine engine) {
    try (Harness h = kashierCardHarness(engine)) {
      FakeProvider provider = kashierCardProvider(PIPELINE_REFERENCE, false, List.of());
      h.context = h.context.withTransport(provider);
      var payments = h.payments();
      String reference =
          payments
              .checkout("kashier", kashierRequest(PIPELINE_REFERENCE, true), h.context)
              .payment()
              .reference();
      IncomingRequest hook =
          TestConfigs.signedWebhook(
              TestConfigs.testConfig("kashier"), FakeProvider.fixture("kashier/webhook_paid.json"));
      raceKashierWebhooks(h, hook, reference);
      paidOnce(h, reference);
      assertEquals(1, cardsOf(h, CARD_RACE_CUSTOMER), "saved cards");

      List<SavedCard> cards = payments.savedCards(CARD_RACE_CUSTOMER, h.context);
      assertEquals(1, cards.size(), "listed cards");
      boolean[] ok = new boolean[CARD_RACE_TASKS];
      parallel(
          CARD_RACE_TASKS,
          i -> {
            try {
              payments.chargeSavedCard(
                  cards.get(0).id(), kashierRequest("pay_charge", false), h.context);
              ok[i] = true;
            } catch (RuntimeException e) {
              ok[i] = false;
            }
          });
      boolean any = false;
      for (boolean v : ok) {
        any |= v;
      }
      assertTrue(any, "no charge succeeded");
      paidOnce(h, "pay_charge");
      assertEquals(1, ordersSent(provider), "the provider was charged");
      assertEquals(2, h.events.count(PaymentSucceeded.class));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-CONC-013")
  void parallelWebhooksSettleA3dsTokenChargeOnce(Engine engine) {
    try (Harness h = kashierCardHarness(engine)) {
      DriverConfig signing = TestConfigs.testConfig("kashier");
      var payments = h.payments();
      Ctx base = h.context;

      // A card saved by an earlier payment.
      h.context = base.withTransport(kashierCardProvider(PIPELINE_REFERENCE, true, List.of()));
      payments.checkout("kashier", kashierRequest(PIPELINE_REFERENCE, true), h.context);
      IncomingRequest paid =
          TestConfigs.signedWebhook(signing, FakeProvider.fixture("kashier/webhook_paid.json"));
      assertEquals(200, h.post("/egypay/webhooks/kashier", paid).status(), "saving webhook");
      List<SavedCard> cards = payments.savedCards(CARD_RACE_CUSTOMER, h.context);
      assertEquals(1, cards.size(), "saved cards");

      // The charge waits for 3-D Secure.
      Json.Obj pending = (Json.Obj) FakeProvider.fixture("kashier/pay_with_token.json");
      Json.Obj response = pending.object("response");
      response.put("status", "AUTHENTICATION_INITIATED");
      response.put(
          "authentication", Json.obj("redirectUrl", "https://test-fep.kashier.io/3ds/abc"));
      List<String[]> first = new ArrayList<>();
      first.add(new String[] {"*/v3/orders", JsonCodec.encode(pending)});
      h.context = base.withTransport(kashierCardProvider("pay_3ds", true, first));
      var started =
          payments.chargeSavedCard(cards.get(0).id(), kashierRequest("pay_3ds", false), h.context);
      assertEquals(Status.REQUIRES_ACTION, started.payment().status(), "the 3-D Secure charge");

      Json.Obj hook = (Json.Obj) FakeProvider.fixture("kashier/webhook_paid.json");
      Json.Obj data = hook.object("data");
      data.put("merchantOrderId", "pay_3ds");
      data.put("kashierOrderId", "00000000-0000-4000-8000-000000000008");
      data.put("transactionId", "TX-3DS");
      IncomingRequest signed = TestConfigs.signedWebhook(signing, hook);
      raceKashierWebhooks(h, signed, "pay_3ds");
      paidOnce(h, "pay_3ds");
      assertEquals(2, h.events.count(PaymentSucceeded.class));
    }
  }
}
