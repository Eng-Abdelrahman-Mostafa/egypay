package io.github.engabdelrahmanmostafa.egypay.gateway;

import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonEncodable;

/**
 * A verified webhook, normalised. {@code kind} is payment, refund, void or dispute; {@code
 * eventKey} is unique to this event at this provider (replays share it). Mutable, with fluent
 * setters.
 */
public final class WebhookEvent implements JsonEncodable {
  private String provider;
  private String kind = "payment";
  private String reference;
  private String providerReference;
  private String transactionId;
  private Status status;
  private String rawStatus;
  private Money amount;
  private Method method;
  private String eventKey;
  private Long signedAt;
  private CardToken card;
  private String completion;
  private String payerCountry;
  private Dispute dispute;
  private Json raw = Json.NULL;

  public WebhookEvent(String provider, Status status, String rawStatus, String eventKey) {
    this.provider = provider;
    this.status = status;
    this.rawStatus = rawStatus;
    this.eventKey = eventKey;
  }

  public String provider() {
    return provider;
  }

  public WebhookEvent provider(String v) {
    provider = v;
    return this;
  }

  public String kind() {
    return kind;
  }

  public WebhookEvent kind(String v) {
    kind = v;
    return this;
  }

  public String reference() {
    return reference;
  }

  public WebhookEvent reference(String v) {
    reference = v;
    return this;
  }

  public String providerReference() {
    return providerReference;
  }

  public WebhookEvent providerReference(String v) {
    providerReference = v;
    return this;
  }

  public String transactionId() {
    return transactionId;
  }

  public WebhookEvent transactionId(String v) {
    transactionId = v;
    return this;
  }

  public Status status() {
    return status;
  }

  public WebhookEvent status(Status v) {
    status = v;
    return this;
  }

  public String rawStatus() {
    return rawStatus;
  }

  public WebhookEvent rawStatus(String v) {
    rawStatus = v;
    return this;
  }

  public Money amount() {
    return amount;
  }

  public WebhookEvent amount(Money v) {
    amount = v;
    return this;
  }

  public Method method() {
    return method;
  }

  public WebhookEvent method(Method v) {
    method = v;
    return this;
  }

  public String eventKey() {
    return eventKey;
  }

  public WebhookEvent eventKey(String v) {
    eventKey = v;
    return this;
  }

  public Long signedAt() {
    return signedAt;
  }

  public WebhookEvent signedAt(Long v) {
    signedAt = v;
    return this;
  }

  public CardToken card() {
    return card;
  }

  public WebhookEvent card(CardToken v) {
    card = v;
    return this;
  }

  public String completion() {
    return completion;
  }

  public WebhookEvent completion(String v) {
    completion = v;
    return this;
  }

  public String payerCountry() {
    return payerCountry;
  }

  public WebhookEvent payerCountry(String v) {
    payerCountry = v;
    return this;
  }

  public Dispute dispute() {
    return dispute;
  }

  public WebhookEvent dispute(Dispute v) {
    dispute = v;
    return this;
  }

  public Json raw() {
    return raw;
  }

  public WebhookEvent raw(Json v) {
    raw = v;
    return this;
  }

  /** A shallow copy. */
  public WebhookEvent copy() {
    WebhookEvent c = new WebhookEvent(provider, status, rawStatus, eventKey);
    c.kind = kind;
    c.reference = reference;
    c.providerReference = providerReference;
    c.transactionId = transactionId;
    c.amount = amount;
    c.method = method;
    c.signedAt = signedAt;
    c.card = card;
    c.completion = completion;
    c.payerCountry = payerCountry;
    c.dispute = dispute;
    c.raw = raw;
    return c;
  }

  @Override
  public Json toJson() {
    Json.Obj o = Json.obj();
    o.put("provider", provider);
    o.put("kind", kind);
    o.put("reference", reference);
    o.put("provider_reference", providerReference);
    o.put("transaction_id", transactionId);
    o.put("status", status);
    o.put("raw_status", rawStatus);
    o.put("amount", amount);
    o.put("method", method);
    o.put("event_key", eventKey);
    o.put("signed_at", signedAt);
    o.put("card", card);
    o.put("completion", completion);
    o.put("payer_country", payerCountry);
    o.put("dispute", dispute);
    o.put("raw", raw);
    return o;
  }
}
