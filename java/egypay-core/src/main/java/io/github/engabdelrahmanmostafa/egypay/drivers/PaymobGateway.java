package io.github.engabdelrahmanmostafa.egypay.drivers;

import io.github.engabdelrahmanmostafa.egypay.gateway.Action;
import io.github.engabdelrahmanmostafa.egypay.gateway.BaseGateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.Capabilities;
import io.github.engabdelrahmanmostafa.egypay.gateway.Checkout;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.ConfigKeys;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.CurrencyFacts;
import io.github.engabdelrahmanmostafa.egypay.gateway.Customer;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Gateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.Header;
import io.github.engabdelrahmanmostafa.egypay.gateway.Http;
import io.github.engabdelrahmanmostafa.egypay.gateway.IncomingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Inquiry;
import io.github.engabdelrahmanmostafa.egypay.gateway.Item;
import io.github.engabdelrahmanmostafa.egypay.gateway.Method;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.gateway.Operation;
import io.github.engabdelrahmanmostafa.egypay.gateway.OperationResult;
import io.github.engabdelrahmanmostafa.egypay.gateway.OperationStatus;
import io.github.engabdelrahmanmostafa.egypay.gateway.PaymentRef;
import io.github.engabdelrahmanmostafa.egypay.gateway.ProviderResponse;
import io.github.engabdelrahmanmostafa.egypay.gateway.Redact;
import io.github.engabdelrahmanmostafa.egypay.gateway.RefundRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.ReturnOutcome;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.gateway.WebhookEvent;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.json.JsonText;
import io.github.engabdelrahmanmostafa.egypay.signature.Signatures;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Paymob: the Intention API ({@code paymob}) and the legacy Accept API ({@code paymob_legacy}, see
 * {@link PaymobLegacyGateway}). Webhooks are signed with HMAC-SHA512 over the transaction's
 * documented fields; returns are signed the same way over the query.
 */
public final class PaymobGateway extends BaseGateway {
  static final String DEFAULT_BASE = "https://accept.paymob.com";

  /** The fields Paymob signs, in order. */
  public static final List<String> HMAC_FIELDS =
      List.of(
          "amount_cents",
          "created_at",
          "currency",
          "error_occured",
          "has_parent_transaction",
          "id",
          "integration_id",
          "is_3d_secure",
          "is_auth",
          "is_capture",
          "is_refunded",
          "is_standalone_payment",
          "is_voided",
          "order.id",
          "owner",
          "pending",
          "source_data.pan",
          "source_data.sub_type",
          "source_data.type",
          "success");

  private static final Set<String> BOOLEAN_FIELDS =
      Set.of(
          "error_occured",
          "has_parent_transaction",
          "is_3d_secure",
          "is_auth",
          "is_capture",
          "is_refunded",
          "is_standalone_payment",
          "is_voided",
          "pending",
          "success");

  private static final List<String> TOKEN_FIELDS =
      List.of(
          "card_subtype",
          "created_at",
          "email",
          "id",
          "masked_pan",
          "merchant_id",
          "order_id",
          "token");

  public PaymobGateway() {
    super("paymob");
  }

  public static Map<String, Supplier<Gateway>> constructors() {
    Map<String, Supplier<Gateway>> out = new LinkedHashMap<>();
    out.put("paymob", PaymobGateway::new);
    out.put("paymob_legacy", PaymobLegacyGateway::new);
    return out;
  }

  static String base(DriverConfig config) {
    return config.baseUrl(DEFAULT_BASE, DEFAULT_BASE);
  }

  private static String ptr(String field) {
    return "/" + field.replace('.', '/');
  }

  /** The string a transaction callback's HMAC is computed over. */
  public static String transactionHmacString(Json obj) {
    StringBuilder out = new StringBuilder();
    for (String field : HMAC_FIELDS) {
      Json v = JsonText.pointer(obj, ptr(field));
      if (BOOLEAN_FIELDS.contains(field)) {
        out.append(v instanceof Json.Bool b && b.value());
        continue;
      }
      if (v != null) {
        out.append(JsonText.valueText(v));
      }
    }
    return out.toString();
  }

