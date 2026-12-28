package io.github.engabdelrahmanmostafa.egypay.gateway;

import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonEncodable;

/**
 * A card (or other instrument) a provider saved for later charges; the token is a secret, stored
 * encrypted. Mutable, with fluent setters.
 */
public final class CardToken implements JsonEncodable {
  private String token;
  private String lastFour;
  private String brand;
  private Integer expiryMonth;
  private Integer expiryYear;
  private String providerCustomer;
  private String kind = "card";

  public CardToken(String token) {
    this.token = token;
  }

  public String token() {
    return token;
  }

  public CardToken token(String v) {
    token = v;
    return this;
  }

  public String lastFour() {
    return lastFour;
  }

  public CardToken lastFour(String v) {
    lastFour = v;
    return this;
  }

  public String brand() {
    return brand;
  }

  public CardToken brand(String v) {
    brand = v;
    return this;
  }

  public Integer expiryMonth() {
    return expiryMonth;
  }

  public CardToken expiryMonth(Integer v) {
    expiryMonth = v;
    return this;
  }

  public Integer expiryYear() {
    return expiryYear;
  }

  public CardToken expiryYear(Integer v) {
    expiryYear = v;
    return this;
  }

  public String providerCustomer() {
    return providerCustomer;
  }

  public CardToken providerCustomer(String v) {
    providerCustomer = v;
    return this;
  }

  public String kind() {
    return kind;
  }

  public CardToken kind(String v) {
    kind = v;
    return this;
  }

  /** A shallow copy. */
  public CardToken copy() {
    CardToken c = new CardToken(token);
    c.lastFour = lastFour;
    c.brand = brand;
    c.expiryMonth = expiryMonth;
    c.expiryYear = expiryYear;
    c.providerCustomer = providerCustomer;
    c.kind = kind;
    return c;
  }

  @Override
  public Json toJson() {
    Json.Obj o = Json.obj();
    o.put("token", token);
    o.put("last_four", lastFour);
    o.put("brand", brand);
    o.put("expiry_month", expiryMonth);
    o.put("expiry_year", expiryYear);
    o.put("provider_customer", providerCustomer);
    o.put("kind", kind);
    return o;
  }
}
