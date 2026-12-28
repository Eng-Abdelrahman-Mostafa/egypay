package io.github.engabdelrahmanmostafa.egypay.gateway;

/** One request header. */
public record Header(String name, String value) {
  public static Header of(String name, String value) {
    return new Header(name, value);
  }
}
