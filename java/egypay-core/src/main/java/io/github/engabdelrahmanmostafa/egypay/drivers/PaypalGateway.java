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
import io.github.engabdelrahmanmostafa.egypay.gateway.KeyStore;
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
import java.io.ByteArrayInputStream;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiFunction;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

/**
 * PayPal: Orders v2 (the PayPal wallet button flow), the capture that completes an approved order,
 * refunds, saved PayPal wallets (vault v3, opt-in) and webhooks verified locally against PayPal's
 * signing certificate.
 *
 * <p>Credentials: {@code client_id}, {@code client_secret}. Options: {@code webhook_id} (required,
 * part of every signed message), {@code base_url}, {@code verify} ({@code local}, the default, or
 * {@code postback}), {@code cert_hosts} (comma-separated hosts the signing certificate may come
 * from), {@code webhook_tolerance} (seconds, default 4 days), {@code accept_simulator} (sandbox
 * only), {@code brand_name}, {@code expires_in} (seconds before an unapproved order counts as
 * expired, default 3 hours), {@code vault}.
 *
 * <p>An approved order isn't paid until the merchant captures it: egypay captures it once.
 */
public final class PaypalGateway extends BaseGateway {
  private static final String LIVE = "https://api-m.paypal.com";
  private static final String SANDBOX = "https://api-m.sandbox.paypal.com";

  /** The signing algorithm PayPal names in {@code paypal-auth-algo}. */
  public static final String AUTH_ALGO = "SHA256withRSA";

  /** The webhook id the Webhooks Simulator signs with. */
  public static final String SIMULATOR_WEBHOOK_ID = "WEBHOOK_ID";

  /** The default transmission-time window, in seconds (4 days: deliveries are retried for 3). */
  public static final long DEFAULT_TOLERANCE = 4L * 24 * 3600;

  /** The headers a PayPal webhook carries. */
  public static final List<String> HEADERS =
      List.of(
          "paypal-transmission-id",
          "paypal-transmission-time",
          "paypal-transmission-sig",
          "paypal-cert-url",
          "paypal-auth-algo");

  /** The currencies PayPal takes (BRL, CNY and MYR only for in-country accounts). */
  public static final List<String> CURRENCIES =
      List.of(
          "AUD", "BRL", "CAD", "CNY", "CZK", "DKK", "EUR", "HKD", "HUF", "ILS", "JPY", "MYR", "MXN",
          "TWD", "NZD", "NOK", "PHP", "PLN", "GBP", "SGD", "SEK", "CHF", "THB", "USD");

  // Currencies PayPal takes without decimals.
  private static final List<String> ZERO_DIGIT = List.of("HUF", "JPY", "TWD");

  private static final BigInteger U64_LIMIT = BigInteger.ONE.shiftLeft(64);

  // Cached OAuth tokens, by base URL, client id and a hash of the secret.
  private record CachedToken(String token, long expires) {}

  private static final Map<String, CachedToken> TOKENS = new ConcurrentHashMap<>();

  public PaypalGateway() {
    super("paypal");
  }

  /** The driver constructors this class provides. */
  public static Map<String, Supplier<Gateway>> constructors() {
    return Map.of("paypal", PaypalGateway::new);
  }

  private static String base(DriverConfig config) {
    return config.baseUrl(SANDBOX, LIVE);
  }

  /**
   * A PayPal amount ({@code "20.73"}, {@code "500"} for zero-digit currencies) from egypay minor
   * units; invalid_request for a currency PayPal doesn't take, or a fraction of a zero-digit one.
   */
  public static String amountValue(Money money) {
    String code = money.currency();
    if (!CURRENCIES.contains(code)) {
      throw EgypayException.invalidRequest(
          "PayPal doesn't take "
              + code
              + "; route it with a currency PayPal takes (USD, EUR, …)");
    }
    if (ZERO_DIGIT.contains(code)) {
      long factor = BigInteger.TEN.pow(Money.exponent(code)).longValueExact();
      if (money.minor() % factor != 0) {
        throw EgypayException.invalidRequest("PayPal takes " + code + " in whole units");
      }
      return Long.toString(money.minor() / factor);
    }
    return money.decimal();
  }

  /** An egypay amount from PayPal's {@code {currency_code, value}}. */
  public static Money moneyOf(Json value) {
    String code = JsonText.text(value, "/currency_code");
    if (code == null) {
      return null;
    }
    String currency;
    try {
      currency = Money.parseCurrency(code);
    } catch (RuntimeException e) {
      return null;
    }
    String amount = JsonText.text(value, "/value");
    if (amount == null) {
      return null;
    }
    try {
      return Money.fromDecimal(amount, currency);
    } catch (RuntimeException e) {
      return null;
    }
  }

  private static Money moneyAt(Json value, String path) {
    Json found = JsonText.pointer(value, path);
    if (found == null) {
      return null;
    }
    return moneyOf(found);
  }

  /** The CRC-32 (IEEE) of the raw body, as PayPal's signed message writes it. */
  public static long crc32Of(byte[] body) {
    CRC32 crc = new CRC32();
    crc.update(body);
    return crc.getValue();
  }

