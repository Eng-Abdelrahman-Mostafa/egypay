package io.github.engabdelrahmanmostafa.egypay.drivers;

import io.github.engabdelrahmanmostafa.egypay.gateway.Action;
import io.github.engabdelrahmanmostafa.egypay.gateway.BaseGateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.Capabilities;
import io.github.engabdelrahmanmostafa.egypay.gateway.CardToken;
import io.github.engabdelrahmanmostafa.egypay.gateway.Checkout;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.ConfigKeys;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.CurrencyFacts;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Gateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.Header;
import io.github.engabdelrahmanmostafa.egypay.gateway.Http;
import io.github.engabdelrahmanmostafa.egypay.gateway.IncomingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Inquiry;
import io.github.engabdelrahmanmostafa.egypay.gateway.Method;
import io.github.engabdelrahmanmostafa.egypay.gateway.Mode;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.gateway.Operation;
import io.github.engabdelrahmanmostafa.egypay.gateway.OperationResult;
import io.github.engabdelrahmanmostafa.egypay.gateway.OperationStatus;
import io.github.engabdelrahmanmostafa.egypay.gateway.PaymentRef;
import io.github.engabdelrahmanmostafa.egypay.gateway.ProviderResponse;
import io.github.engabdelrahmanmostafa.egypay.gateway.QueryPair;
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
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Kashier: payment sessions (hosted checkout), session inquiry, refund and void through the orders
 * API, {@code x-kashier-signature} webhooks and signed redirects.
 *
 * <p>Credentials: {@code secret_key} (the {@code Authorization} header), {@code api_key} (the
 * "Payment API key": the {@code api-key} header and the key of every Kashier signature). Options:
 * {@code merchant_id}, {@code base_url}, {@code fep_url}, {@code save_card_mode}, {@code
 * token_interaction_source}.
 *
 * <p>A refund or void targets Kashier's order id and, optionally, one of its transactions, so the
 * transaction id this driver reports is {@code "{kashierOrderId}:{transactionId}"}, or just the
 * order id when Kashier gives no transaction id; without one Kashier refunds the order's pay
 * transaction.
 *
 * <p>Saved cards: a checkout with {@code save_card} asks the session to save the card under the
 * customer's id. Once an inquiry finds the payment paid, the card is read from Kashier's
 * transaction record and kept only if the customer's saved-card list holds it. A saved card is
 * charged with the pay-with-token API; such a charge has no session, its provider reference is
 * Kashier's order id.
 */
public final class KashierGateway extends BaseGateway {
  private static final System.Logger LOG = System.getLogger(KashierGateway.class.getName());

  /** The webhook signature header. */
  public static final String SIGNATURE_HEADER = "x-kashier-signature";

  /** The redirect parameters Kashier signs, in order. */
  public static final List<String> REDIRECT_FIELDS =
      List.of(
          "paymentStatus",
          "cardDataToken",
          "maskedCard",
          "merchantOrderId",
          "orderId",
          "cardBrand",
          "orderReference",
          "transactionId",
          "amount",
          "currency");

  /**
   * The webhook fields that must be in {@code signatureKeys}: everything used to locate and settle
   * the payment. A webhook that doesn't sign them is rejected.
   */
  public static final List<String> SIGNED_WEBHOOK_KEYS =
      List.of("amount", "currency", "kashierOrderId", "merchantOrderId", "status");

  /** The latest representable instant, 9999-12-31T23:59:59Z, in Unix seconds. */
  private static final long MAX_UNIX = 253402300799L;

  private static final BigInteger I64_MIN = BigInteger.valueOf(Long.MIN_VALUE);
  private static final BigInteger U64_MAX = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

  public KashierGateway() {
    super("kashier");
  }

  public static Map<String, Supplier<Gateway>> constructors() {
    return Map.of("kashier", KashierGateway::new);
  }

  private static String api(DriverConfig config) {
    return config.baseUrl("https://test-api.kashier.io", "https://api.kashier.io");
  }

  private static String fep(DriverConfig config) {
    String u = config.get("fep_url");
    if (u == null) {
      u = config.mode() == Mode.LIVE ? "https://fep.kashier.io" : "https://test-fep.kashier.io";
    }
    return u.replaceAll("/+$", "");
  }

  private static String asciiUpper(String s) {
    StringBuilder sb = new StringBuilder(s.length());
    for (char c : s.toCharArray()) {
      sb.append(c >= 'a' && c <= 'z' ? (char) (c - 32) : c);
    }
    return sb.toString();
  }

  private static String asciiLower(String s) {
    StringBuilder sb = new StringBuilder(s.length());
    for (char c : s.toCharArray()) {
      sb.append(c >= 'A' && c <= 'Z' ? (char) (c + 32) : c);
    }
    return sb.toString();
  }

