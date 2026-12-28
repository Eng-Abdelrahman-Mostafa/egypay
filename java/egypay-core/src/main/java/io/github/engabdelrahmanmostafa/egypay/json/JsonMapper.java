package io.github.engabdelrahmanmostafa.egypay.json;

import java.lang.reflect.Array;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.RecordComponent;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.Collection;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/** Java values to {@link Json} (see {@link Json#of}). */
final class JsonMapper {
  private JsonMapper() {}

  private static final DateTimeFormatter ISO_MILLIS =
      DateTimeFormatter.ofPattern("uuuu-MM-dd'T'HH:mm:ss.SSS'Z'").withZone(ZoneOffset.UTC);

  private static final Map<Class<?>, RecordComponent[]> COMPONENTS = new ConcurrentHashMap<>();
  private static final Map<String, String> SNAKE = new ConcurrentHashMap<>();

  static Json toJson(Object value) {
    if (value == null) {
      return Json.NULL;
    }
    if (value instanceof Json j) {
      return j;
    }
    if (value instanceof String s) {
      return new Json.Str(s);
    }
    if (value instanceof Boolean b) {
      return Json.bool(b);
    }
    if (value instanceof Long || value instanceof Integer || value instanceof Short) {
      return new Json.Num(value.toString());
    }
    if (value instanceof BigInteger b) {
      return new Json.Num(b.toString());
    }
    if (value instanceof BigDecimal d) {
      return new Json.Num(d.toPlainString());
    }
    if (value instanceof Double d) {
      return new Json.Num(JsonText.jsNumber(d));
    }
    if (value instanceof Float f) {
      return new Json.Num(JsonText.jsNumber(f.doubleValue()));
    }
    if (value instanceof JsonEncodable e) {
      return e.toJson();
    }
    if (value instanceof Wire w) {
      return new Json.Str(w.wire());
    }
    if (value instanceof Enum<?> e) {
      return new Json.Str(e.name().toLowerCase(java.util.Locale.ROOT));
    }
    if (value instanceof Optional<?> o) {
      return o.isPresent() ? toJson(o.get()) : Json.NULL;
    }
    if (value instanceof byte[] bytes) {
      return new Json.Str(Base64.getEncoder().encodeToString(bytes));
    }
    if (value instanceof Instant i) {
      return new Json.Str(ISO_MILLIS.format(i));
    }
    if (value instanceof Map<?, ?> m) {
      Json.Obj out = new Json.Obj();
      for (Map.Entry<?, ?> e : m.entrySet()) {
        out.fields().put(String.valueOf(e.getKey()), toJson(e.getValue()));
      }
      return out;
    }
    if (value instanceof Collection<?> c) {
      Json.Arr out = new Json.Arr();
      for (Object item : c) {
        out.items().add(toJson(item));
      }
      return out;
    }
    if (value.getClass().isArray()) {
      Json.Arr out = new Json.Arr();
      int n = Array.getLength(value);
      for (int i = 0; i < n; i++) {
        out.items().add(toJson(Array.get(value, i)));
      }
      return out;
    }
    if (value instanceof Record r) {
      return record(r);
    }
    if (value instanceof Character c) {
      return new Json.Str(c.toString());
    }
    throw new IllegalArgumentException("cannot encode " + value.getClass().getName() + " as JSON");
  }

  private static Json record(Record r) {
    RecordComponent[] components =
        COMPONENTS.computeIfAbsent(r.getClass(), c -> c.getRecordComponents());
    Json.Obj out = new Json.Obj();
    for (RecordComponent component : components) {
      Object v;
      try {
        var accessor = component.getAccessor();
        accessor.setAccessible(true);
        v = accessor.invoke(r);
      } catch (IllegalAccessException | InvocationTargetException e) {
        throw new IllegalStateException("cannot read " + component, e);
      }
      out.fields().put(snake(component.getName()), toJson(v));
    }
    return out;
  }

  /** camelCase to snake_case: {@code rawStatus} becomes {@code raw_status}. */
  static String snake(String name) {
    return SNAKE.computeIfAbsent(
        name,
        n -> {
          StringBuilder sb = new StringBuilder(n.length() + 4);
          for (int i = 0; i < n.length(); i++) {
            char ch = n.charAt(i);
            if (Character.isUpperCase(ch)) {
              sb.append('_').append(Character.toLowerCase(ch));
            } else {
              sb.append(ch);
            }
          }
          return sb.toString();
        });
  }
}
