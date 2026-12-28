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
import io.github.engabdelrahmanmostafa.egypay.gateway.Http;
import io.github.engabdelrahmanmostafa.egypay.gateway.IncomingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Inquiry;
import io.github.engabdelrahmanmostafa.egypay.gateway.Method;
import io.github.engabdelrahmanmostafa.egypay.gateway.Mode;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.gateway.Operation;
import io.github.engabdelrahmanmostafa.egypay.gateway.PaymentRef;
import io.github.engabdelrahmanmostafa.egypay.gateway.ProviderResponse;
import io.github.engabdelrahmanmostafa.egypay.gateway.Redact;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.gateway.WebhookAck;
import io.github.engabdelrahmanmostafa.egypay.gateway.WebhookEvent;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonText;
import io.github.engabdelrahmanmostafa.egypay.signature.Signatures;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * PaySky OMNI: the PayForm Plus lightbox (there is no server-side create call), signed server
 * notifications and the FilterTransactions data service.
 *
 * <p>Credentials: {@code secret_key} (hex). Options: {@code merchant_id}, {@code terminal_id},
 * {@code script_url}, {@code inquiry_url}. The notification signature does not cover the outcome,
 * so the webhook pipeline confirms with an inquiry. PaySky has no public refund or void API.
 */
public final class PayskyGateway extends BaseGateway {
  /** The fields a server notification's {@code SecureHash} covers. */
  public static final List<String> NOTIFICATION_FIELDS =
      List.of("Amount", "Currency", "DateTimeLocalTrxn", "MerchantId", "TerminalId");

  public PayskyGateway() {
    super("paysky");
  }

  public static Map<String, Supplier<Gateway>> constructors() {
    return Map.of("paysky", PayskyGateway::new);
  }

