package io.github.engabdelrahmanmostafa.egypay.routing;

import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Case handling is ASCII-only, like the reference: codes and method names are ASCII, and a
 * non-ASCII letter never folds into one. Also the small set and number helpers the routing classes
 * share.
 */
public final class Ascii {
  private Ascii() {}

  private static final BigInteger I64_MAX = BigInteger.valueOf(Long.MAX_VALUE);
  private static final BigInteger I64_MIN = BigInteger.valueOf(Long.MIN_VALUE);

  /** ASCII upper case. */
  public static String asciiUpper(String s) {
    StringBuilder b = new StringBuilder(s.length());
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      b.append(c >= 'a' && c <= 'z' ? (char) (c - 32) : c);
    }
    return b.toString();
  }

  /** ASCII lower case. */
  public static String asciiLower(String s) {
    StringBuilder b = new StringBuilder(s.length());
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      b.append(c >= 'A' && c <= 'Z' ? (char) (c + 32) : c);
    }
    return b.toString();
  }

  /** ASCII case-insensitive equality. */
  public static boolean asciiEqualFold(String a, String b) {
    return a.length() == b.length() && asciiLower(a).equals(asciiLower(b));
  }

  /** Trims white space at both ends (ASCII and Unicode white space, like JavaScript's trim). */
  public static String trimSpace(String s) {
    int start = 0;
    int end = s.length();
    while (start < end && isJsSpace(s.charAt(start))) {
      start++;
    }
    while (end > start && isJsSpace(s.charAt(end - 1))) {
      end--;
    }
    return s.substring(start, end);
  }

  private static boolean isJsSpace(char c) {
    return c == ' '
        || c == '\t'
        || c == '\n'
        || c == '\u000b'
        || c == '\f'
        || c == '\r'
        || c == '\u00a0'
        || c == '\u1680'
        || (c >= '\u2000' && c <= '\u200a')
        || c == '\u2028'
        || c == '\u2029'
        || c == '\u202f'
        || c == '\u205f'
        || c == '\u3000'
        || c == '\ufeff';
  }

  /** Sorts strings in place by their UTF-8 bytes. */
  public static void sortStrings(List<String> items) {
    items.sort(JsonCodec.KEY_ORDER);
  }

  /** Items sorted by their UTF-8 bytes and de-duplicated (a new list). */
  public static List<String> sortedSet(Collection<String> items) {
    List<String> sorted = new ArrayList<>(items);
    sortStrings(sorted);
    List<String> out = new ArrayList<>(sorted.size());
    for (int i = 0; i < sorted.size(); i++) {
      if (i == 0 || !sorted.get(i).equals(sorted.get(i - 1))) {
        out.add(sorted.get(i));
      }
    }
    return out;
  }

  /** Whether list holds item. */
  public static boolean contains(Collection<String> list, String item) {
    return list != null && list.contains(item);
  }

  /** The byte length of a string as UTF-8. */
  public static int byteLength(String s) {
    return s.getBytes(StandardCharsets.UTF_8).length;
  }

  /** Whether text is ASCII digits only (and not empty). */
  static boolean isDigits(String text) {
    if (text.isEmpty()) {
      return false;
    }
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (c < '0' || c > '9') {
        return false;
      }
    }
    return true;
  }

  /**
   * Go's strconv.ParseInt(text, 10, 64): an optional sign and ASCII digits, in range; else null.
   */
  public static Long parseInt64(String text) {
    String digits = text.startsWith("+") || text.startsWith("-") ? text.substring(1) : text;
    if (!isDigits(digits)) {
      return null;
    }
    BigInteger v = new BigInteger(text.startsWith("+") ? digits : text);
    if (v.compareTo(I64_MAX) > 0 || v.compareTo(I64_MIN) < 0) {
      return null;
    }
    return v.longValue();
  }

  /** Go's strconv.ParseUint(text, 10, bits); null when malformed or out of range. */
  public static BigInteger parseUint(String text, int bits) {
    if (!isDigits(text)) {
      return null;
    }
    BigInteger v = new BigInteger(text);
    return v.compareTo(BigInteger.ONE.shiftLeft(bits)) >= 0 ? null : v;
  }
}
