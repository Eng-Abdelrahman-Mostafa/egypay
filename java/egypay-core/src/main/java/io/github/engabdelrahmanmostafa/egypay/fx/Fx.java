package io.github.engabdelrahmanmostafa.egypay.fx;

import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import java.math.BigInteger;

/**
 * Converts amounts between currencies: exact rates, one rounding, locked quotes and refund shares.
 *
 * <pre>
 *     exact  = base_minor × (rate / per) × 10^(exponent(to) − exponent(from)) × (10000 + markup_bps) / 10000
 *     result = round(exact / step, rounding) × step
 * </pre>
 *
 * The arithmetic mirrors the reference's 128-bit checked integers: any intermediate value outside
 * that range is an overflow. A positive amount that converts to nothing is amount_too_small.
 */
public final class Fx {
  private Fx() {}

  private static final BigInteger MAX_I128 = BigInteger.ONE.shiftLeft(127).subtract(BigInteger.ONE);
  private static final BigInteger MIN_I128 = BigInteger.ONE.shiftLeft(127).negate();
  private static final BigInteger I64_MAX = BigInteger.valueOf(Long.MAX_VALUE);
  private static final BigInteger I64_MIN = BigInteger.valueOf(Long.MIN_VALUE);
  private static final BigInteger TEN_THOUSAND = BigInteger.valueOf(10_000);

  /** Go's strings.TrimSpace. */
  static String trimSpace(String s) {
    int start = 0;
    int end = s.length();
    while (start < end && isSpace(s.charAt(start))) {
      start++;
    }
    while (end > start && isSpace(s.charAt(end - 1))) {
      end--;
    }
    return s.substring(start, end);
  }

  private static boolean isSpace(char c) {
    return c == '\t'
        || c == '\n'
        || c == 0x0B
        || c == '\f'
        || c == '\r'
        || c == ' '
        || c == 0x85
        || c == 0xA0
        || c == 0x1680
        || (c >= 0x2000 && c <= 0x200A)
        || c == 0x2028
        || c == 0x2029
        || c == 0x202F
        || c == 0x205F
        || c == 0x3000;
  }

  private static FxException fail(String code) {
    return new FxException(code);
  }

  private static boolean inI128(BigInteger v) {
    return v.compareTo(MAX_I128) <= 0 && v.compareTo(MIN_I128) >= 0;
  }

  private static BigInteger checkedMul(BigInteger a, BigInteger b) {
    BigInteger out = a.multiply(b);
    if (!inI128(out)) {
      throw fail(FxException.OVERFLOW);
    }
    return out;
  }

  private static BigInteger pow10(int exponent) {
    if (exponent > 38) {
      throw fail(FxException.OVERFLOW);
    }
    return BigInteger.TEN.pow(exponent);
  }

  private record Decimal(BigInteger mantissa, int scale) {}

  private static Decimal parseDecimal(String input) {
    String text = trimSpace(input);
    boolean negative = false;
    if (text.startsWith("-")) {
      negative = true;
      text = text.substring(1);
    }
    int dot = text.indexOf('.');
    String whole = dot == -1 ? text : text.substring(0, dot);
    String fraction = dot == -1 ? "" : text.substring(dot + 1);
    if (whole.isEmpty() && fraction.isEmpty()) {
      return null;
    }
    BigInteger mantissa = BigInteger.ZERO;
    for (char c : (whole + fraction).toCharArray()) {
      if (c < '0' || c > '9') {
        return null;
      }
      mantissa = mantissa.multiply(BigInteger.TEN).add(BigInteger.valueOf(c - '0'));
      if (!inI128(mantissa)) {
        return null;
      }
    }
    return new Decimal(negative ? mantissa.negate() : mantissa, fraction.length());
  }

  private record Frac(BigInteger n, BigInteger d) {}

  private static BigInteger gcd(BigInteger a, BigInteger b) {
    BigInteger g = a.gcd(b);
    return g.signum() == 0 ? BigInteger.ONE : g;
  }

