package io.github.engabdelrahmanmostafa.egypay.gateway;

/** A line item. */
public record Item(String id, String name, String description, Money unitPrice, long quantity) {

  /** The item's total in minor units. */
  public long totalMinor() {
    return Math.multiplyExact(unitPrice.minor(), quantity);
  }
}
