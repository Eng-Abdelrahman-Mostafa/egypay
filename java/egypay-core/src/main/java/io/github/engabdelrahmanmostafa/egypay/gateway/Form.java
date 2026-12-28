package io.github.engabdelrahmanmostafa.egypay.gateway;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** application/x-www-form-urlencoded, the WHATWG way. */
public final class Form {
  private Form() {}

  private static boolean isHex(int c) {
    return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
  }

  /** Decode one form component: '+' is a space; bad escapes are kept as they are. */
  public static String decode(String s) {
    byte[] bytes = s.replace('+', ' ').getBytes(StandardCharsets.UTF_8);
    ByteArrayOutputStream out = new ByteArrayOutputStream(bytes.length);
    for (int i = 0; i < bytes.length; i++) {
      int c = bytes[i] & 0xFF;
      if (c == '%' && i + 2 < bytes.length && isHex(bytes[i + 1]) && isHex(bytes[i + 2])) {
        out.write(Integer.parseInt(new String(bytes, i + 1, 2, StandardCharsets.US_ASCII), 16));
        i += 2;
        continue;
      }
      out.write(c);
    }
    return out.toString(StandardCharsets.UTF_8);
  }

  /** Form pairs, in order. */
  public static List<QueryPair> parse(String text) {
    List<QueryPair> out = new ArrayList<>();
    for (String part : text.split("&", -1)) {
      if (part.isEmpty()) {
        continue;
      }
      int eq = part.indexOf('=');
      String name = eq == -1 ? part : part.substring(0, eq);
      String value = eq == -1 ? "" : part.substring(eq + 1);
      out.add(new QueryPair(decode(name), decode(value)));
    }
    return out;
  }

  private static String encodeComponent(String s) {
    StringBuilder out = new StringBuilder();
    for (byte b : s.getBytes(StandardCharsets.UTF_8)) {
      int c = b & 0xFF;
      if ((c >= 'a' && c <= 'z')
          || (c >= 'A' && c <= 'Z')
          || (c >= '0' && c <= '9')
          || c == '-'
          || c == '.'
          || c == '_'
          || c == '*') {
        out.append((char) c);
      } else if (c == ' ') {
        out.append('+');
      } else {
        out.append('%').append(String.format("%02X", c));
      }
    }
    return out.toString();
  }

  /** Encode ordered pairs (spaces as '+'). */
  public static String encode(List<QueryPair> pairs) {
    StringBuilder out = new StringBuilder();
    for (QueryPair p : pairs) {
      if (!out.isEmpty()) {
        out.append('&');
      }
      out.append(encodeComponent(p.name())).append('=').append(encodeComponent(p.value()));
    }
    return out.toString();
  }
}
