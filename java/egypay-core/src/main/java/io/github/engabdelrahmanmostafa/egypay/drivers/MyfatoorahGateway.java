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
import io.github.engabdelrahmanmostafa.egypay.gateway.Mode;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.gateway.Operation;
import io.github.engabdelrahmanmostafa.egypay.gateway.OperationResult;
import io.github.engabdelrahmanmostafa.egypay.gateway.OperationStatus;
import io.github.engabdelrahmanmostafa.egypay.gateway.PaymentRef;
import io.github.engabdelrahmanmostafa.egypay.gateway.ProviderMethod;
import io.github.engabdelrahmanmostafa.egypay.gateway.ProviderResponse;
import io.github.engabdelrahmanmostafa.egypay.gateway.Redact;
import io.github.engabdelrahmanmostafa.egypay.gateway.RefundRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.gateway.WebhookEvent;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.json.JsonText;
import io.github.engabdelrahmanmostafa.egypay.signature.Signatures;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * MyFatoorah: the hosted payment page ({@code POST /v3/payments}), invoice inquiry ({@code GET
 * /v3/invoices/…}), refunds ({@code POST /v3/refunds}), the methods and service charges {@code
 * InitiatePayment} lists for an amount, and version 2 webhooks signed with {@code
 * MyFatoorah-Signature}.
 *
 * <p>Credentials: {@code api_key} and {@code webhook_secret}. Options: {@code country} (the live
 * host, default {@code EGY}) and {@code base_url}. The webhook signature does not cover the amount,
 * so a verified webhook only says which invoice to ask about and the payment settles from the
 * invoice inquiry. A refund is a request MyFatoorah's finance team reviews: it starts pending.
 */
public final class MyfatoorahGateway extends BaseGateway {
  /** The webhook signature header. */
  public static final String SIGNATURE_HEADER = "myfatoorah-signature";

  /** The webhook version header (only {@code v2} is accepted). */
  public static final String VERSION_HEADER = "myfatoorah-webhook-version";

  /** The test host every country shares. */
  public static final String TEST_HOST = "https://apitest.myfatoorah.com";

  private static final BigInteger I64_MAX = BigInteger.valueOf(Long.MAX_VALUE);
  private static final BigInteger I64_MIN = BigInteger.valueOf(Long.MIN_VALUE);
  private static final BigInteger U64_MAX = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

  public MyfatoorahGateway() {
    super("myfatoorah");
  }

  public static Map<String, Supplier<Gateway>> constructors() {
    return Map.of("myfatoorah", MyfatoorahGateway::new);
  }

  /** The live API host for a country (ISO 3166 alpha-3); config error for an unserved one. */
  public static String liveHost(String country) {
    String upper = country.toUpperCase(Locale.ROOT);
    return switch (upper) {
      case "EGY" -> "https://api-eg.myfatoorah.com";
      case "KWT", "BHR", "OMN", "JOR" -> "https://api.myfatoorah.com";
      case "SAU" -> "https://api-sa.myfatoorah.com";
      case "ARE" -> "https://api-ae.myfatoorah.com";
      case "QAT" -> "https://api-qa.myfatoorah.com";
      default ->
          throw EgypayException.config(
              "MyFatoorah has no API host for country `"
                  + upper
                  + "` (EGY, KWT, BHR, OMN, JOR, SAU, ARE, QAT)");
    };
  }

  private static String base(DriverConfig config) {
    String url = config.get("base_url");
    if (url != null) {
      return url.replaceAll("/+$", "");
    }
    if (config.mode() != Mode.LIVE) {
      return TEST_HOST;
    }
    return liveHost(config.getOr("country", "EGY"));
  }

  private static boolean isInt(String t) {
    return t.matches("[+-]?\\d+");
  }

