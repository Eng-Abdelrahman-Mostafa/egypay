package io.github.engabdelrahmanmostafa.egypay.fx;

/**
 * The FX settings: the one rounding (EGYPAY_FX_ROUNDING, default half_up), a spread in basis points
 * added before the rounding (EGYPAY_FX_MARKUP_BPS, default 0) and how long a quote's rate is locked
 * (EGYPAY_FX_QUOTE_TTL, default 1800 seconds).
 */
public record FxSettings(Rounding rounding, long markupBps, long quoteTtlSeconds) {
  /** half_up, no markup and a 30-minute quote lifetime. */
  public static FxSettings defaults() {
    return new FxSettings(Rounding.HALF_UP, 0, 30 * 60);
  }
}
