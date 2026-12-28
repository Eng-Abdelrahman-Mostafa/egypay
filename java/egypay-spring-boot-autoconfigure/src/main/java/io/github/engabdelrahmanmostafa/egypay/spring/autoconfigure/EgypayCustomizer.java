package io.github.engabdelrahmanmostafa.egypay.spring.autoconfigure;

import io.github.engabdelrahmanmostafa.egypay.Egypay;

/**
 * Adjusts the auto-configured {@link Egypay} manager once it is built: extra drivers, fees, rate
 * sources, rules sources, settings providers… Every bean of this type runs, in order.
 */
@FunctionalInterface
public interface EgypayCustomizer {
  void customize(Egypay egypay);
}
