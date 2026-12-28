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
import io.github.engabdelrahmanmostafa.egypay.json.JsonText;
import io.github.engabdelrahmanmostafa.egypay.signature.Signatures;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * XPay (xpay.app): hosted Checkout Sessions (cards, ValU, Fawry reference, Apple Pay), session
 * inquiry, refunds, cancelling an uncaptured payment, and {@code XPay-Signature} webhooks.
 *
 * <p>Credentials: {@code secret_key} (sent as {@code Authorization: Bearer}) and {@code
 * webhook_secret}. Options: {@code base_url}, {@code api_version}, {@code webhook_tolerance}
 * (seconds; {@code 0} turns the check off). The signature covers the whole raw body and a
 * timestamp, so a verified {@code checkout.session.*} event settles the payment directly. Amounts
 * are in minor units.
 */
public final class XpayGateway extends BaseGateway {
  /** The webhook signature header: {@code t=<unix seconds>,v1=<hex>}. */
  public static final String SIGNATURE_HEADER = "xpay-signature";

  /** The API version the driver is written against (sent as {@code X-API-Version}). */
  public static final String API_VERSION = "2026-12-10";

  /** The replay window XPay's webhook docs ask receivers to enforce, in seconds. */
  public static final long DEFAULT_TOLERANCE = 300;

  /** The query parameter added to the return URL. */
  public static final String RETURN_SESSION_PARAM = "session_id";

  private static final String HOST = "https://api.xpay.app";

  public XpayGateway() {
    super("xpay");
  }

  public static Map<String, Supplier<Gateway>> constructors() {
    return Map.of("xpay", XpayGateway::new);
  }

  private static String base(DriverConfig config) {
    return config.baseUrl(HOST, HOST);
  }

  private static List<Header> headers(DriverConfig config) {
    String key = config.secret("secret_key");
    List<Header> out = new ArrayList<>();
    out.add(new Header("Authorization", "Bearer " + key));
    out.add(new Header("X-API-Version", config.getOr("api_version", API_VERSION)));
    return out;
  }

