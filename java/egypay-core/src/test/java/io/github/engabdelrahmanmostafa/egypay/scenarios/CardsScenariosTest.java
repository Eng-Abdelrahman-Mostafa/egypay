package io.github.engabdelrahmanmostafa.egypay.scenarios;

import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.egp;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.expectCode;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.find;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.withAppKey;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.engabdelrahmanmostafa.egypay.EgypayEvent.PaymentSucceeded;
import io.github.engabdelrahmanmostafa.egypay.FakePayouts;
import io.github.engabdelrahmanmostafa.egypay.Payout;
import io.github.engabdelrahmanmostafa.egypay.PayoutGateway;
import io.github.engabdelrahmanmostafa.egypay.Payouts;
import io.github.engabdelrahmanmostafa.egypay.SavedCard;
import io.github.engabdelrahmanmostafa.egypay.conformance.Scenario;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.drivers.FakeGateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Customer;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.settings.Crypt;
import io.github.engabdelrahmanmostafa.egypay.store.Store;
import io.github.engabdelrahmanmostafa.egypay.testing.EgypayTest;
import io.github.engabdelrahmanmostafa.egypay.testing.Harness;
import java.util.List;
import java.util.function.Supplier;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Port of the card and payout scenarios (go/scenarios_cards_test.go). */
class CardsScenariosTest {
  static CheckoutRequest cardCheckout(long minor, String customer, boolean save) {
    CheckoutRequest request =
        CheckoutRequest.of(egp(minor))
            .customer(
                new Customer()
                    .id(customer)
                    .firstName("Mona")
                    .lastName("Adel")
                    .email("mona@example.test")
                    .phone("+201000000000"));
    if (save) {
      request.option("save_card", true);
    }
    return request;
  }

