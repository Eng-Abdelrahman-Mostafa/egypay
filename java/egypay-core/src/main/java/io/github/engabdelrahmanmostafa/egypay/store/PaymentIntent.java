package io.github.engabdelrahmanmostafa.egypay.store;

import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import java.time.Instant;

/**
 * What is to be paid, before a gateway is chosen (a payment_intents row). Every gateway attempt is
 * a payment transaction with this intent's id.
 *
 * @param reference the intent's reference (pi_..., unguessable)
 * @param status open, paid or cancelled
 * @param beneficiaryId the tenant a central intent collects for ("" otherwise)
 * @param rulesHash the hash of the routing rules its decision was taken with (null: no rules)
 * @param country the resolved customer country
 * @param template the checkout request every attempt starts from (JSON)
 * @param routingDecision the stored routing plan (JSON), null until rules decided it
 * @param context the redacted routing context (JSON)
 */
public record PaymentIntent(
    long id,
    String tenantId,
    String reference,
    String idempotencyKey,
    Money amount,
    String status,
    String description,
    Json customer,
    Json items,
    Json.Obj metadata,
    String beneficiaryId,
    Long paidTransactionId,
    Instant paidAt,
    Instant createdAt,
    Instant updatedAt,
    String rulesHash,
    String country,
    String template,
    String routingDecision,
    String context,
    String fingerprint) {

  /** Whether more attempts may start (not paid, not cancelled). */
  public boolean isOpen() {
    return status.equals("open");
  }

  /** The JSON a frontend reads. */
  public Json.Obj frontend() {
    return Json.obj(
        "reference", reference,
        "status", status,
        "amount", amount.decimal(),
        "amount_minor", amount.minor(),
        "currency", amount.currency());
  }
}
