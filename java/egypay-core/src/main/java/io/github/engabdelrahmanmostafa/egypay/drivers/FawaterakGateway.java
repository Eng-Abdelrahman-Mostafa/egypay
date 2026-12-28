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
import io.github.engabdelrahmanmostafa.egypay.gateway.PaymentRef;
import io.github.engabdelrahmanmostafa.egypay.gateway.ProviderResponse;
import io.github.engabdelrahmanmostafa.egypay.gateway.QueryPair;
import io.github.engabdelrahmanmostafa.egypay.gateway.Redact;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.gateway.WebhookEvent;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.json.JsonText;
import io.github.engabdelrahmanmostafa.egypay.signature.Signatures;
import java.math.BigInteger;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Fawaterak: {@code invoiceInitPay} (cards, wallets, Fawry, Meeza, Aman, Masary), invoice lookup
 * and {@code hashKey} webhooks.
 *
 * <p>Credentials: {@code api_key} (also the "vendor key" webhooks are signed with). Options: {@code
 * base_url}, {@code method_ids}. The webhook {@code hashKey} does not cover the status or the
 * amount, so the webhook pipeline settles only from {@code getInvoiceData}. Fawaterak has no public
 * refund or void API.
 */
public final class FawaterakGateway extends BaseGateway {
  private static final String DEFAULT_METHOD_IDS = "card=2,fawry=3,meeza=4,wallet=4";

  public FawaterakGateway() {
    super("fawaterak");
  }

  public static Map<String, Supplier<Gateway>> constructors() {
    return Map.of("fawaterak", FawaterakGateway::new);
  }

  private static String base(DriverConfig config) {
    return config.baseUrl("https://staging.fawaterk.com", "https://app.fawaterk.com");
  }

  /** The string a paid webhook's {@code hashKey} is computed over. */
  public static String paidHashString(String invoiceId, String invoiceKey, String paymentMethod) {
    return "InvoiceId="
        + invoiceId
        + "&InvoiceKey="
        + invoiceKey
        + "&PaymentMethod="
        + paymentMethod;
  }

  /** The string a cancellation/expiry webhook's {@code hashKey} is computed over. */
  public static String expiryHashString(String referenceId, String paymentMethod) {
    return "referenceId=" + referenceId + "&PaymentMethod=" + paymentMethod;
  }

  private static boolean isI64(String s) {
    if (!s.matches("[+-]?\\d+")) {
      return false;
    }
    BigInteger n = new BigInteger(s.startsWith("+") ? s.substring(1) : s);
    return n.bitLength() < 64;
  }

  /** An id as a JSON integer when it is one, else as a string. */
  private static Json idValue(String id) {
    return isI64(id) ? Json.num(id) : Json.str(id);
  }

  /** The Fawaterak {@code payment_method_id} for a method. */
  public static Json methodId(DriverConfig config, Method method) {
    if (method.type().equals("other")) {
      return idValue(method.value() == null ? "" : method.value());
    }
    String key =
        switch (method.type()) {
          case "card" -> "card";
          case "fawry_reference" -> "fawry";
          case "meeza" -> "meeza";
          case "wallet" -> "wallet";
          case "kiosk" ->
              "aman".equals(method.network())
                  ? "aman"
                  : "masary".equals(method.network()) ? "masary" : "kiosk";
          case "bnpl" -> "valu";
          case "bank_installments" -> "installments";
          default -> method.type();
        };
    for (String entry : config.getOr("method_ids", DEFAULT_METHOD_IDS).split(",", -1)) {
      int eq = entry.indexOf('=');
      if (eq == -1) {
        continue;
      }
      if (entry
          .substring(0, eq)
          .trim()
          .toLowerCase(Locale.ROOT)
          .equals(key.toLowerCase(Locale.ROOT))) {
        return idValue(entry.substring(eq + 1).trim());
      }
    }
    throw EgypayException.invalidRequest(
        "no Fawaterak payment_method_id is configured for "
            + method
            + " (set `"
            + key
            + "=<id>` in method_ids)");
  }

  private static String[] errorFields(Json body) {
    String message = JsonText.firstText(body, "/message", "/data/message");
    if (message == null) {
      message = "";
      Json found = JsonText.pointer(body, "/message");
      if (found != null) {
        message = JsonCodec.encode(found);
      }
    }
    String code = JsonText.firstText(body, "/status");
    return new String[] {code == null ? "" : code, message};
  }

  private static ProviderResponse ensureOk(Http http, ProviderResponse response) {
    response = http.ensure(response, FawaterakGateway::errorFields);
    String status = JsonText.text(response.body(), "/status");
    if (status != null && !status.equals("success")) {
      throw http.providerError(response, FawaterakGateway::errorFields);
    }
    return response;
  }

  private static List<Header> bearer(DriverConfig config) {
    return List.of(new Header("Authorization", "Bearer " + config.secret("api_key")));
  }

