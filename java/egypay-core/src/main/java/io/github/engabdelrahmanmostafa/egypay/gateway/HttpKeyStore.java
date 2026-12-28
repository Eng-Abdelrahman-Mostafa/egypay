package io.github.engabdelrahmanmostafa.egypay.gateway;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Fetches keys over HTTPS only, caches them (24 h), limits fetches (10 a minute) and sizes (64
 * KiB), and never follows redirects.
 */
public final class HttpKeyStore implements KeyStore {
  private record Cached(long at, byte[] bytes) {}

  private final Map<String, Cached> cache = new ConcurrentHashMap<>();
  private final Deque<Long> fetches = new ArrayDeque<>();
  private final Duration ttl;
  private final int perMinute;
  private final HttpClient client;
  private final Duration timeout;

  public HttpKeyStore() {
    this(Duration.ofHours(24), 10, Duration.ofSeconds(10));
  }

  public HttpKeyStore(Duration ttl, int perMinute, Duration timeout) {
    this.ttl = ttl;
    this.perMinute = perMinute;
    this.timeout = timeout;
    this.client =
        HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NEVER)
            .connectTimeout(timeout)
            .build();
  }

  @Override
  public byte[] fetch(Ctx ctx, String driver, String url) {
    long now = System.currentTimeMillis();
    Cached cached = cache.get(url);
    if (cached != null && now - cached.at() < ttl.toMillis()) {
      return cached.bytes();
    }
    if (!url.startsWith("https://")) {
      throw EgypayException.http(driver, "key URLs must be https", false, false);
    }
    synchronized (fetches) {
      while (!fetches.isEmpty() && now - fetches.peekFirst() >= 60_000) {
        fetches.pollFirst();
      }
      if (fetches.size() >= perMinute) {
        throw EgypayException.http(driver, "too many key fetches; retry later", false, false);
      }
      fetches.addLast(now);
    }
    HttpResponse<byte[]> res;
    try {
      res =
          client.send(
              HttpRequest.newBuilder(URI.create(url)).timeout(timeout).GET().build(),
              HttpResponse.BodyHandlers.ofByteArray());
    } catch (IOException e) {
      throw EgypayException.http(
          driver, "fetching the signing certificate failed: " + e.getMessage(), false, false);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw EgypayException.http(
          driver, "fetching the signing certificate was interrupted", false, false);
    }
    if (res.statusCode() < 200 || res.statusCode() >= 300) {
      throw EgypayException.http(
          driver, "fetching the signing certificate answered " + res.statusCode(), false, false);
    }
    byte[] bytes = res.body();
    if (bytes.length > 64 * 1024) {
      throw EgypayException.http(driver, "the signing certificate is too large", false, false);
    }
    cache.put(url, new Cached(now, bytes));
    return bytes;
  }
}