  /**
   * A JSON value as PHP's sprintf('%s', …) writes it into the signed string: null and false are
   * empty, true is 1, whole floats have no fraction.
   */
  private static String phpText(Json value) {
    if (value == null || value.isNull()) {
      return "";
    }
    if (value instanceof Json.Bool b) {
      return b.value() ? "1" : "";
    }
    if (value instanceof Json.Str s) {
      return s.value();
    }
    if (value instanceof Json.Num num) {
      String t = num.text();
      if (isInt(t)) {
        BigInteger n = new BigInteger(t.startsWith("+") ? t.substring(1) : t);
        if ((n.compareTo(I64_MIN) >= 0 && n.compareTo(I64_MAX) <= 0)
            || (n.signum() >= 0 && n.compareTo(U64_MAX) <= 0 && !t.startsWith("-"))) {
          return t;
        }
      }
      double f;
      try {
        f = Double.parseDouble(t);
      } catch (NumberFormatException e) {
        return JsonText.numberText(num);
      }
      if (Double.isFinite(f) && f == Math.rint(f) && Math.abs(f) < 1e15) {
        return new BigDecimal(f).toBigInteger().toString();
      }
      return JsonText.numberText(num);
    }
    return JsonCodec.encode(value);
  }

  private static List<String> signedFields(long code) {
    if (code == 1) {
      return List.of(
          "Invoice.Id",
          "Invoice.Status",
          "Transaction.Status",
          "Transaction.PaymentId",
          "Invoice.ExternalIdentifier");
    } else if (code == 2) {
      return List.of(
          "Refund.Id", "Refund.Status", "Amount.ValueInBaseCurrency", "ReferencedInvoice.Id");
    } else if (code == 3) {
      return List.of(
          "Deposit.Reference", "Deposit.ValueInBaseCurrency", "Deposit.NumberOfTransactions");
    } else if (code == 4) {
      return List.of("Supplier.Code", "KycDecision.Status");
    } else if (code == 5) {
      return List.of("Recurring.Id", "Recurring.Status", "Recurring.InitialInvoiceId");
    }
    return null;
  }

  /** An object's member, or null when not found (a JSON null is {@link Json#NULL}). */
  private static Json get(Json value, String key) {
    if (!(value instanceof Json.Obj o) || !o.has(key)) {
      return null;
    }
    return o.get(key);
  }

  private static Json field(Json data, String path) {
    Json current = data;
    for (String key : path.split("\\.", -1)) {
      current = get(current, key);
      if (current == null) {
        return null;
      }
    }
    return current;
  }

  /**
   * The string a version 2 webhook is signed over: the event's fields in MyFatoorah's order, {@code
   * Name=value} joined with {@code ,}. Null for an undocumented event code.
   */
  public static String webhookSignatureString(long code, Json data) {
    List<String> fields = signedFields(code);
    if (fields == null) {
      return null;
    }
    List<String> parts = new ArrayList<>();
    for (String name : fields) {
      Json f = field(data, name);
      parts.add(name + "=" + (f != null ? phpText(f) : ""));
    }
    return String.join(",", parts);
  }

  /**
   * The {@code MyFatoorah-Signature} of a version 2 webhook: base64(HMAC_SHA256(secret, string)).
   */
  public static String webhookSignature(String secret, long code, Json data) {
    String message = webhookSignatureString(code, data);
    if (message == null) {
      return null;
    }
    return Signatures.hmacSha256Base64(secret, message);
  }

  private static String textOr(Json value, String path) {
    String t = JsonText.text(value, path);
    return t == null ? "" : t;
  }

  private static boolean equalFold(String a, String b) {
    return a.toLowerCase(Locale.ROOT).equals(b.toLowerCase(Locale.ROOT));
  }

  private static String[] errorFields(Json body) {
    Json errs = get(body, "ValidationErrors");
    if (errs == null) {
      errs = get(body, "FieldsErrors");
    }
    String message = "";
    if (errs instanceof Json.Arr a) {
      List<String> parts = new ArrayList<>();
      for (Json e : a) {
        parts.add(textOr(e, "/Name") + ": " + textOr(e, "/Error"));
      }
      message = String.join("; ", parts);
    }
    if (message.isEmpty()) {
      String m = JsonText.firstText(body, "/Data/ErrorMessage", "/Message");
      message = m == null ? "" : m;
    }
    String code = JsonText.firstText(body, "/Data/ErrorCode", "/ErrorCode");
    return new String[] {code == null ? "" : code, message};
  }

