package io.github.engabdelrahmanmostafa.egypay.fx;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** A table of rates by (from, to), as used by an evaluation. */
public final class RateTable {
  private final Map<String, Rate> rates = new LinkedHashMap<>();

  /** A table of rates; a later rate for the same pair replaces an earlier one. */
  public RateTable(Rate... rates) {
    for (Rate r : rates) {
      insert(r);
    }
  }

  public RateTable(List<Rate> rates) {
    for (Rate r : rates) {
      insert(r);
    }
  }

  private static String key(String from, String to) {
    return from + "\u0000" + to;
  }

  public void insert(Rate rate) {
    rates.put(key(rate.from(), rate.to()), rate);
  }

  /** The rate for a pair: direct, inverted, or the identity; null when none. */
  public Rate find(String from, String to) {
    if (from.equals(to)) {
      return Rate.identity(from);
    }
    Rate direct = rates.get(key(from, to));
    if (direct != null) {
      return direct;
    }
    Rate reverse = rates.get(key(to, from));
    return reverse != null ? reverse.inverse() : null;
  }

  public boolean isEmpty() {
    return rates.isEmpty();
  }
}
