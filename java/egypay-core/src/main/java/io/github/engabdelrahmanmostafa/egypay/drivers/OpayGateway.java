package io.github.engabdelrahmanmostafa.egypay.drivers;

import io.github.engabdelrahmanmostafa.egypay.gateway.Action;
import io.github.engabdelrahmanmostafa.egypay.gateway.BaseGateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.Capabilities;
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
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.gateway.WebhookEvent;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.json.JsonText;
import io.github.engabdelrahmanmostafa.egypay.signature.Signatures;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * OPay Egypt: the cashier (hosted checkout), payment status, refunds and signed callbacks.
 *
 * <p>Credentials: {@code secret_key} (signs status/refund calls and callbacks). Options: {@code
 * public_key}, {@code merchant_id}, {@code base_url}, {@code refund_path}, {@code country} ({@code
 * EG}).
 */
public final class OpayGateway extends BaseGateway {
  public OpayGateway() {
    super("opay");
  }

  public static Map<String, Supplier<Gateway>> constructors() {
    return Map.of("opay", OpayGateway::new);
  }

  private static String base(DriverConfig config) {
    return config.baseUrl("https://sandboxapi.opaycheckout.com", "https://api.opaycheckout.com");
  }

  private static String country(DriverConfig config) {
    return config.getOr("country", "EG");
  }

  private static boolean refundedFlag(Json payload) {
    Json v = JsonText.pointer(payload, "/refunded");
    if (v instanceof Json.Bool b) {
      return b.value();
    }
    if (v instanceof Json.Str s) {
      return s.value().equals("true") || s.value().equals("t");
    }
    return false;
  }

  private static String field(Json payload, String key) {
    Json f = JsonText.pointer(payload, "/" + key);
    return f != null ? JsonText.valueText(f) : "";
  }

  /** The string a callback is signed over. */
  public static String callbackString(Json payload) {
    String refunded = refundedFlag(payload) ? "t" : "f";
    return "{Amount:\""
        + field(payload, "amount")
        + "\",Currency:\""
        + field(payload, "currency")
        + "\",Reference:\""
        + field(payload, "reference")
        + "\",Refunded:"
        + refunded
        + ",Status:\""
        + field(payload, "status")
        + "\",Timestamp:\""
        + field(payload, "timestamp")
        + "\",Token:\""
        + field(payload, "token")
        + "\",TransactionID:\""
        + field(payload, "transactionId")
        + "\"}";
  }

  /** An OPay status, normalised. */
  public static Status statusOf(String raw) {
    return switch (raw.toUpperCase(Locale.ROOT)) {
      case "SUCCESS" -> Status.PAID;
      case "FAIL", "FAILED" -> Status.FAILED;
      case "CLOSE", "CLOSED" -> Status.EXPIRED;
      case "CANCEL", "CANCELLED" -> Status.CANCELLED;
      default -> Status.PENDING;
    };
  }

  private static String payMethod(Method method) {
    String provider = method.provider();
    return switch (method.type()) {
      case "card", "meeza" -> "BankCard";
      case "fawry_reference", "kiosk" -> "ReferenceCode";
      case "bnpl" -> {
        if ("valu".equals(provider)) {
          yield "VALU";
        }
        if ("shahry".equals(provider)) {
          yield "Shahry";
        }
        yield null;
      }
      case "wallet" -> "vodafone_cash".equals(provider) ? "VodafoneCash" : "MWALLET";
      case "bank_installments" -> "BankInstallment";
      default -> null;
    };
  }

  private static Method methodOf(String instrument) {
    return switch (instrument.toUpperCase(Locale.ROOT)) {
      case "BANKCARD", "CARD" -> Method.CARD;
      case "REFERENCECODE" -> Method.kiosk("any");
      case "VALU" -> Method.bnpl("valu");
      case "SHAHRY" -> Method.bnpl("shahry");
      case "VODAFONECASH" -> Method.wallet("vodafone_cash");
      case "MWALLET", "BALANCEPAYMENT" -> Method.wallet("any");
      case "BANKINSTALLMENT" -> Method.simple("bank_installments");
      default -> Method.other(instrument.toUpperCase(Locale.ROOT).toLowerCase(Locale.ROOT));
    };
  }

  private static String[] errorFields(Json body) {
    return new String[] {
      nz(JsonText.firstText(body, "/code")), nz(JsonText.firstText(body, "/message"))
    };
  }

  private static String nz(String s) {
    return s == null ? "" : s;
  }

  private static ProviderResponse ensureOk(Http http, ProviderResponse response) {
    http.ensure(response, OpayGateway::errorFields);
    String code = JsonText.text(response.body(), "/code");
    if (code != null && !code.equals("00000")) {
      throw http.providerError(response, OpayGateway::errorFields);
    }
    return response;
  }

  private static Long parseI64(String s) {
    if (!s.matches("[+-]?[0-9]+")) {
      return null;
    }
    try {
      return Long.parseLong(s.startsWith("+") ? s.substring(1) : s);
    } catch (NumberFormatException e) {
      return null;
    }
  }