  private static ProviderResponse ensureOk(Http http, ProviderResponse response) {
    response = http.ensure(response, MyfatoorahGateway::errorFields);
    boolean refused = false;
    Json v = get(response.body(), "IsSuccess");
    if (v instanceof Json.Bool b) {
      refused = !b.value();
    } else if (v instanceof Json.Str s) {
      refused = !equalFold(s.value(), "true");
    }
    if (refused) {
      throw http.providerError(response, MyfatoorahGateway::errorFields);
    }
    return response;
  }

  private static List<Header> bearer(DriverConfig config) {
    List<Header> out = new ArrayList<>();
    out.add(new Header("Authorization", "Bearer " + config.secret("api_key")));
    return out;
  }

  private static Json amountNumber(Money m) {
    return Json.num(JsonText.numberText(m.decimal()));
  }

  private static String v3Method(Method method) {
    return switch (method.type()) {
      case "card" -> "CARD";
      case "apple_pay" -> "APPLE_PAY";
      case "other" -> (method.value() == null ? "" : method.value()).toUpperCase(Locale.ROOT);
      default -> null;
    };
  }

  private static Method methodOfCode(String code) {
    return switch (code.toLowerCase(Locale.ROOT)) {
      case "vm" -> Method.CARD;
      case "ap" -> Method.simple("apple_pay");
      case "gp" -> Method.other("GOOGLE_PAY");
      case "kn" -> Method.other("KNET");
      default -> null;
    };
  }

  private static Method methodOfName(String name) {
    String upper = name.toUpperCase(Locale.ROOT).replace(" ", "").replace("_", "");
    if (upper.contains("VISA") || upper.contains("MASTER") || upper.equals("CARD")) {
      return Method.CARD;
    }
    if (upper.contains("APPLEPAY")) {
      return Method.simple("apple_pay");
    }
    return Method.other(name.toLowerCase(Locale.ROOT));
  }

  private static String withReference(String url, String reference) {
    return url + (url.contains("?") ? "&" : "?") + "reference=" + reference;
  }

  private static Money moneyOrNull(Json value, String currency) {
    try {
      return Money.fromJsonMajor(value, currency);
    } catch (EgypayException e) {
      return null;
    }
  }

  private static String currencyOrNull(String code) {
    try {
      return Money.parseCurrency(code);
    } catch (EgypayException e) {
      return null;
    }
  }

  private static Json withStatus(List<Json> transactions, String wanted) {
    for (Json t : transactions) {
      String s = JsonText.text(t, "/Status");
      if (s != null && equalFold(s, wanted)) {
        return t;
      }
    }
    return Json.NULL;
  }

  private static Money amountMoney(Json amount, String value, String currencyPtr) {
    String code = JsonText.text(amount, currencyPtr);
    if (code == null) {
      return null;
    }
    String currency = currencyOrNull(code);
    if (currency == null) {
      return null;
    }
    Json v = get(amount, value);
    if (v == null) {
      return null;
    }
    return moneyOrNull(v, currency);
  }

