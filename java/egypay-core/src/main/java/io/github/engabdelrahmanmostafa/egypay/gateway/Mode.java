package io.github.engabdelrahmanmostafa.egypay.gateway;

import io.github.engabdelrahmanmostafa.egypay.json.Wire;
import java.util.Locale;

/** A gateway's mode. */
public enum Mode implements Wire {
  SANDBOX("sandbox"),
  LIVE("live");

  private final String wire;

  Mode(String wire) {
    this.wire = wire;
  }

  @Override
  public String wire() {
    return wire;
  }

  /** Parse sandbox|test|staging or live|production|prod; config error otherwise. */
  public static Mode parse(String value) {
    String v = value.trim().toLowerCase(Locale.ROOT);
    return switch (v) {
      case "sandbox", "test", "staging" -> SANDBOX;
      case "live", "production", "prod" -> LIVE;
      default -> throw EgypayException.config("`" + v + "` is not a mode (sandbox or live)");
    };
  }
}
