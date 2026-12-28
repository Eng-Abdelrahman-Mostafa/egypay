package io.github.engabdelrahmanmostafa.egypay.gateway;

import io.github.engabdelrahmanmostafa.egypay.json.Wire;

/** A payment's status (the {@code payment_transactions.status} values). */
public enum Status implements Wire {
  PENDING("pending"),
  REQUIRES_ACTION("requires_action"),
  AUTHORIZED("authorized"),
  PAID("paid"),
  PARTIALLY_REFUNDED("partially_refunded"),
  REFUNDED("refunded"),
  VOIDED("voided"),
  FAILED("failed"),
  EXPIRED("expired"),
  CANCELLED("cancelled");

  private final String wire;

  Status(String wire) {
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

  /** Parse a status name; invalid_request when unknown. */
  public static Status parse(String value) {
    for (Status s : values()) {
      if (s.wire.equals(value)) {
        return s;
      }
    }
    throw EgypayException.invalidRequest("`" + value + "` is not a payment status");
  }

  /** The status of a name, or null. */
  public static Status of(String value) {
    for (Status s : values()) {
      if (s.wire.equals(value)) {
        return s;
      }
    }
    return null;
  }

  /** Paid, partially refunded or refunded: money arrived. */
  public boolean isPaid() {
    return this == PAID || this == PARTIALLY_REFUNDED || this == REFUNDED;
  }

  /** Pending, requires action or authorized. */
  public boolean isOpen() {
    return this == PENDING || this == REQUIRES_ACTION || this == AUTHORIZED;
  }

  /** Failed, expired, cancelled or voided. */
  public boolean isUnsuccessful() {
    return this == FAILED || this == EXPIRED || this == CANCELLED || this == VOIDED;
  }

  private int rank() {
    return switch (this) {
      case PENDING -> 0;
      case REQUIRES_ACTION -> 1;
      case AUTHORIZED -> 2;
      case FAILED, EXPIRED, CANCELLED -> 3;
      case PAID -> 4;
      case PARTIALLY_REFUNDED -> 5;
      default -> 6;
    };
  }

  /** Whether a payment may move from this status to another (forward only, R5). */
  public boolean canTransitionTo(Status to) {
    if (this == to) {
      return false;
    }
    return switch (this) {
      case REFUNDED, VOIDED -> false;
      case FAILED, EXPIRED, CANCELLED -> to == AUTHORIZED || to == PAID;
      case PAID, PARTIALLY_REFUNDED -> to == PARTIALLY_REFUNDED || to == REFUNDED || to == VOIDED;
      case AUTHORIZED -> to != PENDING && to != REQUIRES_ACTION;
      default -> to.rank() > rank();
    };
  }
}
