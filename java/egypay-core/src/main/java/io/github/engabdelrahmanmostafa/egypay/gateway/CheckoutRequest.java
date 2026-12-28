package io.github.engabdelrahmanmostafa.egypay.gateway;

import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonEncodable;
import io.github.engabdelrahmanmostafa.egypay.json.JsonText;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;

/** A checkout request. Mutable, with fluent setters. */
public final class CheckoutRequest implements JsonEncodable {
  private String reference;
  private Money amount;
  private String description;
  private Customer customer = new Customer();
  private List<Item> items = new ArrayList<>();
  private List<Method> methods = new ArrayList<>();
  private String returnUrl;
  private String webhookUrl;
  private String language = "ar";
  private Long expiresIn;
  private Json.Obj metadata = new Json.Obj();
  private Json.Obj options = new Json.Obj();
  private String idempotencyKey;
  private String onBehalfOf;

  /** A checkout request for an amount, with a fresh {@code pay_} reference. */
  public CheckoutRequest(Money amount) {
    this.amount = amount;
    this.reference = newReference();
  }

  /** A checkout request for an amount. */
  public static CheckoutRequest of(Money amount) {
    return new CheckoutRequest(amount);
  }

  // --- accessors ------------------------------------------------------------------------------

  public String reference() {
    return reference;
  }

  public CheckoutRequest reference(String v) {
    reference = v;
    return this;
  }

  public Money amount() {
    return amount;
  }

  public CheckoutRequest amount(Money v) {
    amount = v;
    return this;
  }

  public String description() {
    return description;
  }

  public CheckoutRequest description(String v) {
    description = v;
    return this;
  }

  public Customer customer() {
    return customer;
  }

  public CheckoutRequest customer(Customer v) {
    customer = v == null ? new Customer() : v;
    return this;
  }

  public List<Item> items() {
    return items;
  }

  public CheckoutRequest items(List<Item> v) {
    items = new ArrayList<>(v);
    return this;
  }

  public List<Method> methods() {
    return methods;
  }

  public CheckoutRequest methods(List<Method> v) {
    methods = new ArrayList<>(v);
    return this;
  }

  public CheckoutRequest method(Method m) {
    methods = new ArrayList<>(List.of(m));
    return this;
  }

  public String returnUrl() {
    return returnUrl;
  }

  public CheckoutRequest returnUrl(String v) {
    returnUrl = v;
    return this;
  }

  public String webhookUrl() {
    return webhookUrl;
  }

  public CheckoutRequest webhookUrl(String v) {
    webhookUrl = v;
    return this;
  }

  /** {@code ar} or {@code en}. */
  public String language() {
    return language;
  }

  public CheckoutRequest language(String v) {
    language = v;
    return this;
  }

  /** Seconds until the payment expires, or null. */
  public Long expiresIn() {
    return expiresIn;
  }

  public CheckoutRequest expiresIn(Long v) {
    expiresIn = v;
    return this;
  }

  public Json.Obj metadata() {
    return metadata;
  }

  public CheckoutRequest metadata(Json.Obj v) {
    metadata = v == null ? new Json.Obj() : v;
    return this;
  }

  public Json.Obj options() {
    return options;
  }

  public CheckoutRequest options(Json.Obj v) {
    options = v == null ? new Json.Obj() : v;
    return this;
  }

  /** Set one option. */
  public CheckoutRequest option(String key, Object value) {
    options.put(key, value);
    return this;
  }

  public String idempotencyKey() {
    return idempotencyKey;
  }

  public CheckoutRequest idempotencyKey(String v) {
    idempotencyKey = v;
    return this;
  }

  public String onBehalfOf() {
    return onBehalfOf;
  }

  public CheckoutRequest onBehalfOf(String v) {
    onBehalfOf = v;
    return this;
  }

  // --- helpers --------------------------------------------------------------------------------

  /** A string option, when set and not blank; else null. */
  public String optionString(String key) {
    return options.get(key) instanceof Json.Str s && !s.value().trim().isEmpty() ? s.value() : null;
  }

  /** A boolean option (true only for JSON true). */
  public boolean optionBool(String key) {
    return options.isTrue(key);
  }

  /** The first method, or null. */
  public Method primaryMethod() {
    return methods.isEmpty() ? null : methods.get(0);
  }

  public String descriptionOr(String fallback) {
    return description != null ? description : fallback;
  }

  /** The items, or one item for the whole amount. */
  public List<Item> itemsOrTotal() {
    if (!items.isEmpty()) {
      return items;
    }
    return List.of(new Item(reference, descriptionOr("Payment " + reference), null, amount, 1));
  }

