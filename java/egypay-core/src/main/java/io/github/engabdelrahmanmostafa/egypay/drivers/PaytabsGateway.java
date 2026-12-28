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
import io.github.engabdelrahmanmostafa.egypay.gateway.ReturnOutcome;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.gateway.WebhookEvent;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonText;
import io.github.engabdelrahmanmostafa.egypay.signature.Signatures;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * PayTabs (Egypt region): the hosted payment page, transaction query, refund, void and capture
 * through follow-up transactions, signed IPNs and signed returns.
 *
 * <p>Credentials: {@code server_key}. Options: {@code profile_id}, {@code base_url}. PayTabs has no
 * separate sandbox host: test profiles are created in the dashboard.
 */
public final class PaytabsGateway extends BaseGateway {
  /** The IPN signature header. */
  public static final String SIGNATURE_HEADER = "signature";

  private static final String HOST = "https://secure-egypt.paytabs.com";

  public PaytabsGateway() {
    super("paytabs");
  }

  public static Map<String, Supplier<Gateway>> constructors() {
    return Map.of("paytabs", PaytabsGateway::new);
  }

  private static String base(DriverConfig config) {
    return config.baseUrl(HOST, HOST);
  }

  /**
   * The string a return POST is signed over: every non-empty field but {@code signature}, sorted by
   * key, encoded like PHP's {@code http_build_query}.
   */
  public static String returnString(Map<String, String> fields) {
    StringBuilder out = new StringBuilder();
    for (String key : sortedKeys(fields)) {
      String value = fields.get(key);
      if (value == null) {
        value = "";
      }
      if (key.equals("signature") || value.isEmpty()) {
        continue;
      }
      if (!out.isEmpty()) {
        out.append('&');
      }
      out.append(Signatures.phpUrlEncode(key)).append('=').append(Signatures.phpUrlEncode(value));
    }
    return out.toString();
  }

  /** A {@code payment_result.response_status} for a transaction type, normalised. */
  public static Status statusOf(String responseStatus, String tranType) {
    String kind = tranType.toLowerCase(Locale.ROOT);
    return switch (responseStatus.toUpperCase(Locale.ROOT)) {
      case "A" ->
          switch (kind) {
            case "refund" -> Status.REFUNDED;
            case "void", "release" -> Status.VOIDED;
            case "auth" -> Status.AUTHORIZED;
            case "register" -> Status.PENDING;
            default -> Status.PAID;
          };
      case "H", "P" -> Status.PENDING;
      case "V" -> Status.VOIDED;
      case "X" -> Status.EXPIRED;
      case "C" -> Status.CANCELLED;
      default -> Status.FAILED;
    };
  }

  private static String textOr(Json value, String path, String fallback) {
    String t = JsonText.text(value, path);
    return t != null ? t : fallback;
  }

  private static Method methodOf(Json info) {
    String raw = JsonText.firstText(info, "/payment_method", "/card_scheme");
    if (raw == null) {
      return null;
    }
    String method = raw.toLowerCase(Locale.ROOT);
    if (method.contains("meeza")) {
      return Method.simple("meeza");
    }
    if (method.contains("valu")) {
      return Method.bnpl("valu");
    }
    if (method.contains("aman")) {
      return Method.kiosk("aman");
    }
    if (method.contains("apple")) {
      return Method.simple("apple_pay");
    }
    if (method.contains("wallet")) {
      return Method.wallet("any");
    }
    for (String p : List.of("visa", "mastercard", "card", "mada", "amex")) {
      if (method.contains(p)) {
        return Method.CARD;
      }
    }
    return Method.other(method);
  }

  private static List<String> paymentMethods(List<Method> methods) {
    List<String> out = new ArrayList<>();
    for (Method method : methods) {
      switch (method.type()) {
        case "card" -> out.add("creditcard");
        case "meeza" -> out.add("meezaqr");
        case "bnpl" -> out.add("valu");
        case "kiosk" -> out.add("aman");
        case "apple_pay" -> out.add("applepay");
        case "other" -> out.add(method.value() == null ? "" : method.value());
        default -> {}
      }
    }
    return out;
  }

  private static Json field(Json body, String key) {
    return body instanceof Json.Obj o && o.has(key) ? o.get(key) : null;
  }

  private static Money moneyOf(Json body) {
    String currency = "EGP";
    String code = JsonText.firstText(body, "/cart_currency", "/tran_currency");
    if (code != null) {
      try {
        currency = Money.parseCurrency(code);
      } catch (EgypayException e) {
        // keep EGP
      }
    }
    Json value = field(body, "cart_amount");
    if (value == null) {
      value = field(body, "tran_total");
      if (value == null) {
        return null;
      }
    }
    try {
      return Money.fromJsonMajor(value, currency);
    } catch (EgypayException e) {
      return null;
    }
  }