  private static boolean asciiEqualFold(String a, String b) {
    return asciiLower(a).equals(asciiLower(b));
  }

  /**
   * The order hash Kashier's hosted page and Direct API check: {@code hex(HMAC_SHA256(api_key,
   * "/?payment={mid}.{order}.{amount}.{currency}"))}, with {@code .{customer_reference}} appended
   * when the payment saves or uses a card token.
   */
  public static String orderHash(
      String apiKey,
      String merchantId,
      String order,
      String amount,
      String currency,
      String customerReference) {
    String path = "/?payment=" + merchantId + "." + order + "." + amount + "." + currency;
    if (customerReference != null) {
      path += "." + customerReference;
    }
    return Signatures.hmacSha256Hex(apiKey, path);
  }

  /**
   * The {@code Kashier-Hash} of the saved-card (tokenization) API: {@code hex(HMAC_SHA256(api_key,
   * "/?tokenization={mid}.{customer_reference}"))}.
   */
  public static String tokenizationHash(
      String apiKey, String merchantId, String customerReference) {
    return Signatures.hmacSha256Hex(
        apiKey, "/?tokenization=" + merchantId + "." + customerReference);
  }

  /**
   * Whether value is a Kashier order id (a UUID) rather than a payment session id: a saved-card
   * charge has no session, and its provider reference is the order id.
   */
  public static boolean isOrderId(String value) {
    String[] parts = value.split("-", -1);
    if (parts.length != 5) {
      return false;
    }
    int[] lengths = {8, 4, 4, 4, 12};
    for (int i = 0; i < 5; i++) {
      if (parts[i].length() != lengths[i] || !parts[i].matches("[0-9a-fA-F]*")) {
        return false;
      }
    }
    return true;
  }

  private static List<String> stringKeys(Json data) {
    List<String> out = new ArrayList<>();
    if (JsonText.pointer(data, "/signatureKeys") instanceof Json.Arr a) {
      for (Json k : a) {
        if (k instanceof Json.Str s) {
          out.add(s.value());
        }
      }
    }
    return out;
  }

  /**
   * The string a webhook is signed over: {@code data.signatureKeys} sorted, {@code
   * key=rfc3986(value)} joined with {@code &}.
   */
  public static String webhookSignatureString(Json data) {
    List<String> keys = stringKeys(data);
    keys.sort(JsonCodec::compareKeys);
    Json.Obj obj = data instanceof Json.Obj o ? o : new Json.Obj();
    List<String> parts = new ArrayList<>();
    for (String key : keys) {
      String value = obj.has(key) ? signedText(obj.get(key)) : "";
      parts.add(key + "=" + Signatures.rfc3986(value));
    }
    return String.join("&", parts);
  }

  /**
   * A value as Kashier's Node servers write it into the signed string: whole numbers without a
   * fraction ({@code 100.0} is {@code 100}), everything else as valueText.
   */
  private static String signedText(Json value) {
    if (value instanceof Json.Num n) {
      String t = n.text();
      boolean isInt = false;
      if (t.matches("-?\\d+")) {
        BigInteger b = new BigInteger(t);
        isInt = b.compareTo(I64_MIN) >= 0 && b.compareTo(U64_MAX) <= 0;
      }
      if (!isInt) {
        double f;
        try {
          f = Double.parseDouble(t);
        } catch (NumberFormatException e) {
          f = Double.NaN;
        }
        if (Double.isFinite(f) && f == Math.rint(f) && Math.abs(f) < 1e15) {
          return Long.toString((long) f);
        }
      }
    }
    return JsonText.valueText(value);
  }

  private static List<Header> headers(DriverConfig config) {
    String secret = config.secret("secret_key");
    String apiKey = config.secret("api_key");
    return List.of(new Header("Authorization", secret), new Header("api-key", apiKey));
  }

  private static String allowedMethods(List<Method> methods) {
    List<String> out = new ArrayList<>();
    for (Method method : methods) {
      String value =
          switch (method.type()) {
            case "card", "meeza" -> "card";
            case "wallet" -> "wallet";
            case "bank_installments" -> "bank_installments";
            case "bnpl" -> "valu".equals(method.provider()) ? "bnpl[valu]" : "bnpl";
            case "apple_pay" -> "apple_pay";
            case "instapay" -> "instapay";
            case "other" -> method.value() == null ? "" : method.value();
            default -> null;
          };
      if (value != null && !out.contains(value)) {
        out.add(value);
      }
    }
    return out.isEmpty() ? null : String.join(",", out);
  }

