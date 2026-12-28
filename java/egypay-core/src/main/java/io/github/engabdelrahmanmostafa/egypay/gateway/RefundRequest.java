package io.github.engabdelrahmanmostafa.egypay.gateway;

/**
 * A refund (or void, or capture) request. {@code refundReference} is the refund's idempotency key,
 * unique per payment.
 */
public record RefundRequest(Money amount, String reason, String refundReference) {

  /** A refund of an amount with a fresh {@code ref_} reference. */
  public static RefundRequest of(Money amount) {
    return new RefundRequest(amount, null, "ref_" + CheckoutRequest.randomToken(24));
  }
}