  private static Frac reduce(BigInteger n, BigInteger d) {
    BigInteger g = gcd(n, d);
    BigInteger rn = n.divide(g);
    BigInteger rd = d.divide(g);
    if (rd.signum() < 0) {
      rn = rn.negate();
      rd = rd.negate();
    }
    return new Frac(rn, rd);
  }

  private static Frac mulFrac(Frac a, Frac b) {
    BigInteger g1 = gcd(a.n, b.d);
    BigInteger g2 = gcd(b.n, a.d);
    BigInteger n = checkedMul(a.n.divide(g1), b.n.divide(g2));
    BigInteger d = checkedMul(a.d.divide(g2), b.d.divide(g1));
    return reduce(n, d);
  }

  /** Round numerator / denominator (denominator &gt; 0) to an integer. */
  static BigInteger round(BigInteger numerator, BigInteger denominator, Rounding mode) {
    BigInteger[] qr = numerator.divideAndRemainder(denominator);
    BigInteger quotient = qr[0];
    BigInteger remainder = qr[1];
    if (remainder.signum() < 0) {
      quotient = quotient.subtract(BigInteger.ONE);
      remainder = remainder.add(denominator);
    }
    if (remainder.signum() == 0) {
      return quotient;
    }
    boolean negative = numerator.signum() < 0;
    BigInteger ceiling = quotient.add(BigInteger.ONE);
    BigInteger towardZero = negative ? ceiling : quotient;
    BigInteger away = negative ? quotient : ceiling;
    int half = remainder.shiftLeft(1).compareTo(denominator);
    switch (mode) {
      case FLOOR:
        return quotient;
      case CEILING:
        return ceiling;
      case DOWN:
        return towardZero;
      case UP:
        return away;
      case UNNECESSARY:
        throw fail(FxException.ROUNDING_NECESSARY);
      default:
        break;
    }
    if (half < 0) {
      return quotient;
    }
    if (half > 0) {
      return ceiling;
    }
    return switch (mode) {
      case HALF_UP -> away;
      case HALF_DOWN -> towardZero;
      default -> quotient.testBit(0) ? ceiling : quotient;
    };
  }

  static Frac ratio(Rate r) {
    Decimal rate = parseDecimal(r.rate());
    Decimal per = parseDecimal(r.per());
    if (rate == null || per == null || rate.mantissa.signum() <= 0 || per.mantissa.signum() <= 0) {
      throw fail(FxException.INVALID_RATE);
    }
    BigInteger ps = pow10(per.scale);
    BigInteger rs = pow10(rate.scale);
    return reduce(checkedMul(rate.mantissa, ps), checkedMul(per.mantissa, rs));
  }

  private static long toLong(BigInteger v) {
    if (v.compareTo(I64_MAX) > 0 || v.compareTo(I64_MIN) < 0) {
      throw fail(FxException.OVERFLOW);
    }
    return v.longValue();
  }

  /**
   * Convert base with rate into rate.to, rounding once to a multiple of step (at least 1), with a
   * markup in basis points applied before the rounding. Throws {@link FxException}.
   */
  public static Money convert(Money base, Rate rate, Rounding rounding, long markupBps, long step) {
    if (!rate.from().equals(base.currency())) {
      throw fail(FxException.CURRENCY_MISMATCH);
    }
    Frac r =
        rate.from().equals(rate.to()) && rate.rate().equals(rate.per())
            ? new Frac(BigInteger.ONE, BigInteger.ONE)
            : ratio(rate);
    int shift = Money.exponent(rate.to()) - Money.exponent(base.currency());
    BigInteger power = pow10(Math.abs(shift));
    Frac scale = shift < 0 ? new Frac(BigInteger.ONE, power) : new Frac(power, BigInteger.ONE);
    Frac markup = reduce(TEN_THOUSAND.add(BigInteger.valueOf(markupBps)), TEN_THOUSAND);
    BigInteger s = BigInteger.valueOf(step < 1 ? 1 : step);
    Frac exact = new Frac(BigInteger.valueOf(base.minor()), BigInteger.ONE);
    for (Frac factor : new Frac[] {r, scale, markup, new Frac(BigInteger.ONE, s)}) {
      exact = mulFrac(exact, factor);
    }
    BigInteger units = round(exact.n, exact.d, rounding);
    BigInteger minor = checkedMul(units, s);
    if (base.minor() > 0 && minor.compareTo(BigInteger.ONE) < 0) {
      throw fail(FxException.AMOUNT_TOO_SMALL);
    }
    return new Money(toLong(minor), rate.to());
  }

