package io.github.engabdelrahmanmostafa.egypay.gateway;

import io.github.engabdelrahmanmostafa.egypay.db.Transactions;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

/**
 * A driver's HTTP client: refuses calls inside a database transaction (R52), retries read-only
 * calls on outages, redacts the driver's secrets from errors.
 */
public final class Http {
  private static volatile Transport defaultTransport = new JdkHttpTransport();

  /** Replace the transport used when a call's ctx names none. */
  public static void setDefaultTransport(Transport transport) {
    defaultTransport = transport;
  }

  /** The transport used when a call's ctx names none. */
  public static Transport defaultTransport() {
    return defaultTransport;
  }

  /** Pulls a provider's error code and message out of a refusal: {@code [code, message]}. */
  @FunctionalInterface
  public interface Extract extends Function<Json, String[]> {}

  private final DriverConfig config;
  private final String driver;

  public Http(DriverConfig config) {
    this.config = config;
    this.driver = config.name();
  }

  public String driver() {
    return driver;
  }

  /** A JSON value with this driver's secrets redacted. */
  public Json redact(Json value) {
    return Redact.value(value, config.secretValues());
  }

  public ProviderResponse postJson(Ctx ctx, String url, List<Header> headers, Object body) {
    return send(ctx, "POST", url, headers, JsonCodec.encodeBytes(body), "application/json", false);
  }

  public ProviderResponse postJsonReadOnly(Ctx ctx, String url, List<Header> headers, Object body) {
    return send(ctx, "POST", url, headers, JsonCodec.encodeBytes(body), "application/json", true);
  }

  public ProviderResponse postRawJson(
      Ctx ctx, String url, List<Header> headers, String body, boolean readOnly) {
    return send(
        ctx,
        "POST",
        url,
        headers,
        body.getBytes(StandardCharsets.UTF_8),
        "application/json",
        readOnly);
  }

  public ProviderResponse putJson(Ctx ctx, String url, List<Header> headers, Object body) {
    return send(ctx, "PUT", url, headers, JsonCodec.encodeBytes(body), "application/json", false);
  }

  public ProviderResponse postForm(
      Ctx ctx, String url, List<Header> headers, List<QueryPair> form) {
    return send(
        ctx,
        "POST",
        url,
        headers,
        Form.encode(form).getBytes(StandardCharsets.UTF_8),
        "application/x-www-form-urlencoded",
        false);
  }

  public ProviderResponse get(Ctx ctx, String url, List<Header> headers) {
    return get(ctx, url, headers, List.of());
  }

  public ProviderResponse get(Ctx ctx, String url, List<Header> headers, List<QueryPair> query) {
    if (!query.isEmpty()) {
      url += (url.contains("?") ? "&" : "?") + Form.encode(query);
    }
    return send(ctx, "GET", url, headers, null, "", true);
  }

  /** Send a request; read-only requests are retried (4 attempts) on outages. */
  public ProviderResponse send(
      Ctx ctx,
      String method,
      String url,
      List<Header> headers,
      byte[] body,
      String contentType,
      boolean readOnly) {
    if (Transactions.inTransaction()) {
      throw EgypayException.framework(
          "`"
              + driver
              + "`: a provider call was made inside a database transaction; call the provider"
              + " outside it");
    }
    Duration timeout =
        ctx.httpTimeout() != null && !ctx.httpTimeout().isZero() && !ctx.httpTimeout().isNegative()
            ? ctx.httpTimeout()
            : Duration.ofSeconds(30);
    List<Header> all = new ArrayList<>();
    all.add(new Header("Accept", "application/json"));
    all.addAll(headers);
    OutgoingRequest request = new OutgoingRequest(method, url, all, body, contentType, timeout);
    Transport transport = ctx.transport() != null ? ctx.transport() : defaultTransport;
    List<String> secrets = config.secretValues();
    int attempts = readOnly ? 4 : 1;
    long wait = 200;
    EgypayException lastErr = null;
    for (int attempt = 0; attempt < attempts; attempt++) {
      if (attempt > 0 && !ctx.noRetryWaits()) {
        try {
          Thread.sleep(wait);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw EgypayException.http(driver, "interrupted", true, true);
        }
        wait *= 2;
      }
      TransportResponse res;
      try {
        res = transport.send(ctx, request);
      } catch (TransportException te) {
        lastErr =
            EgypayException.http(
                driver,
                Redact.text(String.valueOf(te.getMessage()), secrets),
                te.timeout(),
                te.connected());
        continue;
      } catch (RuntimeException e) {
        lastErr =
            EgypayException.http(
                driver, Redact.text(String.valueOf(e.getMessage()), secrets), false, true);
        continue;
      }
      ProviderResponse out = convert(res);
      if (readOnly && out.status() >= 500 && attempt + 1 < attempts) {
        lastErr = null;
        continue;
      }
      return out;
    }
    throw lastErr != null ? lastErr : EgypayException.http(driver, "no answer", false, true);
  }

  /** The response when it is 2xx, else a provider error. */
  public ProviderResponse ensure(ProviderResponse response) {
    return ensure(response, null);
  }

  /** The response when it is 2xx, else a provider error (code and message by {@code extract}). */
  public ProviderResponse ensure(ProviderResponse response, Extract extract) {
    if (response.successful()) {
      return response;
    }
    throw providerError(response, extract);
  }

  /** A provider error for a refusal. */
  public EgypayException providerError(ProviderResponse response, Extract extract) {
    String code = "";
    String message = "";
    if (extract != null) {
      String[] cm = extract.apply(response.body());
      code = cm[0] == null ? "" : cm[0];
      message = cm[1] == null ? "" : cm[1];
    }
    if (message.isEmpty()) {
      message = firstCodePoints(response.text(), 300);
      if (message.isEmpty()) {
        message = "HTTP " + response.status();
      }
    }
    return EgypayException.provider(
        driver, response.status(), code, Redact.text(message, config.secretValues()));
  }

  private static String firstCodePoints(String s, int n) {
    int count = s.codePointCount(0, s.length());
    if (count <= n) {
      return s;
    }
    return s.substring(0, s.offsetByCodePoints(0, n));
  }

  /** A transport response as a provider response. */
  public static ProviderResponse convert(TransportResponse res) {
    String text = new String(res.body(), StandardCharsets.UTF_8);
    Optional<Json> body = JsonCodec.tryDecode(text);
    return body.map(json -> new ProviderResponse(res.status(), json, text, true))
        .orElseGet(() -> new ProviderResponse(res.status(), Json.str(text), text, false));
  }
}
