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
import io.github.engabdelrahmanmostafa.egypay.gateway.Method;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.gateway.Operation;
import io.github.engabdelrahmanmostafa.egypay.gateway.OperationResult;
import io.github.engabdelrahmanmostafa.egypay.gateway.OperationStatus;
import io.github.engabdelrahmanmostafa.egypay.gateway.PaymentRef;
import io.github.engabdelrahmanmostafa.egypay.gateway.ProviderResponse;
import io.github.engabdelrahmanmostafa.egypay.gateway.Redact;
import io.github.engabdelrahmanmostafa.egypay.gateway.RefundRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.gateway.WebhookEvent;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.json.JsonText;
import io.github.engabdelrahmanmostafa.egypay.signature.Signatures;
import java.nio.charset.StandardCharsets;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Geidea: Checkout v2 sessions (hosted page / JS SDK), order inquiry, refund, void, cancel and
 * signed callbacks.
 *
 * <p>Credentials: {@code api_password}. Options: {@code public_key}, {@code base_url}, {@code
 * checkout_url}, {@code script_url}, {@code refund_path}. Geidea has no separate sandbox host. The
 * session id is the checkout's provider reference; the order id arrives with the callback and
 * becomes the transaction id.
 */
public final class GeideaGateway extends BaseGateway {
  private static final String API = "https://api.merchant.geidea.net";

  public GeideaGateway() {
    super("geidea");
  }

  public static Map<String, Supplier<Gateway>> constructors() {
    return Map.of("geidea", GeideaGateway::new);
  }

  private static String base(DriverConfig config) {
    return config.baseUrl(API, API);
  }

  /** The timestamp format Geidea's samples send ({@code 2/21/2024 5:16:48 AM}, UTC). */
  public static String timestamp(Ctx ctx) {
    ZonedDateTime t = ctx.now().atZone(ZoneOffset.UTC);
    int hour = t.getHour();
    int h12 = hour % 12 == 0 ? 12 : hour % 12;
    return String.format(
        Locale.ROOT,
        "%d/%d/%d %d:%02d:%02d %s",
        t.getMonthValue(),
        t.getDayOfMonth(),
        t.getYear(),
        h12,
        t.getMinute(),
        t.getSecond(),
        hour < 12 ? "AM" : "PM");
  }

  private static String twoDp(Json value) {
    try {
      return Money.fromJsonMajor(value, "EGP").decimal();
    } catch (EgypayException e) {
      return JsonText.valueText(value);
    }
  }

  /** The session request's signature. */
  public static String sessionSignature(
      String apiPassword,
      String publicKey,
      String amount,
      String currency,
      String reference,
      String timestamp) {
    return Signatures.hmacSha256Base64(
        apiPassword, publicKey + amount + currency + reference + timestamp);
  }

  /** The string a callback is signed over (without the key). */
  public static String callbackString(String publicKey, Json order, String timestamp) {
    Json a = JsonText.pointer(order, "/amount");
    String amount = a != null ? twoDp(a) : "";
    return publicKey
        + amount
        + field(order, "currency")
        + field(order, "orderId")
        + field(order, "status")
        + field(order, "merchantReferenceId")
        + timestamp;
  }

  private static String field(Json order, String key) {
    Json f = JsonText.pointer(order, "/" + key);
    return f != null ? JsonText.valueText(f) : "";
  }

  /** An order's status / detailedStatus, normalised: {@code [status, raw]}. */
  public static Object[] statusOf(Json order) {
    String status = nz(JsonText.text(order, "/status"));
    String detailed = nz(JsonText.text(order, "/detailedStatus"));
    String raw = !detailed.isEmpty() ? status + "/" + detailed : status;
    Status normalised =
        switch (detailed.toLowerCase(Locale.ROOT)) {
          case "paid", "captured" ->
              status.toLowerCase(Locale.ROOT).equals("success") ? Status.PAID : Status.PENDING;
          case "authorized" -> Status.AUTHORIZED;
          case "refunded" -> Status.REFUNDED;
          case "partiallyrefunded", "partially_refunded" -> Status.PARTIALLY_REFUNDED;
          case "voided", "reversed" -> Status.VOIDED;
          case "cancelled", "canceled" -> Status.CANCELLED;
          case "expired" -> Status.EXPIRED;
          case "failed", "declined", "authenticationfailed" -> Status.FAILED;
          default ->
              status.toLowerCase(Locale.ROOT).equals("failed") ? Status.FAILED : Status.PENDING;
        };
    return new Object[] {normalised, raw};
  }

  private static String nz(String s) {
    return s == null ? "" : s;
  }

  private static Method methodOf(Json order) {
    String kind =
        JsonText.firstText(
            order,
            "/paymentMethod/type",
            "/transactions/0/paymentMethod/type",
            "/paymentMethod/brand");
    if (kind == null) {
      return null;
    }
    kind = kind.toLowerCase(Locale.ROOT);
    return switch (kind) {
      case "card", "visa", "mastercard" -> Method.CARD;
      case "meeza", "meezadigital" -> Method.simple("meeza");
      case "valu" -> Method.bnpl("valu");
      case "applepay", "apple_pay" -> Method.simple("apple_pay");
      case "wallet" -> Method.wallet("any");
      default -> Method.other(kind);
    };
  }