  /** Round an amount already in its currency to a multiple of step (half up). */
  public static Money roundToStep(Money amount, long step) {
    long s = step < 1 ? 1 : step;
    if (amount.minor() % s == 0) {
      return amount;
    }
    BigInteger bs = BigInteger.valueOf(s);
    BigInteger minor = round(BigInteger.valueOf(amount.minor()), bs, Rounding.HALF_UP).multiply(bs);
    boolean out = minor.compareTo(I64_MAX) > 0 || minor.compareTo(I64_MIN) < 0;
    return new Money(out ? amount.minor() : minor.longValue(), amount.currency());
  }

  /**
   * The presentment share of a refund given in the base currency, rounded cumulatively (half up) so
   * many small refunds never exceed the presentment total. Throws {@link FxException}.
   */
  public static Money refundShare(
      Money baseTotal,
      Money presentmentTotal,
      Money baseRefund,
      Money baseRefundedBefore,
      Money presentmentRefundedBefore) {
    if (!baseRefund.currency().equals(baseTotal.currency())
        || !baseRefundedBefore.currency().equals(baseTotal.currency())
        || !presentmentRefundedBefore.currency().equals(presentmentTotal.currency())) {
      throw fail(FxException.CURRENCY_MISMATCH);
    }
    BigInteger after =
        BigInteger.valueOf(baseRefundedBefore.minor()).add(BigInteger.valueOf(baseRefund.minor()));
    if (baseRefund.minor() <= 0
        || after.compareTo(BigInteger.valueOf(baseTotal.minor())) > 0
        || baseTotal.minor() <= 0) {
      throw fail(FxException.REFUND_EXCEEDS_PAID);
    }
    BigInteger product = checkedMul(after, BigInteger.valueOf(presentmentTotal.minor()));
    BigInteger cumulative = round(product, BigInteger.valueOf(baseTotal.minor()), Rounding.HALF_UP);
    BigInteger share = cumulative.subtract(BigInteger.valueOf(presentmentRefundedBefore.minor()));
    if (share.signum() < 0) {
      throw fail(FxException.REFUND_EXCEEDS_PAID);
    }
    return new Money(toLong(share), presentmentTotal.currency());
  }

  /** Parse EGYPAY_FX_RATES-style text: {@code EGP:USD=1/48.25,EGP:SAR=1/13.10}. */
  public static StaticRates parseStaticRates(String text) {
    StaticRates rates = new StaticRates();
    for (String raw : text.split(",", -1)) {
      String entry = trimSpace(raw);
      if (entry.isEmpty()) {
        continue;
      }
      int eq = entry.indexOf('=');
      if (eq == -1) {
        throw EgypayException.config("malformed exchange rate `" + entry + "`");
      }
      String pair = entry.substring(0, eq);
      String value = entry.substring(eq + 1);
      int colon = pair.indexOf(':');
      if (colon == -1) {
        throw EgypayException.config("malformed exchange rate `" + entry + "`");
      }
      int slash = value.indexOf('/');
      String rate = slash == -1 ? value : value.substring(0, slash);
      String per = slash == -1 ? "1" : value.substring(slash + 1);
      String from = Money.parseCurrency(trimSpace(pair.substring(0, colon)));
      String to = Money.parseCurrency(trimSpace(pair.substring(colon + 1)));
      try {
        rates.with(Rate.of(from, to, trimSpace(rate), trimSpace(per)));
      } catch (FxException e) {
        throw e.gateway();
      }
    }
    return rates;
  }
}
