package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.store.OutboxEntry;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentRefund;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentTransaction;
import io.github.engabdelrahmanmostafa.egypay.store.Source;
import io.github.engabdelrahmanmostafa.egypay.store.Store;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The transactional outbox: events are written in the transaction that changed the payment and
 * delivered once it committed; a failed delivery is retried by {@link #deliverOutbox} (call it from
 * a scheduler, or run the reconcile command).
 */
public final class Outbox {
  private Outbox() {}

  /** An outbox row claimed this long ago by a worker that never finished is claimed again. */
  static final long STALE_SECONDS = 300;

  /** An outbox row that failed this many deliveries stops being retried. */
  static final long MAX_ATTEMPTS = 25;

  /** How many rows a delivery run tried and delivered. */
  public record Delivery(long tried, long delivered) {}

  /** The outbox rows a transaction wrote, to deliver once it committed. */
  static final class Rows {
    final List<Long> ids = new ArrayList<>();

    void write(
        Ctx ctx, PaymentTransaction payment, String kind, String dedupeKey, Json.Obj payload) {
      Long id = Store.insertOutbox(ctx, payment.tenantId(), payment.id(), kind, dedupeKey, payload);
      if (id != null) {
        ids.add(id);
      }
    }

    void statusChanged(
        Ctx ctx,
        PaymentTransaction payment,
        Status from,
        Source source,
        Money refunded,
        String refundReference,
        long history) {
      write(
          ctx,
          payment,
          "status_changed",
          "change:" + history,
          Json.obj(
              "from", from.wire(),
              "to", payment.status().wire(),
              "source", source.wire(),
              "refunded_minor", refunded == null ? Json.NULL : Json.num(refunded.minor()),
              "refund_reference", refundReference == null ? Json.NULL : Json.str(refundReference)));
      mirror(ctx, payment, history);
    }

    void mirror(Ctx ctx, PaymentTransaction payment, long history) {
      if (payment.beneficiaryId() == null
          || payment.beneficiaryId().isEmpty()
          || payment.isMirror()) {
        return;
      }
      write(
          ctx,
          payment,
          "mirror",
          "mirror:" + history,
          Json.obj("beneficiary_id", payment.beneficiaryId()));
    }

    void mismatch(Ctx ctx, PaymentTransaction payment, Update u, long history) {
      write(
          ctx,
          payment,
          "amount_mismatch",
          "mismatch:" + history,
          Json.obj(
              "received_minor",
              u.amount == null ? Json.NULL : Json.num(u.amount.minor()),
              "received_currency",
              u.amount == null ? Json.NULL : Json.str(u.amount.currency()),
              "reported_status",
              u.status.wire(),
              "source",
              u.source.wire()));
    }

    void review(Ctx ctx, PaymentTransaction payment, String reason, long history) {
      write(ctx, payment, "needs_review", "review:" + history, Json.obj("reason", reason));
    }
  }

  /**
   * Deliver the rows a committed transaction wrote; a failed delivery stays pending for
   * deliverOutbox. Inside a caller's transaction the rows are delivered once it commits (and never
   * when it rolls back, which removes them).
   */
  static void deliver(Payments p, Ctx ctx, String owner, Rows o) {
    if (o.ids.isEmpty()) {
      return;
    }
    Ctx sctx = p.in(ctx, owner);
    if (Store.inTransaction(sctx)) {
      try {
        Store.db(sctx).afterCommit(() -> deliverNow(p, ctx, owner, o));
      } catch (RuntimeException e) {
        p.egypay()
            .log()
            .error(
                "egypay could not defer an outbox delivery",
                Map.of("owner", owner, "error", String.valueOf(e.getMessage())));
      }
      return;
    }
    deliverNow(p, ctx, owner, o);
  }

  private static void deliverNow(Payments p, Ctx ctx, String owner, Rows o) {
    for (long id : o.ids) {
      try {
        deliverOne(p, ctx, owner, id);
      } catch (RuntimeException e) {
        p.egypay()
            .log()
            .error(
                "egypay could not deliver an outbox row",
                Map.of(
                    "owner",
                    owner,
                    "outbox",
                    Long.toString(id),
                    "error",
                    String.valueOf(e.getMessage())));
      }
    }
  }

  private static boolean deliverOne(Payments p, Ctx ctx, String owner, long id) {
    Ctx sctx = p.in(ctx, owner);
    OutboxEntry entry = Store.claimOutbox(sctx, id, STALE_SECONDS);
    if (entry == null) {
      return false;
    }
    RuntimeException deliveryError = null;
    try {
      dispatchEntry(p, ctx, entry);
    } catch (RuntimeException e) {
      deliveryError = e;
    }
    Store.finishOutbox(
        sctx,
        id,
        deliveryError == null ? null : String.valueOf(deliveryError.getMessage()),
        MAX_ATTEMPTS);
    if (deliveryError != null) {
      p.egypay()
          .log()
          .warn(
              "egypay outbox delivery failed; it will be retried",
              Map.of(
                  "outbox", Long.toString(id),
                  "kind", entry.kind(),
                  "error", String.valueOf(deliveryError.getMessage())));
    }
    return deliveryError == null;
  }

