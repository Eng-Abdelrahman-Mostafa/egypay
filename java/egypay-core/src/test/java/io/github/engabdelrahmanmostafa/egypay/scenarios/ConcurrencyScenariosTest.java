package io.github.engabdelrahmanmostafa.egypay.scenarios;

import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.egp;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.expectCode;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.find;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.paidPayment;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.paidTransitions;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.parallel;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.refundOf;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.statusChangedRows;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.engabdelrahmanmostafa.egypay.EgypayEvent.PaymentStatusChanged;
import io.github.engabdelrahmanmostafa.egypay.EgypayEvent.PaymentSucceeded;
import io.github.engabdelrahmanmostafa.egypay.EgypayEvent.WebhookRejected;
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
import io.github.engabdelrahmanmostafa.egypay.testing.EgypayTest;
import io.github.engabdelrahmanmostafa.egypay.testing.Harness;
import io.github.engabdelrahmanmostafa.egypay.testing.TestDatabases;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Port of the concurrency scenarios (go/scenarios_concurrency_test.go). */
class ConcurrencyScenariosTest {
  private static final String SECRET = FakeGateway.TEST_SECRET;

  static IncomingRequest distinctPaidWebhook(String reference, long minor, String event) {
    return FakeGateway.webhook(
        SECRET,
        Json.obj(
            "event_id",
            event,
            "reference",
            reference,
            "transaction_id",
            "txn_" + reference,
            "status",
            "paid",
            "amount_minor",
            minor,
            "currency",
            "EGP"));
  }

