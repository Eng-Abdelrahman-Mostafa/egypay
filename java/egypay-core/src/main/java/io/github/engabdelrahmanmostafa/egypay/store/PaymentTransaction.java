package io.github.engabdelrahmanmostafa.egypay.store;

import io.github.engabdelrahmanmostafa.egypay.gateway.Action;
import io.github.engabdelrahmanmostafa.egypay.gateway.Checkout;
import io.github.engabdelrahmanmostafa.egypay.gateway.Method;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.gateway.PaymentRef;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import java.time.Instant;

/**
 * A stored payment (a payment_transactions row). JSON columns are {@link Json} values ({@code
 * Json.NULL} when empty); timestamps are instants or null.
 */
public record PaymentTransaction(
    long id,
    String tenantId,
    String provider,
    String driver,
    String reference,
    String providerReference,
    String transactionId,
    String idempotencyKey,
    Money amount,
    Money refunded,
    Status status,
    String rawStatus,
    Method method,
    String description,
    Action action,
    Json customer,
    Json.Obj metadata,
    Json rawRequest,
    Json rawResponse,
    String lastError,
    Instant authorizedAt,
    Instant paidAt,
    Instant failedAt,
    Instant refundedAt,
    Instant voidedAt,
    Instant expiredAt,
    Instant cancelledAt,
    Instant createdAt,
    Instant updatedAt,
    Long intentId,
    String collector,
    String beneficiaryId,
    String mirrorOf,
    boolean needsReview,
    String reviewReason,
    Money paid,
    Money baseAmount,
    Long fxQuoteId,
    String routingRule,
    Money settled,
    String payerCountry,
    Money customerPaid,
    Instant completionRequestedAt,
    String fingerprint) {

  /** The payment with another status (an event describing an earlier change). */
  public PaymentTransaction withStatus(Status status) {
    return new PaymentTransaction(
        id,
        tenantId,
        provider,
        driver,
        reference,
        providerReference,
        transactionId,
        idempotencyKey,
        amount,
        refunded,
        status,
        rawStatus,
        method,
        description,
        action,
        customer,
        metadata,
        rawRequest,
        rawResponse,
        lastError,
        authorizedAt,
        paidAt,
        failedAt,
        refundedAt,
        voidedAt,
        expiredAt,
        cancelledAt,
        createdAt,
        updatedAt,
        intentId,
        collector,
        beneficiaryId,
        mirrorOf,
        needsReview,
        reviewReason,
        paid,
        baseAmount,
        fxQuoteId,
        routingRule,
        settled,
        payerCountry,
        customerPaid,
        completionRequestedAt,
        fingerprint);
  }

  /** Whether the row mirrors a payment the central application collected. */
  public boolean isMirror() {
    return !collector.isEmpty();
  }

  /** The row's owner ("" for central). */
  public String owner() {
    return tenantId;
  }

  /** What can still be refunded (amount minus refunded, never negative). */
  public Money refundable() {
    long left = amount.minor() - refunded.minor();
    return new Money(Math.max(left, 0), amount.currency());
  }

  /** What a driver needs to act on the payment. */
  public PaymentRef paymentRef() {
    String saveCardFor = null;
    if (metadata.get("egypay_save_card") instanceof Json.Bool b
        && b.value()
        && customer instanceof Json.Obj c
        && c.get("id") instanceof Json.Str id
        && !id.value().isEmpty()) {
      saveCardFor = id.value();
    }
    return new PaymentRef(reference, providerReference, transactionId, amount, saveCardFor);
  }

  /** The payment as a frontend may see it. */
  public Json.Obj frontend() {
    String link = null;
    Json actionJson = Json.NULL;
    if (action != null) {
      link = action.link();
      actionJson = Json.of(action);
    }
    Json.Obj out = Json.obj();
    out.put("reference", reference);
    out.put("provider", provider);
    out.put("status", status.wire());
    out.put("amount", amount.decimal());
    out.put("amount_minor", Checkout.jsonSafeInteger(amount.minor()));
    out.put("refunded_minor", Checkout.jsonSafeInteger(refunded.minor()));
    out.put("currency", amount.currency());
    out.put("link", link);
    out.put("action", actionJson);
    out.put("paid_at", paidAt == null ? null : Store.rfc3339Nano(paidAt));
    out.put("needs_review", needsReview);
    return out;
  }
}