  /**
   * The inquiry an invoice ({@code GET /v3/invoices/…}) answers, after checking it is this
   * payment's (decode error when the invoice is another payment's or has no status).
   */
  public static Inquiry invoiceInquiry(String driver, Json body, PaymentRef payment) {
    Json data = get(body, "Data");
    Json invoice = get(data, "Invoice");
    String id = JsonText.text(invoice, "/Id");
    if (id == null) {
      throw EgypayException.decode(driver, "the invoice has no Id");
    }
    if (payment.providerReference() != null && !payment.providerReference().equals(id)) {
      throw EgypayException.decode(
          driver,
          "asked for invoice Some("
              + JsonCodec.quote(payment.providerReference())
              + "), MyFatoorah answered "
              + id);
    }
    String external = JsonText.text(invoice, "/ExternalIdentifier");
    if (external != null && !external.equals(payment.reference())) {
      throw EgypayException.decode(
          driver, "the invoice belongs to `" + external + "`, not `" + payment.reference() + "`");
    }
    String rawStatus = JsonText.text(invoice, "/Status");
    if (rawStatus == null) {
      throw EgypayException.decode(driver, "the invoice has no Status");
    }
    rawStatus = rawStatus.toUpperCase(Locale.ROOT);
    List<Json> transactions =
        get(data, "Transactions") instanceof Json.Arr a ? a.items() : List.of();
    Json success = withStatus(transactions, "SUCCESS");
    Json authorized = withStatus(transactions, "AUTHORIZE");
    Json last = transactions.isEmpty() ? Json.NULL : transactions.get(transactions.size() - 1);
    String lastStatus = JsonText.text(last, "/Status");
    boolean lastFailed = lastStatus != null && equalFold(lastStatus, "FAILED");
    Status status;
    Json transaction;
    if (rawStatus.equals("PAID") && !success.isNull()) {
      status = Status.PAID;
      transaction = success;
    } else if (!authorized.isNull() && !rawStatus.equals("CANCELED")) {
      status = Status.AUTHORIZED;
      transaction = authorized;
    } else if (rawStatus.equals("CANCELED")
        || rawStatus.equals("CANCELLED")
        || rawStatus.equals("EXPIRED")) {
      status = Status.EXPIRED;
      transaction = last;
    } else if (lastFailed) {
      status = Status.FAILED;
      transaction = last;
    } else {
      status = Status.PENDING;
      transaction = last;
    }
    Inquiry inquiry =
        new Inquiry(status, rawStatus)
            .reference(payment.reference())
            .providerReference(id)
            .transactionId(JsonText.text(transaction, "/PaymentId"));
    String name = JsonText.text(transaction, "/PaymentMethod");
    if (name != null) {
      inquiry.method(methodOfName(name));
    }
    Json amount = get(data, "Amount");
    Money display = amountMoney(amount, "ValueInDisplayCurrency", "/DisplayCurrency");
    if (display != null && display.currency().equals(payment.amount().currency())) {
      inquiry.amount(display);
    } else {
      inquiry.amount(amountMoney(amount, "ValueInBaseCurrency", "/BaseCurrency"));
    }
    inquiry.raw(Redact.value(body, List.of()));
    return inquiry;
  }

  private static long saturatingAdd(long a, long b) {
    long r = a + b;
    if (((a ^ r) & (b ^ r)) < 0) {
      return a < 0 ? Long.MIN_VALUE : Long.MAX_VALUE;
    }
    return r;
  }

  /**
   * The refunded total a {@code GetRefundStatus} answer reports: refunds in the {@code Refunded}
   * state, in the account's base currency (null when there is none or it can't be read).
   */
  public static Money refundedTotal(Json body) {
    if (!(JsonText.pointer(body, "/Data/RefundStatusResult") instanceof Json.Arr results)) {
      return null;
    }
    Money total = null;
    for (Json refund : results) {
      String s = JsonText.text(refund, "/RefundStatus");
      if (s == null || !equalFold(s, "Refunded")) {
        continue;
      }
      String code = JsonText.text(refund, "/BaseCurrency");
      if (code == null) {
        return null;
      }
      String currency = currencyOrNull(code);
      if (currency == null) {
        return null;
      }
      Json v = get(refund, "RefundAmount");
      if (v == null) {
        v = get(refund, "Amount");
        if (v == null) {
          return null;
        }
      }
      Money m = moneyOrNull(v, currency);
      if (m == null) {
        return null;
      }
      if (total == null) {
        total = m;
      } else if (total.currency().equals(m.currency())) {
        total = new Money(saturatingAdd(total.minor(), m.minor()), total.currency());
      } else {
        return null;
      }
    }
    return total;
  }

