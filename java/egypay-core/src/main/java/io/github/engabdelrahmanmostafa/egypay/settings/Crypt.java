package io.github.engabdelrahmanmostafa.egypay.settings;

import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;
import java.util.regex.Pattern;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Decrypts (and encrypts) values the way Laravel's Crypt facade does.
 *
 * <p>Crypt::encrypt($value) serializes the value with PHP's serialize() and encrypts it with the
 * application key: AES-256-CBC (or the configured cipher) with a random IV, a SHA-256 HMAC over
 * base64(iv) . base64(ciphertext), and the envelope base64(json({"iv", "value", "mac", "tag"})).
 * Crypt::encryptString($value) skips the serialization.
 *
 * <p>Decryption tries the current key first and then each previous key (key rotation); encryption
 * always uses the current key.
 */
public final class Crypt {
  private static final SecureRandom RANDOM = new SecureRandom();
  private static final Pattern HEX = Pattern.compile("(?:[0-9a-fA-F]{2})*");

  // Laravel's own decrypt messages, kept word for word.
  private static final String INVALID_PAYLOAD = "The payload is invalid.";
  private static final String INVALID_MAC = "The MAC is invalid.";
  private static final String FAILED = "Could not decrypt the data.";

  private final List<byte[]> keys;
  private final Cipher cipher;

  private Crypt(List<byte[]> keys, Cipher cipher) {
    this.keys = keys;
    this.cipher = cipher;
  }

  /**
   * A Crypt with key (base64:… as in APP_KEY, or the raw key) and AES-256-CBC. previous are older
   * keys still accepted for decryption. A key of the wrong size or with bad base64 is a config
   * error.
   */
  public static Crypt of(String key, String... previous) {
    return withCipher(key, Cipher.AES_256_CBC, previous);
  }

  /** A Crypt with key, cipher and previous keys. */
  public static Crypt withCipher(String key, Cipher cipher, String... previous) {
    List<byte[]> keys = new ArrayList<>();
    try {
      keys.add(parseKey(cipher, key));
    } catch (IllegalArgumentException e) {
      throw EgypayException.config("invalid encryption key: " + e.getMessage());
    }
    for (int i = 0; i < previous.length; i++) {
      try {
        keys.add(parseKey(cipher, previous[i]));
      } catch (IllegalArgumentException e) {
        throw EgypayException.config(
            "invalid encryption key: key "
                + (i + 1)
                + " of `APP_PREVIOUS_KEYS` isn't a valid "
                + cipher.wire().toUpperCase(Locale.ROOT)
                + " key");
      }
    }
    return new Crypt(keys, cipher);
  }

  /**
   * The application's Crypt from APP_KEY, APP_PREVIOUS_KEYS and APP_CIPHER (default aes-256-cbc).
   */
  public static Crypt fromEnv() {
    return fromEnv(System::getenv);
  }

  /** The application's Crypt from env; no key is a config error. */
  public static Crypt fromEnv(Function<String, String> env) {
    String key = env.apply("APP_KEY");
    if (key == null || key.isEmpty()) {
      throw EgypayException.config(
          "the application key can't be used: no application encryption key has been specified");
    }
    Cipher c = Cipher.AES_256_CBC;
    String name =
        Settings.trimSpace(env.apply("APP_CIPHER") == null ? "" : env.apply("APP_CIPHER"));
    if (!name.isEmpty()) {
      c = Cipher.parse(name);
    }
    List<String> previous = new ArrayList<>();
    String prev = env.apply("APP_PREVIOUS_KEYS");
    for (String p : (prev == null ? "" : prev).split(",", -1)) {
      String t = Settings.trimSpace(p);
      if (!t.isEmpty()) {
        previous.add(t);
      }
    }
    return withCipher(key, c, previous.toArray(String[]::new));
  }

