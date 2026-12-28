package io.github.engabdelrahmanmostafa.egypay.gateway;

import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.channels.UnresolvedAddressException;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;

/** The default transport: {@link HttpClient}, with a timeout per request. */
public final class JdkHttpTransport implements Transport {
  private static final Set<String> RESTRICTED =
      Set.of("connection", "content-length", "expect", "host", "upgrade");

  private final HttpClient client;
  private final String userAgent;

  public JdkHttpTransport() {
    this(
        HttpClient.newBuilder()
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(Duration.ofSeconds(10))
            .build(),
        "egypay-java/" + io.github.engabdelrahmanmostafa.egypay.Egypay.VERSION);
  }

  public JdkHttpTransport(HttpClient client, String userAgent) {
    this.client = client;
    this.userAgent = userAgent;
  }

  @Override
  public TransportResponse send(Ctx ctx, OutgoingRequest request) throws TransportException {
    HttpRequest.Builder b =
        HttpRequest.newBuilder(URI.create(request.url())).timeout(request.timeout());
    b.header("User-Agent", userAgent);
    for (Header h : request.headers()) {
      if (!RESTRICTED.contains(h.name().toLowerCase(Locale.ROOT))) {
        b.header(h.name(), h.value());
      }
    }
    if (!request.contentType().isEmpty()) {
      b.setHeader("Content-Type", request.contentType());
    }
    HttpRequest.BodyPublisher body =
        request.body() == null
            ? HttpRequest.BodyPublishers.noBody()
            : HttpRequest.BodyPublishers.ofByteArray(request.body());
    b.method(request.method(), body);
    try {
      HttpResponse<byte[]> res = client.send(b.build(), HttpResponse.BodyHandlers.ofByteArray());
      return new TransportResponse(res.statusCode(), res.body());
    } catch (HttpConnectTimeoutException e) {
      throw new TransportException("connect timed out", true, true);
    } catch (HttpTimeoutException e) {
      throw new TransportException("operation timed out", true, true);
    } catch (ConnectException | UnknownHostException | NoRouteToHostException e) {
      throw new TransportException(String.valueOf(e.getMessage()), false, false);
    } catch (IOException e) {
      if (e.getCause() instanceof UnresolvedAddressException
          || e.getCause() instanceof ConnectException) {
        throw new TransportException(String.valueOf(e.getMessage()), false, false);
      }
      throw new TransportException(String.valueOf(e.getMessage()), false, true);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new TransportException("interrupted", true, true);
    }
  }
}
