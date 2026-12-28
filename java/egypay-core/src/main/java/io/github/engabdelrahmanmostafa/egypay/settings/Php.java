package io.github.engabdelrahmanmostafa.egypay.settings;

import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/** PHP's serialize() and a safe unserialize() for scalars and arrays. */
public final class Php {
  private Php() {}

  /**
   * Serialize a value as PHP's serialize() would: strings ({@code s:<bytes>:"…";}), integers,
   * floats, booleans, null and arrays. JSON arrays are lists; JSON objects keep their key order. A
   * JSON number is an integer when it is a whole number in the signed 64-bit range, a float
   * otherwise. Other values are converted with {@link Json#of}. NaN or an infinity is a config
   * error.
   */
  public static String serialize(Object value) {
    StringBuilder out = new StringBuilder();
    into(out, value instanceof Json j ? j : Json.of(value));
    return out.toString();
  }

  private static void into(StringBuilder out, Json value) {
    switch (value) {
      case Json.Null n -> out.append("N;");
      case Json.Bool b -> out.append(b.value() ? "b:1;" : "b:0;");
      case Json.Str s -> string(out, s.value());
      case Json.Arr a -> {
        out.append("a:").append(a.size()).append(":{");
        for (int i = 0; i < a.size(); i++) {
          out.append("i:").append(i).append(';');
          into(out, a.get(i));
        }
        out.append('}');
      }
      case Json.Obj o -> {
        out.append("a:").append(o.size()).append(":{");
        for (Map.Entry<String, Json> e : o.entries()) {
          string(out, e.getKey());
          into(out, e.getValue());
        }
        out.append('}');
      }
      case Json.Num n -> {
        Numbers c = Numbers.classify(n.text());
        if (c.invalid()) {
          throw EgypayException.config(n.text() + " can't be serialized");
        }
        if (c.isInt()) {
          out.append("i:").append(c.integer()).append(';');
        } else {
          out.append("d:").append(Numbers.plainFloat(c.flt())).append(';');
        }
      }
    }
  }

  private static void string(StringBuilder out, String s) {
    out.append("s:")
        .append(s.getBytes(StandardCharsets.UTF_8).length)
        .append(":\"")
        .append(s)
        .append("\";");
  }

  /**
   * Unserialize a PHP serialize() string holding a scalar or an array of scalars and arrays: null,
   * booleans, integers, floats (always written with a point or an exponent), strings, a JSON array
   * for an array whose keys are 0..n-1 in order, and an insertion-ordered JSON object for any other
   * array (keys as text).
   *
   * <p>Objects and references are refused (PHP object injection). Malformed input, trailing bytes,
   * invalid UTF-8 or arrays nested deeper than 32 are config errors as well.
   */
  public static Json unserialize(String input) {
    Parser p = new Parser(input.getBytes(StandardCharsets.UTF_8));
    Json value = p.value();
    if (p.at != p.bytes.length) {
      throw p.error("trailing data");
    }
    return value;
  }

  private static final Pattern INTEGER = Pattern.compile("[+-]?\\d+");
  private static final Pattern SPECIAL =
      Pattern.compile("[+-]?(?:inf|infinity|nan)", Pattern.CASE_INSENSITIVE);
  private static final Pattern FORBIDDEN = Pattern.compile("[_xXpP]");
  private static final BigInteger I64_MIN = BigInteger.valueOf(Long.MIN_VALUE);
  private static final BigInteger I64_MAX = BigInteger.valueOf(Long.MAX_VALUE);

  private static final class Parser {
    final byte[] bytes;
    int at;
    int depth;

    Parser(byte[] bytes) {
      this.bytes = bytes;
    }

    EgypayException error(String what) {
      return EgypayException.config("invalid PHP serialized value at byte " + at + ": " + what);
    }

    void expect(char c) {
      if (at < bytes.length && bytes[at] == (byte) c) {
        at++;
        return;
      }
      throw error("expected `" + c + "`");
    }

    String until(char end) {
      int start = at;
      int i = start;
      while (i < bytes.length && bytes[i] != (byte) end) {
        i++;
      }
      if (i >= bytes.length) {
        throw error("missing `" + end + "`");
      }
      at = i + 1;
      String s = Settings.utf8(bytes, start, i);
      if (s == null) {
        throw error("not UTF-8");
      }
      return s;
    }