  /** A new random key for the cipher, as base64:…. */
  public static String generateKey(Cipher c) {
    byte[] key = new byte[c.keySize()];
    RANDOM.nextBytes(key);
    return "base64:" + Base64.getEncoder().encodeToString(key);
  }

  private static byte[] parseKey(Cipher c, String key) {
    byte[] raw = key.getBytes(StandardCharsets.UTF_8);
    if (key.startsWith("base64:")) {
      raw = Settings.strictBase64(key.substring(7));
      if (raw == null) {
        throw new IllegalArgumentException("the application encryption key isn't valid base64");
      }
    }
    if (raw.length != c.keySize()) {
      throw new IllegalArgumentException(
          "the application encryption key is "
              + raw.length
              + " bytes, but "
              + c.wire().toUpperCase(Locale.ROOT)
              + " needs "
              + c.keySize());
    }
    return raw;
  }

  /** The cipher in use. */
  public Cipher cipher() {
    return cipher;
  }

  /** Names the cipher, never the keys. */
  @Override
  public String toString() {
    return "Crypt(" + cipher.wire().toUpperCase(Locale.ROOT) + ")";
  }

  /**
   * Decrypt a Crypt::encrypt payload and unserialize the PHP value inside. An invalid payload, a
   * bad MAC, another key, or a PHP value other than scalars and arrays is a config error.
   */
  public Json decrypt(String payload) {
    return Php.unserialize(decryptString(payload));
  }

  /** Decrypt a Crypt::encryptString payload. Errors as {@link #decrypt}. */
  public String decryptString(String payload) {
    try {
      return decryptInner(payload);
    } catch (Failure e) {
      throw EgypayException.config("cannot decrypt a value: " + e.getMessage());
    }
  }

  /** Encrypt like Crypt::encrypt($value). */
  public String encrypt(Object value) {
    return encryptString(Php.serialize(value));
  }

