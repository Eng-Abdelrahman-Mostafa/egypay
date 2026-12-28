package io.github.engabdelrahmanmostafa.egypay.store;

import io.github.engabdelrahmanmostafa.egypay.json.Wire;

/** Where a status change came from. */
public enum Source implements Wire {
  CHECKOUT("checkout"),
  WEBHOOK("webhook"),
  INQUIRY("inquiry"),
  REFUND("refund"),
  VOID("void"),
  CAPTURE("capture"),
  CANCEL("cancel"),
  MANUAL("manual"),
  MIRROR("mirror");

  private final String wire;

  Source(String wire) {
    this.wire = wire;
  }

  @Override
  public String wire() {
    return wire;
  }

  @Override
  public String toString() {
    return wire;
  }

  /** A source by name, or null. */
  public static Source parse(String value) {
    for (Source s : values()) {
      if (s.wire.equals(value)) {
        return s;
      }
    }
    return null;
  }
}