  /** A Kashier session or transaction status as a payment status. */
  public static Status statusOf(String raw) {
    return switch (asciiUpper(raw)) {
      case "PAID", "SUCCESS", "SUCCESSFUL", "CAPTURED" -> Status.PAID;
      case "AUTHORIZED" -> Status.AUTHORIZED;
      case "REFUNDED" -> Status.REFUNDED;
      case "PARTIALLY_REFUNDED" -> Status.PARTIALLY_REFUNDED;
      case "VOIDED", "REVERSED" -> Status.VOIDED;
      case "FAILED", "FAILURE", "REJECTED" -> Status.FAILED;
      case "EXPIRED", "ABANDONED" -> Status.EXPIRED;
      case "CANCELLED", "CANCELED" -> Status.CANCELLED;
      default -> Status.PENDING;
    };
  }

  private static Method methodOf(Json data) {
    String raw = JsonText.text(data, "/method");
    if (raw == null) {
      return null;
    }
    String method = asciiLower(raw);
    return switch (method) {
      case "card" -> Method.CARD;
      case "wallet" -> Method.wallet("any");
      case "bank_installments", "installments" -> Method.simple("bank_installments");
      case "valu" -> Method.bnpl("valu");
      case "bnpl" -> Method.bnpl("any");
      default -> Method.other(method);
    };
  }

  private static String[] errorFields(Json body) {
    String code = JsonText.firstText(body, "/status", "/error/code", "/response/code");
    String message =
        JsonText.firstText(body, "/message", "/error/message", "/response/message", "/messages/en");
    return new String[] {code == null ? "" : code, message == null ? "" : message};
  }

  private static Money amountOf(Json value, String path, String currency) {
    String cur = "EGP";
    if (currency != null) {
      try {
        cur = Money.parseCurrency(currency);
      } catch (EgypayException e) {
        // keep EGP
      }
    }
    Json found = JsonText.pointer(value, path);
    if (found == null) {
      return null;
    }
    try {
      return Money.fromJsonMajor(found, cur);
    } catch (RuntimeException e) {
      return null;
    }
  }

  private static OperationStatus operationOf(String value) {
    return switch (asciiUpper(value)) {
      case "SUCCESS" -> OperationStatus.SUCCEEDED;
      case "PENDING", "REFUND_PENDING", "INITIATED" -> OperationStatus.PENDING;
      case "FAILURE", "FAILED", "DECLINED", "ERROR", "REJECTED" -> OperationStatus.FAILED;
      default -> null;
    };
  }

  /**
   * The outcome of a refund, void or capture answer: {@code response.result} when present, else
   * {@code response.status}, else the top-level {@code status}.
   */
  public static OperationStatus operationStatus(Json body) {
    String result = JsonText.text(body, "/response/result");
    if (result != null) {
      OperationStatus outcome = operationOf(result);
      return outcome != null ? outcome : OperationStatus.FAILED;
    }
    String status = JsonText.text(body, "/response/status");
    if (status != null) {
      OperationStatus outcome = operationOf(status);
      if (outcome != null) {
        return outcome;
      }
    }
    String top = JsonText.text(body, "/status");
    if (top != null) {
      OperationStatus outcome = operationOf(top);
      if (outcome != null) {
        return outcome;
      }
    }
    return OperationStatus.FAILED;
  }

  private static boolean wantsSavedCard(CheckoutRequest request) {
    return request.optionBool("save_card");
  }

  /** The customer reference a saved card lives under: the customer's own id. */
  private static String customerReference(CheckoutRequest request) {
    String id = request.customer().id();
    if (id == null || id.isEmpty()) {
      throw EgypayException.invalidRequest("a Kashier saved card needs the customer's id");
    }
    return id;
  }

  /** A Kashier order status (the reconciliation vocabulary) as a payment status. */
  private static Status orderStatusOf(String raw) {
    String upper = asciiUpper(raw);
    return switch (upper) {
      case "CAPTURED" -> Status.PAID;
      case "INITIATED", "PENDING", "AUTHENTICATION_INITIATED" -> Status.PENDING;
      default -> statusOf(upper);
    };
  }

  private static String composite(String order, String transaction) {
    if (order != null && transaction != null) {
      return order + ":" + transaction;
    }
    return order;
  }

  /** The inquiry a transaction record (the transactions API) answers. */
  private static Inquiry transactionInquiry(Json record, PaymentRef payment) {
    String rawStatus = JsonText.firstText(record, "/lastStatus", "/status");
    if (rawStatus == null) {
      rawStatus = "UNKNOWN";
    }
    Status status;
    if (asciiEqualFold(rawStatus, "Approved")) {
      status = Status.PAID;
    } else if (asciiEqualFold(rawStatus, "Rejected")) {
      status = Status.FAILED;
    } else {
      status = orderStatusOf(rawStatus);
    }
    Inquiry inquiry = new Inquiry(status, rawStatus);
    inquiry.reference(payment.reference());
    String order = JsonText.firstText(record, "/id", "/order/orderId");
    inquiry.providerReference(order);
    inquiry.transactionId(composite(order, JsonText.text(record, "/transactionId")));
    String currency = JsonText.text(record, "/currency");
    for (String path : List.of("/totalCapturedAmount", "/totalAuthorizedAmount", "/amount")) {
      Money m = amountOf(record, path, currency);
      if (m != null && m.minor() > 0) {
        inquiry.amount(m);
        break;
      }
    }
    Money refunded = amountOf(record, "/totalRefundedAmount", currency);
    if (refunded != null && refunded.minor() > 0) {
      inquiry.refunded(refunded);
    }
    inquiry.method(methodOf(record));
    inquiry.raw(Redact.value(record, List.of()));
    return inquiry;
  }