  private static String currencyOr(Json value) {
    String code = JsonText.text(value, "/currency");
    if (code != null) {
      try {
        return Money.parseCurrency(code);
      } catch (EgypayException e) {
        // keep EGP
      }
    }
    return "EGP";
  }

  private static Money amountOf(Json value) {
    Json v = JsonText.pointer(value, "/total");
    if (v == null) {
      return null;
    }
    Long total = null;
    if (v instanceof Json.Num n) {
      total = parseI64(n.text());
    } else if (v instanceof Json.Str s) {
      total = parseI64(s.value());
    }
    if (total == null) {
      return null;
    }
    return new Money(total, currencyOr(value));
  }

  /**
   * Value with every object's keys in alphabetical order, at every depth, and numbers written the
   * way the reference implementation prints them.
   */
  public static Json sorted(Object value) {
    return normalised(JsonCodec.toValue(value));
  }

  private static Json normalised(Json value) {
    if (value instanceof Json.Num n) {
      return Json.num(JsonText.numberText(n));
    }
    if (value instanceof Json.Arr a) {
      Json.Arr out = new Json.Arr();
      for (Json v : a) {
        out.add(normalised(v));
      }
      return out;
    }
    if (value instanceof Json.Obj o) {
      Json.Obj out = new Json.Obj();
      o.forEach((k, v) -> out.put(k, normalised(v)));
      return out;
    }
    return value;
  }

  /** The compact JSON text of {@link #sorted}: the exact text OPay signs. */
  public static String sortedJson(Object value) {
    return JsonCodec.encode(sorted(value));
  }

  private record Signed(Http http, ProviderResponse response) {}

  private static Signed signedPost(
      Ctx ctx, DriverConfig config, String path, Json.Obj body, boolean readOnly) {
    String secret = config.secret("secret_key");
    String merchant = config.require("merchant_id");
    String raw = sortedJson(body);
    String sig = Signatures.hmacSha512Hex(secret, raw);
    Http http = new Http(config);
    ProviderResponse response =
        http.postRawJson(
            ctx,
            base(config) + path,
            List.of(
                new Header("Authorization", "Bearer " + sig), new Header("MerchantId", merchant)),
            raw,
            readOnly);
    return new Signed(http, response);
  }

  @Override
  public ConfigKeys configKeys() {
    return new ConfigKeys(
        List.of("secret_key"),
        List.of("public_key", "merchant_id", "base_url", "refund_path", "country"),
        List.of("secret_key", "public_key", "merchant_id"));
  }

  @Override
  public Capabilities capabilities() {
    return new Capabilities(
        List.of(Operation.CHECKOUT, Operation.INQUIRE, Operation.REFUND, Operation.WEBHOOK),
        List.of("card", "wallet", "kiosk", "bnpl", "bank_installments"),
        true,
        false,
        true,
        CurrencyFacts.of());
  }

  @Override
  public Checkout checkout(Ctx ctx, DriverConfig config, CheckoutRequest request) {
    String publicKey = config.require("public_key");
    String merchant = config.require("merchant_id");
    if (request.returnUrl() == null) {
      throw EgypayException.invalidRequest("OPay needs a return URL");
    }
    String returnUrl = request.returnUrl();
    if (request.webhookUrl() == null) {
      throw EgypayException.invalidRequest("OPay needs a callback (webhook) URL");
    }
    String webhookUrl = request.webhookUrl();
    List<Item> items = request.itemsOrTotal();
    String name = request.reference();
    if (request.description() != null) {
      name = request.description();
    } else if (!items.isEmpty()) {
      name = items.get(0).name();
    }
    String cancelUrl = request.optionString("cancel_url");
    if (cancelUrl == null) {
      cancelUrl = returnUrl;
    }
    long expireAt = 30;
    if (request.expiresIn() != null) {
      expireAt = Math.max(Math.floorDiv(request.expiresIn() + 59, 60), 1);
    }
    Json.Arr products = new Json.Arr();
    for (Item item : items) {
      products.add(
          Json.obj(
              "productId", item.id(),
              "name", item.name(),
              "description", item.description() != null ? item.description() : item.name(),
              "price", item.unitPrice().minor(),
              "quantity", item.quantity()));
    }
    Json.Obj body =
        Json.obj(
            "country",
            country(config),
            "reference",
            request.reference(),
            "amount",
            Json.obj("total", request.amount().minor(), "currency", request.amount().currency()),
            "returnUrl",
            returnUrl,
            "callbackUrl",
            webhookUrl,
            "cancelUrl",
            cancelUrl,
            "expireAt",
            expireAt,
            "product",
            Json.obj("name", name, "description", request.descriptionOr(name)),
            "productList",
            products,
            "userInfo",
            Json.obj(
                "userEmail", request.customer().email(),
                "userId", request.customer().id() != null ? request.customer().id() : "",
                "userMobile", request.customer().phone(),
                "userName", request.customer().fullName()));
    Method method = request.primaryMethod();
    if (method != null) {
      String pm = payMethod(method);
      if (pm != null) {
        body.put("payMethod", pm);
      }
    }
    Http http = new Http(config);
    ProviderResponse response =
        ensureOk(
            http,
            http.postJson(
                ctx,
                base(config) + "/api/v1/international/cashier/create",
                List.of(
                    new Header("Authorization", "Bearer " + publicKey),
                    new Header("MerchantId", merchant)),
                body));
    String url = JsonText.text(response.body(), "/data/cashierUrl");
    if (url == null) {
      throw EgypayException.decode(config.name(), "the cashier response has no cashierUrl");
    }
    return new Checkout(
        config.name(),
        request.reference(),
        JsonText.text(response.body(), "/data/orderNo"),
        Status.PENDING,
        Action.redirect(url),
        request.amount(),
        http.redact(body),
        http.redact(response.body()));
  }

