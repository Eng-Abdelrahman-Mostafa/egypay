package io.github.engabdelrahmanmostafa.egypay.fx;

import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Rates set in code or configuration. A pair is found directly or inverted exactly. */
public final class StaticRates implements RateSource {
  private final List<Rate> rates = new CopyOnWriteArrayList<>();

  /** Add a rate. */
  public StaticRates with(Rate rate) {
    rates.add(rate);
    return this;
  }

  /**
   * The identity, the latest direct rate, else the latest reverse rate inverted; null when none.
   */
  public Rate find(String from, String to) {
    if (from.equals(to)) {
      return Rate.identity(from);
    }
    for (int i = rates.size() - 1; i >= 0; i--) {
      Rate r = rates.get(i);
      if (r.from().equals(from) && r.to().equals(to)) {
        return r;
      }
    }
    for (int i = rates.size() - 1; i >= 0; i--) {
      Rate r = rates.get(i);
      if (r.from().equals(to) && r.to().equals(from)) {
        return r.inverse();
      }
    }
    return null;
  }

  /** Every rate. */
  public List<Rate> rates() {
    return new ArrayList<>(rates);
  }

  @Override
  public Rate rate(Ctx ctx, String from, String to, String on) {
    return find(from, to);
  }
}