  /** The methods an {@code InitiatePayment} answer lists, with their service charges. */
  public static List<ProviderMethod> listedMethods(Json body, Money amount) {
    List<Json> methods =
        JsonText.pointer(body, "/Data/PaymentMethods") instanceof Json.Arr a
            ? a.items()
            : List.of();
    List<ProviderMethod> listed = new ArrayList<>();
    for (Json entry : methods) {
      String code = JsonText.text(entry, "/PaymentMethodCode");
      if (code == null) {
        continue;
      }
      Method method = methodOfCode(code);
      if (method == null) {
        continue;
      }
      boolean seen = false;
      for (ProviderMethod l : listed) {
        if (l.method().type().equals(method.type())
            && Objects.equals(l.method().value(), method.value())) {
          seen = true;
          break;
        }
      }
      if (seen) {
        continue;
      }
      String currency = amount.currency();
      String iso = JsonText.text(entry, "/CurrencyIso");
      if (iso != null) {
        String c = currencyOrNull(iso);
        if (c != null) {
          currency = c;
        }
      }
      Money charge = new Money(0, currency);
      Json sc = get(entry, "ServiceCharge");
      if (sc != null) {
        Money m = moneyOrNull(sc, currency);
        if (m != null) {
          charge = m;
        }
      }
      Money total = new Money(saturatingAdd(amount.minor(), charge.minor()), currency);
      Json ta = get(entry, "TotalAmount");
      if (ta != null) {
        Money m = moneyOrNull(ta, currency);
        if (m != null) {
          total = m;
        }
      }
      String label = JsonText.firstText(entry, "/PaymentMethodEn", "/PaymentMethodAr");
      listed.add(
          new ProviderMethod(
              method,
              code,
              label == null ? "" : label,
              charge,
              total,
              JsonText.text(entry, "/ImageUrl")));
    }
    return listed;
  }

  private static Money refundStatus(Ctx ctx, DriverConfig config, String invoice) {
    String root = base(config);
    List<Header> headers = bearer(config);
    Http http = new Http(config);
    ProviderResponse response =
        http.postJsonReadOnly(
            ctx,
            root + "/v2/GetRefundStatus",
            headers,
            Json.obj("Key", invoice, "KeyType", "InvoiceId"));
    // An invoice with no refunds may answer with a refusal: that is no refund.
    ProviderResponse ok;
    try {
      ok = ensureOk(http, response);
    } catch (RuntimeException e) {
      return null;
    }
    return refundedTotal(ok.body());
  }

  @Override
  public ConfigKeys configKeys() {
    return new ConfigKeys(
        List.of("api_key", "webhook_secret"),
        List.of("country", "base_url"),
        List.of("api_key", "webhook_secret"));
  }

  @Override
  public Capabilities capabilities() {
    return new Capabilities(
        List.of(Operation.CHECKOUT, Operation.INQUIRE, Operation.REFUND, Operation.WEBHOOK),
        List.of("card", "apple_pay"),
        false,
        false,
        true,
        CurrencyFacts.of());
  }