  @Override
  public Inquiry inquire(Ctx ctx, DriverConfig config, PaymentRef payment) {
    Json.Obj body = Json.obj("country", country(config), "reference", payment.reference());
    Signed s = signedPost(ctx, config, "/api/v1/international/cashier/status", body, true);
    Http http = s.http();
    ProviderResponse response = ensureOk(http, s.response());
    Json data = JsonText.pointer(response.body(), "/data");
    String rawStatus = JsonText.text(data, "/status");
    if (rawStatus == null) {
      rawStatus = "UNKNOWN";
    }
    Inquiry inquiry = new Inquiry(statusOf(rawStatus), rawStatus);
    String ref = JsonText.text(data, "/reference");
    inquiry.reference(ref != null ? ref : payment.reference());
    inquiry.providerReference(JsonText.text(data, "/orderNo"));
    inquiry.transactionId(JsonText.text(data, "/orderNo"));
    Json amount = JsonText.pointer(data, "/amount");
    if (amount != null) {
      inquiry.amount(amountOf(amount));
    }
    inquiry.raw(http.redact(response.body()));
    return inquiry;
  }

  @Override
  public OperationResult refund(
      Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request) {
    Json.Obj body =
        Json.obj(
            "country", country(config),
            "reference", request.refundReference(),
            "originalReference", payment.reference(),
            "amount",
                Json.obj(
                    "total", request.amount().minor(), "currency", request.amount().currency()));
    if (request.reason() != null) {
      body.put("refundReason", request.reason());
    }
    String path = config.getOr("refund_path", "/api/v1/international/payment/refund/create");
    Signed s = signedPost(ctx, config, path, body, false);
    Http http = s.http();
    ProviderResponse response = ensureOk(http, s.response());
    String orderStatus = nz(JsonText.text(response.body(), "/data/orderStatus"));
    OperationStatus status =
        switch (orderStatus.toUpperCase(Locale.ROOT)) {
          case "SUCCESS" -> OperationStatus.SUCCEEDED;
          case "FAIL", "FAILED", "CLOSE" -> OperationStatus.FAILED;
          default -> OperationStatus.PENDING;
        };
    return new OperationResult(
        status,
        JsonText.text(response.body(), "/data/orderNo"),
        request.amount(),
        http.redact(response.body()));
  }

  @Override
  public WebhookEvent parseWebhook(Ctx ctx, DriverConfig config, IncomingRequest request) {
    String secret = config.secret("secret_key");
    Json body = request.json(config.name());
    String received = JsonText.text(body, "/sha512");
    if (received == null) {
      throw EgypayException.missingSignature(config.name());
    }
    Json payload = JsonText.pointer(body, "/payload");
    if (payload == null) {
      throw EgypayException.decode(config.name(), "the callback has no `payload`");
    }
    String expected = Signatures.hmacSha3512Hex(secret, callbackString(payload));
    if (!Signatures.hexEq(expected, received)) {
      throw EgypayException.invalidSignature(config.name());
    }
    String rawStatus = nz(JsonText.text(payload, "/status"));
    boolean refunded = refundedFlag(payload);
    Status status = statusOf(rawStatus);
    if (refunded && rawStatus.toLowerCase(Locale.ROOT).equals("success")) {
      status = Status.REFUNDED;
    }
    String transaction = nz(JsonText.text(payload, "/transactionId"));
    WebhookEvent event =
        new WebhookEvent(
            config.name(),
            status,
            rawStatus,
            transaction + ":" + rawStatus + ":" + (refunded ? "refund" : "pay"));
    if (refunded) {
      event.kind("refund");
    }
    event.reference(JsonText.text(payload, "/reference"));
    event.transactionId(transaction.isEmpty() ? null : transaction);
    String currency = currencyOr(payload);
    String amount = JsonText.text(payload, "/amount");
    if (amount != null) {
      Long minor = parseI64(amount);
      if (minor != null) {
        event.amount(new Money(minor, currency));
      }
    }
    String instrument = JsonText.text(payload, "/instrumentType");
    if (instrument != null) {
      event.method(methodOf(instrument));
    }
    event.raw(Redact.value(body, config.secretValues()));
    return event;
  }
}
