package io.github.engabdelrahmanmostafa.egypay.gateway;

import io.github.engabdelrahmanmostafa.egypay.json.Wire;
import java.util.Locale;

/** How a reported amount is compared with the payment's: exactly, or at least. */
public enum AmountPolicy implements Wire {
  EXACT("exact"),
  AT_LEAST("at_least");

  private final String wire;

  AmountPolicy(String wire) {
    this.wire = wire;
  }

  @Override
  public String wire() {
    return wire;
  }

  /** Parse exact, or at_least|at-least|covers; null when unknown. */
  public static AmountPolicy parse(String value) {
    return switch (value.trim().toLowerCase(Locale.ROOT)) {
      case "exact" -> EXACT;
      case "at_least", "at-least", "covers" -> AT_LEAST;
      default -> null;
    };
  }
}
