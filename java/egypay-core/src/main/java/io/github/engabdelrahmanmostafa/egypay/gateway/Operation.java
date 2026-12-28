package io.github.engabdelrahmanmostafa.egypay.gateway;

import io.github.engabdelrahmanmostafa.egypay.json.Wire;

/** The operations a driver may or may not support. */
public enum Operation implements Wire {
  CHECKOUT("checkout"),
  INQUIRE("inquire"),
  REFUND("refund"),
  VOID("void"),
  CAPTURE("capture"),
  CANCEL("cancel"),
  WEBHOOK("webhook"),
  RETURN("return"),
  CHARGE_SAVED_CARD("charge_saved_card"),
  PAYOUT("payout"),
  COMPLETE("complete");

  private final String wire;

  Operation(String wire) {
    this.wire = wire;
  }

  @Override
  public String wire() {
    return wire;
  }

  /** The operation of a wire name, or null. */
  public static Operation of(String wire) {
    for (Operation o : values()) {
      if (o.wire.equals(wire)) {
        return o;
      }
    }
    return null;
  }
}