  private static Integer parseUintBits(String s, int max) {
    if (!s.matches("[0-9]+")) {
      return null;
    }
    BigInteger n = new BigInteger(s);
    return n.compareTo(BigInteger.valueOf(max)) <= 0 ? n.intValue() : null;
  }

  /**
   * The saved card token names in a Retrieve-tokens answer for customer, with the brand from the
   * payment's transaction record; null when the customer's list doesn't hold it.
   */
  public static CardToken savedCardOf(Json body, String token, String customer, Json record) {
    if (!(JsonText.pointer(body, "/response/paymentMethods") instanceof Json.Arr methods)) {
      return null;
    }
    Json saved = null;
    for (Json method : methods) {
      String cardToken = JsonText.text(method, "/card/cardToken");
      if (cardToken == null || !cardToken.equals(token)) {
        continue;
      }
      String owner = JsonText.text(method, "/customer/reference");
      if (owner != null && !owner.equals(customer)) {
        continue;
      }
      saved = method;
      break;
    }
    if (saved == null) {
      return null;
    }
    CardToken out = new CardToken(token);
    String number = JsonText.firstText(saved, "/card/number");
    if (number == null) {
      number = JsonText.text(record, "/sourceOfFunds/cardInfo/maskedCard");
    }
    String digits = number == null ? "" : number.replaceAll("[^0-9]", "");
    if (digits.length() >= 4) {
      out.lastFour(digits.substring(digits.length() - 4));
    }
    out.brand(JsonText.text(record, "/sourceOfFunds/cardInfo/cardBrand"));
    String month = JsonText.text(saved, "/card/expiry/month");
    if (month != null) {
      Integer n = parseUintBits(month, 255);
      if (n != null) {
        out.expiryMonth(n);
      }
    }
    String year = JsonText.text(saved, "/card/expiry/year");
    if (year != null) {
      Integer n = parseUintBits(year, 65535);
      if (n != null) {
        out.expiryYear(n < 100 ? n + 2000 : n);
      }
    }
    return out;
  }

  /**
   * The checkout a pay-with-token answer describes: settled on creation ({@code CAPTURED}), held
   * ({@code AUTHORIZED}), waiting for 3-D Secure ({@code AUTHENTICATION_INITIATED} with a redirect
   * URL), or declined.
   */
  private static Checkout tokenChargeCheckout(
      DriverConfig config, CheckoutRequest request, Http http, Json sent, Json body) {
    Json response = JsonText.pointer(body, "/response");
    if (response == null) {
      response = Json.NULL;
    }
    String st = JsonText.text(response, "/status");
    if (st == null) {
      st = JsonText.text(body, "/status");
    }
    String rawStatus = asciiUpper(st == null ? "" : st);
    String order = JsonText.text(response, "/orderId");
    String redirectUrl =
        JsonText.firstText(response, "/authentication/redirectUrl", "/authentication/redirectURL");
    Action awaiting = Action.awaitApproval("saved_card", null);
    Status status;
    Action action;
    switch (rawStatus) {
      case "CAPTURED", "SUCCESS" -> {
        status = Status.PAID;
        action = awaiting;
      }
      case "AUTHORIZED" -> {
        status = Status.AUTHORIZED;
        action = awaiting;
      }
      case "AUTHENTICATION_INITIATED", "PENDING", "INITIATED" -> {
        if (redirectUrl != null) {
          status = Status.REQUIRES_ACTION;
          action = Action.redirect(redirectUrl);
        } else {
          status = Status.PENDING;
          action = awaiting;
        }
      }
      case "FAILURE", "FAILED", "DECLINED", "REJECTED", "ERROR" ->
          // Kashier answered and turned the charge down: nothing was taken.
          throw http.providerError(
              new ProviderResponse(402, body, JsonCodec.encode(body), true),
              KashierGateway::errorFields);
      default -> {
        // An answer this driver doesn't know: not settled, not refused; reconciliation asks.
        status = Status.PENDING;
        action = awaiting;
      }
    }
    // What settles is what Kashier says it charged, not what was asked.
    Money amount = request.amount();
    if (status == Status.PAID || status == Status.AUTHORIZED) {
      Money m = amountOf(response, "/amount", JsonText.text(response, "/currency"));
      if (m == null) {
        throw EgypayException.decode(config.name(), "the token charge answer has no amount");
      }
      amount = m;
    }
    return new Checkout(
        config.name(),
        request.reference(),
        order,
        status,
        action,
        amount,
        http.redact(sent),
        http.redact(body));
  }

