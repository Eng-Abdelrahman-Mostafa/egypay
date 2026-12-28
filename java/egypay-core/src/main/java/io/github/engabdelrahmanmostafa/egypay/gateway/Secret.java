package io.github.engabdelrahmanmostafa.egypay.gateway;

import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonEncodable;

/** A credential value: never printed, logged or serialized. */
public final class Secret implements JsonEncodable {
  /** What secrets print as. */
  public static final String REDACTED = "[redacted]";

  private final String value;

  public Secret(String value) {
    this.value = value == null ? "" : value;
  }

  /** The value itself. */
  public String expose() {
    return value;
  }

  public boolean isEmpty() {
    return value.trim().isEmpty();
  }

  @Override
  public String toString() {
    return REDACTED;
  }

  @Override
  public Json toJson() {
    return Json.str(REDACTED);
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof Secret s && s.value.equals(value);
  }

  @Override
  public int hashCode() {
    return value.hashCode();
  }
}