  private static Method methodOf(String name) {
    String lower = name.toLowerCase(Locale.ROOT);
    if (lower.contains("fawry")) {
      return Method.simple("fawry_reference");
    }
    if (lower.contains("meeza")) {
      return Method.simple("meeza");
    }
    if (lower.contains("aman")) {
      return Method.kiosk("aman");
    }
    if (lower.contains("masary")) {
      return Method.kiosk("masary");
    }
    if (lower.contains("wallet") || lower.contains("vodafone")) {
      return Method.wallet("any");
    }
    if (lower.contains("card") || lower.contains("visa") || lower.contains("master")) {
      return Method.CARD;
    }
    if (lower.contains("valu")) {
      return Method.bnpl("valu");
    }
    return Method.other(lower);
  }

  @Override
  public ConfigKeys configKeys() {
    return new ConfigKeys(
        List.of("api_key"), List.of("base_url", "method_ids"), List.of("api_key"));
  }

  @Override
  public Capabilities capabilities() {
    return new Capabilities(
        List.of(Operation.CHECKOUT, Operation.INQUIRE, Operation.WEBHOOK),
        List.of("card", "wallet", "fawry_reference", "meeza", "kiosk", "bnpl"),
        false,
        false,
        false,
        CurrencyFacts.of());
  }

  private static Action code(Json payment, String path, String network, String qr) {
    String c = JsonText.text(payment, path);
    if (c == null) {
      return null;
    }
    String qrCode = !qr.isEmpty() ? JsonText.text(payment, qr) : null;
    return Action.referenceCode(c, network, JsonText.text(payment, "/expireDate"), qrCode);
  }

  @Override
  public Checkout checkout(Ctx ctx, DriverConfig config, CheckoutRequest request) {
    List<Header> headers = bearer(config);
    Method method = request.primaryMethod() != null ? request.primaryMethod() : Method.CARD;
    Json paymentMethodId = methodId(config, method);
    Customer customer = request.customer();
    Json cartTotal = Json.num(JsonText.numberText(request.amount().decimal()));
    Json.Obj redirection = Json.obj();
    if (request.returnUrl() != null) {
      for (String key : List.of("successUrl", "failUrl", "pendingUrl")) {
        redirection.put(key, request.returnUrl());
      }
    }
    if (request.webhookUrl() != null) {
      redirection.put("webhookUrl", request.webhookUrl());
    }
    Json.Arr cartItems = new Json.Arr();
    for (Item item : request.itemsOrTotal()) {
      cartItems.add(
          Json.obj(
              "name", item.name(),
              "price", item.unitPrice().decimal(),
              "quantity", Long.toString(item.quantity())));
    }
    Json.Obj body =
        Json.obj(
            "payment_method_id", paymentMethodId,
            "cartTotal", cartTotal,
            "currency", request.amount().currency(),
            "customer",
                Json.obj(
                    "first_name", customer.firstNameOrNa(),
                    "last_name", customer.lastNameOrNa(),
                    "email", customer.email(),
                    "phone", customer.phone(),
                    "address", customer.street() != null ? customer.street() : "NA"),
            "redirectionUrls", redirection,
            "cartItems", cartItems,
            "payLoad", Json.obj("reference", request.reference()));
    if (method.type().equals("wallet")) {
      String phone = request.optionString("wallet_phone");
      body.put("mobileWalletNumber", phone != null ? phone : customer.phone());
    }
    Http http = new Http(config);
    ProviderResponse response =
        ensureOk(http, http.postJson(ctx, base(config) + "/api/v2/invoiceInitPay", headers, body));
    Json data = JsonText.pointer(response.body(), "/data");
    String invoice = JsonText.text(data, "/invoice_id");
    if (invoice == null) {
      throw EgypayException.decode(config.name(), "the response has no invoice_id");
    }
    Json payment = JsonText.pointer(data, "/payment_data");
    Action action;
    String url = JsonText.text(payment, "/redirectTo");
    if (url != null) {
      action = Action.redirect(url);
    } else {
      action = code(payment, "/fawryCode", "fawry", "");
      if (action == null) {
        action = code(payment, "/meezaReference", "meeza", "/meezaQrCode");
      }
      if (action == null) {
        action = code(payment, "/amanCode", "aman", "");
      }
      if (action == null) {
        action = code(payment, "/masaryCode", "masary", "");
      }
    }
    if (action == null) {
      throw EgypayException.decode(
          config.name(), "payment_data has no redirect URL or payment code");
    }
    return new Checkout(
        config.name(),
        request.reference(),
        invoice,
        Status.PENDING,
        action,
        request.amount(),
        http.redact(body),
        http.redact(response.body()));
  }