  private static String payloadText(Json.Obj payload, String key) {
    return payload.get(key) instanceof Json.Str s ? s.value() : null;
  }

  private static Long payloadInt(Json.Obj payload, String key) {
    if (payload.get(key) instanceof Json.Num n) {
      return n.asLong().orElse(null);
    }
    return null;
  }

  private static Status statusOr(String text, Status fallback) {
    if (text == null) {
      return fallback;
    }
    try {
      return Status.parse(text);
    } catch (RuntimeException e) {
      return fallback;
    }
  }

  private static Source sourceOr(String text, Source fallback) {
    if (text == null) {
      return fallback;
    }
    Source s = Source.parse(text);
    return s == null ? fallback : s;
  }

  private static void dispatchEntry(Payments p, Ctx ctx, OutboxEntry entry) {
    String owner = entry.tenantId();
    Ctx sctx = p.in(ctx, owner);
    Json.Obj payload = entry.payloadValue();
    PaymentTransaction payment = Store.findId(sctx, entry.paymentTransactionId());
    if (payment == null) {
      throw EgypayException.notFound("payment #" + entry.paymentTransactionId());
    }
    PendingEvents events = new PendingEvents();
    switch (entry.kind()) {
      case "status_changed" -> {
        Status from = statusOr(payloadText(payload, "from"), payment.status());
        // The event describes this change, even if the payment moved on since.
        payment = payment.withStatus(statusOr(payloadText(payload, "to"), payment.status()));
        Source source = sourceOr(payloadText(payload, "source"), Source.MANUAL);
        Long minor = payloadInt(payload, "refunded_minor");
        Money refunded = minor == null ? null : new Money(minor, payment.amount().currency());
        PaymentRefund refund = null;
        String reference = payloadText(payload, "refund_reference");
        if (reference != null) {
          refund = Store.findRefund(sctx, entry.tenantId(), reference);
        }
        events.statusChanged(payment, from, source, refunded, refund);
      }
      case "amount_mismatch" -> {
        Money received = null;
        Long minor = payloadInt(payload, "received_minor");
        String code = payloadText(payload, "received_currency");
        if (minor != null && code != null) {
          received = new Money(minor, Money.parseCurrency(code));
        }
        Status reported = statusOr(payloadText(payload, "reported_status"), Status.PENDING);
        Source source = sourceOr(payloadText(payload, "source"), Source.WEBHOOK);
        events.push(
            new EgypayEvent.AmountMismatch(payment, payment.amount(), received, reported, source));
      }
      case "needs_review" -> {
        String reason = payloadText(payload, "reason");
        events.push(new EgypayEvent.PaymentNeedsReview(payment, reason == null ? "" : reason));
      }
      case "mirror" -> {
        syncMirror(p, ctx, payment);
        return;
      }
      default -> {
        p.egypay().log().warn("egypay skipped an unknown outbox row", Map.of("kind", entry.kind()));
        return;
      }
    }
    Egypay e = p.egypay();
    EgypayException error =
        PendingEvents.listenerError(
            events.dispatch(
                Tenancy.withTenant(ctx, owner),
                (c, event) -> e.dispatch(event, c),
                err ->
                    e.log()
                        .error(
                            "an egypay event listener failed",
                            Map.of("error", String.valueOf(err.getMessage())))));
    if (error != null) {
      throw error;
    }
  }

  /**
   * Copy a payment the central application collected on a tenant's behalf into the tenant's records
   * (the tenant sees it, and its events, as its own).
   */
  private static void syncMirror(Payments p, Ctx ctx, PaymentTransaction central) {
    if (central.beneficiaryId() == null || central.beneficiaryId().isEmpty()) {
      return;
    }
    String tenant = central.beneficiaryId();
    Ctx tctx = p.in(ctx, tenant);
    PaymentTransaction mirror = Store.findMirror(tctx, tenant, central.reference());
    if (mirror == null) {
      Store.insertMirror(tctx, tenant, central);
      mirror = Store.findMirror(tctx, tenant, central.reference());
      if (mirror == null) {
        throw EgypayException.notFound("mirror of `" + central.reference() + "`");
      }
    }
    Update u = new Update(central.status(), Source.MIRROR);
    u.refunded = central.refunded();
    u.transactionId = central.transactionId();
    u.providerReference = central.providerReference();
    u.method = central.method();
    u.note = "collected by the central application as " + central.reference();
    p.apply(ctx, tenant, mirror.id(), u);
  }

  /**
   * Deliver the service owner's events whose delivery failed (rows last touched more than
   * olderThanMs ago, at most limit); how many rows it tried and delivered.
   */
  static Delivery deliverOutbox(Payments p, Ctx ctx, long olderThanMs, int limit) {
    String owner = p.owner(ctx);
    Ctx sctx = p.in(ctx, owner);
    Instant before = Store.now(sctx).minusMillis(olderThanMs);
    List<OutboxEntry> rows = Store.pendingOutbox(sctx, owner, before, limit);
    long delivered = 0;
    for (OutboxEntry row : rows) {
      try {
        if (deliverOne(p, ctx, owner, row.id())) {
          delivered++;
        }
      } catch (RuntimeException e) {
        // counted as not delivered
      }
    }
    return new Delivery(rows.size(), delivered);
  }
}
