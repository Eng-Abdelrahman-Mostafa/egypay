package io.github.engabdelrahmanmostafa.egypay.gateway;

import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonEncodable;
import java.math.BigInteger;
import java.util.Map;
import java.util.Objects;

/** Money in minor units of a currency (an upper-case ISO 4217 code). Never a float. */
public record Money(long minor, String currency) implements JsonEncodable {

  public Money {
    Objects.requireNonNull(currency, "currency");
  }

  /** Money from minor units. */
  public static Money of(long minor, String currency) {
    return new Money(minor, currency);
  }

  /** EGP money from piasters. */
  public static Money egp(long piasters) {
    return new Money(piasters, "EGP");
  }

  /** A currency code, validated (three ASCII letters) and upper-cased; invalid_request when not. */
  public static String parseCurrency(String code) {
    String t = code.trim();
    if (t.length() != 3
        || !t.chars().allMatch(c -> (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z'))) {
      throw EgypayException.invalidRequest("`" + code + "` is not an ISO 4217 currency code");
    }
    return t.toUpperCase(java.util.Locale.ROOT);
  }

  /** The currency's minor-unit exponent. */
  public static int exponent(String currency) {
    return switch (currency) {
      case "BHD", "IQD", "JOD", "KWD", "LYD", "OMR", "TND" -> 3;
      case "BIF",
          "CLP",
          "DJF",
          "GNF",
          "ISK",
          "JPY",
          "KMF",
          "KRW",
          "PYG",
          "RWF",
          "UGX",
          "VND",
          "VUV",
          "XAF",
          "XOF",
          "XPF" ->
          0;
      default -> 2;
    };
  }

  private static final Map<String, Integer> NUMERICS =
      Map.ofEntries(
          Map.entry("EGP", 818),
          Map.entry("USD", 840),
          Map.entry("EUR", 978),
          Map.entry("GBP", 826),
          Map.entry("SAR", 682),
          Map.entry("AED", 784),
          Map.entry("KWD", 414),
          Map.entry("QAR", 634),
          Map.entry("OMR", 512),
          Map.entry("BHD", 48),
          Map.entry("JOD", 400));

  /** The ISO 4217 numeric code, for the currencies providers ask it of; null otherwise. */
  public static Integer numeric(String currency) {
    return NUMERICS.get(currency);
  }

  /** The currency of a numeric code, or null. */
  public static String fromNumeric(int numeric) {
    for (Map.Entry<String, Integer> e : NUMERICS.entrySet()) {
      if (e.getValue() == numeric) {
        return e.getKey();
      }
    }
    return null;
  }

  private static final BigInteger I64_MAX = BigInteger.valueOf(Long.MAX_VALUE);

  /** A decimal major-unit amount in minor units. Never rounds: too many decimals is invalid. */
  public static Money fromDecimal(String amount, String currency) {
    String text = amount.trim();
    boolean negative = false;
    if (text.startsWith("-")) {
      negative = true;
      text = text.substring(1);
    }
    int dot = text.indexOf('.');
    String whole = dot == -1 ? text : text.substring(0, dot);
    String fraction = dot == -1 ? "" : text.substring(dot + 1);
    if ((whole.isEmpty() && fraction.isEmpty()) || !digits(whole) || !digits(fraction)) {
      throw invalidAmount(amount, currency);
    }
    int exponent = exponent(currency);
    String trimmed = fraction.replaceAll("0+$", "");
    if (trimmed.length() > exponent) {
      throw invalidAmount(amount, currency);
    }
    String padded = trimmed + "0".repeat(exponent - trimmed.length());
    BigInteger w = whole.isEmpty() ? BigInteger.ZERO : new BigInteger(whole);
    BigInteger f = padded.isEmpty() ? BigInteger.ZERO : new BigInteger(padded);
    BigInteger minor = w.multiply(BigInteger.TEN.pow(exponent)).add(f);
    if (w.compareTo(I64_MAX) > 0 || f.compareTo(I64_MAX) > 0 || minor.compareTo(I64_MAX) > 0) {
      throw invalidAmount(amount, currency);
    }
    long m = minor.longValueExact();
    return new Money(negative ? -m : m, currency);
  }

  private static EgypayException invalidAmount(String amount, String currency) {
    return EgypayException.invalidRequest(
        "`" + amount + "` is not a valid " + currency + " amount");
  }

  private static boolean digits(String s) {
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c < '0' || c > '9') {
        return false;
      }
    }
    return true;
  }

  /** A provider's major-unit JSON amount (string or number) in minor units. */
  public static Money fromJsonMajor(Json value, String currency) {
    if (value instanceof Json.Str s) {
      return fromDecimal(s.value(), currency);
    }
    if (value instanceof Json.Num n) {
      return fromDecimal(n.text(), currency);
    }
    throw EgypayException.invalidRequest("`" + value + "` is not an amount");
  }

  /** Money from its JSON form {@code {"minor": "100" | 100, "currency": "EGP"}}. */
  public static Money fromJson(Json value) {
    if (!(value instanceof Json.Obj o)) {
      throw EgypayException.invalidRequest("money must be an object");
    }
    Json minor = o.get("minor");
    long m;
    if (minor instanceof Json.Str s) {
      try {
        m = Long.parseLong(s.value().trim());
      } catch (NumberFormatException e) {
        throw EgypayException.invalidRequest("money minor " + s.value() + " is not an integer");
      }
    } else if (minor instanceof Json.Num n) {
      m =
          n.asLong()
              .orElseThrow(
                  () ->
                      EgypayException.invalidRequest(
                          "money minor " + n.text() + " is not an integer"));
    } else {
      throw EgypayException.invalidRequest("money needs minor");
    }
    String currency = o.string("currency");
    if (currency == null) {
      throw EgypayException.invalidRequest("money needs currency");
    }
    return new Money(m, parseCurrency(currency));
  }

  /** The decimal text of this amount ({@code 100.50}). */
  public String decimal() {
    int exponent = exponent(currency);
    boolean negative = minor < 0;
    BigInteger abs = BigInteger.valueOf(minor).abs();
    String sign = negative ? "-" : "";
    if (exponent == 0) {
      return sign + abs;
    }
    BigInteger[] qr = abs.divideAndRemainder(BigInteger.TEN.pow(exponent));
    String frac = qr[1].toString();
    return sign + qr[0] + "." + "0".repeat(exponent - frac.length()) + frac;
  }

  /** The sum of two amounts of one currency. */
  public Money plus(Money other) {
    if (!currency.equals(other.currency)) {
      throw EgypayException.invalidRequest(
          "cannot combine " + currency + " with " + other.currency);
    }
    try {
      return new Money(Math.addExact(minor, other.minor), currency);
    } catch (ArithmeticException e) {
      throw EgypayException.invalidRequest("amount overflow");
    }
  }

  /** The difference of two amounts of one currency. */
  public Money minus(Money other) {
    if (!currency.equals(other.currency)) {
      throw EgypayException.invalidRequest(
          "cannot combine " + currency + " with " + other.currency);
    }
    try {
      return new Money(Math.subtractExact(minor, other.minor), currency);
    } catch (ArithmeticException e) {
      throw EgypayException.invalidRequest("amount overflow");
    }
  }

  /** {@code 100.50 EGP}. */
  @Override
  public String toString() {
    return decimal() + " " + currency;
  }

  /** {@code {"currency": "EGP", "minor": 10050}}. */
  @Override
  public Json toJson() {
    return Json.obj("currency", currency, "minor", minor);
  }
}