  /** Create a payment and redirect to its page. */
  @Override
  public Checkout checkout(Ctx ctx, DriverConfig config, CheckoutRequest request) {
    List<Header> headers = bearer(config);
    Customer customer = request.customer();
    Json.Obj customerJson = Json.obj("Reference", request.reference());
    String name = (customer.firstName() + " " + customer.lastName()).trim();
    if (!name.isEmpty()) {
      customerJson.put("Name", name);
    }
    if (!customer.email().isEmpty()) {
      customerJson.put("Email", customer.email());
    }
    Json.Obj urls = Json.obj();
    if (request.returnUrl() != null) {
      urls.put("Redirection", withReference(request.returnUrl(), request.reference()));
    }
    if (request.webhookUrl() != null) {
      urls.put("Webhook", request.webhookUrl());
    }
    Json.Obj body =
        Json.obj(
            "Order",
            Json.obj(
                "Amount", amountNumber(request.amount()),
                "Currency", request.amount().currency(),
                "ExternalIdentifier", request.reference()),
            "Customer",
            customerJson,
            "IntegrationUrls",
            urls,
            "Language",
            request.language().toUpperCase(Locale.ROOT));
    Method primary = request.primaryMethod();
    if (primary != null) {
      String method = v3Method(primary);
      if (method != null) {
        body.put("PaymentMethod", method);
      }
    }
    String root = base(config);
    Http http = new Http(config);
    ProviderResponse response =
        ensureOk(http, http.postJson(ctx, root + "/v3/payments", headers, body));
    Json data = get(response.body(), "Data");
    String invoice = JsonText.text(data, "/InvoiceId");
    if (invoice == null) {
      throw EgypayException.decode(config.name(), "the payment has no InvoiceId");
    }
    String url = JsonText.text(data, "/PaymentURL");
    if (url == null) {
      throw EgypayException.decode(config.name(), "the payment has no PaymentURL");
    }
    return new Checkout(
        config.name(),
        request.reference(),
        invoice,
        Status.PENDING,
        Action.redirect(url),
        request.amount(),
        http.redact(body),
        http.redact(response.body()));
  }

  /** Read the invoice and, for a paid or authorised one, the refunds made since. */
  @Override
  public Inquiry inquire(Ctx ctx, DriverConfig config, PaymentRef payment) {
    String root = base(config);
    String url =
        payment.providerReference() != null
            ? root + "/v3/invoices/" + Signatures.rfc3986(payment.providerReference())
            : root + "/v3/invoices/externalIdentifier/" + Signatures.rfc3986(payment.reference());
    List<Header> headers = bearer(config);
    Http http = new Http(config);
    ProviderResponse response = ensureOk(http, http.get(ctx, url, headers));
    Inquiry inquiry = invoiceInquiry(config.name(), response.body(), payment);
    if ((inquiry.status() == Status.PAID || inquiry.status() == Status.AUTHORIZED)
        && inquiry.providerReference() != null) {
      try {
        inquiry.refunded(refundStatus(ctx, config, inquiry.providerReference()));
      } catch (RuntimeException e) {
        // unknown
      }
    }
    return inquiry;
  }

  /** Request a refund (reviewed by MyFatoorah: it starts pending). */
  @Override
  public OperationResult refund(
      Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request) {
    String paymentId = payment.requireTransactionId(config.name());
    Json.Obj body =
        Json.obj(
            "PaymentId", paymentId,
            "Amount", amountNumber(request.amount()),
            "ExternalIdentifier", request.refundReference());
    if (request.reason() != null) {
      body.put("Comment", request.reason());
    }
    String root = base(config);
    List<Header> headers = bearer(config);
    Http http = new Http(config);
    ProviderResponse response =
        ensureOk(http, http.postJson(ctx, root + "/v3/refunds", headers, body));
    Json refund = JsonText.pointer(response.body(), "/Data/Refund");
    if (refund == null) {
      refund = Json.NULL;
    }
    OperationStatus status =
        switch (textOr(refund, "/Status").toUpperCase(Locale.ROOT)) {
          case "REFUNDED" -> OperationStatus.SUCCEEDED;
          case "CANCELED", "CANCELLED", "REJECTED" -> OperationStatus.FAILED;
          default -> OperationStatus.PENDING;
        };
    return new OperationResult(
        status, JsonText.text(refund, "/Id"), request.amount(), http.redact(response.body()));
  }

  /** The methods {@code InitiatePayment} offers for an amount, with their service charges. */
  @Override
  public List<ProviderMethod> providerMethods(Ctx ctx, DriverConfig config, Money amount) {
    Http http = new Http(config);
    Json.Obj body =
        Json.obj("InvoiceAmount", amountNumber(amount), "CurrencyIso", amount.currency());
    String root = base(config);
    List<Header> headers = bearer(config);
    ProviderResponse response =
        ensureOk(http, http.postJsonReadOnly(ctx, root + "/v2/InitiatePayment", headers, body));
    return listedMethods(response.body(), amount);
  }