  /**
   * Check out 1000 for customer with save_card and settle it with a signed webhook carrying the
   * fake's token for the reference.
   */
  static String saveACard(Harness h, String customer) {
    String reference =
        h.payments()
            .checkout("fake", cardCheckout(1000, customer, true), h.context)
            .payment()
            .reference();
    var hook =
        FakeGateway.webhook(
            FakeGateway.TEST_SECRET,
            Json.obj(
                "reference", reference,
                "status", "paid",
                "amount_minor", 1000,
                "currency", "EGP",
                "card_token", FakeGateway.tokenFor(reference),
                "card_last_four", "4242",
                "card_brand", "visa"));
    assertEquals(200, h.post("/egypay/webhooks/fake", hook).status(), "saving webhook");
    return reference;
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-CARD-001")
  void savedCardIsChargedOnItsGatewayForItsCustomerOnly(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      withAppKey(h);
      var payments = h.payments();
      String first = saveACard(h, "cust-1");

      List<SavedCard> cards = payments.savedCards("cust-1", h.context);
      assertEquals(1, cards.size());
      SavedCard card = cards.get(0);
      assertEquals("4242", card.lastFour());
      assertEquals("fake", card.provider());
      assertEquals(first, card.reference());
      assertNotNull(card.token());
      assertNotEquals(FakeGateway.tokenFor(first), card.token());
      assertFalse(
          card.token().contains(FakeGateway.tokenFor(first)), "the token is stored in plain text");
      Json.Obj serialized = (Json.Obj) JsonCodec.decode(JsonCodec.encode(card));
      assertFalse(serialized.has("token"), "the serialized card has its token");

      var again =
          FakeGateway.webhook(
              FakeGateway.TEST_SECRET,
              Json.obj(
                  "event_id",
                  "evt_again",
                  "reference",
                  first,
                  "status",
                  "paid",
                  "amount_minor",
                  1000,
                  "currency",
                  "EGP",
                  "card_token",
                  FakeGateway.tokenFor(first)));
      assertEquals(200, h.post("/egypay/webhooks/fake", again).status(), "second webhook");
      assertEquals(
          1, payments.savedCards("cust-1", h.context).size(), "cards after the second webhook");

      var charged =
          payments.chargeSavedCard(card.id(), cardCheckout(7500, "cust-1", false), h.context);
      assertEquals(Status.PAID, charged.payment().status());
      assertEquals("fake", charged.payment().provider());
      var charges = h.fake.savedCardCharges();
      assertEquals(1, charges.size());
      assertEquals(charged.payment().reference(), charges.get(0).reference());
      assertEquals(FakeGateway.tokenFor(first), charges.get(0).token());
      assertEquals(2, h.events.count(PaymentSucceeded.class));

      expectCode(
          "invalid_request",
          () ->
              payments.chargeSavedCard(card.id(), cardCheckout(7500, "cust-2", false), h.context));

      payments.deleteSavedCard(card.id(), h.context);
      assertEquals(0, payments.savedCards("cust-1", h.context).size(), "cards after deleting");
      expectCode(
          "not_found",
          () ->
              payments.chargeSavedCard(card.id(), cardCheckout(7500, "cust-1", false), h.context));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-CARD-002")
  void cardsAreKeptOnlyWhenAskedAndForASucceededPayment(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      withAppKey(h);
      var payments = h.payments();
      String reference =
          payments
              .checkout("fake", cardCheckout(1000, "cust-3", false), h.context)
              .payment()
              .reference();
      var hook =
          FakeGateway.webhook(
              FakeGateway.TEST_SECRET,
              Json.obj(
                  "reference", reference,
                  "status", "paid",
                  "amount_minor", 1000,
                  "currency", "EGP",
                  "card_token", "tok_x"));
      assertEquals(200, h.post("/egypay/webhooks/fake", hook).status(), "paid webhook");
      assertEquals(Status.PAID, find(h, reference).status());
      assertEquals(
          0, payments.savedCards("cust-3", h.context).size(), "a card was saved without asking");

      reference =
          payments
              .checkout("fake", cardCheckout(1000, "cust-3", true), h.context)
              .payment()
              .reference();
      hook =
          FakeGateway.webhook(
              FakeGateway.TEST_SECRET,
              Json.obj("reference", reference, "status", "failed", "card_token", "tok_y"));
      assertEquals(200, h.post("/egypay/webhooks/fake", hook).status(), "failed webhook");
      assertEquals(Status.FAILED, find(h, reference).status());
      assertEquals(
          0, payments.savedCards("cust-3", h.context).size(), "a failed payment saved a card");
      assertEquals(0, h.count(Store.SAVED_CARDS));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-CARD-003")
  void payoutsAreIdempotentAndNeverResentWhenUnknown(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      Crypt crypt = withAppKey(h);
      FakePayouts payouts = new FakePayouts();
      h.egypay.extendPayouts(payouts);
      Payouts service = h.payments().payouts();
      Supplier<PayoutGateway.Request> request =
          () ->
              new PayoutGateway.Request(egp(25000), "wallet", "01012345678", "payout-1")
                  .withRecipientName("Mona Adel");

      Payout sent = service.send("fake", request.get(), h.context);
      assertEquals("…5678", sent.destinationHint());
      assertFalse(
          sent.destination().equals("01012345678") || sent.destination().contains("5678"),
          "the destination is stored in plain text");
      assertEquals("01012345678", crypt.decryptString(sent.destination()));
      Json.Obj serialized = (Json.Obj) JsonCodec.decode(JsonCodec.encode(sent));
      assertFalse(serialized.has("destination"), "the serialized payout has its destination");
      String printed = String.valueOf(request.get());
      assertFalse(
          printed.contains("01012345678"), "the request prints its destination: " + printed);

      Payout again = service.send("fake", request.get(), h.context);
      assertEquals(sent.reference(), again.reference());
      assertEquals(1, payouts.sent().size());

      expectCode(
          "idempotency_conflict",
          () ->
              service.send(
                  "fake",
                  new PayoutGateway.Request(egp(25000), "wallet", "01099999999", "payout-1"),
                  h.context));

      payouts.failNext(EgypayException.timedOut("fake"));
      Supplier<PayoutGateway.Request> second =
          () -> new PayoutGateway.Request(egp(1000), "wallet", "01011111111", "payout-2");
      assertNotEquals(
          "",
          EgypayTest.code(() -> service.send("fake", second.get(), h.context)),
          "a timed out payout reported success");
      Payout pending = service.send("fake", second.get(), h.context);
      assertEquals(PayoutGateway.Status.PENDING, pending.payoutStatus());
      assertNotNull(pending.lastError());
      assertEquals(1, payouts.sent().size(), "provider sends");

      payouts.setStatus(pending.reference(), PayoutGateway.Status.SUCCEEDED);
      Payout done = service.sync(pending.reference(), h.context);
      assertEquals(PayoutGateway.Status.SUCCEEDED, done.payoutStatus());
      assertNotNull(done.completedAt());
      assertEquals(2, h.count(Store.PAYOUTS));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-CARD-004")
  void payoutProviderCallsAreRefusedInsideATransaction(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      withAppKey(h);
      FakePayouts payouts = new FakePayouts();
      h.egypay.extendPayouts(payouts);
      Payouts service = h.payments().payouts();
      Supplier<PayoutGateway.Request> request =
          () -> new PayoutGateway.Request(egp(5000), "wallet", "01012345678", "payout-tx");

      // The refusal is kept and the transaction commits, so a row written before the check
      // would stay.
      String[] refused = {""};
      Store.run(
          h.egypay.bind(h.context),
          () -> refused[0] = EgypayTest.code(() -> service.send("fake", request.get(), h.context)));
      assertEquals("framework", refused[0]);
      assertEquals(0, payouts.sent().size(), "sends inside a transaction");
      assertEquals(0, h.count(Store.PAYOUTS), "a refused send stored payouts");

      Payout sent = service.send("fake", request.get(), h.context);
      assertEquals(1, payouts.sent().size());
      assertEquals(PayoutGateway.Status.PENDING, sent.payoutStatus());

      payouts.setStatus(sent.reference(), PayoutGateway.Status.SUCCEEDED);
      Store.run(
          h.egypay.bind(h.context),
          () -> refused[0] = EgypayTest.code(() -> service.sync(sent.reference(), h.context)));
      assertEquals("framework", refused[0]);
      Payout still = service.find(sent.reference(), h.context);
      assertNotNull(still);
      assertEquals(PayoutGateway.Status.PENDING, still.payoutStatus());

      Payout done = service.sync(sent.reference(), h.context);
      assertEquals(PayoutGateway.Status.SUCCEEDED, done.payoutStatus());
      assertTrue(done.completedAt() != null);
    }
  }
}
