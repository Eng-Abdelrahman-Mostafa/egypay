package io.github.engabdelrahmanmostafa.egypay.json;

import java.math.BigDecimal;
import java.math.BigInteger;

/** Reading scalars out of JSON values and printing numbers the way the other ports do. */
public final class JsonText {
  private JsonText() {}

  private static final BigInteger I64_MIN = BigInteger.valueOf(Long.MIN_VALUE);
  private static final BigInteger U64_END = BigInteger.ONE.shiftLeft(64);

  /** Whether a text is a decimal integer ({@code -?\d+}). */
  public static boolean isInteger(String text) {
    int n = text.length();
    if (n == 0) {
      return false;
    }
    int i = text.charAt(0) == '-' ? 1 : 0;
    if (i == n) {
      return false;
    }
    for (; i < n; i++) {
      char c = text.charAt(i);
      if (c < '0' || c > '9') {
        return false;
      }
    }
    return true;
  }

  /**
   * A number's text the way the reference implementation prints it: integers (within i64 or u64) as
   * they are, other numbers as the shortest float text with at least one decimal ({@code 1.0},
   * {@code 100.5}), in exponent form below 1e-5 or from 1e16 ({@code 1e16}, {@code 1.5e-7}).
   */
  public static String numberText(Json.Num n) {
    return numberText(n.text());
  }

  /** See {@link #numberText(Json.Num)}. */
  public static String numberText(String t) {
    if (isInteger(t)) {
      BigInteger big = new BigInteger(t);
      if (big.compareTo(I64_MIN) >= 0 && big.compareTo(U64_END) < 0) {
        return t;
      }
    }
    double f;
    try {
      f = Double.parseDouble(t);
    } catch (NumberFormatException e) {
      return t;
    }
    if (!Double.isFinite(f)) {
      return t;
    }
    double abs = Math.abs(f);
    if (abs != 0 && (abs < 1e-5 || abs >= 1e16)) {
      return exponential(f);
    }
    String out = shortest(f).toPlainString();
    if (!out.contains(".")) {
      out += ".0";
    }
    return out;
  }

  /** {@code JSON.stringify} of a double: integers without a fraction, exponents from 1e21. */
  public static String jsNumber(double f) {
    if (!Double.isFinite(f)) {
      throw new IllegalArgumentException("JSON cannot encode " + f);
    }
    if (f == 0) {
      return "0";
    }
    double abs = Math.abs(f);
    if (abs < 1e-6 || abs >= 1e21) {
      String e = exponential(f);
      int at = e.indexOf('e');
      if (e.charAt(at + 1) != '-') {
        e = e.substring(0, at + 1) + "+" + e.substring(at + 1);
      }
      return e;
    }
    return shortest(f).toPlainString();
  }

  /** The shortest decimal that round-trips to f, trailing zeros stripped. */
  private static BigDecimal shortest(double f) {
    BigDecimal bd = new BigDecimal(Double.toString(f)).stripTrailingZeros();
    if (bd.scale() < 0) {
      bd = bd.setScale(0);
    }
    return bd;
  }

  /**
   * JavaScript's {@code toExponential()} with "e+" written as "e": {@code 1e16}, {@code 1.5e-7}.
   */
  private static String exponential(double f) {
    BigDecimal bd = new BigDecimal(Double.toString(f)).stripTrailingZeros();
    String digits = bd.unscaledValue().abs().toString();
    int exponent = digits.length() - 1 - bd.scale();
    StringBuilder sb = new StringBuilder();
    if (f < 0) {
      sb.append('-');
    }
    sb.append(digits.charAt(0));
    if (digits.length() > 1) {
      sb.append('.').append(digits, 1, digits.length());
    }
    sb.append('e').append(exponent);
    return sb.toString();
  }

  /** Resolve a JSON pointer (RFC 6901); null when it doesn't resolve. */
  public static Json pointer(Json value, String path) {
    if (path.isEmpty()) {
      return value;
    }
    if (!path.startsWith("/")) {
      return null;
    }
    Json current = value;
    for (String raw : path.substring(1).split("/", -1)) {
      String token = raw.replace("~1", "/").replace("~0", "~");
      if (current instanceof Json.Arr a) {
        if (!isInteger(token)
            || token.startsWith("-")
            || (token.length() > 1 && token.charAt(0) == '0')) {
          return null;
        }
        int index;
        try {
          index = Integer.parseInt(token);
        } catch (NumberFormatException e) {
          return null;
        }
        if (index >= a.size()) {
          return null;
        }
        current = a.get(index);
      } else if (current instanceof Json.Obj o) {
        if (!o.has(token)) {
          return null;
        }
        current = o.get(token);
      } else {
        return null;
      }
    }
    return current;
  }

  /**
   * A scalar at a pointer as text: strings (non-empty), numbers (see {@link #numberText}) and
   * booleans. Null when missing, null, an object or an empty string.
   */
  public static String text(Json value, String path) {
    Json v = pointer(value, path);
    if (v == null) {
      return null;
    }
    return switch (v) {
      case Json.Str s -> s.value().isEmpty() ? null : s.value();
      case Json.Num n -> numberText(n);
      case Json.Bool b -> b.value() ? "true" : "false";
      default -> null;
    };
  }

  /** The first pointer that has text. */
  public static String firstText(Json value, String... paths) {
    for (String path : paths) {
      String t = text(value, path);
      if (t != null) {
        return t;
      }
    }
    return null;
  }

  /**
   * Any value as text: strings as they are, null as "", numbers as their text, the rest as JSON.
   */
  public static String valueText(Json value) {
    if (value == null) {
      return "";
    }
    return switch (value) {
      case Json.Str s -> s.value();
      case Json.Null n -> "";
      case Json.Num n -> numberText(n);
      default -> JsonCodec.encode(value);
    };
  }

  /** A decimal integer (JSON number or string) as a long; null when it isn't one or overflows. */
  public static Long toLong(Json value) {
    String t =
        switch (value) {
          case null -> null;
          case Json.Num n -> n.text();
          case Json.Str s -> s.value().trim();
          default -> null;
        };
    if (t == null || !isInteger(t)) {
      return null;
    }
    try {
      return Long.parseLong(t);
    } catch (NumberFormatException e) {
      return null;
    }
  }
}