  /** A deep copy. */
  public CheckoutRequest copy() {
    CheckoutRequest r = new CheckoutRequest(amount);
    r.reference = reference;
    r.description = description;
    r.customer = customer.copy();
    r.items = new ArrayList<>(items);
    r.methods = new ArrayList<>(methods);
    r.returnUrl = returnUrl;
    r.webhookUrl = webhookUrl;
    r.language = language;
    r.expiresIn = expiresIn;
    r.metadata = metadata.copy();
    r.options = options.copy();
    r.idempotencyKey = idempotencyKey;
    r.onBehalfOf = onBehalfOf;
    return r;
  }

  /** Validate: a positive amount, a 1–64 byte reference, items adding up. */
  public void validate() {
    if (amount.minor() <= 0) {
      throw EgypayException.invalidRequest("the amount must be positive, got " + amount);
    }
    if (reference == null
        || reference.trim().isEmpty()
        || reference.getBytes(StandardCharsets.UTF_8).length > 64) {
      throw EgypayException.invalidRequest("the reference must be 1 to 64 characters");
    }
    if (!items.isEmpty()) {
      long total = 0;
      for (Item item : items) {
        if (!item.unitPrice().currency().equals(amount.currency())) {
          throw EgypayException.invalidRequest("every item must be in the payment's currency");
        }
        total += item.totalMinor();
      }
      if (total != amount.minor()) {
        throw EgypayException.invalidRequest(
            "the items add up to " + total + " minor units, the amount is " + amount.minor());
      }
    }
  }

  @Override
  public Json toJson() {
    Json.Arr ms = new Json.Arr();
    for (Method m : methods) {
      ms.add(m);
    }
    return Json.obj(
        "reference", reference,
        "amount", amount,
        "description", description,
        "customer", customer,
        "items", items,
        "methods", ms,
        "return_url", returnUrl,
        "webhook_url", webhookUrl,
        "language", language,
        "expires_in", expiresIn,
        "metadata", metadata,
        "options", options,
        "idempotency_key", idempotencyKey,
        "on_behalf_of", onBehalfOf);
  }

  /** Parse a checkout request's JSON form (the vectors' and the HTTP API's). */
  public static CheckoutRequest parse(Json value) {
    if (!(value instanceof Json.Obj o)) {
      throw new IllegalArgumentException("a checkout request must be an object");
    }
    String language =
        o.has("language") && !o.get("language").isNull() ? o.string("language") : "ar";
    if (!"ar".equals(language) && !"en".equals(language)) {
      throw new IllegalArgumentException("unknown language \"" + language + "\"");
    }
    CheckoutRequest r = new CheckoutRequest(Money.fromJson(o.get("amount")));
    String ref = o.string("reference");
    if (ref != null) {
      r.reference = ref;
    }
    r.description = o.string("description");
    r.customer = Customer.parse(o.get("customer"));
    if (o.get("items") instanceof Json.Arr a) {
      for (Json raw : a) {
        Json.Obj i = raw instanceof Json.Obj io ? io : Json.obj();
        Json q = i.get("quantity");
        long quantity = q == null || q.isNull() ? 0 : Long.parseLong(JsonText.valueText(q));
        r.items.add(
            new Item(
                i.string("id", ""),
                i.string("name", ""),
                i.string("description"),
                Money.fromJson(i.get("unit_price")),
                quantity));
      }
    }
    if (o.get("methods") instanceof Json.Arr a) {
      for (Json m : a) {
        r.methods.add(Method.parse(m));
      }
    }
    r.returnUrl = o.string("return_url");
    r.webhookUrl = o.string("webhook_url");
    r.language = language;
    Json expires = o.get("expires_in");
    r.expiresIn =
        expires == null || expires.isNull() ? null : Long.parseLong(JsonText.valueText(expires));
    r.metadata = o.object("metadata") != null ? o.object("metadata") : new Json.Obj();
    r.options = o.object("options") != null ? o.object("options") : new Json.Obj();
    r.idempotencyKey = o.string("idempotency_key");
    r.onBehalfOf = o.string("on_behalf_of");
    return r;
  }

  // --- references -----------------------------------------------------------------------------

  private static final String ALPHABET = "abcdefghijklmnopqrstuvwxyz234567";
  private static final SecureRandom RANDOM = new SecureRandom();

  /** n random characters of the lower-case base32 alphabet. */
  public static String randomToken(int n) {
    byte[] bytes = new byte[n];
    RANDOM.nextBytes(bytes);
    StringBuilder sb = new StringBuilder(n);
    for (byte b : bytes) {
      sb.append(ALPHABET.charAt((b & 0xFF) % ALPHABET.length()));
    }
    return sb.toString();
  }

  /** A fresh payment reference: {@code pay_} + 24 random characters. */
  public static String newReference() {
    return "pay_" + randomToken(24);
  }
}
