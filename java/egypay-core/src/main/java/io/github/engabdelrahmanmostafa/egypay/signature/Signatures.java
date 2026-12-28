package io.github.engabdelrahmanmostafa.egypay.signature;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.Locale;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** The digests, encodings and constant-time comparisons drivers sign and verify with. */
public final class Signatures {
  private Signatures() {}

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] utf8(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  /** HMAC with a JCA algorithm name ({@code HmacSHA256}...). */
  public static byte[] mac(String algorithm, byte[] key, byte[] message) {
    try {
      Mac mac = Mac.getInstance(algorithm);
      // An empty HMAC key is padded with zeros, so it equals a one-zero-byte key (which the JCA
      // accepts, unlike an empty one).
      mac.init(new SecretKeySpec(key.length == 0 ? new byte[1] : key, algorithm));
      return mac.doFinal(message);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(algorithm + " is not available", e);
    }
  }

  public static byte[] hmacSha256(byte[] key, byte[] message) {
    return mac("HmacSHA256", key, message);
  }

  public static byte[] hmacSha256(String key, String message) {
    return hmacSha256(utf8(key), utf8(message));
  }

  public static String hmacSha256Hex(byte[] key, byte[] message) {
    return HEX.formatHex(hmacSha256(key, message));
  }

  public static String hmacSha256Hex(String key, String message) {
    return hmacSha256Hex(utf8(key), utf8(message));
  }

  public static String hmacSha256Base64(byte[] key, byte[] message) {
    return Base64.getEncoder().encodeToString(hmacSha256(key, message));
  }

  public static String hmacSha256Base64(String key, String message) {
    return hmacSha256Base64(utf8(key), utf8(message));
  }

  public static String hmacSha512Hex(byte[] key, byte[] message) {
    return HEX.formatHex(mac("HmacSHA512", key, message));
  }

  public static String hmacSha512Hex(String key, String message) {
    return hmacSha512Hex(utf8(key), utf8(message));
  }

  public static String hmacSha3512Hex(byte[] key, byte[] message) {
    return HEX.formatHex(mac("HmacSHA3-512", key, message));
  }

  public static String hmacSha3512Hex(String key, String message) {
    return hmacSha3512Hex(utf8(key), utf8(message));
  }

  /** A message digest ({@code SHA-256}, {@code SHA-512}, {@code MD5}...). */
  public static byte[] digest(String algorithm, byte[] message) {
    try {
      return MessageDigest.getInstance(algorithm).digest(message);
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(algorithm + " is not available", e);
    }
  }

  public static String sha256Hex(byte[] message) {
    return HEX.formatHex(digest("SHA-256", message));
  }

  public static String sha256Hex(String message) {
    return sha256Hex(utf8(message));
  }

  /** Lower-case hex of bytes. */
  public static String hex(byte[] bytes) {
    return HEX.formatHex(bytes);
  }

  /** Byte-equal in constant time (for equal lengths). */
  public static boolean constantTimeEq(byte[] a, byte[] b) {
    return a.length == b.length && MessageDigest.isEqual(a, b);
  }

  /** UTF-8 byte-equal in constant time (for equal lengths). */
  public static boolean constantTimeEq(String a, String b) {
    return constantTimeEq(utf8(a), utf8(b));
  }

  /** Hex digests equal, case- and whitespace-insensitive; an empty received value never matches. */
  public static boolean hexEq(String expected, String received) {
    String e = expected.trim().toLowerCase(Locale.ROOT);
    String r = received.trim().toLowerCase(Locale.ROOT);
    return !r.isEmpty() && constantTimeEq(e, r);
  }

  /** Exact equality (received trimmed); an empty received value never matches. */
  public static boolean exactEq(String expected, String received) {
    String r = received.trim();
    return !r.isEmpty() && constantTimeEq(expected, r);
  }

  private static boolean isAlnum(int c) {
    return (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
  }

  private static void hex2(StringBuilder out, int c) {
    out.append('%').append(String.format("%02X", c));
  }

  /** RFC 3986 percent-encoding of the UTF-8 bytes (unreserved characters kept). */
  public static String rfc3986(String value) {
    StringBuilder out = new StringBuilder();
    for (byte b : utf8(value)) {
      int c = b & 0xFF;
      if (isAlnum(c) || c == '-' || c == '_' || c == '.' || c == '~') {
        out.append((char) c);
      } else {
        hex2(out, c);
      }
    }
    return out.toString();
  }

  /** PHP's urlencode(): spaces as '+', {@code -_.} and alphanumerics kept. */
  public static String phpUrlEncode(String value) {
    StringBuilder out = new StringBuilder();
    for (byte b : utf8(value)) {
      int c = b & 0xFF;
      if (isAlnum(c) || c == '-' || c == '_' || c == '.') {
        out.append((char) c);
      } else if (c == ' ') {
        out.append('+');
      } else {
        hex2(out, c);
      }
    }
    return out.toString();
  }
}