  /**
   * {@code UPPER(hex(HMAC_SHA256(hex_decode(secret), "k1=v1&k2=v2…")))} with the fields sorted by
   * name. A secret that isn't hex is a config error.
   */
  public static String secureHash(String secretHex, Map<String, String> fields) {
    String trimmed = secretHex.trim();
    if (trimmed.length() % 2 != 0 || !trimmed.matches("[0-9a-fA-F]*")) {
      throw EgypayException.config("the PaySky secret_key must be hex");
    }
    byte[] key = HexFormat.of().parseHex(trimmed);
    StringBuilder message = new StringBuilder();
    for (String name : sortedKeys(fields)) {
      if (!message.isEmpty()) {
        message.append('&');
      }
      message.append(name).append('=').append(fields.get(name));
    }
    return Signatures.hex(
            Signatures.hmacSha256(
                key, message.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8)))
        .toUpperCase(Locale.ROOT);
  }

  private static String scriptUrl(DriverConfig config) {
    String v = config.get("script_url");
    if (v != null) {
      return v;
    }
    return config.mode() == Mode.LIVE
        ? "https://cube.paysky.io:6006/js/LightBox.js"
        : "https://grey.paysky.io:9006/invchost/JS/LightBox.js";
  }

  private static String inquiryUrl(DriverConfig config) {
    String v = config.get("inquiry_url");
    if (v != null) {
      return v;
    }
    return config.mode() == Mode.LIVE
        ? "https://cube.paysky.io/cube/paylink.svc/api/FilterTransactions"
        : "https://grey.paysky.io/cube/paylink.svc/api/FilterTransactions";
  }

  private static String currencyOf(String code) {
    if (code == null) {
      return "EGP";
    }
    if (code.matches("[0-9]+")
        && new java.math.BigInteger(code).compareTo(java.math.BigInteger.valueOf(65535)) <= 0) {
      String c = Money.fromNumeric(Integer.parseInt(code));
      if (c != null) {
        return c;
      }
    }
    try {
      return Money.parseCurrency(code);
    } catch (EgypayException e) {
      return "EGP";
    }
  }

  private static Method methodOf(String paidThrough) {
    String lower = paidThrough.toLowerCase(Locale.ROOT);
    return switch (lower) {
      case "card" -> Method.CARD;
      case "tahweel", "wallet" -> Method.wallet("any");
      case "mvisa", "qr" -> Method.simple("meeza");
      default -> Method.other(lower);
    };
  }

  private static String[] messageField(Json body) {
    String m = JsonText.firstText(body, "/Message");
    return new String[] {"", m == null ? "" : m};
  }

  private static String firstNonEmpty(Map<String, String> fields, String... keys) {
    for (String key : keys) {
      String v = fields.get(key);
      if (v != null && !v.isEmpty() && !v.equals("null")) {
        return v;
      }
    }
    return null;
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

  @Override
  public ConfigKeys configKeys() {
    return new ConfigKeys(
        List.of("secret_key"),
        List.of("merchant_id", "terminal_id", "script_url", "inquiry_url"),
        List.of("secret_key", "merchant_id", "terminal_id"));
  }

  @Override
  public Capabilities capabilities() {
    return new Capabilities(
        List.of(Operation.CHECKOUT, Operation.INQUIRE, Operation.WEBHOOK),
        List.of("card", "wallet", "meeza"),
        false,
        false,
        false,
        CurrencyFacts.of());
  }

  @Override
  public Checkout checkout(Ctx ctx, DriverConfig config, CheckoutRequest request) {
    String secret = config.secret("secret_key");
    String merchant = config.require("merchant_id");
    String terminal = config.require("terminal_id");
    ZonedDateTime t = ctx.now().atZone(ZoneOffset.UTC);
    String when =
        String.format(
            Locale.ROOT,
            "%04d%02d%02d%02d%02d",
            t.getYear(),
            t.getMonthValue(),
            t.getDayOfMonth(),
            t.getHour(),
            t.getMinute());
    String amount = Long.toString(request.amount().minor());
    Map<String, String> signedFields = new LinkedHashMap<>();
    signedFields.put("Amount", amount);
    signedFields.put("DateTimeLocalTrxn", when);
    signedFields.put("MerchantId", merchant);
    signedFields.put("MerchantReference", request.reference());
    signedFields.put("TerminalId", terminal);
    String hash = secureHash(secret, signedFields);
    Json.Obj params =
        Json.obj(
            "MID", merchant,
            "TID", terminal,
            "AmountTrxn", amount,
            "MerchantReference", request.reference(),
            "TrxDateTime", when,
            "SecureHash", hash);
    return new Checkout(
        config.name(),
        request.reference(),
        null,
        Status.PENDING,
        Action.lightbox(scriptUrl(config), params),
        request.amount(),
        Redact.value(params.copy(), config.secretValues()),
        Json.NULL);
  }

  @Override
  public Inquiry inquire(Ctx ctx, DriverConfig config, PaymentRef payment) {
    String secret = config.secret("secret_key");
    String merchant = config.require("merchant_id");
    String terminal = config.require("terminal_id");
    ZonedDateTime t = ctx.now().atZone(ZoneOffset.UTC);
    String when =
        String.format(
            Locale.ROOT,
            "%02d%02d%02d%02d%02d%02d",
            t.getYear() % 100,
            t.getMonthValue(),
            t.getDayOfMonth(),
            t.getHour(),
            t.getMinute(),
            t.getSecond());
    Map<String, String> signedFields = new LinkedHashMap<>();
    signedFields.put("DateTimeLocalTrxn", when);
    signedFields.put("MerchantId", merchant);
    signedFields.put("TerminalId", terminal);
    String hash = secureHash(secret, signedFields);
    Json.Obj body =
        Json.obj(
            "MerchantReference", payment.reference(),
            "TerminalId", terminal,
            "MerchantId", merchant,
            "DisplayLength", "10",
            "DisplayStart", "0",
            "DateTimeLocalTrxn", when,
            "SecureHash", hash);
    Http http = new Http(config);
    ProviderResponse response =
        http.ensure(
            http.postJsonReadOnly(ctx, inquiryUrl(config), List.of(), body),
            PayskyGateway::messageField);
    Json success = JsonText.pointer(response.body(), "/Success");
    if (success != null && success.equals(Json.FALSE)) {
      throw http.providerError(response, PayskyGateway::messageField);
    }
    List<Json> transactions = new ArrayList<>();
    if (JsonText.pointer(response.body(), "/Transactions") instanceof Json.Arr days) {
      for (Json day : days) {
        List<Json> entries = List.of(day);
        if (JsonText.pointer(day, "/DateTransactions") instanceof Json.Arr inner) {
          entries = inner.items();
        }
        for (Json entry : entries) {
          if (payment.reference().equals(JsonText.text(entry, "/MerchantReference"))) {
            transactions.add(entry);
          }
        }
      }
    }
    Json chosen = null;
    for (Json entry : transactions) {
      String s = JsonText.text(entry, "/Status");
      if (s != null && s.toLowerCase(Locale.ROOT).equals("approved")) {
        chosen = entry;
        break;
      }
    }
    if (chosen == null && !transactions.isEmpty()) {
      chosen = transactions.get(0);
    }
    Inquiry inquiry;
    if (chosen != null) {
      String statusText = nz(JsonText.text(chosen, "/Status"));
      String kind = nz(JsonText.text(chosen, "/TransType")).toLowerCase(Locale.ROOT);
      Status status;
      if (!statusText.toLowerCase(Locale.ROOT).equals("approved")) {
        status = Status.FAILED;
      } else if (kind.contains("refund")) {
        status = Status.REFUNDED;
      } else if (kind.contains("void") || kind.contains("reverse")) {
        status = Status.VOIDED;
      } else {
        status = Status.PAID;
      }
      inquiry = new Inquiry(status, statusText + ":" + kind);
      String amount = JsonText.text(chosen, "/Amnt");
      if (amount != null) {
        Long minor = parseI64(amount);
        if (minor != null) {
          inquiry.amount(new Money(minor, currencyOf(JsonText.text(chosen, "/Currency"))));
        }
      }
      inquiry.transactionId(JsonText.firstText(chosen, "/RRN", "/ReceiptNo", "/STAN"));
    } else {
      inquiry = new Inquiry(Status.PENDING, "not_found");
    }
    inquiry.reference(payment.reference());
    inquiry.raw(http.redact(response.body()));
    return inquiry;
  }

  private static String nz(String s) {
    return s == null ? "" : s;
  }

  @Override
  public WebhookEvent parseWebhook(Ctx ctx, DriverConfig config, IncomingRequest request) {
    String secret = config.secret("secret_key");
    Map<String, String> fields = request.fields();
    String received = fields.get("SecureHash");
    if (received == null || received.isEmpty()) {
      throw EgypayException.missingSignature(config.name());
    }
    Map<String, String> signedFields = new LinkedHashMap<>();
    for (String key : NOTIFICATION_FIELDS) {
      signedFields.put(key, fields.getOrDefault(key, ""));
    }
    String expected = secureHash(secret, signedFields);
    if (!Signatures.hexEq(expected, received)) {
      throw EgypayException.invalidSignature(config.name());
    }
    String mid = config.get("merchant_id");
    if (mid != null) {
      String got = fields.get("MerchantId");
      if (got != null && !got.equals(mid)) {
        throw EgypayException.invalidSignature(config.name());
      }
    }
    String tid = config.get("terminal_id");
    if (tid != null) {
      String got = fields.get("TerminalId");
      if (got != null && !got.equals(tid)) {
        throw EgypayException.invalidSignature(config.name());
      }
    }
    String action = fields.getOrDefault("ActionCode", "");
    String txnType = fields.getOrDefault("TxnType", "1");
    String kind = "payment";
    Status status = Status.FAILED;
    if (action.equals("00")) {
      switch (txnType) {
        case "2" -> {
          kind = "refund";
          status = Status.REFUNDED;
        }
        case "3" -> {
          kind = "void";
          status = Status.VOIDED;
        }
        case "4" -> {
          kind = "void";
          status = Status.PAID;
        }
        default -> {
          kind = "payment";
          status = Status.PAID;
        }
      }
    }
    String system = nz(firstNonEmpty(fields, "SystemReference", "NetworkReference"));
    WebhookEvent event =
        new WebhookEvent(
            config.name(),
            status,
            action + ":" + txnType,
            system
                + ":"
                + fields.getOrDefault("DateTimeLocalTrxn", "")
                + ":"
                + txnType
                + ":"
                + action);
    event.kind(kind);
    event.reference(firstNonEmpty(fields, "MerchantReference"));
    event.transactionId(system.isEmpty() ? null : system);
    String amount = fields.get("Amount");
    if (amount != null) {
      Long minor = parseI64(amount);
      if (minor != null) {
        event.amount(new Money(minor, currencyOf(fields.get("Currency"))));
      }
    }
    String paid = fields.get("PaidThrough");
    if (paid != null) {
      event.method(methodOf(paid));
    }
    event.raw(Redact.value(Json.of(fields), config.secretValues()));
    return event;
  }

  @Override
  public WebhookAck webhookAck() {
    return new WebhookAck(200, "application/json", "{\"Message\":\"Success\",\"Success\":true}");
  }

  /** The notification fields a test or a replay tool signs, with its {@code SecureHash}. */
  public static Json.Obj signedNotification(String secretHex, List<String[]> fields) {
    Json.Obj out = Json.obj();
    for (String[] kv : fields) {
      out.put(kv[0], kv[1]);
    }
    Map<String, String> signedFields = new LinkedHashMap<>();
    for (String key : NOTIFICATION_FIELDS) {
      signedFields.put(key, out.has(key) ? JsonText.valueText(out.get(key)) : "");
    }
    out.put("SecureHash", secureHash(secretHex, signedFields));
    return out;
  }
}
