package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.gateway.Checkout;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.routing.Route.SkippedGateway;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentIntent;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentTransaction;
import java.util.List;

/**
 * A checkout's outcome: the stored payment and what the frontend does next. replayed is true when
 * an idempotency key returned an earlier checkout; intent is the intent the payment is an attempt
 * of (routed checkouts and the picker); skipped the gateways a routed checkout passed over.
 */
public record StartedPayment(
    PaymentTransaction payment,
    Checkout checkout,
    boolean replayed,
    PaymentIntent intent,
    List<SkippedGateway> skipped) {

  public StartedPayment(PaymentTransaction payment, Checkout checkout) {
    this(payment, checkout, false, null, List.of());
  }

  /** What a frontend needs to continue the checkout. */
  public Json.Obj frontend() {
    return checkout.frontend();
  }

  /** The started payment with its intent (and the gateways passed over). */
  public StartedPayment withIntent(PaymentIntent i, List<SkippedGateway> s) {
    return new StartedPayment(payment, checkout, replayed, i, List.copyOf(s));
  }

  /** The started payment with its intent. */
  public StartedPayment withIntent(PaymentIntent i) {
    return withIntent(i, skipped);
  }

  /** The started payment of a stored payment and its action. */
  static StartedPayment from(
      PaymentTransaction payment,
      io.github.engabdelrahmanmostafa.egypay.gateway.Action action,
      boolean replayed) {
    return new StartedPayment(
        payment,
        new Checkout(
            payment.provider(),
            payment.reference(),
            payment.providerReference(),
            payment.status(),
            action,
            payment.amount(),
            payment.rawRequest(),
            payment.rawResponse()),
        replayed,
        null,
        List.of());
  }
}
