package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.db.Row;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonEncodable;
import io.github.engabdelrahmanmostafa.egypay.store.Store;
import java.time.Instant;

/** A stored payout (a payment_payouts row). The destination (encrypted) is never serialized. */
public record Payout(
    long id,
    String tenantId,
    String provider,
    String reference,
    String idempotencyKey,
    long amountMinor,
    String currency,
    String method,
    String destination,
    String destinationHint,
    String status,
    String providerReference,
    String raw,
    String lastError,
    Instant completedAt,
    Instant createdAt,
    Instant updatedAt)
    implements JsonEncodable {

  static Payout of(Row row) {
    return new Payout(
        row.longValue("id"),
        row.text("tenant_id", ""),
        row.text("provider", ""),
        row.text("reference", ""),
        row.text("idempotency_key", ""),
        row.longValue("amount_minor"),
        row.text("currency", ""),
        row.text("method", ""),
        row.text("destination", ""),
        row.text("destination_hint"),
        row.text("status", ""),
        row.text("provider_reference"),
        row.text("raw"),
        row.text("last_error"),
        row.instant("completed_at"),
        row.instant("created_at"),
        row.instant("updated_at"));
  }

  /** The payout's amount. */
  public Money amount() {
    return new Money(amountMinor, Money.parseCurrency(currency));
  }

  /** The payout's status. */
  public PayoutGateway.Status payoutStatus() {
    return PayoutGateway.Status.parse(status);
  }

  private static Json at(Instant i) {
    return i == null ? Json.NULL : Json.str(Store.rfc3339Nano(i));
  }

  private static Json text(String s) {
    return s == null ? Json.NULL : Json.str(s);
  }

  /** The payout as JSON (no destination). */
  @Override
  public Json toJson() {
    return Json.obj(
        "id", id,
        "tenant_id", tenantId,
        "provider", provider,
        "reference", reference,
        "idempotency_key", idempotencyKey,
        "amount_minor", amountMinor,
        "currency", currency,
        "method", method,
        "destination_hint", text(destinationHint),
        "status", status,
        "provider_reference", text(providerReference),
        "raw", text(raw),
        "last_error", text(lastError),
        "completed_at", at(completedAt),
        "created_at", at(createdAt),
        "updated_at", at(updatedAt));
  }

  @Override
  public String toString() {
    return "Payout{reference: " + reference + ", status: " + status + ", destination: [redacted]}";
  }
}