  /** The message PayPal signs: {@code {transmission_id}|{transmission_time}|{webhook_id}|{crc32}}. */
  public static String signedMessage(
      String transmissionId, String transmissionTime, String webhookId, byte[] body) {
    return transmissionId + "|" + transmissionTime + "|" + webhookId + "|" + crc32Of(body);
  }

  private static boolean isAlpha(char c) {
    return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
  }

  private static boolean isDigit(char c) {
    return c >= '0' && c <= '9';
  }

  private static final Pattern HOST_CHARS = Pattern.compile("[A-Za-z0-9\\-._~!$&'()*+,;=:]*");
  private static final Pattern CERT_NAME = Pattern.compile("[A-Za-z0-9_-]+");

  /**
   * The certificate URL, rebuilt from its host and path, when it is on an allowed host and on
   * PayPal's certificate path ({@code https:} only, no port, no query); null otherwise: nothing is
   * fetched.
   */
  public static String trustedCertUrl(String raw, List<String> hosts) {
    // A query or a fragment, even empty, is refused.
    if (raw.contains("?") || raw.contains("#")) {
      return null;
    }
    String s = raw.trim();
    // Control characters make the URL invalid.
    for (int i = 0; i < s.length(); i++) {
      char ch = s.charAt(i);
      if (ch < 0x20 || ch == 0x7f) {
        return null;
      }
    }
    // The scheme: a letter, then letters, digits, `+`, `-`, `.`, up to `:`.
    int colon = s.indexOf(':');
    if (colon <= 0 || !isAlpha(s.charAt(0))) {
      return null;
    }
    for (int i = 1; i < colon; i++) {
      char c = s.charAt(i);
      if (!(isAlpha(c) || isDigit(c) || c == '+' || c == '-' || c == '.')) {
        return null;
      }
    }
    if (!s.substring(0, colon).toLowerCase(Locale.ROOT).equals("https")) {
      return null;
    }
    String rest = s.substring(colon + 1);
    // Without `//` there is no host (or the URL is opaque).
    if (!rest.startsWith("//")) {
      return null;
    }
    String afterSlashes = rest.substring(2);
    int slash = afterSlashes.indexOf('/');
    String authority = slash == -1 ? afterSlashes : afterSlashes.substring(0, slash);
    String path = slash == -1 ? "" : afterSlashes.substring(slash);
    if (authority.contains("@")) {
      return null;
    }
    String hostname;
    String port = "";
    if (authority.startsWith("[")) {
      int close = authority.indexOf(']');
      if (close == -1) {
        return null;
      }
      hostname = authority.substring(1, close);
      String after = authority.substring(close + 1);
      if (!after.isEmpty()) {
        if (!after.startsWith(":")) {
          return null;
        }
        port = after.substring(1);
      }
    } else {
      int last = authority.lastIndexOf(':');
      if (last == -1) {
        hostname = authority;
      } else {
        hostname = authority.substring(0, last);
        port = authority.substring(last + 1);
      }
      // Escapes and characters a host can't hold make the URL invalid.
      if (!HOST_CHARS.matcher(hostname).matches()) {
        return null;
      }
    }
    if (!port.matches("[0-9]*")) {
      return null;
    }
    // The default port is no port.
    if (!port.isEmpty() && !port.equals("443")) {
      return null;
    }
    String host = hostname.toLowerCase(Locale.ROOT);
    if (host.isEmpty()) {
      return null;
    }
    boolean allowed = false;
    for (String h : hosts) {
      if (h.toLowerCase(Locale.ROOT).equals(host)) {
        allowed = true;
      }
    }
    if (!allowed) {
      return null;
    }
    String prefix = "/v1/notifications/certs/CERT-";
    if (!path.startsWith(prefix)) {
      return null;
    }
    String name = path.substring(prefix.length());
    if (name.isEmpty() || !CERT_NAME.matcher(name).matches()) {
      return null;
    }
    return "https://" + host + path;
  }

  private static List<String> certHosts(DriverConfig config) {
    String list = config.get("cert_hosts");
    if (list != null) {
      List<String> out = new ArrayList<>();
      for (String h : list.split(",", -1)) {
        String t = h.trim().toLowerCase(Locale.ROOT);
        if (!t.isEmpty()) {
          out.add(t);
        }
      }
      return out;
    }
    return config.mode() == Mode.LIVE
        ? List.of("api.paypal.com")
        : List.of("api.sandbox.paypal.com");
  }

  private static final Pattern BASE64 =
      Pattern.compile("[A-Za-z0-9+/]*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?");

