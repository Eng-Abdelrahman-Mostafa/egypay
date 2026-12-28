package io.github.engabdelrahmanmostafa.egypay.store;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import io.github.engabdelrahmanmostafa.egypay.db.Database.Engine;
import io.github.engabdelrahmanmostafa.egypay.gateway.Action;
import io.github.engabdelrahmanmostafa.egypay.gateway.CardToken;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Method;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.gateway.WebhookEvent;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.migrations.Migrations;
import io.github.engabdelrahmanmostafa.egypay.testing.TestClock;
import io.github.engabdelrahmanmostafa.egypay.testing.TestDatabases;
import io.github.engabdelrahmanmostafa.egypay.testing.TestDatabases.FreshDatabase;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/** The store on every configured engine. */
class StoreTest {
  private static final Instant T0 = Instant.parse("2026-03-01T10:00:00Z");

  private interface Body {
    void run(Ctx ctx, TestClock clock);
  }

  private static void withStore(Engine engine, Body body) {
    assumeTrue(TestDatabases.configured(engine), engine + " is not configured");
    try (FreshDatabase fresh = TestDatabases.fresh(engine)) {
      Migrations.migrate(fresh.database(), Migrations.centralMigrations());
      TestClock clock = new TestClock(T0);
      body.run(clock.context(Ctx.BACKGROUND.withDatabase(fresh.database())), clock);
    }
  }

  private static NewTransaction payment(String reference) {
    return new NewTransaction("fake", "fake", reference, Money.egp(25000))
        .tenantId("7")
        .idempotencyKey("idem_" + reference)
        .fingerprint("fp")
        .method(Method.wallet("vodafone_cash"))
        .customer(Json.obj("id", "cus_1", "name", "Mona"))
        .metadata(Json.obj("egypay_save_card", true))
        .beneficiaryId("");
  }

