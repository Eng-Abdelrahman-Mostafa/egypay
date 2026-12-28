package io.github.engabdelrahmanmostafa.egypay.store;

import io.github.engabdelrahmanmostafa.egypay.gateway.Method;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.json.Json;

/** A payment row to reserve ({@link Store#insertTransaction}). */
public final class NewTransaction {
  private String tenantId = "";
  private String provider;
  private String driver;
  private String reference;
  private String idempotencyKey;
  private String fingerprint = "";
  private Money amount;
  private Method method;
  private String description;
  private Json customer = Json.NULL;
  private Json.Obj metadata;
  private Long intentId;
  private String beneficiaryId = "";
  private Money baseAmount;
  private Long fxQuoteId;
  private String routingRule;

  public NewTransaction(String provider, String driver, String reference, Money amount) {
    this.provider = provider;
    this.driver = driver;
    this.reference = reference;
    this.amount = amount;
  }

  public String tenantId() {
    return tenantId;
  }

  public NewTransaction tenantId(String v) {
    tenantId = v;
    return this;
  }

  public String provider() {
    return provider;
  }

  public NewTransaction provider(String v) {
    provider = v;
    return this;
  }

  public String driver() {
    return driver;
  }

  public NewTransaction driver(String v) {
    driver = v;
    return this;
  }

  public String reference() {
    return reference;
  }

  public NewTransaction reference(String v) {
    reference = v;
    return this;
  }

  public String idempotencyKey() {
    return idempotencyKey;
  }

  public NewTransaction idempotencyKey(String v) {
    idempotencyKey = v;
    return this;
  }

  public String fingerprint() {
    return fingerprint;
  }

  public NewTransaction fingerprint(String v) {
    fingerprint = v;
    return this;
  }

  public Money amount() {
    return amount;
  }

  public NewTransaction amount(Money v) {
    amount = v;
    return this;
  }

  public Method method() {
    return method;
  }

  public NewTransaction method(Method v) {
    method = v;
    return this;
  }

  public String description() {
    return description;
  }

  public NewTransaction description(String v) {
    description = v;
    return this;
  }

  public Json customer() {
    return customer;
  }

  public NewTransaction customer(Json v) {
    customer = v == null ? Json.NULL : v;
    return this;
  }

  public Json.Obj metadata() {
    return metadata;
  }

  public NewTransaction metadata(Json.Obj v) {
    metadata = v;
    return this;
  }

  public Long intentId() {
    return intentId;
  }

  public NewTransaction intentId(Long v) {
    intentId = v;
    return this;
  }

  public String beneficiaryId() {
    return beneficiaryId;
  }

  public NewTransaction beneficiaryId(String v) {
    beneficiaryId = v;
    return this;
  }

  public Money baseAmount() {
    return baseAmount;
  }

  public NewTransaction baseAmount(Money v) {
    baseAmount = v;
    return this;
  }

  public Long fxQuoteId() {
    return fxQuoteId;
  }

  public NewTransaction fxQuoteId(Long v) {
    fxQuoteId = v;
    return this;
  }

  public String routingRule() {
    return routingRule;
  }

  public NewTransaction routingRule(String v) {
    routingRule = v;
    return this;
  }
}