  private static String[] errorFields(Json body) {
    String code = JsonText.firstText(body, "/code", "/payment_result/response_code");
    String message = JsonText.firstText(body, "/message", "/payment_result/response_message");
    return new String[] {code == null ? "" : code, message == null ? "" : message};
  }

  private static List<Header> auth(DriverConfig config) {
    return List.of(new Header("Authorization", config.secret("server_key")));
  }

  private static Json profile(DriverConfig config) {
    String id = config.require("profile_id");
    if (id.matches("[+-]?\\d+")) {
      BigInteger n = new BigInteger(id.startsWith("+") ? id.substring(1) : id);
      if (n.bitLength() < 64) {
        return Json.num(n.toString());
      }
    }
    return Json.str(id);
  }

  private static Json decimalNumber(Money amount) {
    return Json.num(JsonText.numberText(amount.decimal()));
  }

  private static OperationResult followUp(
      Ctx ctx,
      DriverConfig config,
      PaymentRef payment,
      String tranType,
      Money amount,
      String reason,
      String cartId) {
    String tranRef =
        payment.transactionId() != null ? payment.transactionId() : payment.providerReference();
    if (tranRef == null) {
      throw EgypayException.invalidRequest(
          "a PayTabs " + tranType + " needs the original tran_ref");
    }
    Json profileId = profile(config);
    Json.Obj body =
        Json.obj(
            "profile_id",
            profileId,
            "tran_type",
            tranType,
            "tran_class",
            "ecom",
            "cart_id",
            cartId,
            "cart_currency",
            amount.currency(),
            "cart_amount",
            decimalNumber(amount),
            "cart_description",
            reason != null ? reason : tranType,
            "tran_ref",
            tranRef);
    List<Header> headers = auth(config);
    Http http = new Http(config);
    ProviderResponse response =
        http.ensure(
            http.postJson(ctx, base(config) + "/payment/request", headers, body),
            PaytabsGateway::errorFields);
    OperationStatus status =
        switch (textOr(response.body(), "/payment_result/response_status", "")) {
          case "A" -> OperationStatus.SUCCEEDED;
          case "H", "P" -> OperationStatus.PENDING;
          default -> OperationStatus.FAILED;
        };
    return new OperationResult(
        status, JsonText.text(response.body(), "/tran_ref"), amount, http.redact(response.body()));
  }

  @Override
  public ConfigKeys configKeys() {
    return new ConfigKeys(
        List.of("server_key"),
        List.of("profile_id", "base_url"),
        List.of("server_key", "profile_id"));
  }

  @Override
  public Capabilities capabilities() {
    return new Capabilities(
        List.of(
            Operation.CHECKOUT,
            Operation.INQUIRE,
            Operation.REFUND,
            Operation.VOID,
            Operation.CAPTURE,
            Operation.WEBHOOK,
            Operation.RETURN),
        List.of("card", "meeza", "bnpl", "kiosk", "apple_pay"),
        true,
        false,
        true,
        CurrencyFacts.of());
  }

  @Override
  public Checkout checkout(Ctx ctx, DriverConfig config, CheckoutRequest request) {
    List<Header> headers = auth(config);
    Json profileId = profile(config);
    String tranType = "manual".equals(request.optionString("capture")) ? "auth" : "sale";
    Customer customer = request.customer();
    Json.Obj body =
        Json.obj(
            "profile_id", profileId,
            "tran_type", tranType,
            "tran_class", "ecom",
            "cart_id", request.reference(),
            "cart_description", request.descriptionOr(request.reference()),
            "cart_currency", request.amount().currency(),
            "cart_amount", decimalNumber(request.amount()),
            "paypage_lang", request.language(),
            "hide_shipping", true,
            "customer_details",
                Json.obj(
                    "name",
                    customer.fullName(),
                    "email",
                    customer.email(),
                    "phone",
                    customer.phone(),
                    "street1",
                    customer.street() != null ? customer.street() : "NA",
                    "city",
                    customer.city() != null ? customer.city() : "Cairo",
                    "state",
                    "C",
                    "country",
                    customer.country() != null ? customer.country() : "EG"));
    if (request.webhookUrl() != null) {
      body.put("callback", request.webhookUrl());
    }
    if (request.returnUrl() != null) {
      body.put("return", request.returnUrl());
    }
    List<String> methods = paymentMethods(request.methods());
    if (!methods.isEmpty()) {
      body.put("payment_methods", methods);
    }
    Http http = new Http(config);
    ProviderResponse response =
        http.ensure(
            http.postJson(ctx, base(config) + "/payment/request", headers, body),
            PaytabsGateway::errorFields);
    String url = JsonText.text(response.body(), "/redirect_url");
    if (url == null) {
      throw EgypayException.decode(config.name(), "the response has no redirect_url");
    }
    return new Checkout(
        config.name(),
        request.reference(),
        JsonText.text(response.body(), "/tran_ref"),
        Status.PENDING,
        Action.redirect(url),
        request.amount(),
        http.redact(body),
        http.redact(response.body()));
  }