  /** Encrypt like Crypt::encryptString($value). */
  public String encryptString(String value) {
    byte[] iv = new byte[cipher.ivSize()];
    RANDOM.nextBytes(iv);
    byte[] key = keys.get(0);
    byte[] ciphertext;
    byte[] tag = new byte[0];
    byte[] plain = value.getBytes(StandardCharsets.UTF_8);
    try {
      if (cipher.isAead()) {
        javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        c.init(
            javax.crypto.Cipher.ENCRYPT_MODE,
            new SecretKeySpec(key, "AES"),
            new GCMParameterSpec(128, iv));
        byte[] out = c.doFinal(plain);
        ciphertext = Arrays.copyOfRange(out, 0, out.length - 16);
        tag = Arrays.copyOfRange(out, out.length - 16, out.length);
      } else {
        javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/CBC/PKCS5Padding");
        c.init(
            javax.crypto.Cipher.ENCRYPT_MODE,
            new SecretKeySpec(key, "AES"),
            new IvParameterSpec(iv));
        ciphertext = c.doFinal(plain);
      }
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
    String ivText = Base64.getEncoder().encodeToString(iv);
    String valueText = Base64.getEncoder().encodeToString(ciphertext);
    String mac = cipher.isAead() ? "" : HexFormat.of().formatHex(sign(key, ivText, valueText));
    Json.Obj envelope =
        Json.obj(
            "iv",
            ivText,
            "value",
            valueText,
            "mac",
            mac,
            "tag",
            Base64.getEncoder().encodeToString(tag));
    return Base64.getEncoder()
        .encodeToString(JsonCodec.encode(envelope, false).getBytes(StandardCharsets.UTF_8));
  }

  private static final class Failure extends Exception {
    private static final long serialVersionUID = 1L;

    Failure(String message) {
      super(message, null, false, false);
    }
  }

  private record Envelope(String iv, String value, String mac, String tag) {}

  private static Envelope decodeEnvelope(String payload) {
    byte[] data = Settings.strictBase64(Settings.trimSpace(payload));
    if (data == null) {
      return null;
    }
    Json fields = JsonCodec.tryDecode(data).orElse(null);
    if (!(fields instanceof Json.Obj o)) {
      return null;
    }
    String iv = field(o, "iv", true);
    String value = field(o, "value", true);
    String mac = field(o, "mac", true);
    String tag = field(o, "tag", false);
    if (iv == null || value == null || mac == null || tag == null) {
      return null;
    }
    return new Envelope(iv, value, mac, tag);
  }

  private static String field(Json.Obj o, String name, boolean required) {
    if (!o.has(name)) {
      return required ? null : "";
    }
    return o.get(name) instanceof Json.Str s ? s.value() : null;
  }

  private static byte[] sign(byte[] key, String... parts) {
    try {
      Mac mac = Mac.getInstance("HmacSHA256");
      mac.init(new SecretKeySpec(key, "HmacSHA256"));
      for (String p : parts) {
        mac.update(p.getBytes(StandardCharsets.UTF_8));
      }
      return mac.doFinal();
    } catch (GeneralSecurityException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Decrypt and remove PKCS#7 padding; null for a bad length or padding. */
  private static byte[] cbcDecrypt(byte[] key, byte[] iv, byte[] ciphertext) {
    if (ciphertext.length == 0 || ciphertext.length % 16 != 0) {
      return null;
    }
    byte[] out;
    try {
      javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/CBC/NoPadding");
      c.init(
          javax.crypto.Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
      out = c.doFinal(ciphertext);
    } catch (GeneralSecurityException e) {
      return null;
    }
    int pad = out[out.length - 1] & 0xFF;
    if (pad == 0 || pad > 16) {
      return null;
    }
    for (int i = out.length - pad; i < out.length; i++) {
      if ((out[i] & 0xFF) != pad) {
        return null;
      }
    }
    return Arrays.copyOf(out, out.length - pad);
  }

  private String decryptInner(String payload) throws Failure {
    Envelope e = decodeEnvelope(payload);
    if (e == null) {
      throw new Failure(INVALID_PAYLOAD);
    }
    byte[] iv = Settings.strictBase64(e.iv());
    byte[] ciphertext = Settings.strictBase64(e.value());
    byte[] tag = Settings.strictBase64(e.tag());
    if (iv == null || ciphertext == null || tag == null || iv.length != cipher.ivSize()) {
      throw new Failure(INVALID_PAYLOAD);
    }
    byte[] plain = null;
    if (cipher.isAead()) {
      if (tag.length != 16) {
        throw new Failure(FAILED);
      }
      byte[] input = new byte[ciphertext.length + tag.length];
      System.arraycopy(ciphertext, 0, input, 0, ciphertext.length);
      System.arraycopy(tag, 0, input, ciphertext.length, tag.length);
      for (byte[] key : keys) {
        try {
          javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
          c.init(
              javax.crypto.Cipher.DECRYPT_MODE,
              new SecretKeySpec(key, "AES"),
              new GCMParameterSpec(128, iv));
          plain = c.doFinal(input);
          break;
        } catch (GeneralSecurityException ignored) {
          // the next key
        }
      }
      if (plain == null) {
        throw new Failure(FAILED);
      }
    } else {
      if (tag.length != 0) {
        throw new Failure(FAILED);
      }
      byte[] key = null;
      if (HEX.matcher(e.mac()).matches()) {
        byte[] mac = HexFormat.of().parseHex(e.mac());
        for (byte[] k : keys) {
          if (MessageDigest.isEqual(sign(k, e.iv(), e.value()), mac)) {
            key = k;
            break;
          }
        }
      }
      if (key == null) {
        throw new Failure(INVALID_MAC);
      }
      plain = cbcDecrypt(key, iv, ciphertext);
      if (plain == null) {
        throw new Failure(FAILED);
      }
    }
    String text = Settings.utf8(plain, 0, plain.length);
    if (text == null) {
      throw new Failure(FAILED);
    }
    return text;
  }
}