  private static String truncate(String s, int n) {
    int count = s.codePointCount(0, s.length());
    return count <= n ? s : s.substring(0, s.offsetByCodePoints(0, n));
  }

  private static Json.Obj withReference(CheckoutRequest request) {
    Json.Obj out = request.metadata().copy();
    out.put("reference", request.reference());
    return out;
  }

  private static final DateTimeFormatter MILLIS =
      DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS").withZone(ZoneOffset.UTC);

  /** An RFC 3339 UTC time with the fraction's trailing zeros dropped. */
  private static String rfc3339(long ms) {
    String t = MILLIS.format(Instant.ofEpochMilli(ms));
    int dot = t.lastIndexOf('.');
    String fraction = t.substring(dot + 1).replaceAll("0+$", "");
    return (fraction.isEmpty() ? t.substring(0, dot) : t.substring(0, dot + 1) + fraction) + "Z";
  }

  private static Inquiry inquireSession(
      Ctx ctx, DriverConfig config, PaymentRef payment, String session) {
    List<Header> hdrs = headers(config);
    Http http = new Http(config);
    ProviderResponse response =
        http.ensure(
            http.get(ctx, api(config) + "/v3/payment/sessions/" + session + "/payment", hdrs),
            KashierGateway::errorFields);
    Json body = response.body();
    if (body instanceof Json.Obj o && o.has("data")) {
      body = o.get("data");
    }
    String rawStatus = JsonText.text(body, "/status");
    if (rawStatus == null) {
      rawStatus = "UNKNOWN";
    }
    Inquiry inquiry = new Inquiry(statusOf(rawStatus), rawStatus);
    String ref = JsonText.firstText(body, "/merchantOrderId", "/order");
    inquiry.reference(ref != null ? ref : payment.reference());
    inquiry.providerReference(session);
    // The documented session payment carries Kashier's `orderId` ("NA" until there is one) and
    // no transaction id: a refund then targets the order's pay transaction.
    String order = JsonText.text(body, "/kashierOrderId");
    if (order == null) {
      order = JsonText.text(body, "/orderId");
    }
    if (order != null && asciiEqualFold(order, "NA")) {
      order = null;
    }
    inquiry.transactionId(composite(order, JsonText.text(body, "/transactionId")));
    inquiry.amount(amountOf(body, "/amount", JsonText.text(body, "/currency")));
    inquiry.method(methodOf(body));
    inquiry.raw(http.redact(response.body()));
    return inquiry;
  }

  /**
   * The newest payment transaction Kashier recorded for reference (the transactions API matches the
   * merchant order id partially: only an exact match counts).
   */
  private static Json findTransaction(Ctx ctx, DriverConfig config, String reference) {
    String secret = config.secret("secret_key");
    Http http = new Http(config);
    ProviderResponse response =
        http.ensure(
            http.get(
                ctx,
                api(config) + "/v2/aggregator/transactions",
                List.of(new Header("Authorization", secret)),
                List.of(
                    QueryPair.of("search", reference),
                    QueryPair.of("sortType", "-1"),
                    QueryPair.of("limit", "50"))),
            KashierGateway::errorFields);
    Json list = null;
    if (response.body() instanceof Json.Obj o) {
      list = o.has("body") ? o.get("body") : o.get("data");
    }
    if (!(list instanceof Json.Arr records)) {
      return null;
    }
    for (Json record : records) {
      String id = JsonText.text(record, "/merchantOrderId");
      if (id == null || !id.equals(reference)) {
        continue;
      }
      String kind = JsonText.text(record, "/type");
      if (kind != null && !asciiEqualFold(kind, "PAYMENT")) {
        continue;
      }
      return record;
    }
    return null;
  }

  /** Reads a payment with no session (a saved-card charge) from Kashier's transaction record. */
  private static Inquiry inquireTransaction(Ctx ctx, DriverConfig config, PaymentRef payment) {
    Json record = findTransaction(ctx, config, payment.reference());
    if (record == null) {
      // Nothing recorded (yet): neither paid nor failed.
      return new Inquiry(Status.PENDING, "NOT_FOUND").reference(payment.reference());
    }
    return transactionInquiry(record, payment);
  }