  /** The string a browser return's HMAC is computed over. */
  public static String returnHmacString(Map<String, String> query) {
    StringBuilder out = new StringBuilder();
    for (String field : HMAC_FIELDS) {
      if (field.equals("order.id")) {
        String v = query.get("order");
        if (v == null) {
          v = query.get("order_id");
        }
        out.append(v == null ? "" : v);
        continue;
      }
      String v = query.get(field);
      out.append(v == null ? "" : v);
    }
    return out.toString();
  }

  static String hmacOf(DriverConfig config, String message) {
    return Signatures.hmacSha512Hex(config.secret("hmac_secret"), message);
  }

  /**
   * A boolean flag, read with the signer's rule ({@link #transactionHmacString}): only JSON {@code
   * true} is true. A string "true" signs as {@code false}, so it must read as {@code false} too, or
   * a signature over a declined transaction would verify a body that claims success.
   */
  static boolean flag(Json value, String path) {
    return JsonText.pointer(value, path) instanceof Json.Bool b && b.value();
  }

  static Long integer(Json value, String path) {
    Json v = JsonText.pointer(value, path);
    if (v instanceof Json.Num n) {
      return n.asLong().orElse(null);
    }
    if (v instanceof Json.Str s && s.value().matches("[+-]?\\d+")) {
      try {
        return Long.parseLong(s.value());
      } catch (NumberFormatException e) {
        return null;
      }
    }
    return null;
  }

  /** A transaction's status and raw status. */
  public static Map.Entry<Status, String> transactionStatus(Json obj) {
    Long a = integer(obj, "/amount_cents");
    Long r = integer(obj, "/refunded_amount_cents");
    long amount = a == null ? 0 : a;
    long refunded = r == null ? 0 : r;
    if (flag(obj, "/is_voided")) {
      return Map.entry(Status.VOIDED, "voided");
    }
    if (flag(obj, "/is_refunded")) {
      if (refunded > 0 && refunded < amount) {
        return Map.entry(Status.PARTIALLY_REFUNDED, "partially_refunded");
      }
      return Map.entry(Status.REFUNDED, "refunded");
    }
    if (flag(obj, "/success")) {
      if (flag(obj, "/is_auth") && !flag(obj, "/is_capture")) {
        return Map.entry(Status.AUTHORIZED, "authorized");
      }
      return Map.entry(Status.PAID, "success");
    }
    if (flag(obj, "/pending")) {
      return Map.entry(Status.PENDING, "pending");
    }
    return Map.entry(Status.FAILED, "failed");
  }

  static Method methodOf(Json obj) {
    String kind = JsonText.text(obj, "/source_data/type");
    if (kind == null) {
      return null;
    }
    kind = kind.toLowerCase(Locale.ROOT);
    String subRaw = JsonText.text(obj, "/source_data/sub_type");
    String sub = subRaw == null ? "" : subRaw.toLowerCase(Locale.ROOT);
    return switch (kind) {
      case "card" -> Method.CARD;
      case "wallet" ->
          sub.contains("vodafone") ? Method.wallet("vodafone_cash") : Method.wallet("any");
      case "aggregator", "cash_collection", "kiosk" -> Method.kiosk("any");
      case "valu" -> Method.bnpl("valu");
      case "apple_pay", "applepay" -> Method.simple("apple_pay");
      default -> Method.other(kind);
    };
  }

  static Money moneyOf(Json obj) {
    Long minor = integer(obj, "/amount_cents");
    if (minor == null) {
      return null;
    }
    String currency = "EGP";
    String code = JsonText.text(obj, "/currency");
    if (code != null) {
      try {
        currency = Money.parseCurrency(code);
      } catch (EgypayException e) {
        // keep EGP
      }
    }
    return new Money(minor, currency);
  }

