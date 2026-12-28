package io.github.engabdelrahmanmostafa.egypay.gateway;

import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonEncodable;

/**
 * The provider's view of a payment ({@code raw} is the provider's response, redacted). Mutable,
 * with fluent setters.
 */
public final class Inquiry implements JsonEncodable {
  private Status status;
  private String rawStatus;
  private String reference;
  private String providerReference;
  private String transactionId;
  private Money amount;
  private Money refunded;
  private Method method;
  private CardToken card;
  private String completion;
  private String payerCountry;
  private Money settled;
  private Money customerPaid;
  private Json raw = Json.NULL;

  public Inquiry(Status status, String rawStatus) {
    this.status = status;
    this.rawStatus = rawStatus;
  }

  public Status status() {
    return status;
  }

  public Inquiry status(Status v) {
    status = v;
    return this;
  }

  public String rawStatus() {
    return rawStatus;
  }

  public Inquiry rawStatus(String v) {
    rawStatus = v;
    return this;
  }

  public String reference() {
    return reference;
  }

  public Inquiry reference(String v) {
    reference = v;
    return this;
  }

  public String providerReference() {
    return providerReference;
  }

  public Inquiry providerReference(String v) {
    providerReference = v;
    return this;
  }

  public String transactionId() {
    return transactionId;
  }

  public Inquiry transactionId(String v) {
    transactionId = v;
    return this;
  }

  public Money amount() {
    return amount;
  }

  public Inquiry amount(Money v) {
    amount = v;
    return this;
  }

  public Money refunded() {
    return refunded;
  }

  public Inquiry refunded(Money v) {
    refunded = v;
    return this;
  }

  public Method method() {
    return method;
  }

  public Inquiry method(Method v) {
    method = v;
    return this;
  }

  public CardToken card() {
    return card;
  }

  public Inquiry card(CardToken v) {
    card = v;
    return this;
  }

  public String completion() {
    return completion;
  }

  public Inquiry completion(String v) {
    completion = v;
    return this;
  }

  public String payerCountry() {
    return payerCountry;
  }

  public Inquiry payerCountry(String v) {
    payerCountry = v;
    return this;
  }

  public Money settled() {
    return settled;
  }

  public Inquiry settled(Money v) {
    settled = v;
    return this;
  }

  public Money customerPaid() {
    return customerPaid;
  }

  public Inquiry customerPaid(Money v) {
    customerPaid = v;
    return this;
  }

  public Json raw() {
    return raw;
  }

  public Inquiry raw(Json v) {
    raw = v;
    return this;
  }

  /** A shallow copy. */
  public Inquiry copy() {
    Inquiry c = new Inquiry(status, rawStatus);
    c.reference = reference;
    c.providerReference = providerReference;
    c.transactionId = transactionId;
    c.amount = amount;
    c.refunded = refunded;
    c.method = method;
    c.card = card;
    c.completion = completion;
    c.payerCountry = payerCountry;
    c.settled = settled;
    c.customerPaid = customerPaid;
    c.raw = raw;
    return c;
  }

  @Override
  public Json toJson() {
    Json.Obj o = Json.obj();
    o.put("status", status);
    o.put("raw_status", rawStatus);
    o.put("reference", reference);
    o.put("provider_reference", providerReference);
    o.put("transaction_id", transactionId);
    o.put("amount", amount);
    o.put("refunded", refunded);
    o.put("method", method);
    o.put("card", card);
    o.put("completion", completion);
    o.put("payer_country", payerCountry);
    o.put("settled", settled);
    o.put("customer_paid", customerPaid);
    o.put("raw", raw);
    return o;
  }
}
