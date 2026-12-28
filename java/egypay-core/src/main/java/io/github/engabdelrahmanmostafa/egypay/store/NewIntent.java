package io.github.engabdelrahmanmostafa.egypay.store;

import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.json.Json;

/** A new intent row ({@link Intents#insertIntent}). */
public final class NewIntent {
  private String tenantId = "";
  private String reference;
  private String idempotencyKey;
  private String fingerprint = "";
  private Money amount;
  private String description;
  private Json customer = Json.NULL;
  private Json items = Json.NULL;
  private Json.Obj metadata;
  private Json template = Json.NULL;
  private String beneficiaryId = "";

  public NewIntent(String reference, Money amount) {
    this.reference = reference;
    this.amount = amount;
  }

  public String tenantId() {
    return tenantId;
  }

  public NewIntent tenantId(String v) {
    tenantId = v;
    return this;
  }

  public String reference() {
    return reference;
  }

  public NewIntent reference(String v) {
    reference = v;
    return this;
  }

  public String idempotencyKey() {
    return idempotencyKey;
  }

  public NewIntent idempotencyKey(String v) {
    idempotencyKey = v;
    return this;
  }

  public String fingerprint() {
    return fingerprint;
  }

  public NewIntent fingerprint(String v) {
    fingerprint = v;
    return this;
  }

  public Money amount() {
    return amount;
  }

  public NewIntent amount(Money v) {
    amount = v;
    return this;
  }

  public String description() {
    return description;
  }

  public NewIntent description(String v) {
    description = v;
    return this;
  }

  public Json customer() {
    return customer;
  }

  public NewIntent customer(Json v) {
    customer = v == null ? Json.NULL : v;
    return this;
  }

  public Json items() {
    return items;
  }

  public NewIntent items(Json v) {
    items = v == null ? Json.NULL : v;
    return this;
  }

  public Json.Obj metadata() {
    return metadata;
  }

  public NewIntent metadata(Json.Obj v) {
    metadata = v;
    return this;
  }

  /** The checkout request every attempt starts from (stored in the options column). */
  public Json template() {
    return template;
  }

  public NewIntent template(Json v) {
    template = v == null ? Json.NULL : v;
    return this;
  }

  public String beneficiaryId() {
    return beneficiaryId;
  }

  public NewIntent beneficiaryId(String v) {
    beneficiaryId = v;
    return this;
  }
}
