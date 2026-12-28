package io.github.engabdelrahmanmostafa.egypay.json;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiConsumer;

/**
 * A lossless JSON value. Numbers keep their source text ({@link Num}), because signed strings are
 * built from those texts ({@code 100} and {@code 100.0} sign differently) and amounts can exceed
 * 2^53. Objects keep insertion order and are encoded with their keys sorted by UTF-8 bytes unless
 * asked otherwise (see {@link JsonCodec}).
 */
public sealed interface Json permits Json.Null, Json.Bool, Json.Str, Json.Num, Json.Arr, Json.Obj {

  /** JSON null. */
  Null NULL = Null.INSTANCE;

  /** JSON true. */
  Bool TRUE = new Bool(true);

  /** JSON false. */
  Bool FALSE = new Bool(false);

  /** The JSON null. */
  enum Null implements Json {
    INSTANCE;

    @Override
    public String toString() {
      return "null";
    }
  }

  /** A JSON boolean. */
  record Bool(boolean value) implements Json {
    @Override
    public String toString() {
      return value ? "true" : "false";
    }
  }

  /** A JSON string. */
  record Str(String value) implements Json {
    public Str {
      Objects.requireNonNull(value, "value");
    }

    @Override
    public String toString() {
      return JsonCodec.encode(this);
    }
  }

  /** A JSON number kept as its source text. */
  record Num(String text) implements Json {
    public Num {
      Objects.requireNonNull(text, "text");
    }

    /** The number as a long, or empty when it is not an integer within range. */
    public Optional<Long> asLong() {
      if (!JsonText.isInteger(text)) {
        return Optional.empty();
      }
      try {
        return Optional.of(Long.parseLong(text));
      } catch (NumberFormatException e) {
        return Optional.empty();
      }
    }

    /** The number as a big integer, or empty when it is not an integer. */
    public Optional<BigInteger> asBigInteger() {
      if (!JsonText.isInteger(text)) {
        return Optional.empty();
      }
      return Optional.of(new BigInteger(text));
    }

    /** The number as an exact decimal. */
    public BigDecimal asBigDecimal() {
      return new BigDecimal(text);
    }

    /** The number as a double (may lose precision). */
    public double asDouble() {
      return Double.parseDouble(text);
    }

    @Override
    public String toString() {
      return text;
    }
  }

  /** A JSON array (mutable). */
  final class Arr implements Json, Iterable<Json> {
    private final List<Json> items;

    public Arr() {
      this.items = new ArrayList<>();
    }

    public Arr(Collection<? extends Json> items) {
      this.items = new ArrayList<>(items);
    }

    public List<Json> items() {
      return items;
    }

    public int size() {
      return items.size();
    }

    public boolean isEmpty() {
      return items.isEmpty();
    }

    public Json get(int index) {
      return items.get(index);
    }

    /** Append a value (anything {@link Json#of} accepts). */
    public Arr add(Object value) {
      items.add(Json.of(value));
      return this;
    }

    @Override
    public Iterator<Json> iterator() {
      return items.iterator();
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Arr a && a.items.equals(items);
    }

    @Override
    public int hashCode() {
      return items.hashCode();
    }

    @Override
    public String toString() {
      return JsonCodec.encode(this);
    }
  }

  /** A JSON object (mutable, insertion-ordered). */
  final class Obj implements Json {
    private final LinkedHashMap<String, Json> fields;

    public Obj() {
      this.fields = new LinkedHashMap<>();
    }

    public Obj(Map<String, ? extends Json> fields) {
      this.fields = new LinkedHashMap<>(fields);
    }

    public Map<String, Json> fields() {
      return fields;
    }

    /** Set a field (anything {@link Json#of} accepts); returns this. */
    public Obj put(String key, Object value) {
      fields.put(key, Json.of(value));
      return this;
    }

    /** Set a field unless the value is null. */
    public Obj putIfNotNull(String key, Object value) {
      if (value != null) {
        fields.put(key, Json.of(value));
      }
      return this;
    }

    /** The field, or null when absent. */
    public Json get(String key) {
      return fields.get(key);
    }