  @ParameterizedTest
  @EnumSource(Engine.class)
  void transactionsHistoryAndRefunds(Engine engine) {
    withStore(
        engine,
        (ctx, clock) -> {
          Long id = Store.insertTransaction(ctx, payment("pay_a"));
          assertNotNull(id);
          assertNull(Store.insertTransaction(ctx, payment("pay_a")));
          PaymentTransaction p = Store.find(ctx, "7", "pay_a");
          assertEquals(id, p.id());
          assertEquals(Status.PENDING, p.status());
          assertEquals(Money.egp(25000), p.amount());
          assertEquals(Method.wallet("vodafone_cash"), p.method());
          assertEquals(T0, p.createdAt());
          assertFalse(p.needsReview());
          assertEquals("cus_1", p.paymentRef().saveCardFor());
          assertEquals(p.id(), Store.findByIdempotencyKey(ctx, "7", "idem_pay_a").id());
          assertNull(Store.find(ctx, "", "pay_a"));

          Store.run(
              ctx,
              () -> {
                PaymentTransaction locked = Store.lock(ctx, id);
                assertEquals("pay_a", locked.reference());
                assertTrue(Store.inTransaction(ctx));
              });
          assertThrows(EgypayException.class, () -> Store.lock(ctx, 999_999));

          clock.advance(Duration.ofSeconds(30));
          Action action = Action.redirect("https://fake.egypay.test/checkout/pay_a");
          Store.update(
              ctx,
              id,
              Store.values("provider_reference", "fake_pay_a", "action", Store.jsonText(action)));
          assertTrue(
              Store.updateIfStatus(
                  ctx,
                  id,
                  Status.PENDING,
                  Store.values("status", Status.PAID, "paid_at", clock.now())));
          assertFalse(
              Store.updateIfStatus(ctx, id, Status.PENDING, Store.values("status", Status.FAILED)));
          p = Store.findId(ctx, id);
          assertEquals(Status.PAID, p.status());
          assertEquals(action, p.action());
          assertEquals(T0.plusSeconds(30), p.updatedAt());
          assertEquals(
              p.id(), Store.findForProvider(ctx, "7", "fake", null, "fake_pay_a", null).id());
          Json.Obj front = p.frontend();
          assertEquals("2026-03-01T10:00:30Z", ((Json.Str) front.get("paid_at")).value());
          assertEquals("250.00", ((Json.Str) front.get("amount")).value());
          assertEquals(action.link(), ((Json.Str) front.get("link")).value());

          long e1 =
              Store.recordEvent(ctx, id, null, Status.PENDING, Source.CHECKOUT, null, null, null);
          long e2 =
              Store.recordEvent(
                  ctx,
                  id,
                  Status.PENDING,
                  Status.PAID,
                  Source.WEBHOOK,
                  "paid",
                  "ok",
                  Json.obj("a", 1));
          assertTrue(e2 > e1);
          List<TransactionEvent> history = Store.history(ctx, id);
          assertEquals(2, history.size());
          assertEquals("7", history.get(1).tenantId());
          assertEquals("{\"a\":1}", history.get(1).payload());

          PaymentRefund r = Store.insertRefund(ctx, p, "ref_1", "k1", Money.egp(1000), "asked");
          assertNotNull(r);
          assertNull(Store.insertRefund(ctx, p, "ref_1", "k2", Money.egp(1000), null));
          Store.updateRefund(ctx, r.id(), Store.values("status", "succeeded"));
          Intents.setRefundBase(ctx, r.id(), 900);
          Intents.setRefundBase(ctx, r.id(), 800);
          List<PaymentRefund> refunds = Store.refundsOf(ctx, id);
          assertEquals("succeeded", refunds.get(0).status());
          assertEquals(900L, refunds.get(0).baseAmountMinor());
          assertEquals(Money.egp(1000), refunds.get(0).amount());

          Store.flagReview(ctx, id, "amount mismatch");
          assertTrue(Store.findId(ctx, id).needsReview());

          // Stale open payments and completion claims follow the clock.
          Long open = Store.insertTransaction(ctx, payment("pay_b"));
          clock.advance(Duration.ofMinutes(10));
          List<PaymentTransaction> stale =
              Store.staleOpen(ctx, clock.now().minusSeconds(60), T0.minusSeconds(3600), 10, "7");
          assertEquals(List.of(open), stale.stream().map(PaymentTransaction::id).toList());
          assertTrue(Store.claimCompletion(ctx, open, 300));
          assertFalse(Store.claimCompletion(ctx, open, 300));
          clock.advance(Duration.ofMinutes(6));
          assertTrue(Store.claimCompletion(ctx, open, 300));

          Store.removeByIdempotencyKey(ctx, "7", "idem_pay_b");
          assertNull(Store.findId(ctx, open));

          Store.insertMirror(ctx, "9", p);
          Store.insertMirror(ctx, "9", p);
          PaymentTransaction mirror = Store.findMirror(ctx, "9", "pay_a");
          assertTrue(mirror.isMirror());
          assertEquals("pay_a", mirror.mirrorOf());
        });
  }