  /** S-DB-001's flow on one engine. */
  static void databaseFlow(Harness h) {
    StartedPayment first =
        h.payments().checkout("", CheckoutRequest.of(egp(12000)).idempotencyKey("pg-1"), h.context);
    StartedPayment second =
        h.payments().checkout("", CheckoutRequest.of(egp(12000)).idempotencyKey("pg-1"), h.context);
    assertTrue(second.replayed());
    assertEquals(first.payment().reference(), second.payment().reference());
    String reference = first.payment().reference();
    IncomingRequest hook = FakeGateway.paidWebhook(reference, egp(12000));
    assertEquals(200, h.post("/egypay/webhooks/fake", hook).status(), "webhook");
    assertEquals(200, h.post("/egypay/webhooks/fake", hook).status(), "webhook again");
    assertEquals(Status.PAID, find(h, reference).status());
    h.payments().refund(reference, refundOf(10000, ""), h.context);
    expectCode(
        "refund_exceeds_paid", () -> h.payments().refund(reference, refundOf(2001, ""), h.context));
    PaymentTransaction p = find(h, reference);
    assertEquals(Status.PARTIALLY_REFUNDED, p.status());
    assertEquals(10000, p.refunded().minor());
    assertEquals(3, h.payments().history(reference, h.context).size());
    h.clock.advance(Duration.ofMinutes(30));
    String late = h.checkout(500).payment().reference();
    h.fake.setStatus(late, Status.EXPIRED);
    h.clock.advance(Duration.ofMinutes(30));
    var report = h.payments().reconcile(15 * 60_000L, 10, h.context);
    assertEquals(1, report.checked());
    assertEquals(1, report.changed());
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-CONC-001")
  void identicalWebhooksSettleOnce(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      PaymentTransaction payment = h.checkout(12000).payment();
      IncomingRequest hook = FakeGateway.paidWebhook(payment.reference(), egp(12000));
      int[] codes = new int[12];
      parallel(12, i -> codes[i] = h.post("/egypay/webhooks/fake", hook).status());
      for (int i = 0; i < codes.length; i++) {
        assertEquals(200, codes[i], "delivery " + i);
      }
      assertEquals(Status.PAID, find(h, payment.reference()).status());
      assertEquals(1, paidTransitions(h, payment.id()));
      assertEquals(1, statusChangedRows(h, payment.id()));
      assertEquals(1, h.events.count(PaymentSucceeded.class));
      assertEquals(1, h.count(Store.RECEIPTS));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-CONC-002")
  void distinctEventsAndAnInquirySettleOnce(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      PaymentTransaction payment = h.checkout(13000).payment();
      h.fake.setStatus(payment.reference(), Status.PAID);
      int[] codes = new int[12];
      RuntimeException[] syncError = {null};
      parallel(
          13,
          i -> {
            if (i == 12) {
              try {
                h.payments().sync(payment.reference(), h.context);
              } catch (RuntimeException e) {
                syncError[0] = e;
              }
              return;
            }
            codes[i] =
                h.post(
                        "/egypay/webhooks/fake",
                        distinctPaidWebhook(payment.reference(), 13000, "evt_" + i))
                    .status();
          });
      assertNull(syncError[0]);
      for (int i = 0; i < codes.length; i++) {
        assertEquals(200, codes[i], "delivery " + i);
      }
      assertEquals(Status.PAID, find(h, payment.reference()).status());
      assertEquals(1, paidTransitions(h, payment.id()));
      assertEquals(1, statusChangedRows(h, payment.id()));
      assertEquals(1, h.events.count(PaymentSucceeded.class));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-CONC-003")
  void outOfOrderWebhooksNeverGoBackwards(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      String reference = h.checkout(14000).payment().reference();
      List<String> statuses = List.of("paid", "pending", "failed");
      for (int i = 0; i < statuses.size(); i++) {
        IncomingRequest hook =
            FakeGateway.webhook(
                SECRET,
                Json.obj(
                    "event_id",
                    "evt_order_" + i,
                    "reference",
                    reference,
                    "status",
                    statuses.get(i),
                    "amount_minor",
                    14000,
                    "currency",
                    "EGP"));
        assertEquals(200, h.post("/egypay/webhooks/fake", hook).status(), statuses.get(i));
      }
      assertEquals(Status.PAID, find(h, reference).status());
      assertEquals(1, h.events.count(PaymentStatusChanged.class));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-CONC-004")
  void forgedWebhooksAreNeverStored(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      String reference = h.checkout(15000).payment().reference();
      Json.Obj payload =
          Json.obj(
              "event_id", "evt_forged",
              "reference", reference,
              "status", "paid",
              "amount_minor", 15000,
              "currency", "EGP");
      Json.Obj other =
          Json.obj(
              "event_id", "evt_other",
              "reference", "pay_other",
              "status", "paid",
              "amount_minor", 1,
              "currency", "EGP");
      byte[] body = JsonCodec.encodeBytes(payload);
      IncomingRequest foreign = FakeGateway.webhook(SECRET, other);
      String borrowedSig = foreign.header(FakeGateway.SIGNATURE_HEADER);
      List<IncomingRequest> requests =
          List.of(
              FakeGateway.webhook("another-secret", payload),
              IncomingRequest.post(body)
                  .withHeader("content-type", "application/json")
                  .withHeader(FakeGateway.SIGNATURE_HEADER, borrowedSig == null ? "" : borrowedSig),
              IncomingRequest.post(body).withHeader("content-type", "application/json"),
              IncomingRequest.post(body).withHeader(FakeGateway.SIGNATURE_HEADER, "zz"));
      for (int i = 0; i < requests.size(); i++) {
        assertEquals(
            401, h.post("/egypay/webhooks/fake", requests.get(i)).status(), "forgery " + i);
      }
      assertEquals(0, h.count(Store.RECEIPTS));
      assertEquals(Status.PENDING, find(h, reference).status());
      assertEquals(4, h.events.count(WebhookRejected.class));
      assertEquals(0, h.events.count(PaymentSucceeded.class));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-CONC-005")
  void aWebhookForAnotherGatewaysPaymentIsIgnored(Engine engine) {
    try (Harness h =
        Helpers.harness(
            engine,
            Helpers.vars(
                "EGYPAY_DRIVERS", "backup",
                "EGYPAY_BACKUP_DRIVER", "fake",
                "EGYPAY_BACKUP_SECRET", SECRET))) {
      String reference = h.checkout(16000).payment().reference();
      assertEquals(
          200,
          h.post("/egypay/webhooks/backup", FakeGateway.paidWebhook(reference, egp(16000)))
              .status(),
          "backup");
      assertEquals(Status.PENDING, find(h, reference).status());
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-CONC-007")
  void parallelWebhooksAndInquiriesSettleOnce(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      PaymentTransaction payment = h.checkout(50000).payment();
      h.fake.setStatus(payment.reference(), Status.PAID);
      IncomingRequest identical = FakeGateway.paidWebhook(payment.reference(), egp(50000));
      String[] failures = new String[16];
      Arrays.fill(failures, "");
      parallel(
          16,
          i -> {
            switch (i % 3) {
              case 0 -> {
                int code = h.post("/egypay/webhooks/fake", identical).status();
                if (code != 200) {
                  failures[i] = "identical webhook answered " + code;
                }
              }
              case 1 -> {
                int code =
                    h.post(
                            "/egypay/webhooks/fake",
                            distinctPaidWebhook(payment.reference(), 50000, "evt_race_" + i))
                        .status();
                if (code != 200) {
                  failures[i] = "distinct webhook answered " + code;
                }
              }
              default -> {
                try {
                  h.payments().sync(payment.reference(), h.context);
                } catch (RuntimeException e) {
                  failures[i] = "inquiry: " + e;
                }
              }
            }
          });
      for (String f : failures) {
        assertEquals("", f);
      }
      assertEquals(Status.PAID, find(h, payment.reference()).status());
      assertEquals(1, paidTransitions(h, payment.id()));
      assertEquals(1, statusChangedRows(h, payment.id()));
      assertEquals(1, h.events.count(PaymentSucceeded.class));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-CONC-008")
  void parallelRefundsNeverExceedThePayment(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      PaymentTransaction payment = paidPayment(h, 10000);
      RuntimeException[] errors = new RuntimeException[16];
      parallel(
          16,
          i -> {
            try {
              h.payments().refund(payment.reference(), refundOf(3000, "race-" + i), h.context);
            } catch (RuntimeException e) {
              errors[i] = e;
            }
          });
      int succeeded = 0;
      for (RuntimeException error : errors) {
        if (error == null) {
          succeeded++;
        } else {
          assertEquals("refund_exceeds_paid", EgypayTest.codeOf(error), String.valueOf(error));
        }
      }
      PaymentTransaction p = find(h, payment.reference());
      assertEquals(3, succeeded);
      assertEquals(9000, p.refunded().minor());
      assertEquals(Status.PARTIALLY_REFUNDED, p.status());
    }
  }

  @Test
  @Scenario("S-DB-001")
  void postgresql() {
    assumeTrue(TestDatabases.configured(Engine.POSTGRES), "EGYPAY_TEST_POSTGRES_URL is not set");
    try (Harness h = EgypayTest.fresh(Engine.POSTGRES)) {
      databaseFlow(h);
    }
  }

  @Test
  @Scenario("S-DB-002")
  void mysql() {
    assumeTrue(TestDatabases.configured(Engine.MYSQL), "EGYPAY_TEST_MYSQL_URL is not set");
    try (Harness h = EgypayTest.fresh(Engine.MYSQL)) {
      databaseFlow(h);
    }
  }
}
