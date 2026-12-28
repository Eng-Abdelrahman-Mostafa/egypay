package io.github.engabdelrahmanmostafa.egypay.gateway;

import io.github.engabdelrahmanmostafa.egypay.json.Wire;
import java.util.Locale;

/** Where a tenant's payments are stored: the central database, or the tenant's own. */
public enum Storage implements Wire {
  CENTRAL("central"),
  SCOPED("scoped");

  private final String wire;

  Storage(String wire) {
    this.wire = wire;
  }

  @Override
  public String wire() {
    return wire;
  }

  /** Parse central, or scoped|tenant; null when unknown. */
  public static Storage parse(String value) {
    return switch (value.trim().toLowerCase(Locale.ROOT)) {
      case "central" -> CENTRAL;
      case "scoped", "tenant" -> SCOPED;
      default -> null;
    };
  }
}
