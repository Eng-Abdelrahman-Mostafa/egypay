package io.github.engabdelrahmanmostafa.egypay.gateway;

/** Fetches verification keys (PayPal's signing certificate) by URL. */
@FunctionalInterface
public interface KeyStore {
  byte[] fetch(Ctx ctx, String driver, String url);
}