    public boolean has(String key) {
      return fields.containsKey(key);
    }

    public Json remove(String key) {
      return fields.remove(key);
    }

    public Set<String> keys() {
      return fields.keySet();
    }

    public Set<Map.Entry<String, Json>> entries() {
      return fields.entrySet();
    }

    public void forEach(BiConsumer<String, Json> action) {
      fields.forEach(action);
    }

    public int size() {
      return fields.size();
    }

    public boolean isEmpty() {
      return fields.isEmpty();
    }

    /** A string field, or null when absent or not a string. */
    public String string(String key) {
      return fields.get(key) instanceof Str s ? s.value() : null;
    }

    /** A string field, or the fallback. */
    public String string(String key, String fallback) {
      String s = string(key);
      return s == null ? fallback : s;
    }

    /** An object field, or null. */
    public Obj object(String key) {
      return fields.get(key) instanceof Obj o ? o : null;
    }

    /** An object field, or an empty object. */
    public Obj objectOrEmpty(String key) {
      return fields.get(key) instanceof Obj o ? o : new Obj();
    }

    /** An array field, or null. */
    public Arr array(String key) {
      return fields.get(key) instanceof Arr a ? a : null;
    }

    /** Whether the field is JSON true. */
    public boolean isTrue(String key) {
      return fields.get(key) instanceof Bool b && b.value();
    }

    /** A deep copy. */
    public Obj copy() {
      return (Obj) Json.copy(this);
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Obj other && other.fields.equals(fields);
    }

    @Override
    public int hashCode() {
      return fields.hashCode();
    }

    @Override
    public String toString() {
      return JsonCodec.encode(this);
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Construction

  /** A new empty object. */
  static Obj obj() {
    return new Obj();
  }

  /** An object from alternating keys and values. */
  static Obj obj(Object... keysAndValues) {
    if (keysAndValues.length % 2 != 0) {
      throw new IllegalArgumentException("obj needs key/value pairs");
    }
    Obj o = new Obj();
    for (int i = 0; i < keysAndValues.length; i += 2) {
      o.put((String) keysAndValues[i], keysAndValues[i + 1]);
    }
    return o;
  }

  /** A new array of these values. */
  static Arr arr(Object... values) {
    Arr a = new Arr();
    for (Object v : values) {
      a.add(v);
    }
    return a;
  }

  /** A string value. */
  static Str str(String value) {
    return new Str(value);
  }

  /** A number from its text. */
  static Num num(String text) {
    return new Num(text);
  }

  /** A number. */
  static Num num(long value) {
    return new Num(Long.toString(value));
  }

  /** A boolean. */
  static Bool bool(boolean value) {
    return value ? TRUE : FALSE;
  }

  /**
   * The JSON value of a Java value: Json values as they are, null, strings, booleans, integral
   * numbers and BigDecimal, {@link JsonEncodable}, {@link Wire} enums (their wire name), other
   * enums (lower-case name), maps (string keys), collections and arrays, Optional, byte arrays
   * (base64), Instants (ISO-8601 with milliseconds), and records (components in snake_case).
   */
  static Json of(Object value) {
    return JsonMapper.toJson(value);
  }

  /** A deep copy of a value. */
  static Json copy(Json value) {
    if (value instanceof Obj o) {
      Obj out = new Obj();
      o.fields.forEach((k, v) -> out.fields.put(k, copy(v)));
      return out;
    }
    if (value instanceof Arr a) {
      Arr out = new Arr();
      for (Json v : a.items) {
        out.items.add(copy(v));
      }
      return out;
    }
    return value;
  }

  // ---------------------------------------------------------------------------------------------
  // Inspection

  /** Whether this is JSON null. */
  default boolean isNull() {
    return this instanceof Null;
  }

  /** The string value, or null when this is not a string. */
  default String asString() {
    return this instanceof Str s ? s.value() : null;
  }

  /** This as an object, or null. */
  default Obj asObj() {
    return this instanceof Obj o ? o : null;
  }

  /** This as an array, or null. */
  default Arr asArr() {
    return this instanceof Arr a ? a : null;
  }
}
