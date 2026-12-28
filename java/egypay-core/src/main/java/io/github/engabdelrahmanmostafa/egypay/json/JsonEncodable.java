package io.github.engabdelrahmanmostafa.egypay.json;

/** A value with its own JSON form. */
public interface JsonEncodable {
  /** This value as JSON. */
  Json toJson();
}
