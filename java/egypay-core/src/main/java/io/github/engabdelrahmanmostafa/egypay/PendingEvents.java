package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentRefund;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentTransaction;
import io.github.engabdelrahmanmostafa.egypay.store.Source;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/** Events collected for one delivery. */
final class PendingEvents {
  final List<EgypayEvent> events = new ArrayList<>();

  void push(EgypayEvent event) {
    events.add(event);
  }

  /** The events of a status change (and the change itself when the status moved). */
  void statusChanged(
      PaymentTransaction payment,
      Status from,
      Source source,
      Money refunded,
      PaymentRefund refund) {
    switch (payment.status()) {
      case PAID -> events.add(new EgypayEvent.PaymentSucceeded(payment));
      case AUTHORIZED -> events.add(new EgypayEvent.PaymentAuthorized(payment));
      case FAILED -> events.add(new EgypayEvent.PaymentFailed(payment));
      case EXPIRED -> events.add(new EgypayEvent.PaymentExpired(payment));
      case CANCELLED -> events.add(new EgypayEvent.PaymentCancelled(payment));
      case VOIDED -> events.add(new EgypayEvent.PaymentVoided(payment));
      case REFUNDED, PARTIALLY_REFUNDED ->
          events.add(new EgypayEvent.PaymentRefunded(payment, refunded, refund));
      default -> {}
    }
    if (from == payment.status()) {
      return;
    }
    events.add(new EgypayEvent.PaymentStatusChanged(payment, from, payment.status(), source));
  }

  /** Send every event; the first listener error (every event is tried). */
  Throwable dispatch(Ctx ctx, BiConsumer<Ctx, EgypayEvent> send, Consumer<Throwable> log) {
    Throwable first = null;
    for (EgypayEvent event : events) {
      try {
        send.accept(ctx, event);
      } catch (RuntimeException e) {
        log.accept(e);
        if (first == null) {
          first = e;
        }
      }
    }
    return first;
  }

  /** A listener's error as an egypay error (egypay errors pass through). */
  static EgypayException listenerError(Throwable error) {
    if (error == null) {
      return null;
    }
    if (error instanceof EgypayException e) {
      return e;
    }
    return EgypayException.framework("an event listener failed: " + error.getMessage(), error);
  }
}
