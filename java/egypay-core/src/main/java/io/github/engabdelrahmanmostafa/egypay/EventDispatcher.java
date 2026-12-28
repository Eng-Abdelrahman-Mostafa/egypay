package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;

/**
 * Receives egypay's events. dispatch runs every listener for the event; a thrown exception makes
 * the outbox deliver a payment event again later. Payment events are dispatched after the
 * transaction that changed the payment committed, never inside it.
 */
@FunctionalInterface
public interface EventDispatcher {
  void dispatch(EgypayEvent event, Ctx ctx);
}
