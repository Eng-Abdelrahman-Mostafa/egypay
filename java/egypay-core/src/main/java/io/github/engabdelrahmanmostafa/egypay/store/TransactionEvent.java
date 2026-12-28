package io.github.engabdelrahmanmostafa.egypay.store;

import java.time.Instant;

/** One row of a payment's history (a payment_transaction_events row). */
public record TransactionEvent(
    long id,
    String tenantId,
    long paymentTransactionId,
    String fromStatus,
    String toStatus,
    String source,
    String rawStatus,
    String note,
    String payload,
    Instant createdAt) {}
