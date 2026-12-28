package io.github.engabdelrahmanmostafa.egypay.db;

import java.time.Instant;
import java.util.LinkedHashMap;

/** A result row: column label (lower case) to the driver's value, with typed readers. */
public final class Row extends LinkedHashMap<String, Object> {
  private static final long serialVersionUID = 1L;

  /** The column as text, or null. */
  public String text(String column) {
    return Database.toText(get(column));
  }

  /** The column as text, or fallback when it is null. */
  public String text(String column, String fallback) {
    String t = text(column);
    return t == null ? fallback : t;
  }

  /** The column as a long (0 when null). */
  public long longValue(String column) {
    return Database.toLong(get(column));
  }

  /** The column as a long, or null. */
  public Long longOrNull(String column) {
    return Database.toLongOrNull(get(column));
  }

  /** The column as a boolean. */
  public boolean bool(String column) {
    return Database.toBool(get(column));
  }

  /** The column as an instant (a stored UTC timestamp), or null. */
  public Instant instant(String column) {
    return Database.toInstant(get(column));
  }
}
