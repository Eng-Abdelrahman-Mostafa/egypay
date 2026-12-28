package io.github.engabdelrahmanmostafa.egypay.settings;

import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Text helpers shared by the settings reader: Go's TrimSpace, strict base64, the Crypt envelope
 * check, stored values as text and compact ordered JSON.
 */
public final class Settings {
  private Settings() {}

  private static final Pattern BASE64 = Pattern.compile("[A-Za-z0-9+/]*={0,2}");

  /** Go's strings.TrimSpace: trims Unicode white space. */
  public static String trimSpace(String s) {
    int start = 0;
    int end = s.length();
    while (start < end && isSpace(s.charAt(start))) {
      start++;
    }
    while (end > start && isSpace(s.charAt(end - 1))) {
      end--;
    }
    return s.substring(start, end);
  }

  private static boolean isSpace(char c) {
    return c == '\t'
        || c == '\n'
        || c == 0x0B
        || c == '\f'
        || c == '\r'
        || c == ' '
        || c == 0x85
        || c == 0xA0
        || c == 0x1680
        || (c >= 0x2000 && c <= 0x200A)
        || c == 0x2028
        || c == 0x2029
        || c == 0x202F
        || c == 0x205F
        || c == 0x3000;
  }

  /**
   * Strict standard padded base64, refusing line breaks and non-canonical padding bits; null if
   * not.
   */
  static byte[] strictBase64(String text) {
    if (text.indexOf('\r') >= 0 || text.indexOf('\n') >= 0) {
      return null;
    }
    if (!BASE64.matcher(text).matches() || text.length() % 4 != 0) {
      return null;
    }
    byte[] out;
    try {
      out = Base64.getDecoder().decode(text);
    } catch (IllegalArgumentException e) {
      return null;
    }
    return Base64.getEncoder().encodeToString(out).equals(text) ? out : null;
  }

  /** The bytes as UTF-8 text, or null when they are not valid UTF-8. */
  static String utf8(byte[] bytes, int from, int to) {
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes, from, to - from))
          .toString();
    } catch (CharacterCodingException e) {
      return null;
    }
  }

  /**
   * Whether value looks like a Laravel Crypt envelope: base64 of a JSON object with iv, value and
   * mac.
   */
  public static boolean looksEncrypted(String value) {
    byte[] data = strictBase64(trimSpace(value));
    if (data == null) {
      return false;
    }
    Json envelope = JsonCodec.tryDecode(data).orElse(null);
    return envelope instanceof Json.Obj o && o.has("iv") && o.has("value") && o.has("mac");
  }

  /** Decode JSON text keeping object key order (objects are insertion-ordered). */
  public static Json decodeOrderedJson(String text) {
    return JsonCodec.decode(text);
  }

  /**
   * A stored value as text: null for null; strings as they are, numbers and booleans as JSON writes
   * them, arrays and objects as compact JSON (keys in their order).
   */
  public static String settingText(Json value) {
    if (value == null || value instanceof Json.Null) {
      return null;
    }
    if (value instanceof Json.Str s) {
      return s.value();
    }
    if (value instanceof Json.Bool b) {
      return b.value() ? "true" : "false";
    }
    if (value instanceof Json.Num n) {
      Numbers c = Numbers.classify(n.text());
      return c.invalid() ? n.text() : c.text();
    }
    return jsonText(value);
  }

  /**
   * A value as compact JSON: object keys in order, only quotes, backslashes and controls escaped.
   */
  public static String jsonText(Json value) {
    StringBuilder out = new StringBuilder();
    write(out, value);
    return out.toString();
  }

  private static void write(StringBuilder out, Json value) {
    switch (value) {
      case Json.Null n -> out.append("null");
      case Json.Bool b -> out.append(b.value() ? "true" : "false");
      case Json.Str s -> string(out, s.value());
      case Json.Num n -> {
        Numbers c = Numbers.classify(n.text());
        out.append(c.invalid() ? n.text() : c.text());
      }
      case Json.Arr a -> {
        out.append('[');
        for (int i = 0; i < a.size(); i++) {
          if (i > 0) {
            out.append(',');
          }
          write(out, a.get(i));
        }
        out.append(']');
      }
      case Json.Obj o -> {
        out.append('{');
        boolean first = true;
        for (Map.Entry<String, Json> e : o.entries()) {
          if (!first) {
            out.append(',');
          }
          first = false;
          string(out, e.getKey());
          out.append(':');
          write(out, e.getValue());
        }
        out.append('}');
      }
    }
  }

  private static void string(StringBuilder out, String s) {
    out.append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        case '\b' -> out.append("\\b");
        case '\f' -> out.append("\\f");
        default -> {
          if (c < 0x20) {
            out.append(String.format("\\u%04x", (int) c));
          } else {
            out.append(c);
          }
        }
      }
    }
    out.append('"');
  }
}
