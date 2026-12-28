package io.github.engabdelrahmanmostafa.egypay.gateway;

import io.github.engabdelrahmanmostafa.egypay.json.Wire;

/** What the provider said about a refund, void or capture. */
public enum OperationStatus implements Wire {
  SUCCEEDED("succeeded"),
  PENDING("pending"),
  FAILED("failed");

  private final String wire;

  OperationStatus(String wire) {
    this.wire = wire;
  }

  @Override
  public String wire() {
    return wire;
  }

  /** The status of a wire name, or null. */
  public static OperationStatus of(String wire) {
    for (OperationStatus s : values()) {
      if (s.wire.equals(wire)) {
        return s;
      }
    }
    return null;
  }
}
