package io.github.engabdelrahmanmostafa.egypay.migrations;

/** A column of a table definition; the modifiers chain. */
public final class Column {
  /** The column kinds egypay's tables use. */
  public enum Kind {
    BIG_INCREMENTS,
    INCREMENTS,
    BIG_INTEGER,
    INTEGER,
    STRING,
    TEXT,
    JSON,
    BOOLEAN,
    TIMESTAMP
  }

  private final String name;
  private final Kind kind;
  private final int length;
  private boolean nullable;
  private String defaultRaw;
  private String defaultText;

  Column(String name, Kind kind, int length) {
    this.name = name;
    this.kind = kind;
    this.length = length;
  }

  public String name() {
    return name;
  }

  public Kind kind() {
    return kind;
  }

  /** The varchar length (255 unless given). */
  public int length() {
    return length;
  }

  public boolean isNullable() {
    return nullable;
  }

  /** Allows NULL. */
  public Column nullable() {
    nullable = true;
    return this;
  }

  /** A string default, written as a quoted literal. */
  public Column defaultText(String text) {
    defaultText = text;
    defaultRaw = null;
    return this;
  }

  /** A raw default expression (a number, a boolean), written as is. */
  public Column defaultRaw(String sql) {
    defaultRaw = sql;
    defaultText = null;
    return this;
  }

  /** A numeric default, written unquoted (0, not '0'). */
  public Column defaultNumber(long n) {
    return defaultRaw(Long.toString(n));
  }

  /** Whether a default is set. */
  public boolean hasDefault() {
    return defaultRaw != null || defaultText != null;
  }

  String defaultRawValue() {
    return defaultRaw;
  }

  String defaultTextValue() {
    return defaultText;
  }

  public boolean autoIncrement() {
    return kind == Kind.BIG_INCREMENTS || kind == Kind.INCREMENTS;
  }
}