  private static Money moneyOf(Json order) {
    String currency = "EGP";
    String code = JsonText.text(order, "/currency");
    if (code != null) {
      try {
        currency = Money.parseCurrency(code);
      } catch (EgypayException e) {
        // keep EGP
      }
    }
    Json v = JsonText.pointer(order, "/amount");
    if (v == null) {
      return null;
    }
    try {
      return Money.fromJsonMajor(v, currency);
    } catch (EgypayException e) {
      return null;
    }
  }

  private static String[] errorFields(Json body) {
    String code = nz(JsonText.firstText(body, "/detailedResponseCode", "/responseCode"));
    String message =
        nz(JsonText.firstText(body, "/detailedResponseMessage", "/responseMessage", "/title"));
    return new String[] {code, message};
  }

  private static List<Header> basic(DriverConfig config) {
    String publicKey = config.require("public_key");
    String password = config.secret("api_password");
    String token =
        Base64.getEncoder()
            .encodeToString((publicKey + ":" + password).getBytes(StandardCharsets.UTF_8));
    return List.of(new Header("Authorization", "Basic " + token));
  }

  private static ProviderResponse ensureOk(Http http, ProviderResponse response) {
    http.ensure(response, GeideaGateway::errorFields);
    String code = JsonText.text(response.body(), "/responseCode");
    if (code != null && !code.equals("000")) {
      throw http.providerError(response, GeideaGateway::errorFields);
    }
    return response;
  }

  /** A decimal amount as the JSON number Geidea is sent ("100.00" is 100.0). */
  private static Json amountNumber(String amount) {
    return Json.num(JsonText.numberText(amount));
  }

  private static OperationResult operate(
      Ctx ctx, DriverConfig config, String path, Json.Obj body, Money amount) {
    List<Header> headers = basic(config);
    Http http = new Http(config);
    ProviderResponse response =
        ensureOk(http, http.postJson(ctx, base(config) + path, headers, body));
    return new OperationResult(
        OperationStatus.SUCCEEDED,
        JsonText.firstText(response.body(), "/order/orderId", "/orderId"),
        amount,
        http.redact(response.body()));
  }

  @Override
  public ConfigKeys configKeys() {
    return new ConfigKeys(
        List.of("api_password"),
        List.of("public_key", "base_url", "checkout_url", "script_url", "refund_path"),
        List.of("api_password", "public_key"));
  }

  @Override
  public Capabilities capabilities() {
    return new Capabilities(
        List.of(
            Operation.CHECKOUT,
            Operation.INQUIRE,
            Operation.REFUND,
            Operation.VOID,
            Operation.CANCEL,
            Operation.WEBHOOK,
            Operation.RETURN),
        List.of("card", "meeza", "bnpl", "bank_installments", "apple_pay"),
        false,
        false,
        true,
        CurrencyFacts.of());
  }

  @Override
  public Checkout checkout(Ctx ctx, DriverConfig config, CheckoutRequest request) {
    List<Header> headers = basic(config);
    String publicKey = config.require("public_key");
    String password = config.secret("api_password");
    String amount = request.amount().decimal();
    String currency = request.amount().currency();
    String ts = timestamp(ctx);
    String sig = sessionSignature(password, publicKey, amount, currency, request.reference(), ts);
    Json.Obj body =
        Json.obj(
            "amount",
            amountNumber(amount),
            "currency",
            currency,
            "timestamp",
            ts,
            "merchantReferenceId",
            request.reference(),
            "signature",
            sig,
            "paymentOperation",
            "Pay",
            "language",
            request.language());
    if (request.webhookUrl() != null) {
      body.put("callbackUrl", request.webhookUrl());
    }
    if (request.returnUrl() != null) {
      body.put("returnUrl", request.returnUrl());
    }
    Customer customer = request.customer();
    if (!customer.email().isEmpty() || !customer.phone().isEmpty()) {
      body.put("customer", Json.obj("email", customer.email(), "phoneNumber", customer.phone()));
    }
    if (!request.metadata().isEmpty()) {
      body.put("metadata", Json.obj("custom", JsonCodec.encode(request.metadata())));
    }
    Http http = new Http(config);
    ProviderResponse response =
        ensureOk(
            http,
            http.postJson(
                ctx, base(config) + "/payment-intent/api/v2/direct/session", headers, body));
    String session = JsonText.text(response.body(), "/session/id");
    if (session == null) {
      throw EgypayException.decode(config.name(), "the session response has no session.id");
    }
    String checkoutUrl = config.get("checkout_url");
    String url =
        checkoutUrl != null
            ? checkoutUrl + session
            : "https://www.merchant.geidea.net/hpp/checkout/?" + session;
    String script =
        config.getOr("script_url", "https://www.merchant.geidea.net/hpp/geideaCheckout.min.js");
    return new Checkout(
        config.name(),
        request.reference(),
        session,
        Status.PENDING,
        Action.hostedSession(session, url, script, null),
        request.amount(),
        http.redact(body),
        http.redact(response.body()));
  }

