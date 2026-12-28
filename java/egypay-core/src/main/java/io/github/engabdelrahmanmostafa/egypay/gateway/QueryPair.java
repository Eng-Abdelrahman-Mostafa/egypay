package io.github.engabdelrahmanmostafa.egypay.gateway;

/** One query or form parameter. */
public record QueryPair(String name, String value) {
  public static QueryPair of(String name, String value) {
    return new QueryPair(name, value);
  }
}
