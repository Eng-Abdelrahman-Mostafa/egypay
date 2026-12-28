package io.github.engabdelrahmanmostafa.egypay.scenarios;

import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.egp;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.expectCode;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.find;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.paidPayment;
import static io.github.engabdelrahmanmostafa.egypay.scenarios.Helpers.refundOf;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.engabdelrahmanmostafa.egypay.EgypayEvent.AmountMismatch;
import io.github.engabdelrahmanmostafa.egypay.EgypayEvent.PaymentRefunded;
import io.github.engabdelrahmanmostafa.egypay.EgypayEvent.PaymentStatusChanged;
import io.github.engabdelrahmanmostafa.egypay.EgypayEvent.PaymentSucceeded;
import io.github.engabdelrahmanmostafa.egypay.StartedPayment;
import io.github.engabdelrahmanmostafa.egypay.conformance.Scenario;
import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.gateway.OperationStatus;
import io.github.engabdelrahmanmostafa.egypay.gateway.RefundRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.store.OutboxEntry;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentRefund;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentTransaction;
import io.github.engabdelrahmanmostafa.egypay.store.Store;
import io.github.engabdelrahmanmostafa.egypay.store.TransactionEvent;
import io.github.engabdelrahmanmostafa.egypay.testing.EgypayTest;
import io.github.engabdelrahmanmostafa.egypay.testing.Harness;
import java.util.List;
import java.util.function.BiFunction;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/** Port of the payments scenarios (go/scenarios_payments_test.go). */
class PaymentsScenariosTest {
  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PAY-001")
  void checkoutStoresAPendingPayment(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      CheckoutRequest request =
          CheckoutRequest.of(egp(15000))
              .description("Course")
              .metadata(Json.obj("order_id", Json.num("42")));
      StartedPayment started = h.payments().checkout("fake", request, h.context);
      assertFalse(started.replayed());
      PaymentTransaction payment = started.payment();
      assertEquals(Status.PENDING, payment.status());
      assertTrue(payment.reference().startsWith("pay_"));
      assertEquals("fake_" + payment.reference(), payment.providerReference());
      Json orderId = payment.metadata().get("order_id");
      assertInstanceOf(Json.Num.class, orderId);
      assertEquals("42", ((Json.Num) orderId).text());
      assertEquals(
          "https://fake.egypay.test/checkout/" + payment.reference(),
          started.frontend().string("link", ""));
      List<CheckoutRequest> sent = h.fake.checkouts();
      assertEquals(1, sent.size());
      assertEquals("https://shop.test/egypay/webhooks/fake", sent.get(0).webhookUrl());
      assertEquals("https://shop.test/egypay/return/fake", sent.get(0).returnUrl());
      assertEquals(egp(15000), find(h, payment.reference()).amount());
      List<TransactionEvent> history = h.payments().history(payment.reference(), h.context);
      assertEquals(1, history.size());
      assertEquals("pending", history.get(0).toStatus());
      assertEquals("checkout", history.get(0).source());
      expectCode("not_found", () -> h.payments().findOrFail("pay_missing", h.context));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PAY-002")
  void idempotencyKeys(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      BiFunction<Long, String, StartedPayment> checkout =
          (minor, key) ->
              h.payments()
                  .checkout("", CheckoutRequest.of(egp(minor)).idempotencyKey(key), h.context);
      StartedPayment first = checkout.apply(9900L, "order-1");
      StartedPayment second = checkout.apply(9900L, "order-1");
      assertTrue(second.replayed());
      assertEquals(first.payment().reference(), second.payment().reference());
      assertEquals(first.checkout().action().toJson(), second.checkout().action().toJson());
      assertEquals(1, h.fake.checkouts().size());
      RuntimeException conflict = EgypayTest.rejection(() -> checkout.apply(10000L, "order-1"));
      assertInstanceOf(EgypayException.class, conflict);
      assertEquals("idempotency_conflict", ((EgypayException) conflict).code().wire());
      assertEquals("order-1", ((EgypayException) conflict).detail());

      h.fake.failNext(EgypayException.provider("fake", 422, "refused", "refused"));
      expectCode("provider", () -> checkout.apply(1000L, "order-2"));
      PaymentTransaction rows = Store.findByIdempotencyKey(h.egypay.bind(h.context), "", "order-2");
      assertEquals(Status.FAILED, rows.status());
      StartedPayment retried = checkout.apply(1000L, "order-2");
      assertFalse(retried.replayed());
      assertEquals(Status.PENDING, retried.payment().status());

      h.fake.failNext(EgypayException.provider("fake", 502, "", "bad gateway"));
      expectCode("provider", () -> checkout.apply(1000L, "order-3"));
      PaymentTransaction row = Store.findByIdempotencyKey(h.egypay.bind(h.context), "", "order-3");
      assertEquals(Status.PENDING, row.status());
      int calls = h.fake.checkouts().size();
      expectCode("invalid_state", () -> checkout.apply(1000L, "order-3"));
      assertEquals(calls, h.fake.checkouts().size());

      CheckoutRequest again = CheckoutRequest.of(egp(500)).reference(first.payment().reference());
      expectCode("invalid_request", () -> h.payments().checkout("", again, h.context));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PAY-003")
  void inquiriesSettleAndNeverGoBackwards(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      String reference = h.checkout(5000).payment().reference();
      h.fake.setStatus(reference, Status.PAID);
      PaymentTransaction payment = h.payments().sync(reference, h.context);
      assertEquals(Status.PAID, payment.status());
      assertNotNull(payment.paidAt());
      assertEquals(1, h.events.count(PaymentSucceeded.class));
      List<PaymentStatusChanged> changes = h.events.of(PaymentStatusChanged.class);
      assertEquals(1, changes.size());
      assertEquals(Status.PENDING, changes.get(0).from());
      assertEquals(Status.PAID, changes.get(0).to());
      h.fake.setStatus(reference, Status.FAILED);
      payment = h.payments().sync(reference, h.context);
      assertEquals(Status.PAID, payment.status());
      assertEquals(1, h.events.count(PaymentSucceeded.class));
      assertEquals(2, h.payments().history(reference, h.context).size());
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PAY-004")
  void aDifferentAmountIsNeverSettled(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      String reference = h.checkout(50000).payment().reference();
      h.fake.setStatus(reference, Status.PAID);
      h.fake.setAmount(reference, egp(100));
      PaymentTransaction payment = h.payments().sync(reference, h.context);
      assertEquals(Status.PENDING, payment.status());
      assertTrue(String.valueOf(payment.lastError()).contains("amount mismatch"));
      List<AmountMismatch> mismatches = h.events.of(AmountMismatch.class);
      assertEquals(1, mismatches.size());
      assertEquals(egp(50000), mismatches.get(0).expected());
      assertEquals(egp(100), mismatches.get(0).received());
      assertEquals(0, h.events.count(PaymentSucceeded.class));
      List<TransactionEvent> history = h.payments().history(reference, h.context);
      assertTrue(
          String.valueOf(history.get(history.size() - 1).note()).contains("amount mismatch"));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PAY-005")
  void refunds(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      PaymentTransaction payment = paidPayment(h, 10000);
      String reference = payment.reference();
      var payments = h.payments();
      PaymentRefund refund = payments.refund(reference, refundOf(3000, "r-1"), h.context);
      assertEquals("succeeded", refund.status());
      payment = find(h, reference);
      assertEquals(Status.PARTIALLY_REFUNDED, payment.status());
      assertEquals(3000, payment.refunded().minor());
      assertEquals(1, h.fake.refunds().size());
      assertEquals(3000, h.fake.refunds().get(0).amount().minor());
      PaymentRefund again = payments.refund(reference, refundOf(3000, "r-1"), h.context);
      assertEquals(refund.id(), again.id());
      assertEquals(1, h.fake.refunds().size());
      expectCode(
          "idempotency_conflict",
          () -> payments.refund(reference, refundOf(3100, "r-1"), h.context));
      expectCode(
          "refund_exceeds_paid", () -> payments.refund(reference, refundOf(7001, ""), h.context));
      expectCode(
          "invalid_request",
          () -> payments.refund(reference, RefundRequest.of(Money.of(100, "USD")), h.context));

      payments.refund(reference, refundOf(2000, ""), h.context);
      payment = find(h, reference);
      assertEquals(Status.PARTIALLY_REFUNDED, payment.status());
      assertEquals(5000, payment.refunded().minor());
      payments.refund(reference, refundOf(5000, ""), h.context);
      payment = find(h, reference);
      assertEquals(Status.REFUNDED, payment.status());
      assertEquals(0, payment.refundable().minor());
      assertEquals(3, payments.refunds(reference, h.context).size());
      assertEquals(3, h.events.count(PaymentRefunded.class));
      expectCode("invalid_state", () -> payments.refund(reference, refundOf(1, ""), h.context));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PAY-006")
  void aRefusedRefundReleasesTheReservation(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      PaymentTransaction payment = paidPayment(h, 10000);
      h.fake.failNext(EgypayException.provider("fake", 400, "refund_rejected", "rejected"));
      expectCode(
          "provider",
          () -> h.payments().refund(payment.reference(), refundOf(10000, ""), h.context));
      List<PaymentRefund> refunds = h.payments().refunds(payment.reference(), h.context);
      assertEquals(1, refunds.size());
      assertEquals("failed", refunds.get(0).status());
      h.payments().refund(payment.reference(), refundOf(10000, ""), h.context);
      assertEquals(Status.REFUNDED, find(h, payment.reference()).status());
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PAY-007")
  void statusMachineOperations(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      var payments = h.payments();
      String pending = h.checkout(1000).payment().reference();
      expectCode("invalid_state", () -> payments.voidPayment(pending, h.context));
      expectCode("invalid_state", () -> payments.capture(pending, null, h.context));
      PaymentTransaction cancelled = payments.cancel(pending, h.context);
      assertEquals(Status.CANCELLED, cancelled.status());
      assertNotNull(cancelled.cancelledAt());

      String authorized = h.checkout(2000).payment().reference();
      h.fake.setStatus(authorized, Status.AUTHORIZED);
      payments.sync(authorized, h.context);
      PaymentTransaction captured = payments.capture(authorized, null, h.context);
      assertEquals(Status.PAID, captured.status());
      PaymentTransaction voided = payments.voidPayment(authorized, h.context);
      assertEquals(Status.VOIDED, voided.status());
      assertEquals(List.of(authorized), h.fake.voids());

      String manual = h.checkout(3000).payment().reference();
      PaymentTransaction marked =
          payments.mark(manual, Status.PAID, "paid at the branch", h.context);
      assertEquals(Status.PAID, marked.status());
      List<TransactionEvent> history = payments.history(manual, h.context);
      TransactionEvent last = history.get(history.size() - 1);
      assertEquals("paid at the branch", last.note());
      assertEquals("manual", last.source());
      expectCode("invalid_state", () -> payments.mark(manual, Status.PENDING, "back", h.context));
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PAY-008")
  void reconcileStaleOpenPayments(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      String first = h.checkout(1000).payment().reference();
      String second = h.checkout(2000).payment().reference();
      h.fake.setStatus(first, Status.PAID);
      h.fake.setStatus(second, Status.EXPIRED);
      var report = h.payments().reconcile(15 * 60_000L, 100, h.context);
      assertEquals(0, report.checked());
      h.clock.advance(java.time.Duration.ofMinutes(20));
      report = h.payments().reconcile(15 * 60_000L, 100, h.context);
      assertEquals(2, report.checked());
      assertEquals(2, report.changed());
      assertEquals(Status.PAID, find(h, first).status());
      assertEquals(Status.EXPIRED, find(h, second).status());
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PAY-009")
  void anAmbiguousRefundKeepsTheReservation(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      PaymentTransaction payment = paidPayment(h, 10000);
      h.fake.failNext(EgypayException.timedOut("fake"));
      expectCode(
          "http",
          () -> h.payments().refund(payment.reference(), refundOf(10000, "r-timeout"), h.context));
      List<PaymentRefund> refunds = h.payments().refunds(payment.reference(), h.context);
      assertEquals(1, refunds.size());
      assertEquals("pending", refunds.get(0).status());
      expectCode(
          "refund_exceeds_paid",
          () -> h.payments().refund(payment.reference(), refundOf(100, ""), h.context));
      PaymentRefund refund =
          h.payments().completeRefund("r-timeout", OperationStatus.SUCCEEDED, null, h.context);
      assertEquals("succeeded", refund.status());
      assertEquals(Status.REFUNDED, find(h, payment.reference()).status());
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PAY-010")
  void aRefundIsCountedOnce(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      PaymentTransaction payment = paidPayment(h, 10000);
      h.fake.failNext(EgypayException.timedOut("fake"));
      expectCode(
          "http",
          () -> h.payments().refund(payment.reference(), refundOf(3000, "r-late"), h.context));
      // The provider did refund it.
      h.fake.recordRefund(payment.reference(), egp(3000));
      PaymentTransaction synced = h.payments().sync(payment.reference(), h.context);
      assertEquals(Status.PARTIALLY_REFUNDED, synced.status());
      assertEquals(3000, synced.refunded().minor());
      h.payments().completeRefund("r-late", OperationStatus.SUCCEEDED, null, h.context);
      PaymentTransaction p = find(h, payment.reference());
      assertEquals(Status.PARTIALLY_REFUNDED, p.status());
      assertEquals(3000, p.refunded().minor());
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  @Scenario("S-PAY-011")
  void noProviderCallsInsideTransactions(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      Ctx ctx = h.egypay.bind(h.context);
      expectCode(
          "framework",
          () ->
              Store.transaction(
                  ctx, () -> h.payments().checkout("fake", CheckoutRequest.of(egp(10000)), ctx)));
      assertEquals(0, h.fake.checkouts().size());
      h.checkout(10000);
      assertEquals(1, h.fake.checkouts().size());
    }
  }

  @ParameterizedTest(name = "{0}")
  @MethodSource(Helpers.ENGINES)
  void eventsWaitForTheCallersTransaction(Engine engine) {
    try (Harness h = Helpers.harness(engine)) {
      String rolledBack = h.checkout(1000).payment().reference();
      Ctx ctx = h.egypay.bind(h.context);
      boolean[] early = {false};
      RuntimeException error =
          EgypayTest.rejection(
              () ->
                  Store.run(
                      ctx,
                      () -> {
                        h.payments().mark(rolledBack, Status.PAID, "at the branch", ctx);
                        if (h.events.count(PaymentSucceeded.class) != 0) {
                          early[0] = true;
                        }
                        throw new IllegalStateException("roll back");
                      }));
      assertFalse(early[0]);
      assertNotNull(error);
      assertEquals(0, h.events.count(PaymentSucceeded.class));
      assertEquals(Status.PENDING, find(h, rolledBack).status());
      String committed = h.checkout(1000).payment().reference();
      Store.run(ctx, () -> h.payments().mark(committed, Status.PAID, "at the branch", ctx));
      assertEquals(1, h.events.count(PaymentSucceeded.class));
      List<OutboxEntry> rows = h.outboxRows();
      assertEquals(1, rows.size());
      assertEquals("delivered", rows.get(0).status());
    }
  }
}