  @ParameterizedTest
  @EnumSource(Engine.class)
  void receiptsAndOutbox(Engine engine) {
    withStore(
        engine,
        (ctx, clock) -> {
          WebhookEvent event =
              new WebhookEvent("fake", Status.PAID, "paid", "evt_" + "é".repeat(200))
                  .reference("pay_a")
                  .amount(Money.egp(25000))
                  .method(Method.CARD)
                  .signedAt(1767225600L)
                  .card(new CardToken("tok_pay_a").lastFour("4242").brand("visa"))
                  .raw(Json.obj("status", "paid"));
          assertTrue(Store.insertReceipt(ctx, "", "fake", event, "json"));
          assertFalse(Store.insertReceipt(ctx, "", "fake", event, "json"));
          WebhookReceipt r = Store.findReceipt(ctx, "", "fake", event.eventKey());
          assertNotNull(r);
          assertEquals(191, r.eventKey().codePointCount(0, r.eventKey().length()));
          WebhookEvent back = r.webhookEvent();
          assertEquals(
              JsonCodec.encode(event.copy().eventKey(r.eventKey())),
              JsonCodec.encode(back.eventKey(r.eventKey())));

          clock.advance(Duration.ofMinutes(1));
          assertEquals(1, Store.retryableReceipts(ctx, "", clock.now(), 10, 5).size());
          assertTrue(Store.claimReceipt(ctx, r.id(), 60));
          assertFalse(Store.claimReceipt(ctx, r.id(), 60));
          Store.markReceipt(ctx, r.id(), "processed", "pay_a", null);
          r = Store.findReceiptId(ctx, r.id());
          assertEquals(1, r.attempts());
          assertEquals("processed", r.status());
          assertEquals(clock.now(), r.processedAt());

          Long o = Store.insertOutbox(ctx, "", 1, "payment.paid", "pay_a:paid", Json.obj("x", 1));
          assertNotNull(o);
          assertNull(
              Store.insertOutbox(ctx, "", 1, "payment.paid", "pay_a:paid", Json.obj("x", 2)));
          OutboxEntry claimed = Store.claimOutbox(ctx, o, 60);
          assertNotNull(claimed);
          long x =
              claimed.payloadValue().get("x") instanceof Json.Num n ? n.asLong().orElse(0L) : 0L;
          assertEquals(1L, x);
          assertNull(Store.claimOutbox(ctx, o, 60));
          Store.finishOutbox(ctx, o, "boom", 2);
          assertEquals("pending", Store.outboxFor(ctx, 1).get(0).status());
          clock.advance(Duration.ofMinutes(1));
          assertEquals(1, Store.pendingOutbox(ctx, null, clock.now(), 10).size());
          assertNotNull(Store.claimOutbox(ctx, o, 60));
          Store.finishOutbox(ctx, o, "boom again", 2);
          OutboxEntry done = Store.outboxFor(ctx, 1).get(0);
          assertEquals("failed", done.status());
          assertEquals(2, done.attempts());
        });
  }

  @ParameterizedTest
  @EnumSource(Engine.class)
  void intentsAndQuotes(Engine engine) {
    withStore(
        engine,
        (ctx, clock) -> {
          PaymentIntent i =
              Intents.insertIntent(
                  ctx,
                  new NewIntent("pi_1", Money.egp(5000))
                      .idempotencyKey("ik")
                      .template(Json.obj("reference", "pi_1")));
          assertNotNull(i);
          assertTrue(i.isOpen());
          assertNull(Intents.insertIntent(ctx, new NewIntent("pi_1", Money.egp(5000))));
          assertEquals(i.id(), Intents.findIntentByKey(ctx, "", "ik").id());
          assertEquals("{\"reference\":\"pi_1\"}", i.template());

          Long attempt =
              Store.insertTransaction(ctx, payment("pay_i").tenantId("").intentId(i.id()));
          assertEquals(
              List.of(attempt),
              Intents.intentAttempts(ctx, i.id()).stream().map(PaymentTransaction::id).toList());
          assertTrue(Intents.claimIntentPaid(ctx, i.id(), attempt));
          assertFalse(Intents.claimIntentPaid(ctx, i.id(), 42));
          PaymentIntent paid = Intents.findIntentId(ctx, i.id());
          assertEquals("paid", paid.status());
          assertEquals(attempt, paid.paidTransactionId());

          PaymentIntent planned = Intents.storePlan(ctx, i.id(), "{\"plan\":1}", "h1", "EG", "{}");
          assertEquals("{\"plan\":1}", planned.routingDecision());
          planned = Intents.storePlan(ctx, i.id(), "{\"plan\":2}", "h2", "EG", "{}");
          assertEquals("h1", planned.rulesHash());

          Instant expires = T0.plusSeconds(900);
          Quote q =
              new Quote(
                  0,
                  "",
                  "fxq_1",
                  i.id(),
                  1,
                  5000,
                  "EGP",
                  "USD",
                  "0.02",
                  "1",
                  "2026-03-01",
                  "fixed",
                  "half_even",
                  0,
                  expires);
          Quote stored = Intents.insertQuote(ctx, q);
          assertEquals(expires, stored.expiresAt());
          assertEquals(stored.id(), Intents.insertQuote(ctx, q).id());
          assertEquals(stored.id(), Intents.latestQuote(ctx, "", i.id(), "USD").id());
          Store.run(ctx, () -> assertEquals("pi_1", Intents.lockIntent(ctx, i.id()).reference()));
        });
  }
}