  /**
   * Verify a version 2 webhook and normalise it. Only the signed fields are read: the invoice id
   * locates the payment and the inquiry settles it.
   */
  @Override
  public WebhookEvent parseWebhook(Ctx ctx, DriverConfig config, IncomingRequest request) {
    String received = request.header(SIGNATURE_HEADER);
    if (received == null) {
      throw EgypayException.missingSignature(config.name());
    }
    String secret = config.secret("webhook_secret");
    String version = request.header(VERSION_HEADER);
    if (version == null || !equalFold(version.trim(), "v2")) {
      // Version 1 signs a different string; this driver verifies version 2 only.
      throw EgypayException.missingSignature(config.name());
    }
    Json payload = request.json(config.name());
    Json codeValue = JsonText.pointer(payload, "/Event/Code");
    String codeText;
    if (codeValue instanceof Json.Num n) {
      codeText = n.text();
    } else if (codeValue instanceof Json.Str s) {
      codeText = s.value();
    } else {
      throw EgypayException.missingSignature(config.name());
    }
    if (!isInt(codeText)) {
      throw EgypayException.missingSignature(config.name());
    }
    BigInteger codeBig =
        new BigInteger(codeText.startsWith("+") ? codeText.substring(1) : codeText);
    if (codeBig.compareTo(I64_MAX) > 0 || codeBig.compareTo(I64_MIN) < 0) {
      throw EgypayException.missingSignature(config.name());
    }
    long code = codeBig.longValue();
    Json data = get(payload, "Data");
    if (!(data instanceof Json.Obj)) {
      throw EgypayException.missingSignature(config.name());
    }
    String expected = webhookSignature(secret, code, data);
    if (expected == null) {
      throw EgypayException.missingSignature(config.name());
    }
    if (!Signatures.exactEq(expected, received)) {
      throw EgypayException.invalidSignature(config.name());
    }
    WebhookEvent event;
    if (code == 1) {
      String rawStatus = signed(data, "Transaction.Status").toUpperCase(Locale.ROOT);
      Status status =
          switch (rawStatus) {
            case "SUCCESS" -> Status.PAID;
            case "AUTHORIZE" -> Status.AUTHORIZED;
            case "FAILED" -> Status.FAILED;
            case "CANCELED", "CANCELLED" -> Status.EXPIRED;
            default -> Status.PENDING;
          };
      String invoice = signed(data, "Invoice.Id");
      String paymentId = signed(data, "Transaction.PaymentId");
      event =
          new WebhookEvent(
              config.name(), status, rawStatus, invoice + ":" + paymentId + ":" + rawStatus);
      event.providerReference(orNull(invoice));
      event.transactionId(orNull(paymentId));
    } else if (code == 2) {
      String rawStatus = signed(data, "Refund.Status").toUpperCase(Locale.ROOT);
      Status status = rawStatus.equals("REFUNDED") ? Status.REFUNDED : Status.PAID;
      event =
          new WebhookEvent(
              config.name(),
              status,
              "refund:" + rawStatus,
              "refund:" + signed(data, "Refund.Id") + ":" + rawStatus);
      event.kind("refund");
      event.providerReference(orNull(signed(data, "ReferencedInvoice.Id")));
    } else {
      // Deposits, supplier KYC and recurring events are verified, then ignored.
      String c = Long.toString(code);
      event =
          new WebhookEvent(
              config.name(), Status.PENDING, "event:" + c, "event:" + c + ":" + expected);
    }
    event.raw(Redact.value(payload, config.secretValues()));
    return event;
  }

  private static String signed(Json data, String path) {
    Json f = field(data, path);
    return f != null ? phpText(f) : "";
  }

  private static String orNull(String s) {
    return s.isEmpty() ? null : s;
  }
}
