package io.github.engabdelrahmanmostafa.egypay.settings;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import org.junit.jupiter.api.Test;

class CryptRoundTripTest {
  @Test
  void everyCipherRoundTrips() {
    for (Cipher c : Cipher.values()) {
      Crypt crypt = Crypt.withCipher(Crypt.generateKey(c), c);
      String payload = crypt.encryptString("hello – مرحبا");
      assertTrue(Settings.looksEncrypted(payload));
      assertEquals("hello – مرحبا", crypt.decryptString(payload));
      Json value = JsonCodec.decode("{\"b\":[1,2.5,null,true],\"a\":\"x\"}");
      assertEquals(value, crypt.decrypt(crypt.encrypt(value)));
    }
  }

  @Test
  void previousKeysStillDecrypt() {
    String old = Crypt.generateKey(Cipher.AES_256_CBC);
    String payload = Crypt.of(old).encryptString("secret");
    assertEquals(
        "secret", Crypt.of(Crypt.generateKey(Cipher.AES_256_CBC), old).decryptString(payload));
    assertThrows(
        EgypayException.class,
        () -> Crypt.of(Crypt.generateKey(Cipher.AES_256_CBC)).decryptString(payload));
  }

  @Test
  void floatsKeepTheirForm() {
    assertEquals("d:0.1;", Php.serialize(JsonCodec.decode("0.1")));
    assertEquals("d:100;", Php.serialize(JsonCodec.decode("1e2")));
    assertEquals("1e16", ((Json.Num) Php.unserialize("d:1e16;")).text());
    assertEquals("5.0", ((Json.Num) Php.unserialize("d:5;")).text());
    assertEquals("1.5e-7", ((Json.Num) Php.unserialize("d:1.5e-7;")).text());
    assertFalse(Settings.looksEncrypted("plain-secret"));
  }
}