  static String[] errorFields(Json body) {
    String message = JsonText.firstText(body, "/message", "/detail", "/data/message");
    if (message == null) {
      message = "";
    }
    if (message.isEmpty() && body instanceof Json.Obj) {
      String t = JsonCodec.encode(body);
      if (t.length() > 2) {
        message = t;
      }
    }
    String code = JsonText.firstText(body, "/code", "/error_code");
    return new String[] {code == null ? "" : code, message};
  }

  private static boolean isInt(String id) {
    if (!id.matches("[+-]?\\d+")) {
      return false;
    }
    return new BigInteger(id.startsWith("+") ? id.substring(1) : id)
            .compareTo(BigInteger.ONE.shiftLeft(63))
        < 0;
  }

  /** The integration ids for the requested methods ({@code card=123,wallet=456} or bare ids). */
  public static List<Json> integrationIds(DriverConfig config, List<Method> methods) {
    String raw = config.require("integration_ids");
    List<String> bare = new ArrayList<>();
    List<String[]> byKind = new ArrayList<>();
    for (String e : raw.split(",", -1)) {
      String entry = e.trim();
      if (entry.isEmpty()) {
        continue;
      }
      int eq = entry.indexOf('=');
      if (eq != -1) {
        byKind.add(
            new String[] {
              entry.substring(0, eq).trim().toLowerCase(Locale.ROOT), entry.substring(eq + 1).trim()
            });
      } else {
        bare.add(entry);
      }
    }
    List<String> ids = new ArrayList<>();
    if (methods.isEmpty()) {
      if (bare.isEmpty()) {
        for (String[] p : byKind) {
          ids.add(p[1]);
        }
      } else {
        ids.addAll(bare);
      }
    } else {
      for (Method method : methods) {
        if (method.type().equals("other")) {
          ids.add(method.value() == null ? "" : method.value());
          continue;
        }
        List<String> keys =
            switch (method.type()) {
              case "card" -> List.of("card");
              case "meeza" -> List.of("meeza", "card");
              case "wallet" -> List.of("wallet");
              case "kiosk", "fawry_reference" -> List.of("kiosk");
              case "bank_installments" -> List.of("installments");
              case "apple_pay" -> List.of("apple_pay");
              case "instapay" -> List.of("instapay");
              case "bnpl" -> List.of(method.provider() == null ? "" : method.provider());
              default -> List.of();
            };
        String found = "";
        for (String[] p : byKind) {
          if (keys.contains(p[0])) {
            found = p[1];
            break;
          }
        }
        if (found.isEmpty()) {
          throw EgypayException.invalidRequest(
              "no Paymob integration id is configured for "
                  + method
                  + " (set `"
                  + (keys.isEmpty() ? "" : keys.get(0))
                  + "=<id>` in integration_ids)");
        }
        ids.add(found);
      }
    }
    if (ids.isEmpty()) {
      throw EgypayException.notConfigured(config.name(), "integration_ids");
    }
    List<Json> out = new ArrayList<>();
    for (String id : ids) {
      out.add(isInt(id) ? Json.num(id) : Json.str(id));
    }
    return out;
  }

  private static String orNa(String value) {
    return value == null || value.isEmpty() ? "NA" : value;
  }

  static Json.Obj billingData(CheckoutRequest request) {
    Customer c = request.customer();
    return Json.obj(
        "first_name", c.firstNameOrNa(),
        "last_name", c.lastNameOrNa(),
        "email", orNa(c.email()),
        "phone_number", orNa(c.phone()),
        "street", orNa(c.street()),
        "building", "NA",
        "floor", "NA",
        "apartment", "NA",
        "city", orNa(c.city()),
        "country", c.country() != null ? c.country() : "EG",
        "state", "NA");
  }

  static String truncate(String s, int n) {
    int count = s.codePointCount(0, s.length());
    return count <= n ? s : s.substring(0, s.offsetByCodePoints(0, n));
  }

