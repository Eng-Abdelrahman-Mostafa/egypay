package io.github.engabdelrahmanmostafa.egypay.settings;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.regex.Pattern;

/**
 * A JSON number classified as a JSON parser that keeps integers exact sees it: a signed or unsigned
 * 64-bit integer, else a float; plus the reference's float formats.
 */
record Numbers(boolean isInt, boolean isUint, BigInteger integer, double flt, boolean invalid) {
  private static final BigInteger I64_MIN = BigInteger.valueOf(Long.MIN_VALUE);
  private static final BigInteger I64_MAX = BigInteger.valueOf(Long.MAX_VALUE);
  private static final BigInteger U64_MAX = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);
  static final Pattern FLOAT = Pattern.compile("[+-]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][+-]?\\d+)?");
  private static final Pattern INTEGER = Pattern.compile("[+-]?\\d+");
  private static final Pattern UNSIGNED = Pattern.compile("\\d+");

  static Numbers ofFloat(double f) {
    return Double.isFinite(f)
        ? new Numbers(false, false, BigInteger.ZERO, f, false)
        : new Numbers(false, false, BigInteger.ZERO, 0, true);
  }

  static Numbers ofInt(BigInteger i) {
    return new Numbers(true, false, i, 0, false);
  }

  /** Classify a number's text. */
  static Numbers classify(String text) {
    if (text.indexOf('.') < 0 && text.indexOf('e') < 0 && text.indexOf('E') < 0) {
      if (text.equals("-0")) {
        return ofFloat(-0.0);
      }
      if (INTEGER.matcher(text).matches()) {
        BigInteger n = new BigInteger(text.startsWith("+") ? text.substring(1) : text);
        if (n.compareTo(I64_MIN) >= 0 && n.compareTo(I64_MAX) <= 0) {
          return ofInt(n);
        }
        if (UNSIGNED.matcher(text).matches() && n.compareTo(U64_MAX) <= 0) {
          return new Numbers(false, true, n, n.doubleValue(), false);
        }
      }
    }
    if (!FLOAT.matcher(text).matches()) {
      return new Numbers(false, false, BigInteger.ZERO, 0, true);
    }
    return ofFloat(Double.parseDouble(text));
  }

  /** The number as JSON writes it: integers as they are, floats via {@link #formatFloat}. */
  String text() {
    if (isInt || isUint) {
      return integer.toString();
    }
    return formatFloat(flt);
  }

  /** The shortest digits and decimal exponent of a finite non-zero float. */
  private static Object[] shortest(double f) {
    BigDecimal bd = new BigDecimal(Double.toString(Math.abs(f))).stripTrailingZeros();
    String digits = bd.unscaledValue().toString();
    int exp = digits.length() - 1 - bd.scale();
    return new Object[] {digits, exp};
  }

  /**
   * A finite float the way the reference JSON encoder writes it: shortest digits, plain with ".0"
   * for whole values below 1e16, a fraction down to 1e-5, scientific notation otherwise.
   */
  static String formatFloat(double f) {
    if (f == 0) {
      return (1 / f) < 0 ? "-0.0" : "0.0";
    }
    String sign = f < 0 ? "-" : "";
    Object[] s = shortest(f);
    String digits = (String) s[0];
    int exp = (Integer) s[1];
    int length = digits.length();
    int kk = exp + 1;
    int k = kk - length;
    String out;
    if (k >= 0 && kk <= 16) {
      out = digits + "0".repeat(k) + ".0";
    } else if (kk > 0 && kk <= 16) {
      out = digits.substring(0, kk) + "." + digits.substring(kk);
    } else if (kk > -5 && kk <= 0) {
      out = "0." + "0".repeat(-kk) + digits;
    } else if (length == 1) {
      out = digits + "e" + (kk - 1);
    } else {
      out = digits.charAt(0) + "." + digits.substring(1) + "e" + (kk - 1);
    }
    return sign + out;
  }

  /** A finite float in shortest plain decimal notation, never an exponent. */
  static String plainFloat(double f) {
    if (f == 0) {
      return (1 / f) < 0 ? "-0" : "0";
    }
    String sign = f < 0 ? "-" : "";
    Object[] s = shortest(f);
    String digits = (String) s[0];
    int point = (Integer) s[1] + 1;
    String out;
    if (point <= 0) {
      out = "0." + "0".repeat(-point) + digits;
    } else if (point >= digits.length()) {
      out = digits + "0".repeat(point - digits.length());
    } else {
      out = digits.substring(0, point) + "." + digits.substring(point);
    }
    return sign + out;
  }
}