  /** The bytes a webhook is signed over: {@code "{t}.{raw body}"}. */
  public static byte[] signedPayload(String timestamp, byte[] body) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.writeBytes((timestamp + ".").getBytes(StandardCharsets.UTF_8));
    out.writeBytes(body);
    return out.toByteArray();
  }

  /** The {@code XPay-Signature} header for a body signed at a timestamp with a secret. */
  public static String signatureHeaderFor(String secret, BigInteger timestamp, byte[] body) {
    String t = timestamp.toString();
    return "t="
        + t
        + ",v1="
        + Signatures.hmacSha256Hex(secret.getBytes(StandardCharsets.UTF_8), signedPayload(t, body));
  }

  /** A parsed {@code XPay-Signature} header. */
  public record SignatureHeader(String timestamp, List<String> signatures) {}

  private static boolean allDigits(String s) {
    return s.chars().allMatch(c -> c >= '0' && c <= '9');
  }

  /**
   * An {@code XPay-Signature} header's timestamp and {@code v1} signatures; null when either part
   * is missing or the timestamp isn't digits.
   */
  public static SignatureHeader parseSignatureHeader(String header) {
    String timestamp = "";
    boolean found = false;
    List<String> signatures = new ArrayList<>();
    for (String part : header.split(",", -1)) {
      String trimmed = part.trim();
      int eq = trimmed.indexOf('=');
      if (eq == -1) {
        continue;
      }
      String key = trimmed.substring(0, eq);
      String value = trimmed.substring(eq + 1);
      if (key.equals("t") && !value.isEmpty() && allDigits(value)) {
        timestamp = value;
        found = true;
      } else if (key.equals("v1") && !value.isEmpty()) {
        signatures.add(value.toLowerCase(Locale.ROOT));
      }
    }
    if (!found || signatures.isEmpty()) {
      return null;
    }
    return new SignatureHeader(timestamp, signatures);
  }

  /** The XPay {@code paymentMethodTypes} value of a method. */
  public static String methodType(Method method) {
    switch (method.type()) {
      case "card":
        return "card";
      case "fawry_reference":
        return "fawry";
      case "bnpl":
        if ("valu".equals(method.provider()) || "any".equals(method.provider())) {
          return "valu";
        }
        break;
      case "apple_pay":
        return "apple_pay";
      case "other":
        return method.value() == null ? "" : method.value();
      default:
        break;
    }
    throw EgypayException.invalidRequest(
        "XPay checkout sessions don't offer " + method + " (card, fawry, valu, apple_pay)");
  }

  private static Method methodOf(String value) {
    String lower = value.toLowerCase(Locale.ROOT);
    return switch (lower) {
      case "card" -> Method.CARD;
      case "fawry" -> Method.simple("fawry_reference");
      case "valu" -> Method.bnpl("valu");
      case "apple_pay" -> Method.simple("apple_pay");
      default -> Method.other(lower);
    };
  }

  /** A Checkout Session's status from its {@code status} and {@code paymentStatus}. */
  public static Status sessionStatus(String status, String paymentStatus) {
    if (paymentStatus.toLowerCase(Locale.ROOT).equals("paid")) {
      return Status.PAID;
    }
    if (status.toLowerCase(Locale.ROOT).equals("expired")) {
      return Status.EXPIRED;
    }
    return Status.PENDING;
  }

  private static String textOr(Json value, String path) {
    String t = JsonText.text(value, path);
    return t == null ? "" : t;
  }

  private static Long integer(Json value, String path) {
    Json v = JsonText.pointer(value, path);
    if (!(v instanceof Json.Num n)) {
      return null;
    }
    return n.asLong().orElse(null);
  }

  private static Json pointerOrNull(Json value, String path) {
    Json v = JsonText.pointer(value, path);
    return v == null ? Json.NULL : v;
  }

  private static Status settledStatus(Json session) {
    Status status = sessionStatus(textOr(session, "/status"), textOr(session, "/paymentStatus"));
    Json intent = pointerOrNull(session, "/paymentIntent");
    switch (textOr(intent, "/status").toLowerCase(Locale.ROOT)) {
      case "requires_capture", "uncaptured" -> {
        if (status != Status.PAID) {
          status = Status.AUTHORIZED;
        }
      }
      case "canceled", "cancelled" -> {
        if (status != Status.PAID) {
          status = Status.CANCELLED;
        }
      }
      default -> {}
    }
    if (status == Status.PAID) {
      Json charge = pointerOrNull(intent, "/latestCharge");
      Long a = integer(charge, "/amount");
      Long r = integer(charge, "/amountRefunded");
      long amount = a == null ? 0 : a;
      long refunded = r == null ? 0 : r;
      if (refunded > 0) {
        status = amount > 0 && refunded >= amount ? Status.REFUNDED : Status.PARTIALLY_REFUNDED;
      }
    }
    return status;
  }

  private static String currencyOf(Json value, String fallback) {
    String code = JsonText.text(value, "/currency");
    if (code != null) {
      try {
        return Money.parseCurrency(code);
      } catch (EgypayException e) {
        // fall back
      }
    }
    return fallback;
  }

  private static Money sessionAmount(Json session, String fallback) {
    Long total = integer(session, "/amountTotal");
    if (total == null) {
      return null;
    }
    Long fee = integer(session, "/totalDetails/amountPlatformFee");
    return new Money(total - (fee == null ? 0 : fee), currencyOf(session, fallback));
  }

  private static Method sessionMethod(Json session) {
    String kind =
        JsonText.firstText(
            session,
            "/paymentIntent/paymentMethod/type",
            "/paymentIntent/latestCharge/paymentMethodDetails/type");
    return kind == null ? null : methodOf(kind);
  }

  private static String[] errorFields(Json body) {
    String code = JsonText.firstText(body, "/error/code", "/error/type");
    String message = JsonText.firstText(body, "/error/message", "/message");
    return new String[] {code == null ? "" : code, message == null ? "" : message};
  }

  private static String returnUrlWithSession(String url) {
    String separator = url.contains("?") ? "&" : "?";
    return url + separator + RETURN_SESSION_PARAM + "={CHECKOUT_SESSION_ID}";
  }

  private static final BigInteger U64_MAX = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

  private static BigInteger tolerance(DriverConfig config) {
    String v = config.get("webhook_tolerance");
    if (v != null) {
      String t = v.trim();
      if (t.matches("\\+?\\d+")) {
        BigInteger n = new BigInteger(t.startsWith("+") ? t.substring(1) : t);
        if (n.compareTo(U64_MAX) <= 0) {
          return n;
        }
      }
    }
    return BigInteger.valueOf(DEFAULT_TOLERANCE);
  }

  private static String truncate(String s, int n) {
    int count = s.codePointCount(0, s.length());
    return count <= n ? s : s.substring(0, s.offsetByCodePoints(0, n));
  }

  @Override
  public ConfigKeys configKeys() {
    return new ConfigKeys(
        List.of("secret_key", "webhook_secret"),
        List.of("base_url", "api_version", "webhook_tolerance"),
        List.of("secret_key", "webhook_secret"));
  }

  @Override
  public Capabilities capabilities() {
    return new Capabilities(
        List.of(
            Operation.CHECKOUT,
            Operation.INQUIRE,
            Operation.REFUND,
            Operation.VOID,
            Operation.WEBHOOK),
        List.of("card", "fawry_reference", "bnpl", "apple_pay"),
        true,
        true,
        true,
        CurrencyFacts.of());
  }

  @Override
  public Checkout checkout(Ctx ctx, DriverConfig config, CheckoutRequest request) {
    List<Header> hdrs = headers(config);
    String currency = request.amount().currency();
    List<String> types = new ArrayList<>();
    for (Method method : request.methods()) {
      String kind = methodType(method);
      if (!types.contains(kind)) {
        types.add(kind);
      }
    }
    Json.Obj metadata = request.metadata().copy();
    metadata.put("reference", request.reference());
    Json.Obj afterCompletion = Json.obj("type", "hosted_confirmation");
    if (request.returnUrl() != null) {
      afterCompletion =
          Json.obj(
              "type",
              "redirect",
              "redirect",
              Json.obj("url", returnUrlWithSession(request.returnUrl())));
    }
    Customer customer = request.customer();
    Json.Obj details = Json.obj();
    String name = customer.fullName();
    if (!name.trim().isEmpty()) {
      details.put("name", name);
    }
    if (!customer.email().isEmpty()) {
      details.put("email", customer.email());
    }
    if (!customer.phone().isEmpty()) {
      details.put("phone", customer.phone());
    }
    Json.Arr lineItems = new Json.Arr();
    for (Item item : request.itemsOrTotal()) {
      lineItems.add(
          Json.obj(
              "quantity",
              item.quantity(),
              "priceData",
              Json.obj(
                  "currency",
                  currency,
                  "unitAmount",
                  item.unitPrice().minor(),
                  "productData",
                  Json.obj("name", truncate(item.name(), 255)))));
    }
    Json.Obj body =
        Json.obj(
            "mode", "payment",
            "uiMode", "hosted",
            "currency", currency,
            "lineItems", lineItems,
            "afterCompletion", afterCompletion,
            "locale", "ar".equals(request.language()) ? "ar" : "en",
            "metadata", metadata);
    if (!details.isEmpty()) {
      body.put("customerDetails", details);
    }
    if (customer.id() != null) {
      body.put("externalCustomerId", customer.id());
    }
    if (!types.isEmpty()) {
      body.put("paymentMethodTypes", types);
    }
    if (request.expiresIn() != null) {
      // XPay's minimum is 30 minutes.
      long minutes = Math.ceilDiv(request.expiresIn(), 60L);
      body.put("expiresAfterMinutes", Math.max(minutes, 30));
    }
    if (request.idempotencyKey() != null) {
      hdrs.add(new Header("Idempotency-Key", request.idempotencyKey()));
    }
    Http http = new Http(config);
    ProviderResponse response =
        http.ensure(
            http.postJson(ctx, base(config) + "/checkout/sessions", hdrs, body),
            XpayGateway::errorFields);
    String session = JsonText.text(response.body(), "/id");
    if (session == null) {
      throw EgypayException.decode(config.name(), "the session has no id");
    }
    String url = JsonText.text(response.body(), "/url");
    if (url == null) {
      throw EgypayException.decode(config.name(), "the session has no url");
    }
    return new Checkout(
        config.name(),
        request.reference(),
        session,
        Status.PENDING,
        Action.redirect(url),
        request.amount(),
        http.redact(body),
        http.redact(response.body()));
  }

  @Override
  public Inquiry inquire(Ctx ctx, DriverConfig config, PaymentRef payment) {
    String sessionId = payment.requireProviderReference(config.name());
    List<Header> hdrs = headers(config);
    Http http = new Http(config);
    ProviderResponse response =
        http.ensure(
            http.get(ctx, base(config) + "/checkout/sessions/" + sessionId, hdrs),
            XpayGateway::errorFields);
    Json session = response.body();
    String rawStatus = textOr(session, "/status") + ":" + textOr(session, "/paymentStatus");
    String reference = JsonText.text(session, "/metadata/reference");
    return new Inquiry(settledStatus(session), rawStatus)
        .reference(reference != null ? reference : payment.reference())
        .providerReference(sessionId)
        .transactionId(JsonText.firstText(session, "/paymentIntentId", "/paymentIntent/id"))
        .amount(sessionAmount(session, payment.amount().currency()))
        .method(sessionMethod(session))
        .raw(http.redact(response.body()));
  }

  @Override
  public OperationResult refund(
      Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request) {
    String intent = payment.requireTransactionId(config.name());
    Json.Obj body =
        Json.obj(
            "paymentIntentId",
            intent,
            "amount",
            request.amount().minor(),
            "reason",
            "requested_by_customer",
            "metadata",
            Json.obj("reference", payment.reference(), "refund", request.refundReference()));
    if (request.reason() != null) {
      body.put("description", truncate(request.reason(), 500));
    }
    List<Header> hdrs = headers(config);
    hdrs.add(new Header("Idempotency-Key", request.refundReference()));
    Http http = new Http(config);
    ProviderResponse response =
        http.ensure(
            http.postJson(ctx, base(config) + "/refunds", hdrs, body), XpayGateway::errorFields);
    OperationStatus status =
        switch (textOr(response.body(), "/status").toLowerCase(Locale.ROOT)) {
          case "succeeded" -> OperationStatus.SUCCEEDED;
          case "failed", "canceled", "cancelled" -> OperationStatus.FAILED;
          default -> OperationStatus.PENDING;
        };
    return new OperationResult(
        status,
        JsonText.text(response.body(), "/id"),
        request.amount(),
        http.redact(response.body()));
  }

  @Override
  public OperationResult voidPayment(Ctx ctx, DriverConfig config, PaymentRef payment) {
    String intent = payment.requireTransactionId(config.name());
    List<Header> hdrs = headers(config);
    Http http = new Http(config);
    Json.Obj body = Json.obj("cancellationReason", "requested_by_customer");
    ProviderResponse response =
        http.ensure(
            http.postJson(ctx, base(config) + "/payment-intents/" + intent + "/cancel", hdrs, body),
            XpayGateway::errorFields);
    OperationStatus status =
        switch (textOr(response.body(), "/status").toLowerCase(Locale.ROOT)) {
          case "canceled", "cancelled" -> OperationStatus.SUCCEEDED;
          case "processing" -> OperationStatus.PENDING;
          default -> OperationStatus.FAILED;
        };
    return new OperationResult(
        status,
        JsonText.text(response.body(), "/id"),
        payment.amount(),
        http.redact(response.body()));
  }

  private static final BigInteger I64_MAX = BigInteger.valueOf(Long.MAX_VALUE);

  @Override
  public WebhookEvent parseWebhook(Ctx ctx, DriverConfig config, IncomingRequest request) {
    String secret = config.secret("webhook_secret");
    String header = request.header(SIGNATURE_HEADER);
    if (header == null || header.trim().isEmpty()) {
      throw EgypayException.missingSignature(config.name());
    }
    SignatureHeader parsedHeader = parseSignatureHeader(header);
    if (parsedHeader == null) {
      throw EgypayException.invalidSignature(config.name());
    }
    String timestamp = parsedHeader.timestamp();
    String expected =
        Signatures.hmacSha256Hex(
            secret.getBytes(StandardCharsets.UTF_8), signedPayload(timestamp, request.body()));
    boolean matched = false;
    for (String candidate : parsedHeader.signatures()) {
      if (Signatures.hexEq(expected, candidate)) {
        matched = true;
        break;
      }
    }
    if (!matched) {
      throw EgypayException.invalidSignature(config.name());
    }
    BigInteger signedAtBig = new BigInteger(timestamp);
    if (signedAtBig.compareTo(I64_MAX) > 0) {
      throw EgypayException.invalidSignature(config.name());
    }
    long signedAt = signedAtBig.longValue();
    BigInteger window = tolerance(config);
    if (window.signum() > 0) {
      BigInteger diff = BigInteger.valueOf(ctx.unixNow()).subtract(signedAtBig).abs();
      if (diff.compareTo(window) > 0) {
        throw EgypayException.staleCallback(config.driver());
      }
    }

    Json event = request.json(config.name());
    String id = textOr(event, "/id");
    String kindName = textOr(event, "/type");
    Json object = pointerOrNull(event, "/data/object");
    String fallback = "EGP";
    String kind = "payment";
    Status status = Status.PENDING;
    if (kindName.equals("checkout.session.completed")
        || kindName.equals("checkout.session.async_payment_succeeded")) {
      status = settledStatus(object);
    } else if (kindName.equals("checkout.session.async_payment_failed")) {
      status = Status.FAILED;
    } else if (kindName.equals("checkout.session.expired")) {
      status = Status.EXPIRED;
    } else if (kindName.equals("payment_intent.canceled")) {
      status = Status.CANCELLED;
    } else if (kindName.equals("charge.refunded")) {
      Long a = integer(object, "/amount");
      Long r = integer(object, "/amountRefunded");
      long amount = a == null ? 0 : a;
      long refunded = r == null ? 0 : r;
      kind = "refund";
      status = amount > 0 && refunded >= amount ? Status.REFUNDED : Status.PARTIALLY_REFUNDED;
    } else if (kindName.startsWith("refund.")) {
      // A refund that failed or is still in flight leaves the payment as it was.
      kind = "refund";
      status = Status.PAID;
    }
    WebhookEvent parsed = new WebhookEvent(config.name(), status, kindName, id);
    if (id.isEmpty()) {
      parsed.eventKey(kindName + ":" + signedAt);
    }
    parsed.kind(kind);
    parsed.signedAt(signedAt);
    switch (textOr(object, "/object")) {
      case "checkout.session" -> {
        parsed.reference(JsonText.text(object, "/metadata/reference"));
        parsed.providerReference(JsonText.text(object, "/id"));
        parsed.transactionId(JsonText.firstText(object, "/paymentIntentId", "/paymentIntent/id"));
        parsed.amount(sessionAmount(object, fallback));
        parsed.method(sessionMethod(object));
      }
      case "payment_intent" -> {
        parsed.reference(JsonText.text(object, "/metadata/reference"));
        parsed.providerReference(JsonText.text(object, "/checkoutSessionId"));
        parsed.transactionId(JsonText.text(object, "/id"));
      }
      case "charge" -> {
        parsed.transactionId(JsonText.text(object, "/paymentIntentId"));
        if (kind.equals("refund")) {
          Long minor = integer(object, "/amountRefunded");
          if (minor != null) {
            parsed.amount(new Money(minor, currencyOf(object, fallback)));
          }
        }
      }
      case "refund" -> parsed.transactionId(JsonText.text(object, "/paymentIntentId"));
      default -> {}
    }
    parsed.raw(Redact.value(event, config.secretValues()));
    return parsed;
  }

  /** XPay signs nothing on the return; it only says which session to ask about. */
  @Override
  public ReturnOutcome verifyReturn(Ctx ctx, DriverConfig config, IncomingRequest request) {
    String id = request.fields().get(RETURN_SESSION_PARAM);
    String providerReference = null;
    if (id != null && !id.isEmpty() && !id.contains("{")) {
      providerReference = id;
    }
    return new ReturnOutcome(null, providerReference, false);
  }
}
