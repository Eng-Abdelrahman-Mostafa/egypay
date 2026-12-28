package io.github.engabdelrahmanmostafa.egypay.json;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Decoding (Jackson's streaming parser, numbers kept as their source text) and encoding (compact,
 * object keys sorted by their UTF-8 bytes unless asked otherwise, strings escaped the way {@code
 * JSON.stringify} does, plus U+2028 and U+2029).
 */
public final class JsonCodec {
  private JsonCodec() {}

  private static final JsonFactory FACTORY =
      JsonFactory.builder()
          .enable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
          .streamReadConstraints(
              StreamReadConstraints.builder()
                  .maxNumberLength(100_000)
                  .maxStringLength(64 * 1024 * 1024)
                  .maxNestingDepth(1000)
                  .build())
          .build();

  /** Thrown when a text is not JSON. */
  public static final class JsonDecodeException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public JsonDecodeException(String message, Throwable cause) {
      super(message, cause);
    }
  }

  /** Decode JSON bytes (UTF-8). Throws {@link JsonDecodeException} when they are not JSON. */
  public static Json decode(byte[] data) {
    return decode(new String(data, StandardCharsets.UTF_8));
  }

  /** Decode a JSON text. Throws {@link JsonDecodeException} when it is not JSON. */
  public static Json decode(String text) {
    try (JsonParser p = FACTORY.createParser(text)) {
      JsonToken t = p.nextToken();
      if (t == null) {
        throw new JsonDecodeException("empty JSON text", null);
      }
      Json out = read(p, t);
      if (p.nextToken() != null) {
        throw new JsonDecodeException("trailing data after the JSON value", null);
      }
      return out;
    } catch (IOException e) {
      throw new JsonDecodeException(
          e instanceof com.fasterxml.jackson.core.JacksonException je
              ? je.getOriginalMessage()
              : e.getMessage(),
          e);
    }
  }

  /** Decode, or empty when it is not JSON. */
  public static Optional<Json> tryDecode(byte[] data) {
    try {
      return Optional.of(decode(data));
    } catch (JsonDecodeException e) {
      return Optional.empty();
    }
  }

  /** Decode, or empty when it is not JSON. */
  public static Optional<Json> tryDecode(String text) {
    try {
      return Optional.of(decode(text));
    } catch (JsonDecodeException e) {
      return Optional.empty();
    }
  }

  private static Json read(JsonParser p, JsonToken t) throws IOException {
    switch (t) {
      case START_OBJECT -> {
        Json.Obj o = new Json.Obj();
        Map<String, Json> fields = o.fields();
        for (JsonToken n = p.nextToken(); n != JsonToken.END_OBJECT; n = p.nextToken()) {
          String key = p.currentName();
          Json value = read(p, p.nextToken());
          fields.put(key, value);
        }
        return o;
      }
      case START_ARRAY -> {
        Json.Arr a = new Json.Arr();
        for (JsonToken n = p.nextToken(); n != JsonToken.END_ARRAY; n = p.nextToken()) {
          a.items().add(read(p, n));
        }
        return a;
      }
      case VALUE_STRING -> {
        return new Json.Str(p.getText());
      }
      case VALUE_NUMBER_INT, VALUE_NUMBER_FLOAT -> {
        return new Json.Num(p.getText());
      }
      case VALUE_TRUE -> {
        return Json.TRUE;
      }
      case VALUE_FALSE -> {
        return Json.FALSE;
      }
      case VALUE_NULL -> {
        return Json.NULL;
      }
      default -> throw new JsonDecodeException("unexpected token " + t, null);
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Encoding

  /** Encode compact JSON with object keys sorted. */
  public static String encode(Object value) {
    return encode(value, true);
  }

  /** Encode compact JSON; keys sorted by UTF-8 bytes when {@code sortKeys}, else in order. */
  public static String encode(Object value, boolean sortKeys) {
    StringBuilder sb = new StringBuilder();
    write(Json.of(value), sortKeys, sb);
    return sb.toString();
  }

  /** Encode as UTF-8 bytes with keys sorted. */
  public static byte[] encodeBytes(Object value) {
    return encode(value, true).getBytes(StandardCharsets.UTF_8);
  }

  /** Encode as UTF-8 bytes. */
  public static byte[] encodeBytes(Object value, boolean sortKeys) {
    return encode(value, sortKeys).getBytes(StandardCharsets.UTF_8);
  }

  /** The JSON value of anything encodable, encoded and decoded again (a deep copy). */
  public static Json toValue(Object value) {
    return decode(encode(value, false));
  }

  /** Compare keys by their UTF-8 bytes (the order the other implementations sort map keys in). */
  public static final Comparator<String> KEY_ORDER = JsonCodec::compareKeys;

  /** Compare two strings by their UTF-8 bytes. */
  public static int compareKeys(String a, String b) {
    if (a.equals(b)) {
      return 0;
    }
    // Comparing code points orders the same as comparing UTF-8 bytes.
    int i = 0;
    int j = 0;
    while (i < a.length() && j < b.length()) {
      int ca = a.codePointAt(i);
      int cb = b.codePointAt(j);
      if (ca != cb) {
        return Integer.compare(ca, cb);
      }
      i += Character.charCount(ca);
      j += Character.charCount(cb);
    }
    return Integer.compare(a.length() - i, b.length() - j);
  }

  private static void write(Json value, boolean sortKeys, StringBuilder out) {
    switch (value) {
      case Json.Null n -> out.append("null");
      case Json.Bool b -> out.append(b.value() ? "true" : "false");
      case Json.Num n -> out.append(n.text());
      case Json.Str s -> writeString(s.value(), out);
      case Json.Arr a -> {
        out.append('[');
        boolean first = true;
        for (Json item : a.items()) {
          if (!first) {
            out.append(',');
          }
          first = false;
          write(item, sortKeys, out);
        }
        out.append(']');
      }
      case Json.Obj o -> {
        List<String> keys = new ArrayList<>(o.fields().keySet());
        if (sortKeys) {
          keys.sort(KEY_ORDER);
        }
        out.append('{');
        boolean first = true;
        for (String key : keys) {
          if (!first) {
            out.append(',');
          }
          first = false;
          writeString(key, out);
          out.append(':');
          write(o.fields().get(key), sortKeys, out);
        }
        out.append('}');
      }
    }
  }

  private static final char[] HEX = "0123456789abcdef".toCharArray();

  /** A string as a JSON string literal, escaped like {@code JSON.stringify} plus U+2028/9. */
  public static String quote(String s) {
    StringBuilder sb = new StringBuilder(s.length() + 2);
    writeString(s, sb);
    return sb.toString();
  }

  private static void writeString(String s, StringBuilder out) {
    out.append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        case '\b' -> out.append("\\b");
        case '\f' -> out.append("\\f");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        case '\u2028' -> out.append("\\u2028");
        case '\u2029' -> out.append("\\u2029");
        default -> {
          if (c < 0x20) {
            unicode(c, out);
          } else if (Character.isHighSurrogate(c)) {
            if (i + 1 < s.length() && Character.isLowSurrogate(s.charAt(i + 1))) {
              out.append(c).append(s.charAt(i + 1));
              i++;
            } else {
              unicode(c, out);
            }
          } else if (Character.isLowSurrogate(c)) {
            unicode(c, out);
          } else {
            out.append(c);
          }
        }
      }
    }
    out.append('"');
  }

  private static void unicode(char c, StringBuilder out) {
    out.append("\\u")
        .append(HEX[(c >> 12) & 0xF])
        .append(HEX[(c >> 8) & 0xF])
        .append(HEX[(c >> 4) & 0xF])
        .append(HEX[c & 0xF]);
  }
}