  @Override
  public Inquiry inquire(Ctx ctx, DriverConfig config, PaymentRef payment) {
    String orderId = payment.requireTransactionId(config.name());
    List<Header> headers = basic(config);
    Http http = new Http(config);
    ProviderResponse response =
        ensureOk(
            http, http.get(ctx, base(config) + "/pgw/api/v1/direct/order/" + orderId, headers));
    Json order = JsonText.pointer(response.body(), "/order");
    if (order == null) {
      order = Json.NULL;
    }
    Object[] st = statusOf(order);
    Inquiry inquiry = new Inquiry((Status) st[0], (String) st[1]);
    String ref = JsonText.text(order, "/merchantReferenceId");
    inquiry.reference(ref != null ? ref : payment.reference());
    inquiry.providerReference(payment.providerReference());
    inquiry.transactionId(JsonText.text(order, "/orderId"));
    inquiry.amount(moneyOf(order));
    Json refunded = JsonText.pointer(order, "/totalRefundedAmount");
    if (refunded != null) {
      try {
        Money m = Money.fromJsonMajor(refunded, payment.amount().currency());
        if (m.minor() > 0) {
          inquiry.refunded(m);
        }
      } catch (EgypayException e) {
        // not an amount
      }
    }
    inquiry.method(methodOf(order));
    inquiry.raw(http.redact(response.body()));
    return inquiry;
  }

  @Override
  public OperationResult refund(
      Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request) {
    String orderId = payment.requireTransactionId(config.name());
    String publicKey = config.require("public_key");
    String password = config.secret("api_password");
    String amount = request.amount().decimal();
    String ts = timestamp(ctx);
    String sig = Signatures.hmacSha256Base64(password, ts + publicKey + amount + orderId);
    Json.Obj body =
        Json.obj(
            "orderId", orderId,
            "refundAmount", amountNumber(amount),
            "timestamp", ts,
            "signature", sig);
    String path = config.getOr("refund_path", "/pgw/api/v2/direct/refund");
    return operate(ctx, config, path, body, request.amount());
  }

  @Override
  public OperationResult voidPayment(Ctx ctx, DriverConfig config, PaymentRef payment) {
    String orderId = payment.requireTransactionId(config.name());
    return operate(
        ctx, config, "/pgw/api/v3/direct/void", Json.obj("orderId", orderId), payment.amount());
  }

  @Override
  public OperationResult cancel(Ctx ctx, DriverConfig config, PaymentRef payment) {
    String orderId = payment.requireTransactionId(config.name());
    return operate(
        ctx,
        config,
        "/pgw/api/v1/direct/cancel",
        Json.obj("orderId", orderId, "reason", "CancelledByUser"),
        payment.amount());
  }

  @Override
  public WebhookEvent parseWebhook(Ctx ctx, DriverConfig config, IncomingRequest request) {
    String password = config.secret("api_password");
    String publicKey = config.require("public_key");
    Json payload = request.json(config.name());
    String received = JsonText.text(payload, "/signature");
    if (received == null) {
      throw EgypayException.missingSignature(config.name());
    }
    Json order = JsonText.pointer(payload, "/order");
    if (order == null) {
      throw EgypayException.decode(config.name(), "the callback has no `order`");
    }
    String ts = nz(JsonText.firstText(payload, "/timeStamp", "/timestamp"));
    String expected = Signatures.hmacSha256Base64(password, callbackString(publicKey, order, ts));
    if (!Signatures.exactEq(expected, received)) {
      throw EgypayException.invalidSignature(config.name());
    }
    Object[] st = statusOf(order);
    Status status = (Status) st[0];
    String rawStatus = (String) st[1];
    String orderId = nz(JsonText.text(order, "/orderId"));
    WebhookEvent event =
        new WebhookEvent(config.name(), status, rawStatus, orderId + ":" + rawStatus);
    if (status == Status.REFUNDED || status == Status.PARTIALLY_REFUNDED) {
      event.kind("refund");
    } else if (status == Status.VOIDED) {
      event.kind("void");
    }
    event.reference(JsonText.text(order, "/merchantReferenceId"));
    event.transactionId(orderId.isEmpty() ? null : orderId);
    event.amount(moneyOf(order));
    if (event.kind().equals("refund")) {
      Json v = JsonText.pointer(order, "/totalRefundedAmount");
      if (v != null) {
        try {
          Money m =
              Money.fromJsonMajor(v, event.amount() != null ? event.amount().currency() : "EGP");
          if (m.minor() > 0) {
            event.amount(m);
          }
        } catch (EgypayException e) {
          // not an amount
        }
      }
    }
    event.method(methodOf(order));
    event.raw(Redact.value(payload, config.secretValues()));
    return event;
  }
}
