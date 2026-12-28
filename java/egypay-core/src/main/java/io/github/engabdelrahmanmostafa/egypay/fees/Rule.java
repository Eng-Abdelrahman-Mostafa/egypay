package io.github.engabdelrahmanmostafa.egypay.fees;

import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import java.math.BigInteger;
import java.util.Locale;

/**
 * A fee: a percentage in basis points plus a fixed amount in minor units, clamped to a minimum and
 * maximum, applying to the transactions its filters (provider, currency, method) match. The builder
 * methods return a new rule.
 */
public record Rule(
    long bps,
    long fixedMinor,
    Long minMinor,
    Long maxMinor,
    String provider,
    String currency,
    String method,
    String name) {

  private static final BigInteger I64_MAX = BigInteger.valueOf(Long.MAX_VALUE);

  /** A percentage fee in basis points (275 = 2.75%). */
  public static Rule percentBps(long bps) {
    return new Rule(bps, 0, null, null, null, null, null, null);
  }

  /** A fixed fee in minor units. */
  public static Rule fixed(long minor) {
    return new Rule(0, minor, null, null, null, null, null, null);
  }

  public Rule plusFixed(long minor) {
    return new Rule(bps, minor, minMinor, maxMinor, provider, currency, method, name);
  }

  public Rule min(long minor) {
    return new Rule(bps, fixedMinor, minor, maxMinor, provider, currency, method, name);
  }

  public Rule max(long minor) {
    return new Rule(bps, fixedMinor, minMinor, minor, provider, currency, method, name);
  }

  public Rule forProvider(String p) {
    return new Rule(bps, fixedMinor, minMinor, maxMinor, p, currency, method, name);
  }

  /** Restrict the rule to a currency (upper-cased). */
  public Rule forCurrency(String c) {
    return new Rule(
        bps, fixedMinor, minMinor, maxMinor, provider, c.toUpperCase(Locale.ROOT), method, name);
  }

  public Rule forMethod(String m) {
    return new Rule(bps, fixedMinor, minMinor, maxMinor, provider, currency, m, name);
  }

  public Rule named(String n) {
    return new Rule(bps, fixedMinor, minMinor, maxMinor, provider, currency, method, n);
  }

  /** Whether the rule applies to provider, currency and method ("" = no method). */
  public boolean matches(String p, String c, String m) {
    return (provider == null || provider.equals(p))
        && (currency == null || currency.equalsIgnoreCase(c) && currency.length() == c.length())
        && (method == null || (!m.isEmpty() && method.equals(m)));
  }

  /** How specific the rule is (more filters win). */
  public int specificity() {
    return (provider != null ? 1 : 0) + (currency != null ? 1 : 0) + (method != null ? 1 : 0);
  }

  private BigInteger gross(Money amount) {
    return BigInteger.valueOf(Math.max(amount.minor(), 0));
  }

  /** Percent (rounded half up) + fixed, clamped to min and max, on max(amount, 0). */
  BigInteger rawFee(Money amount) {
    BigInteger fee =
        gross(amount)
            .multiply(BigInteger.valueOf(bps))
            .add(BigInteger.valueOf(5_000))
            .divide(BigInteger.valueOf(10_000))
            .add(BigInteger.valueOf(fixedMinor));
    if (minMinor != null && fee.compareTo(BigInteger.valueOf(minMinor)) < 0) {
      fee = BigInteger.valueOf(minMinor);
    }
    if (maxMinor != null && fee.compareTo(BigInteger.valueOf(maxMinor)) > 0) {
      fee = BigInteger.valueOf(maxMinor);
    }
    return fee;
  }

  static long saturate(BigInteger v) {
    return v.compareTo(I64_MAX) > 0 ? Long.MAX_VALUE : v.longValue();
  }

  /** The fee on amount, rounded half up to the minor unit, never more than the amount. */
  public Money fee(Money amount) {
    BigInteger gross = gross(amount);
    BigInteger fee = rawFee(amount);
    if (fee.signum() < 0) {
      fee = BigInteger.ZERO;
    }
    if (fee.compareTo(gross) > 0) {
      fee = gross;
    }
    return new Money(saturate(fee), amount.currency());
  }
}
