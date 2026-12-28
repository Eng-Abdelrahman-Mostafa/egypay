package io.github.engabdelrahmanmostafa.egypay.gateway;

import io.github.engabdelrahmanmostafa.egypay.json.Json;

/**
 * A started checkout. {@code rawRequest} and {@code rawResponse} are the redacted provider
 * payloads.
 */
public record Checkout(
    String provider,
    String reference,
    String providerReference,
    Status status,
    Action action,
    Money amount,
    Json rawRequest,
    Json rawResponse) {

  /** An integer as a JSON-safe value: a number, or decimal text beyond 2^53. */
  public static Json jsonSafeInteger(long value) {
    long max = 9007199254740991L;
    return value <= max && value >= -max ? Json.num(value) : Json.str(Long.toString(value));
  }

  /** What a frontend needs to continue the checkout. */
  public Json.Obj frontend() {
    String link = action.link();
    return Json.obj(
        "reference", reference,
        "provider", provider,
        "status", status,
        "amount", amount.decimal(),
        "amount_minor", jsonSafeInteger(amount.minor()),
        "currency", amount.currency(),
        "link", link,
        "redirect_url", link,
        "payment_link", link,
        "action", action);
  }
}
