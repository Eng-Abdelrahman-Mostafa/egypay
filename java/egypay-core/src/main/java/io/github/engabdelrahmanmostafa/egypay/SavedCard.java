package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.db.Row;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonEncodable;
import io.github.engabdelrahmanmostafa.egypay.store.Store;
import java.time.Instant;

/**
 * A card saved for a customer (a payment_saved_cards row). The token (encrypted) is never
 * serialized.
 */
public record SavedCard(
    long id,
    String tenantId,
    String provider,
    String customer,
    String reference,
    String status,
    String token,
    String tokenHash,
    String lastFour,
    String brand,
    Long expiryMonth,
    Long expiryYear,
    boolean isDefault,
    Instant createdAt,
    Instant updatedAt,
    String providerCustomer,
    String kind)
    implements JsonEncodable {

  static SavedCard of(Row row) {
    String kind = row.text("kind");
    return new SavedCard(
        row.longValue("id"),
        row.text("tenant_id", ""),
        row.text("provider", ""),
        row.text("customer", ""),
        row.text("reference", ""),
        row.text("status", ""),
        row.text("token"),
        row.text("token_hash"),
        row.text("last_four"),
        row.text("brand"),
        row.longOrNull("expiry_month"),
        row.longOrNull("expiry_year"),
        row.bool("is_default"),
        row.instant("created_at"),
        row.instant("updated_at"),
        row.text("provider_customer"),
        kind == null ? "card" : kind);
  }

  /** The card as JSON (no token). */
  @Override
  public Json toJson() {
    return Json.obj(
        "id", id,
        "tenant_id", tenantId,
        "provider", provider,
        "customer", customer,
        "reference", reference,
        "status", status,
        "last_four", lastFour == null ? Json.NULL : Json.str(lastFour),
        "brand", brand == null ? Json.NULL : Json.str(brand),
        "expiry_month", expiryMonth == null ? Json.NULL : Json.num(expiryMonth),
        "expiry_year", expiryYear == null ? Json.NULL : Json.num(expiryYear),
        "is_default", isDefault,
        "created_at", createdAt == null ? Json.NULL : Json.str(Store.rfc3339Nano(createdAt)),
        "updated_at", updatedAt == null ? Json.NULL : Json.str(Store.rfc3339Nano(updatedAt)),
        "provider_customer", providerCustomer == null ? Json.NULL : Json.str(providerCustomer),
        "kind", kind);
  }

  /** Never prints the token or its hash. */
  @Override
  public String toString() {
    return "SavedCard{id: "
        + id
        + ", provider: "
        + provider
        + ", customer: "
        + customer
        + ", brand: "
        + brand
        + ", last_four: "
        + lastFour
        + ", token: [redacted]}";
  }
}
