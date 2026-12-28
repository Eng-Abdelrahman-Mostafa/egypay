package io.github.engabdelrahmanmostafa.egypay.fx;

import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;

/**
 * Where exchange rates come from. {@code on} is the UTC day the quote is made (YYYY-MM-DD); a
 * source returns its latest rate on or before it, or null when it has no rate for the pair.
 */
@FunctionalInterface
public interface RateSource {
  Rate rate(Ctx ctx, String from, String to, String on);
}
