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
import io.github.engabdelrahmanmostafa.egypay.gateway.Dispute;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Gateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.Header;
import io.github.engabdelrahmanmostafa.egypay.gateway.Http;
import io.github.engabdelrahmanmostafa.egypay.gateway.IncomingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Inquiry;
import io.github.engabdelrahmanmostafa.egypay.gateway.Item;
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
 * Stripe: hosted Checkout Sessions, PaymentIntent inquiry, refunds, manual capture and
 * cancellation, saved cards charged off-session, and {@code Stripe-Signature} webhooks (disputes
 * included).
 *
 * <p>Credentials: {@code secret_key} ({@code sk_test_…}/{@code rk_test_…} in sandbox mode, {@code
 * sk_live_…}/{@code rk_live_…} in live mode: a key that contradicts the mode is refused) and {@code
 * webhook_secret} (the endpoint's {@code whsec_…}; several, comma-separated, while rolling it).
 * Options: {@code base_url}, {@code api_version}, {@code ui_mode} ({@code hosted_page} or {@code
 * embedded_page}), {@code capture} ({@code manual}), {@code adaptive_pricing} ({@code false} turns
 * it off), {@code account_country} ({@code AE} allows the three-decimal currencies), {@code
 * webhook_tolerance} (seconds, checked in both directions).
 *
 * <p>Webhook endpoints must send snapshot events with an API version of the same release train as
 * {@link #API_VERSION}; thin events are refused as a configuration error.
 */
public final class StripeGateway extends BaseGateway {
  /** The webhook signature header. */
  public static final String SIGNATURE_HEADER = "stripe-signature";

  /** The API version egypay is written against (sent as {@code Stripe-Version}). */
  public static final String API_VERSION = "2026-12-16.endive";

  /** The replay window, in seconds. */
  public static final long DEFAULT_TOLERANCE = 300;

  /**
   * The query parameter added to the success URL; Stripe fills in {@code {CHECKOUT_SESSION_ID}}.
   */
  public static final String RETURN_SESSION_PARAM = "session_id";

  private static final String HOST = "https://api.stripe.com";

  private static final BigInteger I64_MAX = BigInteger.valueOf(Long.MAX_VALUE);
  private static final BigInteger U64_MAX = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

  // Currencies Stripe charges without decimals (its wire amount is whole units).
  private static final List<String> ZERO_DECIMAL =
      List.of(
          "BIF", "CLP", "DJF", "GNF", "JPY", "KMF", "KRW", "MGA", "PYG", "RWF", "VND", "VUV", "XAF",
          "XOF", "XPF");

  // Sent as two-decimal amounts whose decimals must be `00`.
  private static final List<String> TWO_DECIMAL_WHOLE = List.of("ISK", "UGX");

  // Three-decimal currencies (UAE accounts only).
  private static final List<String> THREE_DECIMAL = List.of("BHD", "JOD", "KWD", "OMR", "TND");

  private static final List<String> INTENT_EVENTS =
      List.of(
          "payment_intent.succeeded",
          "payment_intent.payment_failed",
          "payment_intent.canceled",
          "payment_intent.requires_action",
          "payment_intent.amount_capturable_updated");

  public StripeGateway() {
    super("stripe");
  }

  /** The driver constructors this class provides. */
  public static Map<String, Supplier<Gateway>> constructors() {
    return Map.of("stripe", StripeGateway::new);
  }

  private static String base(DriverConfig config) {
    return config.baseUrl(HOST, HOST);
  }

  /** The secret key, refused when its prefix contradicts the configured mode. */
  private static String secretKey(DriverConfig config) {
    String key = config.secret("secret_key");
    boolean live = key.startsWith("sk_live_") || key.startsWith("rk_live_");
    boolean test = key.startsWith("sk_test_") || key.startsWith("rk_test_");
    boolean expectedLive = config.mode() == Mode.LIVE;
    if ((expectedLive && test) || (!expectedLive && live)) {
      String kind = expectedLive ? "live" : "test";
      throw EgypayException.notConfigured(
          config.name(), "a " + kind + " secret_key (the key's prefix contradicts the mode)");
    }
    return key;
  }

  private static List<Header> headers(DriverConfig config) {
    String key = secretKey(config);
    List<Header> h = new ArrayList<>();
    h.add(new Header("Authorization", "Bearer " + key));
    h.add(new Header("Stripe-Version", config.getOr("api_version", API_VERSION)));
    return h;
  }

  private static List<Header> withKey(DriverConfig config, String key) {
    List<Header> h = headers(config);
    h.add(new Header("Idempotency-Key", key));
    return h;
  }

  /** The exponent Stripe's wire amounts use for a currency. */
  public static int wireExponent(String currency) {
    String code = currency.toUpperCase(Locale.ROOT);
    if (ZERO_DECIMAL.contains(code)) {
      return 0;
    }
    if (THREE_DECIMAL.contains(code)) {
      return 3;
    }
    return 2;
  }

  /** An amount as Stripe's wire integer; invalid_request when it can't be expressed. */
  public static long toWire(Money money) {
    String code = money.currency();
    int iso = Money.exponent(code);
    int wire = wireExponent(code);
    long minor;
    if (wire >= iso) {
      BigInteger m = BigInteger.valueOf(money.minor()).multiply(BigInteger.TEN.pow(wire - iso));
      if (m.bitLength() > 63) {
        throw EgypayException.invalidRequest("amount too large");
      }
      minor = m.longValue();
    } else {
      long factor = BigInteger.TEN.pow(iso - wire).longValueExact();
      if (money.minor() % factor != 0) {
        throw EgypayException.invalidRequest("Stripe takes " + code + " in whole units");
      }
      minor = money.minor() / factor;
    }
    if (TWO_DECIMAL_WHOLE.contains(code) && minor % 100 != 0) {
      throw EgypayException.invalidRequest("Stripe takes " + code + " in whole units");
    }
    return minor;
  }

  /** A Stripe wire integer as an amount. */
  public static Money fromWire(long amount, String currency) {
    int iso = Money.exponent(currency);
    int wire = wireExponent(currency);
    long minor;
    if (wire >= iso) {
      minor = amount / BigInteger.TEN.pow(wire - iso).longValueExact();
    } else {
      BigInteger m = BigInteger.valueOf(amount).multiply(BigInteger.TEN.pow(iso - wire));
      if (m.compareTo(I64_MAX) > 0) {
        minor = Long.MAX_VALUE;
      } else if (m.compareTo(BigInteger.valueOf(Long.MIN_VALUE)) < 0) {
        minor = Long.MIN_VALUE;
      } else {
        minor = m.longValue();
      }
    }
    return new Money(minor, currency);
  }

  private static String textOr(Json value, String path) {
    String t = JsonText.text(value, path);
    return t == null ? "" : t;
  }

  /** The value at a pointer when it is a JSON integer (i64). */
  private static Long integer(Json value, String path) {
    if (!(JsonText.pointer(value, path) instanceof Json.Num n)) {
      return null;
    }
    return n.asLong().orElse(null);
  }

  /** The value at a pointer when it is a non-negative JSON integer (u64). */
  private static BigInteger unsigned(Json value, String path) {
    if (!(JsonText.pointer(value, path) instanceof Json.Num n)) {
      return null;
    }
    if (!n.text().matches("\\d+")) {
      return null;
    }
    BigInteger v = new BigInteger(n.text());
    return v.compareTo(U64_MAX) > 0 ? null : v;
  }

  private static Json field(Json value, String key) {
    return value instanceof Json.Obj o && o.has(key) ? o.get(key) : null;
  }

  private static String tryCurrency(String code) {
    try {
      return Money.parseCurrency(code.toUpperCase(Locale.ROOT));
    } catch (RuntimeException e) {
      return null;
    }
  }

  private static String currencyOf(Json value, String fallback) {
    String code = JsonText.text(value, "/currency");
    if (code != null) {
      String c = tryCurrency(code);
      if (c != null) {
        return c;
      }
    }
    return fallback;
  }

  private static Money moneyAt(Json value, String path, String fallback) {
    Long amount = integer(value, path);
    if (amount == null) {
      return null;
    }
    return fromWire(amount, currencyOf(value, fallback));
  }

  /** The bytes a webhook is signed over: {@code "{t}.{raw body}"}. */
  public static byte[] signedPayload(String timestamp, byte[] body) {
    byte[] prefix = (timestamp + ".").getBytes(StandardCharsets.UTF_8);
    byte[] out = new byte[prefix.length + body.length];
    System.arraycopy(prefix, 0, out, 0, prefix.length);
    System.arraycopy(body, 0, out, prefix.length, body.length);
    return out;
  }

  /** A {@code Stripe-Signature} header for a body signed at a timestamp with a secret. */
  public static String signatureHeaderValue(String secret, long timestamp, byte[] body) {
    String t = Long.toString(timestamp);
    return "t="
        + t
        + ",v1="
        + Signatures.hmacSha256Hex(secret.getBytes(StandardCharsets.UTF_8), signedPayload(t, body));
  }

  /** The parts of a {@code Stripe-Signature} header. */
  public record SignatureHeader(String timestamp, List<String> signatures, boolean ok) {}

  /**
   * The timestamp and the {@code v1} signatures of a {@code Stripe-Signature} header (other entries
   * are ignored). {@code ok} is false without a numeric {@code t}; the list is empty without any
   * {@code v1}.
   */
  public static SignatureHeader parseSignatureHeader(String header) {
    String timestamp = "";
    boolean ok = false;
    List<String> signatures = new ArrayList<>();
    for (String part : header.split(",", -1)) {
      String trimmed = part.trim();
      int eq = trimmed.indexOf('=');
      if (eq == -1) {
        continue;
      }
      String key = trimmed.substring(0, eq);
      String value = trimmed.substring(eq + 1);
      if (key.equals("t") && value.matches("[0-9]+")) {
        timestamp = value;
        ok = true;
      } else if (key.equals("v1") && !value.isEmpty()) {
        signatures.add(value.toLowerCase(Locale.ROOT));
      }
    }
    return new SignatureHeader(timestamp, signatures, ok);
  }

  /**
   * Verify a {@code Stripe-Signature} header (null: absent) over a body with any of the secrets at
   * {@code now} (Unix seconds), rejecting timestamps more than {@code tolerance} seconds away in
   * either direction (0: no check). Returns the signed timestamp; missing_signature (no header, or
   * no {@code v1}), invalid_signature, stale_callback.
   */
  public static long verifySignature(
      String driver,
      String header,
      byte[] body,
      List<String> secrets,
      long now,
      BigInteger tolerance) {
    if (header == null || header.trim().isEmpty()) {
      throw EgypayException.missingSignature(driver);
    }
    SignatureHeader parsed = parseSignatureHeader(header);
    if (!parsed.ok()) {
      throw EgypayException.invalidSignature(driver);
    }
    if (parsed.signatures().isEmpty()) {
      throw EgypayException.missingSignature(driver);
    }
    byte[] payload = signedPayload(parsed.timestamp(), body);
    boolean matched = false;
    for (String secret : secrets) {
      if (secret.isEmpty()) {
        continue;
      }
      String expected = Signatures.hmacSha256Hex(secret.getBytes(StandardCharsets.UTF_8), payload);
      for (String candidate : parsed.signatures()) {
        if (Signatures.hexEq(expected, candidate)) {
          matched = true;
        }
      }
    }
    if (!matched) {
      throw EgypayException.invalidSignature(driver);
    }
    BigInteger signedAt = new BigInteger(parsed.timestamp());
    if (signedAt.compareTo(I64_MAX) > 0) {
      throw EgypayException.invalidSignature(driver);
    }
    BigInteger diff = BigInteger.valueOf(now).subtract(signedAt).abs();
    if (tolerance.signum() > 0 && diff.compareTo(tolerance) > 0) {
      throw EgypayException.staleCallback(driver);
    }
    return signedAt.longValue();
  }

  private static BigInteger tolerance(DriverConfig config) {
    String v = config.get("webhook_tolerance");
    if (v != null) {
      String t = v.trim();
      if (t.matches("\\d+")) {
        BigInteger n = new BigInteger(t);
        if (n.compareTo(U64_MAX) <= 0) {
          return n;
        }
      }
    }
    return BigInteger.valueOf(DEFAULT_TOLERANCE);
  }

  /**
   * The Stripe {@code payment_method_types} value of a method; invalid_request for one Checkout
   * doesn't name.
   */
  public static String methodType(Method method) {
    switch (method.type()) {
      case "card", "apple_pay", "google_pay":
        return "card";
      case "link":
        return "link";
      case "paypal":
        return "paypal";
      case "other":
        return method.value() == null ? "" : method.value();
      default:
        throw EgypayException.invalidRequest("Stripe Checkout doesn't offer " + method);
    }
  }

  private static Method methodOf(String kind, String wallet) {
    switch (kind) {
      case "card":
        if ("apple_pay".equals(wallet)) {
          return Method.simple("apple_pay");
        }
        if ("google_pay".equals(wallet)) {
          return Method.simple("google_pay");
        }
        return Method.CARD;
      case "link":
        return Method.simple("link");
      case "paypal":
        return Method.simple("paypal");
      default:
        return Method.other(kind);
    }
  }

  private static Method chargeMethod(Json charge) {
    String kind = JsonText.text(charge, "/payment_method_details/type");
    if (kind == null) {
      return null;
    }
    return methodOf(kind, JsonText.text(charge, "/payment_method_details/card/wallet/type"));
  }

  /**
   * The status of a PaymentIntent. {@code session} says whether it belongs to a Checkout Session
   * (the customer may retry a failed attempt on the page, so it stays pending).
   */
  public static Status intentStatus(String status, boolean session) {
    return switch (status) {
      case "succeeded" -> Status.PAID;
      case "requires_capture" -> Status.AUTHORIZED;
      case "canceled" -> Status.CANCELLED;
      case "requires_action" -> Status.REQUIRES_ACTION;
      case "requires_payment_method" -> session ? Status.PENDING : Status.FAILED;
      default -> Status.PENDING;
    };
  }

  /** The status of a Checkout Session (with its expanded PaymentIntent, when there is one). */
  public static Status sessionStatus(Json session) {
    String status = textOr(session, "/status");
    String paid = textOr(session, "/payment_status");
    Status result =
        paid.equals("paid")
            ? Status.PAID
            : status.equals("expired") ? Status.EXPIRED : Status.PENDING;
    if (field(session, "payment_intent") instanceof Json.Obj intent) {
      switch (textOr(intent, "/status")) {
        case "requires_capture" -> {
          if (result != Status.PAID) {
            result = Status.AUTHORIZED;
          }
        }
        case "canceled" -> {
          if (result != Status.PAID) {
            result = Status.CANCELLED;
          }
        }
        case "succeeded" -> result = Status.PAID;
        default -> {}
      }
    }
    return result;
  }

  /** A paid charge's refund progress. */
  private static Status refundedStatus(Json charge, Status status) {
    if (status != Status.PAID) {
      return status;
    }
    Long a = integer(charge, "/amount");
    Long r = integer(charge, "/amount_refunded");
    long amount = a == null ? 0 : a;
    long refunded = r == null ? 0 : r;
    if (refunded == 0) {
      return status;
    }
    if (amount > 0 && refunded >= amount) {
      return Status.REFUNDED;
    }
    return Status.PARTIALLY_REFUNDED;
  }

  /** The saved card a PaymentIntent set up for later off-session charges. */
  private static CardToken savedCard(Json intent) {
    if (!textOr(intent, "/setup_future_usage").equals("off_session")) {
      return null;
    }
    String customer = JsonText.firstText(intent, "/customer/id", "/customer");
    if (customer == null) {
      return null;
    }
    Json method = field(intent, "payment_method");
    if (method == null) {
      return null;
    }
    String id;
    if (method instanceof Json.Obj) {
      id = JsonText.text(method, "/id");
      if (id == null) {
        return null;
      }
    } else if (method instanceof Json.Str s) {
      id = s.value();
    } else {
      return null;
    }
    CardToken card = new CardToken(id).providerCustomer(customer);
    Json details = field(method, "card");
    if (details != null) {
      card.lastFour(JsonText.text(details, "/last4"));
      card.brand(JsonText.text(details, "/brand"));
      BigInteger m = unsigned(details, "/exp_month");
      if (m != null && m.compareTo(BigInteger.valueOf(255)) <= 0) {
        card.expiryMonth(m.intValue());
      }
      BigInteger y = unsigned(details, "/exp_year");
      if (y != null && y.compareTo(BigInteger.valueOf(65535)) <= 0) {
        card.expiryYear(y.intValue());
      }
    }
    return card;
  }

  private static String[] errorFields(Json body) {
    String code = JsonText.firstText(body, "/error/decline_code", "/error/code", "/error/type");
    String message = JsonText.text(body, "/error/message");
    return new String[] {code == null ? "" : code, message == null ? "" : message};
  }

  private static String returnUrlWithSession(String url) {
    String separator = url.contains("?") ? "&" : "?";
    return url + separator + RETURN_SESSION_PARAM + "={CHECKOUT_SESSION_ID}";
  }

  private static String cancelUrl(String url) {
    String separator = url.contains("?") ? "&" : "?";
    return url + separator + "cancelled=1";
  }

  /**
   * Fill inquiry fields from a PaymentIntent (expanded {@code latest_charge} and {@code
   * payment_method}).
   */
  private static void readIntent(Inquiry inquiry, Json intent, String fallback) {
    inquiry.transactionId(JsonText.text(intent, "/id"));
    Json charge = field(intent, "latest_charge");
    boolean hasCharge = charge instanceof Json.Obj;
    if (inquiry.status() == Status.PAID) {
      inquiry.amount(moneyAt(intent, "/amount_received", fallback));
      if (hasCharge) {
        inquiry.status(refundedStatus(charge, inquiry.status()));
        Money refunded = moneyAt(charge, "/amount_refunded", fallback);
        inquiry.refunded(refunded != null && refunded.minor() > 0 ? refunded : null);
      }
    }
    if (hasCharge) {
      inquiry.method(chargeMethod(charge));
      inquiry.payerCountry(JsonText.text(charge, "/payment_method_details/card/country"));
      if (field(charge, "balance_transaction") instanceof Json.Obj balance) {
        Long net = integer(balance, "/net");
        String code = JsonText.text(balance, "/currency");
        if (net != null && code != null) {
          String currency = tryCurrency(code);
          if (currency != null) {
            inquiry.settled(fromWire(net, currency));
          }
        }
      }
    }
    Json details = field(intent, "presentment_details");
    if (details != null) {
      Long amount = integer(details, "/presentment_amount");
      String code = JsonText.text(details, "/presentment_currency");
      if (amount != null && code != null) {
        String currency = tryCurrency(code);
        if (currency != null) {
          inquiry.customerPaid(fromWire(amount, currency));
        }
      }
    }
    inquiry.card(savedCard(intent));
  }

  private static OperationStatus operationStatus(String status) {
    return switch (status) {
      case "succeeded", "canceled" -> OperationStatus.SUCCEEDED;
      case "failed" -> OperationStatus.FAILED;
      default -> OperationStatus.PENDING;
    };
  }

  /** The form as a JSON object (the request recorded on the checkout). */
  private static Json.Obj formJson(List<QueryPair> form) {
    Json.Obj out = new Json.Obj();
    for (QueryPair p : form) {
      out.put(p.name(), p.value());
    }
    return out;
  }

  private static String truncate(String s, int n) {
    if (s.codePointCount(0, s.length()) <= n) {
      return s;
    }
    return s.substring(0, s.offsetByCodePoints(0, n));
  }

  private static String intentIdOf(Json body) {
    return JsonText.firstText(body, "/payment_intent/id", "/payment_intent");
  }

  private String sessionIntent(Ctx ctx, DriverConfig config, String session) {
    Http http = new Http(config);
    List<Header> h = headers(config);
    ProviderResponse response =
        http.ensure(
            http.get(ctx, base(config) + "/v1/checkout/sessions/" + session, h),
            StripeGateway::errorFields);
    return intentIdOf(response.body());
  }

  private String intentId(Ctx ctx, DriverConfig config, PaymentRef payment) {
    if (payment.transactionId() != null && !payment.transactionId().isEmpty()) {
      return payment.transactionId();
    }
    String reference = payment.requireProviderReference(config.name());
    if (reference.startsWith("pi_")) {
      return reference;
    }
    String id = sessionIntent(ctx, config, reference);
    if (id == null) {
      throw EgypayException.invalidState(
          payment.reference(), "without a PaymentIntent yet", "refunded or captured");
    }
    return id;
  }

  private Json post(Ctx ctx, DriverConfig config, String path, List<QueryPair> form, String key) {
    Http http = new Http(config);
    List<Header> h = withKey(config, key);
    return http.ensure(http.postForm(ctx, base(config) + path, h, form), StripeGateway::errorFields)
        .body();
  }

  @Override
  public ConfigKeys configKeys() {
    return new ConfigKeys(
        List.of("secret_key", "webhook_secret"),
        List.of(
            "base_url",
            "api_version",
            "ui_mode",
            "capture",
            "adaptive_pricing",
            "account_country",
            "publishable_key",
            "webhook_tolerance"),
        List.of("secret_key", "webhook_secret"));
  }

  /**
   * Stripe presents most ISO currencies; the minimums are the documented ones. Three-decimal
   * amounts are kept to multiples of 10.
   */
  @Override
  public Capabilities capabilities() {
    CurrencyFacts currencies =
        CurrencyFacts.of()
            .minimum("USD", 50)
            .minimum("EUR", 50)
            .minimum("GBP", 30)
            .minimum("AED", 200);
    for (String code : THREE_DECIMAL) {
      currencies.step(code, 10);
    }
    return new Capabilities(
        List.of(
            Operation.CHECKOUT,
            Operation.INQUIRE,
            Operation.REFUND,
            Operation.VOID,
            Operation.CAPTURE,
            Operation.CANCEL,
            Operation.WEBHOOK,
            Operation.RETURN,
            Operation.CHARGE_SAVED_CARD),
        List.of("card", "apple_pay", "google_pay", "link"),
        true,
        true,
        true,
        currencies);
  }

  private record Line(String name, Money price, long quantity) {}

  /** Create a Checkout Session. */
  @Override
  public Checkout checkout(Ctx ctx, DriverConfig config, CheckoutRequest request) {
    String code = request.amount().currency();
    if (THREE_DECIMAL.contains(code)) {
      String country = config.get("account_country");
      if (country == null || !country.toUpperCase(Locale.ROOT).equals("AE")) {
        throw EgypayException.invalidRequest(
            "Stripe takes " + code + " only on UAE accounts (account_country=AE)");
      }
    }
    String currency = code.toLowerCase(Locale.ROOT);
    String locale = "ar".equals(request.language()) ? "ar" : "en";
    List<QueryPair> form = new ArrayList<>();
    form.add(new QueryPair("mode", "payment"));
    form.add(new QueryPair("client_reference_id", request.reference()));
    form.add(new QueryPair("metadata[egypay_reference]", request.reference()));
    form.add(new QueryPair("payment_intent_data[metadata][egypay_reference]", request.reference()));
    form.add(new QueryPair("locale", locale));
    // The lines must add up to the attempt's amount: one line for the whole amount otherwise.
    List<Item> items = request.itemsOrTotal();
    BigInteger sum = BigInteger.ZERO;
    boolean sameCurrency = true;
    for (Item item : items) {
      sum =
          sum.add(
              BigInteger.valueOf(item.unitPrice().minor())
                  .multiply(BigInteger.valueOf(item.quantity())));
      sameCurrency = sameCurrency && item.unitPrice().currency().equals(code);
    }
    List<Line> lines = new ArrayList<>();
    if (sum.equals(BigInteger.valueOf(request.amount().minor())) && sameCurrency) {
      for (Item item : items) {
        lines.add(new Line(item.name(), item.unitPrice(), item.quantity()));
      }
    } else {
      lines.add(
          new Line(request.descriptionOr("Order " + request.reference()), request.amount(), 1));
    }
    for (int i = 0; i < lines.size(); i++) {
      Line l = lines.get(i);
      String prefix = "line_items[" + i + "]";
      long wire = toWire(l.price());
      String name = truncate(l.name() == null ? "" : l.name(), 250);
      if (name.trim().isEmpty()) {
        name = request.reference();
      }
      form.add(new QueryPair(prefix + "[quantity]", Long.toString(l.quantity())));
      form.add(new QueryPair(prefix + "[price_data][currency]", currency));
      form.add(new QueryPair(prefix + "[price_data][unit_amount]", Long.toString(wire)));
      form.add(new QueryPair(prefix + "[price_data][product_data][name]", name));
    }
    for (String key : sortedKeys(request.metadata().fields())) {
      if (request.metadata().get(key) instanceof Json.Str s
          && key.getBytes(StandardCharsets.UTF_8).length <= 40
          && !key.startsWith("egypay_")) {
        form.add(new QueryPair("metadata[" + key + "]", truncate(s.value(), 500)));
      }
    }
    String mode = config.get("ui_mode");
    boolean embedded = "embedded_page".equals(mode) || "embedded".equals(mode);
    if (embedded) {
      form.add(new QueryPair("ui_mode", "embedded_page"));
      if (request.returnUrl() == null) {
        throw EgypayException.invalidRequest("an embedded Stripe Checkout needs a return URL");
      }
      form.add(new QueryPair("return_url", returnUrlWithSession(request.returnUrl())));
    } else if (request.returnUrl() != null) {
      form.add(new QueryPair("success_url", returnUrlWithSession(request.returnUrl())));
      form.add(new QueryPair("cancel_url", cancelUrl(request.returnUrl())));
    }
    long seconds = request.expiresIn() == null ? 24 * 3600 : request.expiresIn();
    seconds = Math.max(1800, Math.min(24 * 3600, seconds));
    long expires = ctx.unixNow() + seconds;
    form.add(new QueryPair("expires_at", Long.toString(expires)));
    Json providerCustomer = request.options().get("provider_customer");
    boolean save = request.optionBool("save_card");
    if (providerCustomer instanceof Json.Str pc) {
      form.add(new QueryPair("customer", pc.value()));
    } else {
      String email = request.customer().email();
      if (email != null && !email.isEmpty()) {
        form.add(new QueryPair("customer_email", email));
      }
      if (save) {
        form.add(new QueryPair("customer_creation", "always"));
      }
    }
    if (save) {
      form.add(new QueryPair("payment_intent_data[setup_future_usage]", "off_session"));
    }
    if ("manual".equals(config.get("capture"))) {
      form.add(new QueryPair("payment_intent_data[capture_method]", "manual"));
    }
    String adaptive = config.get("adaptive_pricing");
    if ("false".equals(adaptive) || "0".equals(adaptive) || "off".equals(adaptive)) {
      form.add(new QueryPair("adaptive_pricing[enabled]", "false"));
    }
    List<String> types = new ArrayList<>();
    for (Method method : request.methods()) {
      String kind = methodType(method);
      if (!types.contains(kind)) {
        types.add(kind);
      }
    }
    for (int i = 0; i < types.size(); i++) {
      form.add(new QueryPair("payment_method_types[" + i + "]", types.get(i)));
    }
    Http http = new Http(config);
    List<Header> h = withKey(config, "egypay:" + request.reference() + ":checkout");
    ProviderResponse response =
        http.ensure(
            http.postForm(ctx, base(config) + "/v1/checkout/sessions", h, form),
            StripeGateway::errorFields);
    String session = JsonText.text(response.body(), "/id");
    if (session == null) {
      throw EgypayException.decode(config.name(), "the session has no id");
    }
    Action action;
    if (embedded) {
      action =
          Action.hostedSession(
              textOr(response.body(), "/client_secret"),
              "",
              "https://js.stripe.com/v3/",
              config.get("publishable_key"));
    } else {
      String url = JsonText.text(response.body(), "/url");
      if (url == null) {
        throw EgypayException.decode(config.name(), "the session has no url");
      }
      action = Action.redirect(url);
    }
    return new Checkout(
        config.name(),
        request.reference(),
        session,
        Status.PENDING,
        action,
        request.amount(),
        http.redact(formJson(form)),
        http.redact(response.body()));
  }

  /** Read a PaymentIntent ({@code pi_…}) or a Checkout Session with its PaymentIntent expanded. */
  @Override
  public Inquiry inquire(Ctx ctx, DriverConfig config, PaymentRef payment) {
    String id = payment.requireProviderReference(config.name());
    Http http = new Http(config);
    String fallback = payment.amount().currency();
    List<Header> h = headers(config);
    if (id.startsWith("pi_")) {
      ProviderResponse response =
          http.ensure(
              http.get(
                  ctx,
                  base(config) + "/v1/payment_intents/" + id,
                  h,
                  List.of(
                      new QueryPair("expand[]", "latest_charge.balance_transaction"),
                      new QueryPair("expand[]", "payment_method"))),
              StripeGateway::errorFields);
      Json intent = response.body();
      String raw = textOr(intent, "/status");
      Inquiry inquiry = new Inquiry(intentStatus(raw, false), raw);
      inquiry.reference(JsonText.text(intent, "/metadata/egypay_reference"));
      inquiry.providerReference(id);
      readIntent(inquiry, intent, fallback);
      inquiry.raw(http.redact(intent));
      return inquiry;
    }
    ProviderResponse response =
        http.ensure(
            http.get(
                ctx,
                base(config) + "/v1/checkout/sessions/" + id,
                h,
                List.of(
                    new QueryPair("expand[]", "payment_intent"),
                    new QueryPair("expand[]", "payment_intent.latest_charge.balance_transaction"),
                    new QueryPair("expand[]", "payment_intent.payment_method"))),
            StripeGateway::errorFields);
    Json session = response.body();
    String raw = textOr(session, "/status") + ":" + textOr(session, "/payment_status");
    Inquiry inquiry = new Inquiry(sessionStatus(session), raw);
    inquiry.reference(
        JsonText.firstText(session, "/metadata/egypay_reference", "/client_reference_id"));
    inquiry.providerReference(id);
    if (field(session, "payment_intent") instanceof Json.Obj intent) {
      readIntent(inquiry, intent, fallback);
    } else if (inquiry.status() == Status.PAID) {
      inquiry.amount(moneyAt(session, "/amount_total", fallback));
    }
    inquiry.raw(http.redact(session));
    return inquiry;
  }

  /** Refund part or all of the payment's PaymentIntent. */
  @Override
  public OperationResult refund(
      Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request) {
    String intent = intentId(ctx, config, payment);
    long wire = toWire(request.amount());
    List<QueryPair> form = new ArrayList<>();
    form.add(new QueryPair("payment_intent", intent));
    form.add(new QueryPair("amount", Long.toString(wire)));
    form.add(new QueryPair("metadata[egypay_reference]", payment.reference()));
    form.add(new QueryPair("metadata[egypay_refund]", request.refundReference()));
    if (request.reason() != null) {
      switch (request.reason()) {
        case "duplicate", "fraudulent", "requested_by_customer" ->
            form.add(new QueryPair("reason", request.reason()));
        default -> {}
      }
    }
    Json body =
        post(ctx, config, "/v1/refunds", form, "egypay:" + request.refundReference() + ":refund");
    OperationStatus status =
        switch (textOr(body, "/status")) {
          case "succeeded" -> OperationStatus.SUCCEEDED;
          case "failed", "canceled" -> OperationStatus.FAILED;
          default -> OperationStatus.PENDING;
        };
    return new OperationResult(
        status, JsonText.text(body, "/id"), request.amount(), new Http(config).redact(body));
  }

  /** Cancel the payment's PaymentIntent. */
  @Override
  public OperationResult voidPayment(Ctx ctx, DriverConfig config, PaymentRef payment) {
    String intent = intentId(ctx, config, payment);
    Json body =
        post(
            ctx,
            config,
            "/v1/payment_intents/" + intent + "/cancel",
            List.of(),
            "egypay:" + payment.reference() + ":cancel");
    return new OperationResult(
        operationStatus(textOr(body, "/status")),
        JsonText.text(body, "/id"),
        payment.amount(),
        new Http(config).redact(body));
  }

  /** Capture an authorised PaymentIntent. */
  @Override
  public OperationResult capture(Ctx ctx, DriverConfig config, PaymentRef payment, Money amount) {
    String intent = intentId(ctx, config, payment);
    String w = Long.toString(toWire(amount));
    Json body =
        post(
            ctx,
            config,
            "/v1/payment_intents/" + intent + "/capture",
            List.of(new QueryPair("amount_to_capture", w)),
            "egypay:" + payment.reference() + ":capture:" + w);
    return new OperationResult(
        operationStatus(textOr(body, "/status")),
        JsonText.text(body, "/id"),
        amount,
        new Http(config).redact(body));
  }

  /** Expire an open Checkout Session (a PaymentIntent is voided). */
  @Override
  public OperationResult cancel(Ctx ctx, DriverConfig config, PaymentRef payment) {
    String id = payment.requireProviderReference(config.name());
    if (id.startsWith("pi_")) {
      return voidPayment(ctx, config, payment);
    }
    Json body =
        post(
            ctx,
            config,
            "/v1/checkout/sessions/" + id + "/expire",
            List.of(),
            "egypay:" + payment.reference() + ":cancel");
    return new OperationResult(
        textOr(body, "/status").equals("expired")
            ? OperationStatus.SUCCEEDED
            : OperationStatus.FAILED,
        JsonText.text(body, "/id"),
        payment.amount(),
        new Http(config).redact(body));
  }

  /** Charge a saved card off-session with a confirmed PaymentIntent. */
  @Override
  public Checkout chargeSaved(
      Ctx ctx, DriverConfig config, CheckoutRequest request, CardToken card) {
    if (card.providerCustomer() == null) {
      throw EgypayException.invalidRequest("a saved Stripe card needs its customer");
    }
    long wire = toWire(request.amount());
    List<QueryPair> form = new ArrayList<>();
    form.add(new QueryPair("amount", Long.toString(wire)));
    form.add(new QueryPair("currency", request.amount().currency().toLowerCase(Locale.ROOT)));
    form.add(new QueryPair("customer", card.providerCustomer()));
    form.add(new QueryPair("payment_method", card.token()));
    form.add(new QueryPair("off_session", "true"));
    form.add(new QueryPair("confirm", "true"));
    form.add(new QueryPair("metadata[egypay_reference]", request.reference()));
    form.add(new QueryPair("metadata[egypay_flow]", "off_session"));
    Http http = new Http(config);
    List<Header> h = withKey(config, "egypay:" + request.reference() + ":charge");
    ProviderResponse response =
        http.ensure(
            http.postForm(ctx, base(config) + "/v1/payment_intents", h, form),
            StripeGateway::errorFields);
    Json intent = response.body();
    String id = JsonText.text(intent, "/id");
    if (id == null) {
      throw EgypayException.decode(config.name(), "the payment intent has no id");
    }
    return new Checkout(
        config.name(),
        request.reference(),
        id,
        intentStatus(textOr(intent, "/status"), false),
        Action.awaitApproval("card", null),
        request.amount(),
        http.redact(formJson(form)),
        http.redact(response.body()));
  }

  /** Verify the {@code Stripe-Signature} header and normalise the event. */
  @Override
  public WebhookEvent parseWebhook(Ctx ctx, DriverConfig config, IncomingRequest request) {
    String secret = config.secret("webhook_secret");
    List<String> secrets = new ArrayList<>();
    for (String s : secret.split(",", -1)) {
      secrets.add(s.trim());
    }
    String header = request.header(SIGNATURE_HEADER);
    long signedAt =
        verifySignature(
            config.name(), header, request.body(), secrets, ctx.unixNow(), tolerance(config));
    Json event = request.json(config.name());
    return parseEvent(config, event, signedAt);
  }

  /** A {@code Stripe-Signature} header is present. */
  @Override
  public boolean claimsWebhook(IncomingRequest request) {
    return request.header(SIGNATURE_HEADER) != null;
  }

  @Override
  public long webhookTolerance() {
    return DEFAULT_TOLERANCE;
  }

  /** The session id from the return; unsigned: it only names the session to ask about. */
  @Override
  public ReturnOutcome verifyReturn(Ctx ctx, DriverConfig config, IncomingRequest request) {
    String id = request.fields().get(RETURN_SESSION_PARAM);
    String reference = id != null && !id.isEmpty() && !id.contains("{") ? id : null;
    return new ReturnOutcome(null, reference, false);
  }

  /** The release train of an API version ({@code 2026-12-16.endive} is {@code endive}). */
  private static String train(String version) {
    int i = version.lastIndexOf('.');
    return i >= 0 ? version.substring(i + 1) : version;
  }

  /** Normalise a verified event. */
  public static WebhookEvent parseEvent(DriverConfig config, Json event, long signedAt) {
    Json object = JsonText.pointer(event, "/data/object");
    if (textOr(event, "/object").equals("v2.core.event") || object == null) {
      throw EgypayException.config(
          config.name() + ": a thin Stripe event; the webhook endpoint must send snapshot events");
    }
    String pinned = config.getOr("api_version", API_VERSION);
    String version = JsonText.text(event, "/api_version");
    if (version != null && !train(version).equals(train(pinned))) {
      throw EgypayException.invalidRequest(
          config.name()
              + ": the webhook endpoint renders events with API version "
              + version
              + ", not the "
              + train(pinned)
              + " release train egypay pins");
    }
    String id = textOr(event, "/id");
    String kindName = textOr(event, "/type");
    String fallback = "USD";
    String kind = "payment";
    Status status;
    if (kindName.equals("checkout.session.completed")
        || kindName.equals("checkout.session.async_payment_succeeded")) {
      status = sessionStatus(object);
    } else if (kindName.equals("checkout.session.async_payment_failed")) {
      status = Status.FAILED;
    } else if (kindName.equals("checkout.session.expired")) {
      status = Status.EXPIRED;
    } else if (INTENT_EVENTS.contains(kindName)) {
      // A failed attempt inside a Checkout Session can be retried on the page; only an off-session
      // charge fails for good.
      boolean offSession = textOr(object, "/metadata/egypay_flow").equals("off_session");
      if (kindName.equals("payment_intent.payment_failed") && offSession) {
        status = Status.FAILED;
      } else {
        status = intentStatus(textOr(object, "/status"), !offSession);
      }
    } else if (kindName.equals("charge.refunded")) {
      kind = "refund";
      status = refundedStatus(object, Status.PAID);
    } else if (kindName.startsWith("refund.")) {
      kind = "refund";
      status = Status.PAID;
    } else if (kindName.startsWith("charge.dispute.")) {
      kind = "dispute";
      status = Status.PAID;
    } else {
      status = Status.PENDING;
    }
    WebhookEvent parsed = new WebhookEvent(config.name(), status, kindName, "stripe:" + id);
    if (id.isEmpty()) {
      parsed.eventKey("stripe:" + kindName + ":" + signedAt);
    }
    parsed.kind(kind);
    parsed.signedAt(signedAt);
    switch (textOr(object, "/object")) {
      case "checkout.session" -> {
        parsed.reference(
            JsonText.firstText(object, "/metadata/egypay_reference", "/client_reference_id"));
        parsed.providerReference(JsonText.text(object, "/id"));
        parsed.transactionId(intentIdOf(object));
        if (status == Status.PAID) {
          parsed.amount(moneyAt(object, "/amount_total", fallback));
        }
      }
      case "payment_intent" -> {
        parsed.reference(JsonText.text(object, "/metadata/egypay_reference"));
        parsed.transactionId(JsonText.text(object, "/id"));
        if (status == Status.PAID) {
          parsed.amount(moneyAt(object, "/amount_received", fallback));
        } else if (status == Status.AUTHORIZED) {
          parsed.amount(moneyAt(object, "/amount_capturable", fallback));
        }
      }
      case "charge" -> {
        parsed.transactionId(JsonText.text(object, "/payment_intent"));
        parsed.reference(JsonText.text(object, "/metadata/egypay_reference"));
        if (kind.equals("refund")) {
          parsed.amount(moneyAt(object, "/amount_refunded", fallback));
        }
      }
      case "refund" -> {
        parsed.transactionId(JsonText.text(object, "/payment_intent"));
        parsed.reference(JsonText.text(object, "/metadata/egypay_reference"));
      }
      case "dispute" -> {
        parsed.transactionId(JsonText.text(object, "/payment_intent"));
        parsed.dispute(
            new Dispute(
                textOr(object, "/id"),
                textOr(object, "/status"),
                JsonText.text(object, "/reason")));
        parsed.amount(moneyAt(object, "/amount", fallback));
      }
      default -> {}
    }
    parsed.raw(Redact.value(event, config.secretValues()));
    return parsed;
  }
}