  /** Standard base64 (padded); {@code \r} and {@code \n} are ignored. Null when malformed. */
  private static byte[] decodeBase64(String value) {
    String s = value.replace("\r", "").replace("\n", "");
    if (s.length() % 4 != 0 || !BASE64.matcher(s).matches()) {
      return null;
    }
    try {
      return Base64.getDecoder().decode(s);
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  /** The certificate of PEM or DER bytes, when it holds an RSA key. */
  private static X509Certificate rsaCertificate(byte[] certificate) {
    byte[] der = certificate;
    String textForm = new String(certificate, StandardCharsets.ISO_8859_1);
    if (textForm.startsWith("-----BEGIN")) {
      StringBuilder body = new StringBuilder();
      boolean started = false;
      for (String line : textForm.split("\n", -1)) {
        if (line.endsWith("\r")) {
          line = line.substring(0, line.length() - 1);
        }
        if (!started) {
          started = line.startsWith("-----BEGIN CERTIFICATE");
          continue;
        }
        if (line.startsWith("-----END")) {
          break;
        }
        body.append(line);
      }
      byte[] decoded = decodeBase64(body.toString().trim());
      if (decoded == null) {
        return null;
      }
      der = decoded;
    }
    X509Certificate cert;
    try {
      cert =
          (X509Certificate)
              CertificateFactory.getInstance("X.509")
                  .generateCertificate(new ByteArrayInputStream(der));
    } catch (Exception e) {
      return null;
    }
    if (!(cert.getPublicKey() instanceof RSAPublicKey)) {
      return null;
    }
    return cert;
  }

  /**
   * Verifies signature (base64) over message with the certificate's RSA key (PKCS#1 v1.5, SHA-256,
   * a 2048 to 8192-bit key).
   */
  public static boolean verifyRsa(byte[] certificate, byte[] message, String signature) {
    X509Certificate cert = rsaCertificate(certificate);
    if (cert == null) {
      return false;
    }
    PublicKey key = cert.getPublicKey();
    int bits = ((RSAPublicKey) key).getModulus().bitLength();
    if (bits < 2048 || bits > 8192) {
      return false;
    }
    byte[] decoded = decodeBase64(signature.trim());
    if (decoded == null || decoded.length != (bits + 7) / 8) {
      return false;
    }
    try {
      Signature verifier = Signature.getInstance("SHA256withRSA");
      verifier.initVerify(key);
      verifier.update(message);
      return verifier.verify(decoded);
    } catch (Exception e) {
      return false;
    }
  }

  /** The parts of a PayPal webhook signature, from its headers. */
  public record Transmission(
      String id, String time, String signature, String certUrl, String algorithm) {}

  /** Reads the headers of request; missing_signature when one is missing or empty. */
  public static Transmission transmissionFromRequest(String driver, IncomingRequest request) {
    List<String> values = new ArrayList<>();
    for (String name : HEADERS) {
      String v = request.header(name);
      if (v == null || v.trim().isEmpty()) {
        throw EgypayException.missingSignature(driver);
      }
      values.add(v.trim());
    }
    return new Transmission(
        values.get(0), values.get(1), values.get(2), values.get(3), values.get(4));
  }

  private static long daysFromCivil(long y, long m, long d) {
    y -= m <= 2 ? 1 : 0;
    long era = Math.floorDiv(y, 400);
    long yoe = y - era * 400;
    long doy = (153 * (m + (m > 2 ? -3 : 9)) + 2) / 5 + d - 1;
    long doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    return era * 146097 + doe - 719468;
  }

  private static int daysIn(int month, int year) {
    if (month == 2) {
      return (year % 4 == 0 && year % 100 != 0) || year % 400 == 0 ? 29 : 28;
    }
    return month == 4 || month == 6 || month == 9 || month == 11 ? 30 : 31;
  }

  private static final Pattern RFC3339 =
      Pattern.compile(
          "(\\d{4})-(\\d{2})-(\\d{2})T(\\d{1,2}):(\\d{2}):(\\d{2})(?:[.,]\\d+)?(Z|[+-]\\d{2}:\\d{2})");

  /** An RFC 3339 time in Unix seconds; null when it isn't one. */
  public static Long parseTime(String value) {
    Matcher m = RFC3339.matcher(value);
    if (!m.matches()) {
      return null;
    }
    int year = Integer.parseInt(m.group(1));
    int month = Integer.parseInt(m.group(2));
    int day = Integer.parseInt(m.group(3));
    int hour = Integer.parseInt(m.group(4));
    int minute = Integer.parseInt(m.group(5));
    int second = Integer.parseInt(m.group(6));
    if (month < 1 || month > 12 || day < 1 || day > daysIn(month, year)) {
      return null;
    }
    if (hour >= 24 || minute >= 60 || second >= 60) {
      return null;
    }
    long offset = 0;
    String zone = m.group(7);
    if (!zone.equals("Z")) {
      int zh = Integer.parseInt(zone.substring(1, 3));
      int zm = Integer.parseInt(zone.substring(4, 6));
      if (zh > 24 || zm > 60) {
        return null;
      }
      offset = (zh * 3600L + zm * 60L) * (zone.charAt(0) == '-' ? -1 : 1);
    }
    return daysFromCivil(year, month, day) * 86400
        + hour * 3600L
        + minute * 60L
        + second
        - offset;
  }

  /**
   * Checks a delivery's headers, fetches the certificate through keys (only from an allowed URL) and
   * verifies the signature over the raw body at now (Unix seconds): missing_signature,
   * invalid_signature, stale_callback, and the key store's error when the certificate can't be
   * fetched.
   */
  public static void verifyTransmission(
      Ctx ctx, DriverConfig config, IncomingRequest request, KeyStore keys, long now) {
    String driver = config.name();
    Transmission transmission = transmissionFromRequest(driver, request);
    if (!transmission.algorithm().equals(AUTH_ALGO)) {
      throw EgypayException.invalidSignature(driver);
    }
    String webhookId = config.get("webhook_id");
    if (webhookId == null) {
      throw EgypayException.notConfigured(driver, "webhook_id");
    }
    BigInteger window = BigInteger.valueOf(DEFAULT_TOLERANCE);
    String tolerance = config.get("webhook_tolerance");
    if (tolerance != null && tolerance.matches("[0-9]+")) {
      BigInteger t = new BigInteger(tolerance);
      if (t.compareTo(U64_LIMIT) < 0) {
        window = t;
      }
    }
    Long sent = parseTime(transmission.time());
    if (sent == null) {
      throw EgypayException.invalidSignature(driver);
    }
    BigInteger diff = BigInteger.valueOf(now).subtract(BigInteger.valueOf(sent)).abs();
    if (window.signum() > 0 && diff.compareTo(window) > 0) {
      throw EgypayException.staleCallback(config.driver());
    }
    if ("postback".equals(config.get("verify"))) {
      postback(ctx, config, request, transmission, webhookId);
      return;
    }
    String certUrl = trustedCertUrl(transmission.certUrl(), certHosts(config));
    if (certUrl == null) {
      throw EgypayException.invalidSignature(driver);
    }
    byte[] certificate = keys.fetch(ctx, driver, certUrl);
    List<String> ids = new ArrayList<>();
    ids.add(webhookId);
    if (config.mode() == Mode.SANDBOX) {
      String v = config.get("accept_simulator");
      if ("true".equals(v) || "1".equals(v)) {
        ids.add(SIMULATOR_WEBHOOK_ID);
      }
    }
    for (String id : ids) {
      String message = signedMessage(transmission.id(), transmission.time(), id, request.body());
      if (verifyRsa(
          certificate, message.getBytes(StandardCharsets.UTF_8), transmission.signature())) {
        return;
      }
    }
    throw EgypayException.invalidSignature(driver);
  }

  /** Asks PayPal's verify API, with the raw body spliced in as it was received. */
  private static void postback(
      Ctx ctx, DriverConfig config, IncomingRequest request, Transmission t, String webhookId) {
    String source;
    try {
      source =
          StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(request.body()))
              .toString();
    } catch (CharacterCodingException e) {
      throw EgypayException.invalidSignature(config.name());
    }
    if (JsonCodec.tryDecode(source).isEmpty()) {
      throw EgypayException.invalidSignature(config.name());
    }
    String body =
        "{\"auth_algo\":"
            + JsonCodec.quote(t.algorithm())
            + ",\"cert_url\":"
            + JsonCodec.quote(t.certUrl())
            + ",\"transmission_id\":"
            + JsonCodec.quote(t.id())
            + ",\"transmission_sig\":"
            + JsonCodec.quote(t.signature())
            + ",\"transmission_time\":"
            + JsonCodec.quote(t.time())
            + ",\"webhook_id\":"
            + JsonCodec.quote(webhookId)
            + ",\"webhook_event\":"
            + source
            + "}";
    ProviderResponse response =
        call(
            ctx,
            config,
            (http, token) ->
                http.postRawJson(
                    ctx,
                    base(config) + "/v1/notifications/verify-webhook-signature",
                    List.of(new Header("Authorization", "Bearer " + token)),
                    body,
                    true));
    if ("SUCCESS".equals(JsonText.text(response.body(), "/verification_status"))) {
      return;
    }
    throw EgypayException.invalidSignature(config.name());
  }

  private static String[] errorFields(Json body) {
    String code = JsonText.firstText(body, "/details/0/issue", "/name", "/error");
    String message =
        JsonText.firstText(body, "/details/0/description", "/message", "/error_description");
    return new String[] {code == null ? "" : code, message == null ? "" : message};
  }

  /** The issue code of a PayPal error response. */
  private static String issue(ProviderResponse response) {
    String code = JsonText.firstText(response.body(), "/details/0/issue", "/name");
    return code == null ? "" : code;
  }

  private static String textOr(Json value, String path) {
    String t = JsonText.text(value, path);
    return t == null ? "" : t;
  }

  private static List<Json> links(Json value) {
    if (value instanceof Json.Obj o && o.get("links") instanceof Json.Arr a) {
      return a.items();
    }
    return List.of();
  }

  private static String payerAction(Json order) {
    for (Json link : links(order)) {
      String rel = textOr(link, "/rel");
      if (rel.equals("payer-action") || rel.equals("approve")) {
        return JsonText.text(link, "/href");
      }
    }
    return null;
  }

  /** The status of an order (with its first capture, when there is one). */
  public static Status orderStatus(Json order) {
    Json capture = JsonText.pointer(order, "/purchase_units/0/payments/captures/0");
    if (capture != null) {
      return captureStatus(textOr(capture, "/status"));
    }
    if (textOr(order, "/status").equals("VOIDED")) {
      return Status.CANCELLED;
    }
    return Status.PENDING;
  }

  /** The status of a capture. */
  public static Status captureStatus(String status) {
    return switch (status) {
      case "COMPLETED" -> Status.PAID;
      case "DECLINED", "FAILED" -> Status.FAILED;
      case "PARTIALLY_REFUNDED" -> Status.PARTIALLY_REFUNDED;
      case "REFUNDED" -> Status.REFUNDED;
      default -> Status.PENDING;
    };
  }

  /** An int64 option, when it is one. */
  private static Long intOption(DriverConfig config, String key) {
    String v = config.get(key);
    if (v == null || !v.matches("[+-]?[0-9]+")) {
      return null;
    }
    try {
      return Long.parseLong(v.startsWith("+") ? v.substring(1) : v);
    } catch (NumberFormatException e) {
      return null;
    }
  }

  /** An inquiry from an order. */
  private static Inquiry readOrder(Ctx ctx, DriverConfig config, Json order, PaymentRef payment) {
    String statusName = textOr(order, "/status");
    Json capture = JsonText.pointer(order, "/purchase_units/0/payments/captures/0");
    boolean hasCapture = capture != null;
    Status status = orderStatus(order);
    String raw = statusName;
    if (hasCapture) {
      raw = statusName + ":" + textOr(capture, "/status");
      String reason = JsonText.text(capture, "/status_details/reason");
      if (reason != null) {
        raw += ":" + reason;
      }
    }
    // An order nobody approved in time is expired.
    if (!hasCapture
        && (statusName.equals("CREATED")
            || statusName.equals("PAYER_ACTION_REQUIRED")
            || statusName.equals("SAVED"))) {
      String created = JsonText.text(order, "/create_time");
      if (created != null) {
        Long t = parseTime(created);
        if (t != null) {
          Long option = intOption(config, "expires_in");
          long limit = option == null ? 3 * 3600 : option;
          if (ctx.unixNow() - t > limit) {
            status = Status.EXPIRED;
          }
        }
      }
    }
    Inquiry inquiry = new Inquiry(status, raw);
    String customId = JsonText.text(order, "/purchase_units/0/custom_id");
    inquiry.reference(customId != null ? customId : payment.reference());
    inquiry.providerReference(JsonText.text(order, "/id"));
    inquiry.method(Method.simple("paypal"));
    if (statusName.equals("APPROVED") && !hasCapture) {
      inquiry.completion("capture");
    }
    if (hasCapture) {
      inquiry.transactionId(JsonText.text(capture, "/id"));
      if (status == Status.PAID
          || status == Status.PARTIALLY_REFUNDED
          || status == Status.REFUNDED) {
        inquiry.amount(moneyAt(capture, "/amount"));
        inquiry.settled(moneyAt(capture, "/seller_receivable_breakdown/net_amount"));
      }
      if (status == Status.PARTIALLY_REFUNDED || status == Status.REFUNDED) {
        long refunded = 0;
        if (JsonText.pointer(order, "/purchase_units/0/payments/refunds") instanceof Json.Arr list) {
          for (Json r : list) {
            if (!textOr(r, "/status").equals("COMPLETED")) {
              continue;
            }
            Money m = moneyAt(r, "/amount");
            if (m != null) {
              refunded += m.minor();
            }
          }
        }
        if (inquiry.amount() != null && refunded > 0) {
          inquiry.refunded(new Money(refunded, inquiry.amount().currency()));
        }
      }
    }
    inquiry.payerCountry(
        JsonText.firstText(
            order, "/payer/address/country_code", "/payment_source/paypal/address/country_code"));
    Json vault = JsonText.pointer(order, "/payment_source/paypal/attributes/vault");
    if (vault != null && textOr(vault, "/status").equals("VAULTED")) {
      String id = JsonText.text(vault, "/id");
      if (id != null) {
        inquiry.card(
            new CardToken(id).kind("paypal").providerCustomer(JsonText.text(vault, "/customer/id")));
      }
    }
    inquiry.raw(new Http(config).redact(order));
    return inquiry;
  }

  /** A bearer token, from the cache unless fresh. */
  private static String token(Ctx ctx, DriverConfig config, boolean fresh) {
    String clientId = config.secret("client_id");
    String secret = config.secret("client_secret");
    // Client ids aren't secret: the cache is keyed by the secret too.
    String key = base(config) + "|" + clientId + "|" + Signatures.sha256Hex(secret);
    long now = ctx.unixNow();
    if (!fresh) {
      CachedToken cached = TOKENS.get(key);
      if (cached != null && cached.expires() > now) {
        return cached.token();
      }
    }
    String basic =
        Base64.getEncoder()
            .encodeToString((clientId + ":" + secret).getBytes(StandardCharsets.UTF_8));
    Http http = new Http(config);
    ProviderResponse response =
        http.postForm(
            ctx,
            base(config) + "/v1/oauth2/token",
            List.of(new Header("Authorization", "Basic " + basic)),
            List.of(new QueryPair("grant_type", "client_credentials")));
    if (response.status() == 401) {
      throw EgypayException.notConfigured(
          config.name(), "valid client_id/client_secret (PayPal refused them)");
    }
    response = http.ensure(response, PaypalGateway::errorFields);
    String access = JsonText.text(response.body(), "/access_token");
    if (access == null) {
      throw EgypayException.decode(config.name(), "no access token");
    }
    long lifetime = 3600;
    if (JsonText.pointer(response.body(), "/expires_in") instanceof Json.Num n
        && n.text().matches("[+-]?[0-9]+")) {
      Long v = n.asLong().orElse(null);
      if (v != null) {
        lifetime = v;
      }
    }
    TOKENS.put(key, new CachedToken(access, now + Math.max(lifetime - 300, 60)));
    return access;
  }

  /** Sends a request with a bearer token; a 401 refreshes the token and retries once. */
  private static ProviderResponse call(
      Ctx ctx, DriverConfig config, BiFunction<Http, String, ProviderResponse> send) {
    String t = token(ctx, config, false);
    ProviderResponse response = send.apply(new Http(config), t);
    if (response.status() != 401) {
      return response;
    }
    t = token(ctx, config, true);
    return send.apply(new Http(config), t);
  }

  private static Json getOrder(Ctx ctx, DriverConfig config, String id) {
    String url = base(config) + "/v2/checkout/orders/" + id;
    ProviderResponse response =
        call(
            ctx,
            config,
            (http, t) -> http.get(ctx, url, List.of(new Header("Authorization", "Bearer " + t))));
    return new Http(config).ensure(response, PaypalGateway::errorFields).body();
  }

  private static ProviderResponse post(
      Ctx ctx, DriverConfig config, String path, Json body, String requestId) {
    String url = base(config) + path;
    return call(
        ctx,
        config,
        (http, t) ->
            http.postJson(
                ctx,
                url,
                List.of(
                    new Header("Authorization", "Bearer " + t),
                    new Header("PayPal-Request-Id", requestId),
                    new Header("Prefer", "return=representation")),
                body));
  }

  private static String truncate(String s, int n) {
    if (s.codePointCount(0, s.length()) <= n) {
      return s;
    }
    return s.substring(0, s.offsetByCodePoints(0, n));
  }

  private static Json.Obj orderBody(DriverConfig config, CheckoutRequest request) {
    String value = amountValue(request.amount());
    Json.Obj unit =
        Json.obj(
            "reference_id", "default",
            "custom_id", request.reference(),
            "invoice_id", request.reference(),
            "amount", Json.obj("currency_code", request.amount().currency(), "value", value));
    if (request.description() != null) {
      unit.put("description", truncate(request.description(), 127));
    }
    Json.Obj experience =
        Json.obj(
            "user_action", "PAY_NOW",
            "shipping_preference", "NO_SHIPPING",
            "locale", "ar".equals(request.language()) ? "ar-EG" : "en-US");
    if (request.returnUrl() != null) {
      String u = request.returnUrl();
      String separator = u.contains("?") ? "&" : "?";
      experience.put("return_url", u);
      experience.put("cancel_url", u + separator + "cancelled=1");
    }
    String brand = config.get("brand_name");
    if (brand != null) {
      experience.put("brand_name", truncate(brand, 127));
    }
    Json.Obj paypal = Json.obj("experience_context", experience);
    String vault = config.get("vault");
    if (request.optionBool("save_card") && ("true".equals(vault) || "1".equals(vault))) {
      Json.Obj attributes =
          Json.obj(
              "vault",
              Json.obj(
                  "store_in_vault", "ON_SUCCESS",
                  "usage_type", "MERCHANT",
                  "customer_type", "CONSUMER",
                  "permit_multiple_payment_tokens", false));
      if (request.options().get("provider_customer") instanceof Json.Str customer) {
        attributes.put("customer", Json.obj("id", customer.value()));
      }
      paypal.put("attributes", attributes);
    }
    return Json.obj(
        "intent", "CAPTURE",
        "purchase_units", Json.arr(unit),
        "payment_source", Json.obj("paypal", paypal));
  }

  /** The capture id in a refund's {@code up} link. */
  private static String captureOfRefund(Json resource) {
    for (Json link : links(resource)) {
      if (!textOr(link, "/rel").equals("up")) {
        continue;
      }
      String href = JsonText.text(link, "/href");
      if (href == null) {
        continue;
      }
      int i = href.indexOf("/captures/");
      if (i >= 0) {
        String rest = href.substring(i + "/captures/".length());
        int next = rest.indexOf("/captures/");
        if (next >= 0) {
          rest = rest.substring(0, next);
        }
        return rest.replaceAll("/+$", "");
      }
    }
    return null;
  }

  /** Normalises a verified event. */
  public static WebhookEvent parseEvent(DriverConfig config, Json event) {
    String id = textOr(event, "/id");
    String kindName = textOr(event, "/event_type");
    Json resource = JsonText.pointer(event, "/resource");
    String kind = "payment";
    Status status = Status.PENDING;
    if (kindName.equals("PAYMENT.CAPTURE.COMPLETED")) {
      status = Status.PAID;
    } else if (kindName.equals("PAYMENT.CAPTURE.DECLINED")
        || kindName.equals("PAYMENT.CAPTURE.DENIED")) {
      status = Status.FAILED;
    } else if (kindName.equals("PAYMENT.CAPTURE.REFUNDED")) {
      kind = "refund";
      status = Status.PARTIALLY_REFUNDED;
    } else if (kindName.equals("PAYMENT.REFUND.PENDING")
        || kindName.equals("PAYMENT.REFUND.FAILED")) {
      kind = "refund";
      status = Status.PAID;
    } else if (kindName.equals("PAYMENT.CAPTURE.REVERSED")
        || kindName.startsWith("CUSTOMER.DISPUTE.")) {
      kind = "dispute";
      status = Status.PAID;
    }
    // CHECKOUT.ORDER.APPROVED (a completion), PAYMENT.CAPTURE.PENDING and the rest are pending.
    WebhookEvent parsed = new WebhookEvent(config.name(), status, kindName, "paypal:" + id);
    parsed.kind(kind);
    if (kindName.equals("CHECKOUT.ORDER.APPROVED")) {
      parsed.providerReference(JsonText.text(resource, "/id"));
      parsed.reference(JsonText.text(resource, "/purchase_units/0/custom_id"));
      parsed.completion("capture");
      parsed.payerCountry(JsonText.text(resource, "/payer/address/country_code"));
    } else if (kindName.equals("PAYMENT.CAPTURE.REVERSED")) {
      // A reversal's resource is a refund (PayPal took the money back), like a refund's.
      parsed.transactionId(captureOfRefund(resource));
      parsed.reference(JsonText.text(resource, "/custom_id"));
      parsed.dispute(
          new Dispute(
              textOr(resource, "/id"),
              "reversed",
              JsonText.firstText(resource, "/status_details/reason", "/note_to_payer")));
      parsed.amount(moneyAt(resource, "/amount"));
    } else if (kindName.startsWith("CUSTOMER.DISPUTE.")) {
      parsed.transactionId(
          JsonText.text(resource, "/disputed_transactions/0/seller_transaction_id"));
      parsed.dispute(
          new Dispute(
              textOr(resource, "/dispute_id"),
              textOr(resource, "/status"),
              JsonText.text(resource, "/reason")));
    } else if (kind.equals("refund")) {
      parsed.transactionId(captureOfRefund(resource));
      parsed.reference(JsonText.text(resource, "/custom_id"));
      parsed.amount(moneyAt(resource, "/amount"));
    } else if (kindName.startsWith("PAYMENT.CAPTURE.")) {
      parsed.transactionId(JsonText.text(resource, "/id"));
      parsed.providerReference(
          JsonText.text(resource, "/supplementary_data/related_ids/order_id"));
      parsed.reference(JsonText.text(resource, "/custom_id"));
      if (status == Status.PAID) {
        parsed.amount(moneyAt(resource, "/amount"));
      }
    }
    parsed.method(Method.simple("paypal"));
    parsed.raw(Redact.value(event, config.secretValues()));
    return parsed;
  }

  @Override
  public ConfigKeys configKeys() {
    return new ConfigKeys(
        List.of("client_id", "client_secret"),
        List.of(
            "webhook_id",
            "base_url",
            "verify",
            "cert_hosts",
            "webhook_tolerance",
            "accept_simulator",
            "brand_name",
            "expires_in",
            "vault",
            "account_country"),
        List.of("client_id", "client_secret", "webhook_id"));
  }

  @Override
  public Capabilities capabilities() {
    CurrencyFacts facts =
        CurrencyFacts.of(CURRENCIES.toArray(new String[0])).step("HUF", 100).step("TWD", 100);
    return new Capabilities(
        List.of(
            Operation.CHECKOUT,
            Operation.INQUIRE,
            Operation.REFUND,
            Operation.COMPLETE,
            Operation.WEBHOOK,
            Operation.RETURN,
            Operation.CHARGE_SAVED_CARD),
        List.of("paypal"),
        true,
        true,
        true,
        facts);
  }

  /** Creates an order and returns its approval link. */
  @Override
  public Checkout checkout(Ctx ctx, DriverConfig config, CheckoutRequest request) {
    Json.Obj body = orderBody(config, request);
    Http http = new Http(config);
    ProviderResponse response =
        post(ctx, config, "/v2/checkout/orders", body, "egypay:" + request.reference() + ":create");
    if (issue(response).equals("DUPLICATE_INVOICE_ID")) {
      // An order for this reference may already exist: in doubt, never fail over.
      throw EgypayException.provider(
          config.name(),
          409,
          "DUPLICATE_INVOICE_ID",
          "PayPal already has an order for this reference");
    }
    response = http.ensure(response, PaypalGateway::errorFields);
    Json order = response.body();
    String id = JsonText.text(order, "/id");
    if (id == null) {
      throw EgypayException.decode(config.name(), "no order id");
    }
    String url = payerAction(order);
    if (url == null) {
      throw EgypayException.decode(config.name(), "no payer-action link");
    }
    return new Checkout(
        config.name(),
        request.reference(),
        id,
        Status.PENDING,
        Action.redirect(url),
        request.amount(),
        http.redact(body),
        http.redact(order));
  }

  /** Reads the order. */
  @Override
  public Inquiry inquire(Ctx ctx, DriverConfig config, PaymentRef payment) {
    String id = payment.requireProviderReference(config.name());
    Json order = getOrder(ctx, config, id);
    return readOrder(ctx, config, order, payment);
  }

  /** Captures the approved order (idempotent through its request id). */
  @Override
  public Inquiry complete(Ctx ctx, DriverConfig config, PaymentRef payment) {
    String id = payment.requireProviderReference(config.name());
    ProviderResponse response =
        post(
            ctx,
            config,
            "/v2/checkout/orders/" + id + "/capture",
            new Json.Obj(),
            "egypay:" + payment.reference() + ":complete");
    if (response.successful()) {
      return readOrder(ctx, config, response.body(), payment);
    }
    String code = issue(response);
    switch (code) {
      // Already captured (by an earlier call), or not approved yet: what the order says.
      case "ORDER_ALREADY_CAPTURED", "ORDER_NOT_APPROVED", "PAYER_ACTION_REQUIRED",
          "INSTRUMENT_DECLINED":
        return inquire(ctx, config, payment);
      case "TRANSACTION_REFUSED", "MAX_NUMBER_OF_PAYMENT_ATTEMPTS_EXCEEDED":
        {
          Inquiry inquiry = new Inquiry(Status.FAILED, code);
          inquiry.providerReference(id);
          inquiry.raw(new Http(config).redact(response.body()));
          return inquiry;
        }
      // Another request is completing it: in doubt, retried with the same request id.
      case "PREVIOUS_REQUEST_IN_PROGRESS", "ORDER_COMPLETION_IN_PROGRESS", "RESOURCE_CONFLICT":
        throw EgypayException.provider(
            config.name(), 409, code, "PayPal is still completing this order");
      default:
        throw new Http(config).providerError(response, PaypalGateway::errorFields);
    }
  }

  /** Refunds part or all of the order's capture. */
  @Override
  public OperationResult refund(
      Ctx ctx, DriverConfig config, PaymentRef payment, RefundRequest request) {
    String capture;
    if (payment.transactionId() != null && !payment.transactionId().isEmpty()) {
      capture = payment.transactionId();
    } else {
      Inquiry inquiry = inquire(ctx, config, payment);
      if (inquiry.transactionId() == null) {
        throw EgypayException.invalidState(payment.reference(), "not captured", "refunded");
      }
      capture = inquiry.transactionId();
    }
    String value = amountValue(request.amount());
    Json.Obj body =
        Json.obj(
            "amount", Json.obj("currency_code", request.amount().currency(), "value", value),
            "invoice_id", request.refundReference());
    if (request.reason() != null) {
      body.put("note_to_payer", truncate(request.reason(), 255));
    }
    Http http = new Http(config);
    ProviderResponse response =
        post(
            ctx,
            config,
            "/v2/payments/captures/" + capture + "/refund",
            body,
            "egypay:" + request.refundReference() + ":refund");
    response = http.ensure(response, PaypalGateway::errorFields);
    OperationStatus status =
        switch (textOr(response.body(), "/status")) {
          case "COMPLETED" -> OperationStatus.SUCCEEDED;
          case "FAILED", "CANCELLED" -> OperationStatus.FAILED;
          default -> OperationStatus.PENDING;
        };
    return new OperationResult(
        status,
        JsonText.text(response.body(), "/id"),
        request.amount(),
        http.redact(response.body()));
  }

  /** Charges a vaulted PayPal wallet with a new order. */
  @Override
  public Checkout chargeSaved(
      Ctx ctx, DriverConfig config, CheckoutRequest request, CardToken card) {
    String value = amountValue(request.amount());
    Json.Obj body =
        Json.obj(
            "intent", "CAPTURE",
            "purchase_units",
                Json.arr(
                    Json.obj(
                        "reference_id", "default",
                        "custom_id", request.reference(),
                        "invoice_id", request.reference(),
                        "amount",
                            Json.obj(
                                "currency_code", request.amount().currency(), "value", value))),
            "payment_source", Json.obj("paypal", Json.obj("vault_id", card.token())));
    Http http = new Http(config);
    ProviderResponse response =
        post(ctx, config, "/v2/checkout/orders", body, "egypay:" + request.reference() + ":create");
    response = http.ensure(response, PaypalGateway::errorFields);
    Json order = response.body();
    String id = JsonText.text(order, "/id");
    if (id == null) {
      throw EgypayException.decode(config.name(), "no order id");
    }
    return new Checkout(
        config.name(),
        request.reference(),
        id,
        orderStatus(order),
        Action.awaitApproval("paypal", null),
        request.amount(),
        http.redact(body),
        http.redact(order));
  }

  /** Refuses: verification needs the signing certificate, so only verifyWebhook verifies. */
  @Override
  public WebhookEvent parseWebhook(Ctx ctx, DriverConfig config, IncomingRequest request) {
    throw EgypayException.config(config.name() + ": PayPal webhooks are verified asynchronously");
  }

  /** Verifies a delivery against PayPal's signing certificate and normalises it. */
  @Override
  public WebhookEvent verifyWebhook(
      Ctx ctx, DriverConfig config, IncomingRequest request, KeyStore keys) {
    verifyTransmission(ctx, config, request, keys, ctx.unixNow());
    Json event = request.json(config.name());
    WebhookEvent parsed = parseEvent(config, event);
    String v = request.header(HEADERS.get(1));
    if (v != null) {
      Long t = parseTime(v.trim());
      if (t != null) {
        parsed.signedAt(t);
      }
    }
    return parsed;
  }

  /** Every PayPal transmission header is present. */
  @Override
  public boolean claimsWebhook(IncomingRequest request) {
    for (String name : HEADERS) {
      if (request.header(name) == null) {
        return false;
      }
    }
    return true;
  }

  @Override
  public long webhookTolerance() {
    return DEFAULT_TOLERANCE;
  }

  /** Reads the order id: PayPal returns {@code ?token=<order id>&PayerID=…}, unsigned. */
  @Override
  public ReturnOutcome verifyReturn(Ctx ctx, DriverConfig config, IncomingRequest request) {
    String id = request.fields().get("token");
    return new ReturnOutcome(null, id != null && !id.isEmpty() ? id : null, false);
  }
}