  /**
   * The card a paid payment saved: the token on Kashier's transaction record, kept only if the
   * customer's saved-card list holds it (so a one-time token never becomes a saved card).
   */
  private static CardToken savedCard(
      Ctx ctx, DriverConfig config, PaymentRef payment, String customer) {
    Json record = findTransaction(ctx, config, payment.reference());
    if (record == null) {
      return null;
    }
    String token = JsonText.text(record, "/sourceOfFunds/cardInfo/cardDataToken");
    if (token == null) {
      return null;
    }
    String apiKey = config.secret("api_key");
    String merchantId = config.require("merchant_id");
    Http http = new Http(config);
    ProviderResponse response =
        http.ensure(
            http.get(
                ctx,
                fep(config) + "/v3/cards/customer",
                List.of(new Header("Kashier-Hash", tokenizationHash(apiKey, merchantId, customer))),
                List.of(
                    QueryPair.of("customerReference", customer),
                    QueryPair.of("merchantId", merchantId))),
            KashierGateway::errorFields);
    return savedCardOf(response.body(), token, customer, record);
  }

  private static OperationResult operate(
      Ctx ctx,
      DriverConfig config,
      PaymentRef payment,
      Json.Obj body,
      Json.Obj transaction,
      Money amount) {
    // A saved-card charge settles on creation with only Kashier's order id.
    String target;
    if (payment.transactionId() != null && !payment.transactionId().isEmpty()) {
      target = payment.transactionId();
    } else if (payment.providerReference() != null && isOrderId(payment.providerReference())) {
      target = payment.providerReference();
    } else {
      target = payment.requireTransactionId(config.name());
    }
    String order = target;
    int colon = target.indexOf(':');
    if (colon != -1) {
      transaction.put("targetTransactionId", target.substring(colon + 1));
      order = target.substring(0, colon);
    }
    // No transaction id: Kashier refunds (or voids) the order's pay transaction.
    String secret = config.secret("secret_key");
    Http http = new Http(config);
    ProviderResponse response =
        http.ensure(
            http.putJson(
                ctx,
                fep(config) + "/v3/orders/" + order,
                List.of(new Header("Authorization", secret)),
                body),
            KashierGateway::errorFields);
    return new OperationResult(
        operationStatus(response.body()),
        JsonText.firstText(response.body(), "/response/transactionId", "/transactionId"),
        amount,
        http.redact(response.body()));
  }

  @Override
  public ConfigKeys configKeys() {
    return new ConfigKeys(
        List.of("secret_key", "api_key"),
        List.of("merchant_id", "base_url", "fep_url", "save_card_mode", "token_interaction_source"),
        List.of("secret_key", "api_key", "merchant_id"));
  }

  @Override
  public Capabilities capabilities() {
    return new Capabilities(
        List.of(
            Operation.CHECKOUT,
            Operation.INQUIRE,
            Operation.REFUND,
            Operation.VOID,
            Operation.WEBHOOK,
            Operation.RETURN,
            Operation.CHARGE_SAVED_CARD),
        List.of("card", "wallet", "bank_installments", "bnpl", "apple_pay", "meeza", "instapay"),
        true,
        false,
        true,
        CurrencyFacts.of());
  }

  /** Creates a payment session and returns its hosted page. */
  @Override
  public Checkout checkout(Ctx ctx, DriverConfig config, CheckoutRequest request) {
    List<Header> hdrs = headers(config);
    String merchantId = config.require("merchant_id");
    if (request.returnUrl() == null) {
      throw EgypayException.invalidRequest("Kashier needs a return URL (merchantRedirect)");
    }
    long seconds = request.expiresIn() != null ? request.expiresIn() : 3600L;
    long nowMs = ctx.now().toEpochMilli();
    long nowUnix = Math.floorDiv(nowMs, 1000L);
    if (seconds > MAX_UNIX - nowUnix) {
      throw EgypayException.invalidRequest("the expiry of " + seconds + " seconds is out of range");
    }
    String expireAt = rfc3339(nowMs + seconds * 1000L);
    Json.Obj customer =
        Json.obj(
            "email",
            request.customer().email(),
            "reference",
            request.customer().id() != null ? request.customer().id() : request.reference());
    Json.Obj body =
        Json.obj(
            "expireAt",
            expireAt,
            "maxFailureAttempts",
            3L,
            "paymentType",
            "credit",
            "amount",
            request.amount().decimal(),
            "currency",
            request.amount().currency(),
            "order",
            request.reference(),
            "merchantId",
            merchantId,
            "merchantRedirect",
            request.returnUrl(),
            "type",
            "one-time",
            "display",
            request.language(),
            "interactionSource",
            "ECOMMERCE",
            "customer",
            customer,
            "metaData",
            withReference(request));
    if (request.webhookUrl() != null) {
      body.put("serverWebhook", request.webhookUrl());
    }
    String methods = allowedMethods(request.methods());
    if (methods != null) {
      body.put("allowedMethods", methods);
    }
    if (request.description() != null) {
      body.put("description", truncate(request.description(), 119));
    }
    if (wantsSavedCard(request)) {
      // Kashier saves the card under the customer reference: it must be the customer's own id,
      // the same one a later charge sends.
      customer.put("reference", customerReference(request));
      String mode = config.getOr("save_card_mode", "forced");
      if (!mode.equals("forced") && !mode.equals("optional")) {
        throw EgypayException.config(
            "Kashier option save_card_mode must be `forced` or `optional`, not `" + mode + "`");
      }
      body.put("saveCard", mode);
    }
    Http http = new Http(config);
    ProviderResponse response =
        http.ensure(
            http.postJson(ctx, api(config) + "/v3/payment/sessions", hdrs, body),
            KashierGateway::errorFields);
    String session = JsonText.firstText(response.body(), "/_id", "/data/_id", "/id");
    if (session == null) {
      throw EgypayException.decode(config.name(), "the session has no _id");
    }
    String link = JsonText.firstText(response.body(), "/sessionUrl", "/data/sessionUrl");
    if (link == null) {
      throw EgypayException.decode(config.name(), "the session has no sessionUrl");
    }
    return new Checkout(
        config.name(),
        request.reference(),
        session,
        Status.PENDING,
        Action.hostedSession(session, link, null, null),
        request.amount(),
        http.redact(body),
        http.redact(response.body()));
  }

