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
import io.github.engabdelrahmanmostafa.egypay.gateway.Form;
import io.github.engabdelrahmanmostafa.egypay.gateway.Gateway;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * FawryPay: reference codes paid at Fawry outlets ({@code PayAtFawry}), wallet request-to-pay
 * ({@code MWALLET}), valU, the hosted checkout for cards and everything else, status v2, refunds,
 * cancelling unpaid references and the V2 server notification.
 *
 * <p>Credentials: {@code secure_key}. Options: {@code merchant_code}, {@code base_url} (the server
 * APIs), {@code checkout_base_url} (the hosted checkout; defaults to {@code base_url} when that is
 * set), {@code charge_path}, {@code checkout_init_path}.
 *
 * <p>Fawry signs with plain SHA-256 over the concatenated fields followed by the secure key.
 */
public final class FawryGateway extends BaseGateway {
  public FawryGateway() {
    super("fawry");
  }

  public static Map<String, Supplier<Gateway>> constructors() {
    return Map.of("fawry", FawryGateway::new);
  }

  private static String base(DriverConfig config) {
    return config.baseUrl("https://atfawry.fawrystaging.com", "https://www.atfawry.com");
  }

  /** The hosted checkout's host (production is {@code https://atfawry.com}, no {@code www}). */
  private static String checkoutBase(DriverConfig config) {
    String u = config.get("checkout_base_url");
    if (u != null) {
      return u.replaceAll("/+$", "");
    }
    return config.baseUrl("https://atfawry.fawrystaging.com", "https://atfawry.com");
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

  private static String sign(String secureKey, String... parts) {
    return Signatures.sha256Hex(String.join("", parts) + secureKey);
  }

  /** A Fawry order status (any letter case) as a payment status. */
  public static Status statusOf(String raw) {
    return switch (asciiUpper(raw)) {
      case "PAID", "DELIVERED" -> Status.PAID;
      case "CANCELED", "CANCELLED" -> Status.CANCELLED;
      case "REFUNDED" -> Status.REFUNDED;
      case "PARTIAL_REFUNDED", "PARTIALLY_REFUNDED" -> Status.PARTIALLY_REFUNDED;
      case "EXPIRED" -> Status.EXPIRED;
      case "FAILED" -> Status.FAILED;
      default -> Status.PENDING;
    };
  }

  /** A decimal amount as Fawry signs it: exactly two digits after the point. */
  private static String twoDp(Json value) {
    if (value == null) {
      return "";
    }
    try {
      return Money.fromJsonMajor(value, "EGP").decimal();
    } catch (RuntimeException e) {
      return "";
    }
  }

  private static Json field(Json payload, String key) {
    return payload instanceof Json.Obj o && o.has(key) ? o.get(key) : null;
  }

  private static String textOr(Json value, String path) {
    String t = JsonText.text(value, path);
    return t == null ? "" : t;
  }

  /** The string a V2 server notification is signed over (without the secure key). */
  public static String notificationString(Json payload) {
    return textOr(payload, "/fawryRefNumber")
        + textOr(payload, "/merchantRefNumber")
        + twoDp(field(payload, "paymentAmount"))
        + twoDp(field(payload, "orderAmount"))
        + textOr(payload, "/orderStatus")
        + textOr(payload, "/paymentMethod")
        + textOr(payload, "/paymentRefrenceNumber");
  }

  private static Method methodOf(String raw) {
    return switch (asciiUpper(raw)) {
      case "PAYATFAWRY" -> Method.simple("fawry_reference");
      case "CARD" -> Method.CARD;
      case "MWALLET" -> Method.wallet("any");
      case "VALU" -> Method.bnpl("valu");
      default -> Method.other(asciiLower(asciiUpper(raw)));
    };
  }

  private static String[] errorFields(Json body) {
    String code = JsonText.firstText(body, "/statusCode", "/code");
    String message = JsonText.firstText(body, "/statusDescription", "/description", "/message");
    return new String[] {code == null ? "" : code, message == null ? "" : message};
  }

  private static String language(String l) {
    return "ar".equals(l) ? "ar-eg" : "en-gb";
  }

  private static Json.Arr chargeItems(List<Item> items) {
    Json.Arr out = new Json.Arr();
    for (Item item : items) {
      out.add(
          Json.obj(
              "itemId", item.id(),
              "description", item.description() != null ? item.description() : item.name(),
              "price", item.unitPrice().decimal(),
              "quantity", item.quantity()));
    }
    return out;
  }

  /**
   * The hosted-checkout signature string (without the secure key): merchant code, reference,
   * customer profile id, return URL, then {@code itemId + quantity + price} for each item sorted by
   * id.
   */
  public static String checkoutString(
      String merchantCode, String reference, String profile, String returnUrl, List<Item> items) {
    List<Item> sorted = new ArrayList<>(items);
    sorted.sort((a, b) -> JsonCodec.compareKeys(a.id(), b.id()));
    StringBuilder out = new StringBuilder(merchantCode + reference + profile + returnUrl);
    for (Item item : sorted) {
      out.append(item.id()).append(item.quantity()).append(item.unitPrice().decimal());
    }
    return out.toString();
  }

  private static Money majorOf(Json body, String key, String currency) {
    Json f = field(body, key);
    if (f == null) {
      return null;
    }
    try {
      return Money.fromJsonMajor(f, currency);
    } catch (RuntimeException e) {
      return null;
    }
  }

  private static String fawryReference(PaymentRef payment, String message) {
    if (payment.transactionId() != null) {
      return payment.transactionId();
    }
    if (payment.providerReference() != null) {
      return payment.providerReference();
    }
    throw EgypayException.invalidRequest(message);
  }

  private static OperationStatus succeeded(Json body) {
    String code = JsonText.text(body, "/statusCode");
    return code != null && !code.equals("200") ? OperationStatus.FAILED : OperationStatus.SUCCEEDED;
  }

  /** The payment-id query parameter of a checkout link. */
  private static String paymentIdOf(String link) {
    int hash = link.indexOf('#');
    String withoutFragment = hash == -1 ? link : link.substring(0, hash);
    int q = withoutFragment.indexOf('?');
    if (q == -1) {
      return null;
    }
    for (QueryPair p : Form.parse(withoutFragment.substring(q + 1))) {
      if (p.name().equals("payment-id")) {
        return p.value();
      }
    }
    return null;
  }

  @Override
  public ConfigKeys configKeys() {
    return new ConfigKeys(
        List.of("secure_key"),
        List.of(
            "merchant_code", "base_url", "checkout_base_url", "charge_path", "checkout_init_path"),
        List.of("secure_key", "merchant_code"));
  }

  @Override
  public Capabilities capabilities() {
    return new Capabilities(
        List.of(
            Operation.CHECKOUT,
            Operation.INQUIRE,
            Operation.REFUND,
            Operation.CANCEL,
            Operation.WEBHOOK),
        List.of("fawry_reference", "card", "wallet", "bnpl"),
        true,
        false,
        true,
        CurrencyFacts.of());
  }

  /**
   * Charges a reference code, wallet or valU payment through the server API, or opens the hosted
   * checkout for everything else.
   */
  @Override
  public Checkout checkout(Ctx ctx, DriverConfig config, CheckoutRequest request) {
    String key = config.secret("secure_key");
    String merchant = config.require("merchant_code");
    String profile = request.customer().id() != null ? request.customer().id() : "";
    List<Item> items = request.itemsOrTotal();
    Http http = new Http(config);
    Long expiry = null;
    if (request.expiresIn() != null) {
      expiry = ctx.now().toEpochMilli() + request.expiresIn() * 1000L;
    }

    String method = "";
    Method primary = request.primaryMethod();
    if (primary != null) {
      if (primary.type().equals("fawry_reference")) {
        method = "PAYATFAWRY";
      } else if (primary.type().equals("wallet")) {
        method = "MWALLET";
      } else if (primary.type().equals("bnpl") && "valu".equals(primary.provider())) {
        method = "VALU";
      }
    }

    if (!method.isEmpty()) {
      String amount = request.amount().decimal();
      String extra = "";
      if (method.equals("MWALLET")) {
        String phone = request.optionString("wallet_phone");
        if (phone != null) {
          extra = phone;
        } else if (!request.customer().phone().isEmpty()) {
          extra = request.customer().phone();
        } else {
          throw EgypayException.invalidRequest("a Fawry wallet payment needs the customer's phone");
        }
      } else if (method.equals("VALU")) {
        String code = request.optionString("valu_customer_code");
        if (code == null) {
          throw EgypayException.invalidRequest(
              "a Fawry valU payment needs the `valu_customer_code` option");
        }
        extra = code;
      }
      String sig = sign(key, merchant, request.reference(), profile, method, amount, extra);
      Json.Obj body =
          Json.obj(
              "merchantCode", merchant,
              "merchantRefNum", request.reference(),
              "customerProfileId", profile,
              "customerName", request.customer().fullName(),
              "customerMobile", request.customer().phone(),
              "customerEmail", request.customer().email(),
              "paymentMethod", method,
              "amount", amount,
              "currencyCode", request.amount().currency(),
              "language", language(request.language()),
              "description", request.descriptionOr(request.reference()),
              "chargeItems", chargeItems(items),
              "signature", sig);
      if (method.equals("MWALLET")) {
        body.put("debitMobileWalletNo", extra);
      } else if (method.equals("VALU")) {
        body.put("valuCustomerCode", extra);
      }
      if (expiry != null) {
        body.put("paymentExpiry", expiry);
      }
      if (request.webhookUrl() != null) {
        body.put("orderWebHookUrl", request.webhookUrl());
      }
      String path = config.getOr("charge_path", "/ECommerceWeb/Fawry/payments/charge");
      ProviderResponse response =
          http.ensure(
              http.postJson(ctx, base(config) + path, List.of(), body), FawryGateway::errorFields);
      String code = JsonText.text(response.body(), "/statusCode");
      if (code != null && !code.equals("200")) {
        throw http.providerError(response, FawryGateway::errorFields);
      }
      String referenceNumber = JsonText.text(response.body(), "/referenceNumber");
      Action action;
      if (method.equals("PAYATFAWRY")) {
        if (referenceNumber == null) {
          throw EgypayException.decode(config.name(), "the charge has no referenceNumber");
        }
        action =
            Action.referenceCode(
                referenceNumber,
                "fawry",
                JsonText.firstText(response.body(), "/expirationTime", "/paymentExpiry"),
                null);
      } else if (method.equals("MWALLET")) {
        String qr = null;
        String t = JsonText.text(response.body(), "/walletQr");
        if (t != null) {
          qr = t.startsWith("data:") ? t : "data:image/png;base64," + t;
        }
        action = Action.awaitApproval("wallet", qr);
      } else {
        action = Action.awaitApproval("valu", null);
      }
      return new Checkout(
          config.name(),
          request.reference(),
          referenceNumber,
          method.equals("PAYATFAWRY") ? Status.PENDING : Status.REQUIRES_ACTION,
          action,
          request.amount(),
          http.redact(body),
          http.redact(response.body()));
    }

    // Hosted checkout: cards, and every method the merchant enabled.
    if (request.returnUrl() == null) {
      throw EgypayException.invalidRequest("the Fawry hosted checkout needs a return URL");
    }
    String returnUrl = request.returnUrl();
    String sig =
        Signatures.sha256Hex(
            checkoutString(merchant, request.reference(), profile, returnUrl, items) + key);
    Json.Obj body =
        Json.obj(
            "merchantCode", merchant,
            "merchantRefNum", request.reference(),
            "customerMobile", request.customer().phone(),
            "customerEmail", request.customer().email(),
            "customerName", request.customer().fullName(),
            "customerProfileId", profile,
            "language", language(request.language()),
            "chargeItems", chargeItems(items),
            "returnUrl", returnUrl,
            "authCaptureModePayment", false,
            "signature", sig);
    if (primary != null && (primary.type().equals("card") || primary.type().equals("meeza"))) {
      body.put("paymentMethod", "CARD");
    }
    if (expiry != null) {
      body.put("paymentExpiry", expiry);
    }
    if (request.webhookUrl() != null) {
      body.put("orderWebHookUrl", request.webhookUrl());
    }
    String path = config.getOr("checkout_init_path", "/fawrypay-api/api/payments/init");
    ProviderResponse response =
        http.ensure(
            http.postJson(ctx, checkoutBase(config) + path, List.of(), body),
            FawryGateway::errorFields);
    Json v = response.body();
    String answer;
    if (v instanceof Json.Str s) {
      answer = s.value().trim().replaceAll("^\"+|\"+$", "");
    } else if (v instanceof Json.Num n) {
      answer = JsonText.numberText(n);
    } else {
      String t = JsonText.firstText(v, "/paymentId", "/payment-id", "/url");
      answer = t == null ? "" : t;
    }
    if (answer.isEmpty()) {
      throw EgypayException.decode(config.name(), "the checkout init response has no payment id");
    }
    String link;
    String paymentId;
    if (answer.startsWith("http")) {
      link = answer;
      paymentId = paymentIdOf(answer);
    } else {
      link =
          checkoutBase(config)
              + "/atfawry/plugin/?payment-id="
              + answer
              + "&locale="
              + request.language()
              + "&mode=SEPARATED";
      paymentId = answer;
    }
    return new Checkout(
        config.name(),
        request.reference(),
        paymentId,
        Status.PENDING,
        Action.redirect(link),
        request.amount(),
        http.redact(body),
        http.redact(response.body()));
  }

  /** Reads the payment with status v2. */
  @Override
  public Inquiry inquire(Ctx ctx, DriverConfig config, PaymentRef payment) {
    String key = config.secret("secure_key");
    String merchant = config.require("merchant_code");
    String sig = sign(key, merchant, payment.reference());
    Http http = new Http(config);
    ProviderResponse response =
        http.ensure(
            http.get(
                ctx,
                base(config) + "/ECommerceWeb/Fawry/payments/status/v2",
                List.of(),
                List.of(
                    QueryPair.of("merchantCode", merchant),
                    QueryPair.of("merchantRefNumber", payment.reference()),
                    QueryPair.of("signature", sig))),
            FawryGateway::errorFields);
    Json body = response.body();
    String rawStatus = JsonText.text(body, "/orderStatus");
    if (rawStatus == null) {
      rawStatus = "UNKNOWN";
    }
    Inquiry inquiry = new Inquiry(statusOf(rawStatus), rawStatus);
    String ref = JsonText.text(body, "/merchantRefNumber");
    inquiry.reference(ref != null ? ref : payment.reference());
    inquiry.providerReference(JsonText.text(body, "/fawryRefNumber"));
    inquiry.transactionId(JsonText.text(body, "/fawryRefNumber"));
    String currency = payment.amount() != null ? payment.amount().currency() : "EGP";
    inquiry.amount(majorOf(body, "orderAmount", currency));
    inquiry.refunded(majorOf(body, "refundedAmount", currency));
    String m = JsonText.text(body, "/paymentMethod");
    if (m != null) {
      inquiry.method(methodOf(m));
    }
    inquiry.raw(http.redact(body));
    return inquiry;
  }

  /** Refunds part or all of a paid reference. */
  @Override
  public OperationResult refund(
      Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request) {
    String key = config.secret("secure_key");
    String merchant = config.require("merchant_code");
    String referenceNumber =
        fawryReference(payment, "a Fawry refund needs the Fawry reference number");
    String amount = request.amount().decimal();
    String reason = request.reason() != null ? request.reason() : "";
    Json.Obj body =
        Json.obj(
            "merchantCode", merchant,
            "referenceNumber", referenceNumber,
            "refundAmount", amount,
            "reason", reason,
            "signature", sign(key, merchant, referenceNumber, amount, reason));
    Http http = new Http(config);
    ProviderResponse response =
        http.ensure(
            http.postJson(
                ctx, base(config) + "/ECommerceWeb/Fawry/payments/refund", List.of(), body),
            FawryGateway::errorFields);
    return new OperationResult(
        succeeded(response.body()),
        referenceNumber,
        request.amount(),
        http.redact(response.body()));
  }

  /** Cancels an unpaid reference. */
  @Override
  public OperationResult cancel(Ctx ctx, DriverConfig config, PaymentRef payment) {
    String key = config.secret("secure_key");
    String merchant = config.require("merchant_code");
    String order = fawryReference(payment, "cancelling needs the Fawry reference number");
    String lang = "ar-eg";
    Json.Obj body =
        Json.obj(
            "merchantAccount", merchant,
            "orderRefNo", order,
            "lang", lang,
            "signature", sign(key, merchant, order, lang));
    Http http = new Http(config);
    ProviderResponse response =
        http.ensure(
            http.postJson(
                ctx,
                base(config) + "/ECommerceWeb/api/orders/cancel-unpaid-order",
                List.of(),
                body),
            FawryGateway::errorFields);
    return new OperationResult(
        succeeded(response.body()), order, payment.amount(), http.redact(response.body()));
  }

  /** Verifies and reads a V2 server notification. */
  @Override
  public WebhookEvent parseWebhook(Ctx ctx, DriverConfig config, IncomingRequest request) {
    String key = config.secret("secure_key");
    Json payload = request.json(config.name());
    String received = JsonText.text(payload, "/messageSignature");
    if (received == null) {
      throw EgypayException.missingSignature(config.name());
    }
    String expected = Signatures.sha256Hex(notificationString(payload) + key);
    if (!Signatures.hexEq(expected, received)) {
      throw EgypayException.invalidSignature(config.name());
    }
    String rawStatus = textOr(payload, "/orderStatus");
    Status status = statusOf(rawStatus);
    String fawryRef = textOr(payload, "/fawryRefNumber");
    WebhookEvent event =
        new WebhookEvent(config.name(), status, rawStatus, fawryRef + ":" + asciiUpper(rawStatus));
    event.kind(
        status == Status.REFUNDED || status == Status.PARTIALLY_REFUNDED ? "refund" : "payment");
    event.reference(JsonText.text(payload, "/merchantRefNumber"));
    event.providerReference(fawryRef.isEmpty() ? null : fawryRef);
    event.transactionId(event.providerReference());
    event.amount(majorOf(payload, "orderAmount", "EGP"));
    String m = JsonText.text(payload, "/paymentMethod");
    if (m != null) {
      event.method(methodOf(m));
    }
    event.raw(Redact.value(payload, config.secretValues()));
    return event;
  }

  /** Reads a browser return (Fawry doesn't sign returns). */
  @Override
  public ReturnOutcome verifyReturn(Ctx ctx, DriverConfig config, IncomingRequest request) {
    Map<String, String> fields = request.fields();
    String reference = fields.get("merchantRefNumber");
    if (reference == null) {
      reference = fields.get("merchantRefNum");
    }
    return new ReturnOutcome(reference, fields.get("referenceNumber"), false);
  }
}