  @Override
  public Inquiry inquire(Ctx ctx, DriverConfig config, PaymentRef payment) {
    Json.Obj body = Json.obj("profile_id", profile(config));
    if (payment.providerReference() != null) {
      body.put("tran_ref", payment.providerReference());
    } else {
      body.put("cart_id", payment.reference());
    }
    List<Header> headers = auth(config);
    Http http = new Http(config);
    ProviderResponse response =
        http.ensure(
            http.postJsonReadOnly(ctx, base(config) + "/payment/query", headers, body),
            PaytabsGateway::errorFields);
    Json transaction = response.body();
    if (transaction instanceof Json.Arr a) {
      transaction = a.isEmpty() ? Json.NULL : a.get(a.size() - 1);
    }
    String responseStatus = textOr(transaction, "/payment_result/response_status", "");
    String tranType = textOr(transaction, "/tran_type", "sale");
    Status status = !responseStatus.isEmpty() ? statusOf(responseStatus, tranType) : Status.PENDING;
    Inquiry inquiry = new Inquiry(status, tranType + ":" + responseStatus);
    String cart = JsonText.text(transaction, "/cart_id");
    inquiry.reference(cart != null ? cart : payment.reference());
    inquiry.providerReference(JsonText.text(transaction, "/tran_ref"));
    inquiry.transactionId(JsonText.text(transaction, "/tran_ref"));
    inquiry.amount(moneyOf(transaction));
    Json info = field(transaction, "payment_info");
    if (info != null) {
      inquiry.method(methodOf(info));
    }
    inquiry.raw(http.redact(response.body()));
    return inquiry;
  }

  @Override
  public OperationResult refund(
      Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request) {
    return followUp(
        ctx,
        config,
        payment,
        "refund",
        request.amount(),
        request.reason(),
        request.refundReference());
  }

  @Override
  public OperationResult voidPayment(Ctx ctx, DriverConfig config, PaymentRef payment) {
    return followUp(ctx, config, payment, "void", payment.amount(), null, payment.reference());
  }

  @Override
  public OperationResult capture(Ctx ctx, DriverConfig config, PaymentRef payment, Money amount) {
    return followUp(ctx, config, payment, "capture", amount, null, payment.reference());
  }

  @Override
  public WebhookEvent parseWebhook(Ctx ctx, DriverConfig config, IncomingRequest request) {
    String key = config.secret("server_key");
    String received = request.header(SIGNATURE_HEADER);
    if (received == null) {
      throw EgypayException.missingSignature(config.name());
    }
    String expectedSig =
        Signatures.hmacSha256Hex(key.getBytes(StandardCharsets.UTF_8), request.body());
    if (!Signatures.hexEq(expectedSig, received)) {
      throw EgypayException.invalidSignature(config.name());
    }
    Json body = request.json(config.name());
    String expected = config.get("profile_id");
    if (expected != null) {
      String got = JsonText.text(body, "/profile_id");
      if (got != null && !expected.trim().equals(got.trim())) {
        throw EgypayException.invalidSignature(config.name());
      }
    }
    String responseStatus = textOr(body, "/payment_result/response_status", "");
    String tranType = textOr(body, "/tran_type", "sale");
    Status status = statusOf(responseStatus, tranType);
    String tranRef = textOr(body, "/tran_ref", "");
    boolean succeeded = responseStatus.toUpperCase(Locale.ROOT).equals("A");
    String kind = "payment";
    switch (tranType.toLowerCase(Locale.ROOT)) {
      case "refund" -> {
        kind = "refund";
        if (!succeeded) {
          status = Status.PAID;
        }
      }
      case "void", "release" -> {
        kind = "void";
        if (!succeeded) {
          status = Status.PAID;
        }
      }
      default -> {}
    }
    WebhookEvent event =
        new WebhookEvent(
            config.name(), status, tranType + ":" + responseStatus, tranRef + ":" + responseStatus);
    event.kind(kind);
    event.reference(JsonText.text(body, "/cart_id"));
    String previous = JsonText.text(body, "/previous_tran_ref");
    event.providerReference(previous != null && !kind.equals("payment") ? previous : tranRef);
    event.transactionId(tranRef);
    event.amount(moneyOf(body));
    Json info = field(body, "payment_info");
    if (info != null) {
      event.method(methodOf(info));
    }
    event.raw(Redact.value(body, config.secretValues()));
    return event;
  }

  @Override
  public ReturnOutcome verifyReturn(Ctx ctx, DriverConfig config, IncomingRequest request) {
    String key = config.secret("server_key");
    Map<String, String> fields = request.fields();
    String received = fields.get("signature");
    if (received == null) {
      throw EgypayException.missingSignature(config.name());
    }
    if (!Signatures.hexEq(Signatures.hmacSha256Hex(key, returnString(fields)), received)) {
      throw EgypayException.invalidSignature(config.name());
    }
    return new ReturnOutcome(fields.get("cartId"), fields.get("tranRef"), true);
  }
}
