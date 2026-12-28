package io.github.engabdelrahmanmostafa.egypay.fx;

import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;

/** The registered rate source (none by default: only currency "base" routes work then). */
public final class Rates {
  private final RateSource source;

  public Rates(RateSource source) {
    this.source = source;
  }

  public RateSource source() {
    return source;
  }

  /** Whether a source is registered. */
  public boolean isAvailable() {
    return source != null;
  }

  /**
   * The rate for a pair (the identity without a source when the currencies are equal); null when
   * none.
   */
  public Rate rate(Ctx ctx, String from, String to, String on) {
    if (from.equals(to)) {
      return Rate.identity(from);
    }
    if (source == null) {
      return null;
    }
    return source.rate(ctx, from, to, on);
  }
}
