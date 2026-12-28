package io.github.engabdelrahmanmostafa.egypay.json;

/** An enum constant with the name it has in JSON, the database and the specification. */
public interface Wire {
  /** The wire name ({@code partially_refunded}, {@code charge_saved_card}). */
  String wire();
}
