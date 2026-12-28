package io.github.engabdelrahmanmostafa.egypay.gateway;

import java.util.LinkedHashMap;
import java.util.Map;

/** Keys known in advance (tests). */
public final class StaticKeyStore implements KeyStore {
  private final Map<String, byte[]> keys = new LinkedHashMap<>();

  public StaticKeyStore set(String url, byte[] bytes) {
    keys.put(url, bytes);
    return this;
  }

  @Override
  public byte[] fetch(Ctx ctx, String driver, String url) {
    byte[] b = keys.get(url);
    if (b != null) {
      return b;
    }
    throw EgypayException.http(driver, "no key for " + url, false, false);
  }
}