  /**
   * Reads the payment session, or the transaction record of a payment with no session (a saved-card
   * charge); a paid payment that saves a card reads the saved card too.
   */
  @Override
  public Inquiry inquire(Ctx ctx, DriverConfig config, PaymentRef payment) {
    Inquiry inquiry =
        payment.providerReference() != null && !isOrderId(payment.providerReference())
            ? inquireSession(ctx, config, payment, payment.providerReference())
            // A saved-card charge (or a charge whose answer was lost): no session to ask.
            : inquireTransaction(ctx, config, payment);
    if ((inquiry.status() == Status.PAID || inquiry.status() == Status.AUTHORIZED)
        && payment.saveCardFor() != null) {
      try {
        inquiry.card(savedCard(ctx, config, payment, payment.saveCardFor()));
      } catch (RuntimeException error) {
        LOG.log(
            System.Logger.Level.WARNING,
            "egypay kashier saved card lookup failed for {0}: {1}",
            payment.reference(),
            error.getMessage());
      }
    }
    return inquiry;
  }

  /** Charges a saved card with the pay-with-token API. */
  @Override
  public Checkout chargeSaved(
      Ctx ctx, DriverConfig config, CheckoutRequest request, CardToken cardToken) {
    String apiKey = config.secret("api_key");
    String merchantId = config.require("merchant_id");
    String customer = customerReference(request);
    String token = cardToken.token();
    if (token == null || token.isEmpty()) {
      throw EgypayException.invalidRequest("an empty Kashier card token");
    }
    String amount = request.amount().decimal();
    String currency = request.amount().currency();
    String hash = orderHash(apiKey, merchantId, request.reference(), amount, currency, customer);
    String source = config.getOr("token_interaction_source", "MOTO");
    Json.Obj reconciliation = new Json.Obj();
    if (request.webhookUrl() != null) {
      reconciliation.put("webhookUrl", request.webhookUrl());
    }
    if (request.returnUrl() != null) {
      reconciliation.put("merchantRedirect", request.returnUrl());
      reconciliation.put("redirect", true);
    }
    Json.Obj order =
        Json.obj("reference", request.reference(), "amount", amount, "currency", currency);
    if (request.description() != null) {
      order.put("description", truncate(request.description(), 119));
    }
    boolean enable3ds = request.optionBool("enable_3ds");
    Json.Obj body =
        Json.obj(
            "apiOperation",
            "PAY",
            "paymentMethod",
            Json.obj("type", "CARD", "card", Json.obj("cardToken", token, "enable3DS", enable3ds)),
            "order",
            order,
            "customer",
            Json.obj("reference", customer),
            "interactionSource",
            source,
            "reconciliation",
            reconciliation,
            "metaData",
            withReference(request),
            "merchantId",
            merchantId,
            "timestamp",
            Long.toString(ctx.now().toEpochMilli()));
    Http http = new Http(config);
    ProviderResponse response =
        http.ensure(
            http.postJson(
                ctx, fep(config) + "/v3/orders", List.of(new Header("Kashier-Hash", hash)), body),
            KashierGateway::errorFields);
    return tokenChargeCheckout(config, request, http, body, response.body());
  }

  /** Refunds part or all of the order's pay transaction. */
  @Override
  public OperationResult refund(
      Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request) {
    Json.Obj transaction =
        Json.obj("amount", Json.num(JsonText.numberText(request.amount().decimal())));
    Json.Obj body =
        Json.obj(
            "apiOperation",
            "REFUND",
            "reason",
            request.reason() != null ? request.reason() : "Refund",
            "transaction",
            transaction);
    return operate(ctx, config, payment, body, transaction, request.amount());
  }