  static Json.Arr items(List<Item> list, boolean legacy) {
    Json.Arr out = new Json.Arr();
    for (Item item : list) {
      Json.Obj value =
          Json.obj(
              "name", truncate(item.name(), 50),
              "description",
                  item.description() != null ? item.description() : truncate(item.name(), 255),
              "quantity", item.quantity());
      value.put(legacy ? "amount_cents" : "amount", item.unitPrice().minor());
      out.add(value);
    }
    return out;
  }

  static List<Header> tokenHeader(DriverConfig config) {
    return List.of(new Header("Authorization", "Token " + config.secret("secret_key")));
  }

  static String authToken(Ctx ctx, Http http, DriverConfig config) {
    String apiKey = config.secret("api_key");
    ProviderResponse response =
        http.ensure(
            http.postJsonReadOnly(
                ctx, base(config) + "/api/auth/tokens", List.of(), Json.obj("api_key", apiKey)),
            PaymobGateway::errorFields);
    String token = JsonText.text(response.body(), "/token");
    if (token == null) {
      throw EgypayException.decode(config.name(), "the auth response has no token");
    }
    return token;
  }

  static Inquiry inquireOrder(Ctx ctx, DriverConfig config, PaymentRef payment) {
    Http http = new Http(config);
    String token = authToken(ctx, http, config);
    Json.Obj body = Json.obj("auth_token", token, "merchant_order_id", payment.reference());
    if (payment.providerReference() != null && payment.providerReference().matches("[0-9]+")) {
      body.put("order_id", payment.providerReference());
    }
    ProviderResponse response =
        http.postJsonReadOnly(
            ctx,
            base(config) + "/api/ecommerce/orders/transaction_inquiry",
            List.of(new Header("Authorization", "Bearer " + token)),
            body);
    if (response.status() == 404) {
      return new Inquiry(Status.PENDING, "not_found")
          .reference(payment.reference())
          .raw(http.redact(response.body()));
    }
    response = http.ensure(response, PaymobGateway::errorFields);
    return inquiryFromTransaction(http, response.body(), payment);
  }

  static Inquiry inquiryFromTransaction(Http http, Json obj, PaymentRef payment) {
    Map.Entry<Status, String> st = transactionStatus(obj);
    Inquiry inquiry = new Inquiry(st.getKey(), st.getValue());
    String ref = JsonText.firstText(obj, "/order/merchant_order_id", "/merchant_order_id");
    inquiry.reference(ref != null ? ref : payment.reference());
    inquiry.providerReference(JsonText.firstText(obj, "/order/id", "/order"));
    inquiry.transactionId(JsonText.text(obj, "/id"));
    inquiry.amount(moneyOf(obj));
    Long refunded = integer(obj, "/refunded_amount_cents");
    if (refunded != null) {
      inquiry.refunded(
          new Money(refunded, inquiry.amount() != null ? inquiry.amount().currency() : "EGP"));
    }
    inquiry.method(methodOf(obj));
    inquiry.raw(http.redact(obj));
    return inquiry;
  }

  static OperationResult operationResult(Http http, ProviderResponse response, Money amount) {
    Json body = response.body();
    OperationStatus status =
        flag(body, "/success")
            ? OperationStatus.SUCCEEDED
            : flag(body, "/pending") ? OperationStatus.PENDING : OperationStatus.FAILED;
    return new OperationResult(status, JsonText.text(body, "/id"), amount, http.redact(body));
  }

