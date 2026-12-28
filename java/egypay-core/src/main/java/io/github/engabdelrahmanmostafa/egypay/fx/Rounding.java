package io.github.engabdelrahmanmostafa.egypay.fx;

import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.Wire;

/** How the one rounding of a conversion rounds. */
public enum Rounding implements Wire {
  /** To the nearest; ties away from zero (the default; PHP's round()). */
  HALF_UP("half_up"),
  /** To the nearest; ties toward zero. */
  HALF_DOWN("half_down"),
  /** To the nearest; ties to the even neighbour. */
  HALF_EVEN("half_even"),
  /** Away from zero. */
  UP("up"),
  /** Toward zero. */
  DOWN("down"),
  /** Toward positive infinity. */
  CEILING("ceiling"),
  /** Toward negative infinity. */
  FLOOR("floor"),
  /** No rounding allowed: an inexact result is an error (rounding_necessary). */
  UNNECESSARY("unnecessary");

  private final String wire;

  Rounding(String wire) {
    this.wire = wire;
  }

  @Override
  public String wire() {
    return wire;
  }

  /** The mode of an exact wire name, or null. */
  public static Rounding of(String text) {
    for (Rounding r : values()) {
      if (r.wire.equals(text)) {
        return r;
      }
    }
    return null;
  }

  /** Whether text is a rounding mode's exact wire name. */
  public static boolean isRounding(String text) {
    return of(text) != null;
  }

  /** Parse a wire name (surrounding whitespace ignored); an unknown name is a config error. */
  public static Rounding parse(String text) {
    String t = Fx.trimSpace(text);
    Rounding r = of(t);
    if (r == null) {
      throw EgypayException.config("unknown rounding mode `" + t + "`");
    }
    return r;
  }

  /** A rounding mode from a JSON value: the exact wire names only. */
  public static Rounding fromJson(Json value) {
    Rounding r = value instanceof Json.Str s ? of(s.value()) : null;
    if (r == null) {
      throw EgypayException.config("unknown rounding mode `" + value + "`");
    }
    return r;
  }
}