  /** Voids the order's pay transaction. */
  @Override
  public OperationResult voidPayment(Ctx ctx, DriverConfig config, PaymentRef payment) {
    Json.Obj transaction = new Json.Obj();
    Json.Obj body = Json.obj("apiOperation", "VOID", "transaction", transaction);
    return operate(ctx, config, payment, body, transaction, payment.amount());
  }

  /** Verifies and reads an {@code x-kashier-signature} webhook. */
  @Override
  public WebhookEvent parseWebhook(Ctx ctx, DriverConfig config, IncomingRequest request) {
    String apiKey = config.secret("api_key");
    String received = request.header(SIGNATURE_HEADER);
    if (received == null) {
      throw EgypayException.missingSignature(config.name());
    }
    Json payload = request.json(config.name());
    if (!(payload instanceof Json.Obj p) || !p.has("data")) {
      throw EgypayException.decode(config.name(), "the webhook has no `data`");
    }
    Json data = p.get("data");
    if (!(JsonText.pointer(data, "/signatureKeys") instanceof Json.Arr rawKeys)
        || rawKeys.isEmpty()) {
      // Without the signed key list nothing can be verified: fail closed.
      throw EgypayException.missingSignature(config.name());
    }
    String expected = Signatures.hmacSha256Hex(apiKey, webhookSignatureString(data));
    if (!Signatures.hexEq(expected, received)) {
      throw EgypayException.invalidSignature(config.name());
    }
    // Everything used to locate or settle the payment must be signed.
    List<String> signed = stringKeys(data);
    for (String key : SIGNED_WEBHOOK_KEYS) {
      if (!signed.contains(key)) {
        throw EgypayException.missingSignature(config.name());
      }
    }
    String ev = JsonText.text(payload, "/event");
    String eventName = asciiLower(ev == null ? "pay" : ev);
    String st = JsonText.text(data, "/status");
    String outcome = asciiUpper(st == null ? "" : st);
    String kind = "payment";
    Status status;
    boolean success = outcome.equals("SUCCESS");
    boolean isRefund = eventName.equals("refund") || eventName.equals("partial_refund");
    boolean isVoid = eventName.equals("void") || eventName.equals("reversal");
    if (eventName.equals("refund") && success) {
      kind = "refund";
      status = Status.REFUNDED;
    } else if (eventName.equals("partial_refund") && success) {
      kind = "refund";
      status = Status.PARTIALLY_REFUNDED;
    } else if (isVoid && success) {
      kind = "void";
      status = Status.VOIDED;
    } else if (isRefund) {
      // A failed or pending refund/void leaves the payment as it was.
      kind = "refund";
      status = Status.PAID;
    } else if (isVoid) {
      kind = "void";
      status = Status.PAID;
    } else if (eventName.equals("reject") && success) {
      // A successful `reject` turns the payment down (an instalment or BNPL application).
      status = Status.FAILED;
    } else if (eventName.equals("authorize") && success) {
      status = Status.AUTHORIZED;
    } else if (success) {
      status = Status.PAID;
    } else if (outcome.equals("FAILURE")) {
      status = Status.FAILED;
    } else {
      status = statusOf(outcome);
    }
    String tx = JsonText.text(data, "/transactionId");
    String transaction = tx == null ? "" : tx;
    WebhookEvent event =
        new WebhookEvent(
            config.name(),
            status,
            eventName + ":" + outcome,
            transaction + ":" + eventName + ":" + outcome);
    event.kind(kind);
    event.reference(JsonText.text(data, "/merchantOrderId"));
    event.providerReference(JsonText.text(data, "/kashierOrderId"));
    if (event.providerReference() != null) {
      event.transactionId(event.providerReference() + ":" + transaction);
    }
    event.amount(amountOf(data, "/amount", JsonText.text(data, "/currency")));
    event.method(methodOf(data));
    event.raw(Redact.value(payload, config.secretValues()));
    return event;
  }

  /** Verifies a signed redirect. */
  @Override
  public ReturnOutcome verifyReturn(Ctx ctx, DriverConfig config, IncomingRequest request) {
    String apiKey = config.secret("api_key");
    Map<String, String> fields = request.fields();
    String received = fields.get("signature");
    if (received == null) {
      throw EgypayException.missingSignature(config.name());
    }
    // Absent is `null`; present but empty stays empty (the docs' sample).
    List<String> parts = new ArrayList<>();
    for (String key : REDIRECT_FIELDS) {
      String v = fields.get(key);
      parts.add(key + "=" + (v == null ? "null" : v));
    }
    String message = String.join("&", parts);
    if (!Signatures.hexEq(Signatures.hmacSha256Hex(apiKey, message), received)) {
      throw EgypayException.invalidSignature(config.name());
    }
    return new ReturnOutcome(fields.get("merchantOrderId"), fields.get("orderId"), true);
  }
}