  static WebhookEvent parseTransactionCallback(DriverConfig config, IncomingRequest request) {
    String received = request.queryValue("hmac");
    if (received == null) {
      received = request.header("hmac");
    }
    if (received == null) {
      throw EgypayException.missingSignature(config.name());
    }
    Json payload = request.json(config.name());
    String kindText = JsonText.text(payload, "/type");
    String kind = kindText == null ? "TRANSACTION" : kindText;
    Json obj = JsonText.pointer(payload, "/obj");
    if (obj == null) {
      throw EgypayException.decode(config.name(), "the callback has no `obj`");
    }
    String message;
    if (kind.toUpperCase(Locale.ROOT).equals("TOKEN")) {
      StringBuilder sb = new StringBuilder();
      for (String key : TOKEN_FIELDS) {
        Json f = JsonText.pointer(obj, "/" + key);
        if (f != null) {
          sb.append(JsonText.valueText(f));
        }
      }
      message = sb.toString();
    } else {
      message = transactionHmacString(obj);
    }
    String expected = hmacOf(config, message);
    if (!Signatures.hexEq(expected, received)) {
      throw EgypayException.invalidSignature(config.name());
    }
    if (!kind.toUpperCase(Locale.ROOT).equals("TRANSACTION")) {
      throw EgypayException.invalidRequest(
          "Paymob `" + kind + "` callbacks are not payment events");
    }
    Map.Entry<Status, String> st = transactionStatus(obj);
    Status status = st.getKey();
    String idText = JsonText.text(obj, "/id");
    String id = idText == null ? "" : idText;
    WebhookEvent event =
        new WebhookEvent(config.name(), status, st.getValue(), id + ":" + status.wire());
    if (status == Status.REFUNDED || status == Status.PARTIALLY_REFUNDED) {
      event.kind("refund");
    } else if (status == Status.VOIDED) {
      event.kind("void");
    }
    event.providerReference(JsonText.text(obj, "/order/id"));
    event.transactionId(id);
    event.amount(moneyOf(obj));
    if (event.kind().equals("refund")) {
      Long minor = integer(obj, "/refunded_amount_cents");
      if (minor != null && minor > 0) {
        event.amount(new Money(minor, event.amount() != null ? event.amount().currency() : "EGP"));
      }
    }
    event.method(methodOf(obj));
    event.raw(Redact.value(payload, config.secretValues()));
    return event;
  }

  static ReturnOutcome parseReturn(DriverConfig config, IncomingRequest request) {
    Map<String, String> fields = request.fields();
    String received = fields.get("hmac");
    if (received == null) {
      throw EgypayException.missingSignature(config.name());
    }
    String expected = hmacOf(config, returnHmacString(fields));
    if (!Signatures.hexEq(expected, received)) {
      throw EgypayException.invalidSignature(config.name());
    }
    String reference = fields.get("merchant_order_id");
    String providerReference = fields.get("order");
    if (providerReference == null) {
      providerReference = fields.get("order_id");
    }
    return new ReturnOutcome(
        reference == null || reference.isEmpty() ? null : reference, providerReference, true);
  }

  private static List<Header> operationAuth(
      Ctx ctx, Http http, DriverConfig config, Json.Obj body, boolean authInBody) {
    if (!authInBody) {
      return tokenHeader(config);
    }
    body.put("auth_token", authToken(ctx, http, config));
    return List.of();
  }

  static OperationResult refundTransaction(
      Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request, boolean authInBody) {
    Http http = new Http(config);
    String transaction = payment.requireTransactionId(config.name());
    Json.Obj body =
        Json.obj("transaction_id", transaction, "amount_cents", request.amount().minor());
    List<Header> headers = operationAuth(ctx, http, config, body, authInBody);
    ProviderResponse response =
        http.ensure(
            http.postJson(ctx, base(config) + "/api/acceptance/void_refund/refund", headers, body),
            PaymobGateway::errorFields);
    return operationResult(http, response, request.amount());
  }

  static OperationResult voidTransaction(
      Ctx ctx, DriverConfig config, PaymentRef payment, boolean authInBody) {
    Http http = new Http(config);
    String transaction = payment.requireTransactionId(config.name());
    Json.Obj body = Json.obj("transaction_id", transaction);
    List<Header> headers = operationAuth(ctx, http, config, body, authInBody);
    ProviderResponse response =
        http.ensure(
            http.postJson(ctx, base(config) + "/api/acceptance/void_refund/void", headers, body),
            PaymobGateway::errorFields);
    return operationResult(http, response, payment.amount());
  }

