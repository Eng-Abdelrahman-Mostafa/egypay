package io.github.engabdelrahmanmostafa.egypay.store;

import io.github.engabdelrahmanmostafa.egypay.gateway.WebhookEvent;
import java.time.Instant;

/** A verified webhook egypay received (a payment_webhook_receipts row). */
public record WebhookReceipt(
    long id,
    String tenantId,
    String provider,
    String eventKey,
    String status,
    String reference,
    long attempts,
    String event,
    String lastError,
    Instant processedAt,
    Instant createdAt,
    Instant updatedAt,
    Instant claimedAt,
    String format) {

  /** The stored event, decoded. */
  public WebhookEvent webhookEvent() {
    return Store.receiptEvent(this);
  }
}
