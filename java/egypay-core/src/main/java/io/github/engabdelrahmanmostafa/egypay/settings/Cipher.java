package io.github.engabdelrahmanmostafa.egypay.settings;

import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.json.Wire;
import java.util.Locale;

/** The ciphers Laravel's encrypter supports. */
public enum Cipher implements Wire {
  AES_128_CBC("aes-128-cbc", 16, false),
  /** Laravel's default cipher. */
  AES_256_CBC("aes-256-cbc", 32, false),
  AES_128_GCM("aes-128-gcm", 16, true),
  AES_256_GCM("aes-256-gcm", 32, true);

  private final String wire;
  private final int keySize;
  private final boolean aead;

  Cipher(String wire, int keySize, boolean aead) {
    this.wire = wire;
    this.keySize = keySize;
    this.aead = aead;
  }

  @Override
  public String wire() {
    return wire;
  }

  /** The key length in bytes. */
  public int keySize() {
    return keySize;
  }

  boolean isAead() {
    return aead;
  }

  int ivSize() {
    return aead ? 12 : 16;
  }

  /** Parse a cipher name (any case), as APP_CIPHER holds it. */
  public static Cipher parse(String name) {
    String c = name.toLowerCase(Locale.ROOT);
    for (Cipher v : values()) {
      if (v.wire.equals(c)) {
        return v;
      }
    }
    throw EgypayException.config(
        "the cipher `"
            + name
            + "` isn't supported; supported ciphers are: aes-128-cbc, aes-256-cbc, aes-128-gcm,"
            + " aes-256-gcm");
  }
}
