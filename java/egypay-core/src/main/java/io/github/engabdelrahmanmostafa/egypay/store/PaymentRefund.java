package io.github.engabdelrahmanmostafa.egypay.store;

import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import java.time.Instant;

/** A refund of a payment (a payment_refunds row). */
public record PaymentRefund(
    long id,
    long paymentTransactionId,
    String tenantId,
    String refundReference,
    String idempotencyKey,
    long amountMinor,
    String currency,
    String status,
    String reason,
    String providerId,
    String raw,
    String lastError,
    Instant createdAt,
    Instant updatedAt,
    Long baseAmountMinor) {

  /** The refund's amount. */
  public Money amount() {
    return new Money(amountMinor, Money.parseCurrency(currency));
  }
}
