package io.github.engabdelrahmanmostafa.egypay.store;

import io.github.engabdelrahmanmostafa.egypay.json.Json;
import java.time.Instant;

/** An event waiting to be delivered after its transaction committed (a payment_outbox row). */
public record OutboxEntry(
    long id,
    String tenantId,
    long paymentTransactionId,
    String kind,
    String dedupeKey,
    String payload,
    String status,
    long attempts,
    String lastError,
    Instant claimedAt,
    Instant deliveredAt,
    Instant createdAt,
    Instant updatedAt) {

  /** The payload decoded (an empty object when it isn't one). */
  public Json.Obj payloadValue() {
    return Store.decodeStored(payload) instanceof Json.Obj o ? o : Json.obj();
  }
}