  @Override
  public Inquiry inquire(Ctx ctx, DriverConfig config, PaymentRef payment) {
    String invoice = payment.requireProviderReference(config.name());
    List<Header> headers = bearer(config);
    Http http = new Http(config);
    ProviderResponse response =
        ensureOk(http, http.get(ctx, base(config) + "/api/v2/getInvoiceData/" + invoice, headers));
    Json data = JsonText.pointer(response.body(), "/data");
    boolean paid = false;
    Json v = JsonText.pointer(data, "/paid");
    if (v instanceof Json.Num n) {
      paid = JsonText.isInteger(n.text()) && new BigInteger(n.text()).equals(BigInteger.ONE);
    } else if (v instanceof Json.Bool b) {
      paid = b.value();
    } else if (v instanceof Json.Str s) {
      paid = s.value().equals("1") || s.value().toLowerCase(Locale.ROOT).equals("true");
    }
    String rawStatus = JsonText.text(data, "/status_text");
    if (rawStatus == null) {
      rawStatus = paid ? "paid" : "unpaid";
    }
    Status status = Status.PENDING;
    if (paid) {
      status = Status.PAID;
    } else {
      switch (rawStatus.toLowerCase(Locale.ROOT)) {
        case "expired" -> status = Status.EXPIRED;
        case "canceled", "cancelled" -> status = Status.CANCELLED;
        case "failed" -> status = Status.FAILED;
        case "refunded" -> status = Status.REFUNDED;
        default -> {}
      }
    }
    Inquiry inquiry = new Inquiry(status, rawStatus);
    inquiry.reference(payment.reference());
    inquiry.providerReference(invoice);
    inquiry.transactionId(JsonText.firstText(data, "/referenceNumber", "/invoice_transaction_id"));
    String currency = payment.amount().currency();
    String code = JsonText.text(data, "/currency");
    if (code != null) {
      try {
        currency = Money.parseCurrency(code);
      } catch (EgypayException e) {
        // keep the payment's currency
      }
    }
    Json total = JsonText.pointer(data, "/total");
    if (total != null) {
      try {
        inquiry.amount(Money.fromJsonMajor(total, currency));
      } catch (EgypayException e) {
        // no amount
      }
    }
    String name = JsonText.text(data, "/payment_method");
    if (name != null) {
      inquiry.method(methodOf(name));
    }
    inquiry.raw(http.redact(response.body()));
    return inquiry;
  }

  @Override
  public WebhookEvent parseWebhook(Ctx ctx, DriverConfig config, IncomingRequest request) {
    String key = config.secret("api_key");
    Json payload = null;
    try {
      Json v = request.json(config.name());
      if (v instanceof Json.Obj) {
        payload = v;
      }
    } catch (EgypayException e) {
      // not JSON
    }
    if (payload == null) {
      List<QueryPair> form = request.form();
      if (form.isEmpty()) {
        throw EgypayException.missingSignature(config.name());
      }
      Json.Obj m = Json.obj();
      for (QueryPair p : form) {
        m.put(p.name(), p.value());
      }
      payload = m;
    }
    String received = JsonText.text(payload, "/hashKey");
    if (received == null) {
      throw EgypayException.missingSignature(config.name());
    }
    String invoice = JsonText.text(payload, "/invoice_id");
    if (invoice != null) {
      String invoiceKey = nz(JsonText.text(payload, "/invoice_key"));
      String method = nz(JsonText.text(payload, "/payment_method"));
      String expected = Signatures.hmacSha256Hex(key, paidHashString(invoice, invoiceKey, method));
      if (!Signatures.hexEq(expected, received)) {
        throw EgypayException.invalidSignature(config.name());
      }
      String rawStatus = nz(JsonText.text(payload, "/invoice_status"));
      Status status =
          switch (rawStatus.toLowerCase(Locale.ROOT)) {
            case "paid" -> Status.PAID;
            case "expired" -> Status.EXPIRED;
            case "canceled", "cancelled", "unpaid" -> Status.CANCELLED;
            case "failed" -> Status.FAILED;
            default -> Status.PENDING;
          };
      WebhookEvent event =
          new WebhookEvent(config.name(), status, rawStatus, invoice + ":" + rawStatus);
      event.providerReference(invoice);
      event.transactionId(JsonText.text(payload, "/referenceNumber"));
      event.method(methodOf(method));
      event.raw(Redact.value(payload, config.secretValues()));
      return event;
    }
    String referenceId = JsonText.text(payload, "/referenceId");
    if (referenceId != null) {
      String method = nz(JsonText.firstText(payload, "/paymentMethod", "/payment_method"));
      String expected = Signatures.hmacSha256Hex(key, expiryHashString(referenceId, method));
      if (!Signatures.hexEq(expected, received)) {
        throw EgypayException.invalidSignature(config.name());
      }
      String rawStatus = JsonText.text(payload, "/status");
      if (rawStatus == null) {
        rawStatus = "EXPIRED";
      }
      Status status =
          rawStatus.toLowerCase(Locale.ROOT).equals("expired") ? Status.EXPIRED : Status.CANCELLED;
      WebhookEvent event =
          new WebhookEvent(config.name(), status, rawStatus, referenceId + ":" + rawStatus);
      event.transactionId(referenceId);
      event.method(methodOf(method));
      event.raw(Redact.value(payload, config.secretValues()));
      return event;
    }
    throw EgypayException.missingSignature(config.name());
  }

  private static String nz(String s) {
    return s == null ? "" : s;
  }
}