    BigInteger integer(char end) {
      String text = until(end);
      if (INTEGER.matcher(text).matches()) {
        BigInteger n = new BigInteger(text.startsWith("+") ? text.substring(1) : text);
        if (n.compareTo(I64_MIN) >= 0 && n.compareTo(I64_MAX) <= 0) {
          return n;
        }
      }
      throw error("`" + text + "` is not an integer");
    }

    Json value() {
      if (at >= bytes.length) {
        throw error("unexpected end");
      }
      char tag = (char) (bytes[at] & 0xFF);
      at++;
      switch (tag) {
        case 'N' -> {
          expect(';');
          return Json.NULL;
        }
        case 'b' -> {
          expect(':');
          BigInteger n = integer(';');
          if (n.signum() == 0) {
            return Json.FALSE;
          }
          if (n.equals(BigInteger.ONE)) {
            return Json.TRUE;
          }
          throw error("a boolean is 0 or 1");
        }
        case 'i' -> {
          expect(':');
          return new Json.Num(integer(';').toString());
        }
        case 'd' -> {
          expect(':');
          String text = until(';');
          Double f = parseFloat(text);
          if (f == null) {
            throw error("`" + text + "` is not a float");
          }
          if (!Double.isFinite(f)) {
            throw error("a float that JSON can't hold");
          }
          return new Json.Num(Numbers.formatFloat(f));
        }
        case 's' -> {
          expect(':');
          BigInteger length = integer(':');
          if (length.signum() < 0) {
            throw error("negative string length");
          }
          expect('"');
          if (length.compareTo(BigInteger.valueOf(bytes.length - at)) > 0) {
            throw error("string longer than the input");
          }
          int end = at + length.intValueExact();
          String s = Settings.utf8(bytes, at, end);
          if (s == null) {
            throw error("string is not UTF-8");
          }
          at = end;
          expect('"');
          expect(';');
          return new Json.Str(s);
        }
        case 'a' -> {
          depth++;
          if (depth > 32) {
            throw error("nested too deeply");
          }
          expect(':');
          BigInteger count = integer(':');
          if (count.signum() < 0) {
            throw error("negative array length");
          }
          expect('{');
          List<Map.Entry<String, Json>> entries = new ArrayList<>();
          for (BigInteger i = BigInteger.ZERO; i.compareTo(count) < 0; i = i.add(BigInteger.ONE)) {
            Json k = value();
            String key;
            if (k instanceof Json.Num num) {
              key = num.text();
            } else if (k instanceof Json.Str s) {
              key = s.value();
            } else {
              throw error("array keys are integers or strings");
            }
            entries.add(new AbstractMap.SimpleEntry<>(key, value()));
          }
          expect('}');
          depth--;
          boolean list = true;
          for (int i = 0; i < entries.size(); i++) {
            if (!entries.get(i).getKey().equals(Integer.toString(i))) {
              list = false;
              break;
            }
          }
          if (list) {
            Json.Arr out = new Json.Arr();
            for (Map.Entry<String, Json> e : entries) {
              out.items().add(e.getValue());
            }
            return out;
          }
          // A repeated key keeps its first position and its last value.
          Json.Obj out = new Json.Obj();
          for (Map.Entry<String, Json> e : entries) {
            out.fields().put(e.getKey(), e.getValue());
          }
          return out;
        }
        case 'O', 'C', 'r', 'R', 'E' -> throw error("objects and references are refused");
        default -> throw error("unknown type `" + tag + "`");
      }
    }
  }

  /**
   * A decimal float parser's view of text (digits, a point, an exponent, inf, nan); null if none.
   */
  private static Double parseFloat(String text) {
    if (FORBIDDEN.matcher(text).find()) {
      return null;
    }
    if (Numbers.FLOAT.matcher(text).matches()) {
      return Double.parseDouble(text);
    }
    if (SPECIAL.matcher(text).matches()) {
      String lower = text.toLowerCase(java.util.Locale.ROOT);
      return lower.contains("nan")
          ? Double.NaN
          : text.startsWith("-") ? Double.NEGATIVE_INFINITY : Double.POSITIVE_INFINITY;
    }
    return null;
  }
}