  static Capabilities capabilities(boolean legacy) {
    return new Capabilities(
        List.of(
            Operation.CHECKOUT,
            Operation.INQUIRE,
            Operation.REFUND,
            Operation.VOID,
            Operation.WEBHOOK,
            Operation.RETURN),
        legacy
            ? List.of("card", "wallet", "kiosk")
            : List.of("card", "wallet", "kiosk", "bnpl", "bank_installments", "apple_pay", "meeza"),
        true,
        false,
        true,
        CurrencyFacts.of());
  }

  // ---------------------------------------------------------------------------------------------
  // The Intention API

  @Override
  public ConfigKeys configKeys() {
    return new ConfigKeys(
        List.of("secret_key", "api_key", "hmac_secret"),
        List.of("public_key", "integration_ids", "base_url", "checkout_url"),
        List.of("secret_key", "public_key", "hmac_secret", "integration_ids"));
  }

  @Override
  public Capabilities capabilities() {
    return capabilities(false);
  }

  @Override
  public Checkout checkout(Ctx ctx, DriverConfig config, CheckoutRequest request) {
    String publicKey = config.require("public_key");
    List<Header> headers = tokenHeader(config);
    List<Json> methods = integrationIds(config, request.methods());
    Json.Obj extras = Json.obj("reference", request.reference());
    request.metadata().forEach(extras::put);
    Json.Obj body =
        Json.obj(
            "amount", request.amount().minor(),
            "currency", request.amount().currency(),
            "payment_methods", methods,
            "items", items(request.itemsOrTotal(), false),
            "billing_data", billingData(request),
            "special_reference", request.reference(),
            "extras", extras);
    if (request.webhookUrl() != null) {
      body.put("notification_url", request.webhookUrl());
    }
    if (request.returnUrl() != null) {
      body.put("redirection_url", request.returnUrl());
    }
    if (request.expiresIn() != null) {
      body.put("expiration", request.expiresIn());
    }
    Http http = new Http(config);
    ProviderResponse response =
        http.ensure(
            http.postJson(ctx, base(config) + "/v1/intention/", headers, body),
            PaymobGateway::errorFields);
    String clientSecret = JsonText.text(response.body(), "/client_secret");
    if (clientSecret == null) {
      throw EgypayException.decode(config.name(), "the intention has no client_secret");
    }
    String checkoutBase = config.getOr("checkout_url", base(config) + "/unifiedcheckout/");
    String url =
        checkoutBase
            + "?publicKey="
            + Signatures.rfc3986(publicKey)
            + "&clientSecret="
            + Signatures.rfc3986(clientSecret);
    return new Checkout(
        config.name(),
        request.reference(),
        JsonText.firstText(response.body(), "/intention_order_id", "/id"),
        Status.PENDING,
        Action.hostedSession(clientSecret, url, null, publicKey),
        request.amount(),
        http.redact(body),
        http.redact(response.body()));
  }

  @Override
  public Inquiry inquire(Ctx ctx, DriverConfig config, PaymentRef payment) {
    return inquireOrder(ctx, config, payment);
  }

  @Override
  public OperationResult refund(
      Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request) {
    return refundTransaction(ctx, config, payment, request, false);
  }

  @Override
  public OperationResult voidPayment(Ctx ctx, DriverConfig config, PaymentRef payment) {
    return voidTransaction(ctx, config, payment, false);
  }

  @Override
  public WebhookEvent parseWebhook(Ctx ctx, DriverConfig config, IncomingRequest request) {
    return parseTransactionCallback(config, request);
  }

  @Override
  public ReturnOutcome verifyReturn(Ctx ctx, DriverConfig config, IncomingRequest request) {
    return parseReturn(config, request);
  }
}
