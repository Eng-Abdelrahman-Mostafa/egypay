package io.github.engabdelrahmanmostafa.egypay.spring.autoconfigure;

import io.github.engabdelrahmanmostafa.egypay.Egypay;
import io.github.engabdelrahmanmostafa.egypay.Routes;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import org.springframework.web.HttpRequestHandler;

/**
 * Serves egypay's routes under {@code /{prefix}/} (webhooks, the single callback, returns, the
 * transaction status and, when enabled, the routing admin routes) by handing the raw request to
 * egypay: the method, the undecoded path, the raw query string, the headers and the raw body.
 */
public final class RouteHandler implements HttpRequestHandler {
  private final Egypay egypay;

  public RouteHandler(Egypay egypay) {
    this.egypay = egypay;
  }

  @Override
  public void handleRequest(HttpServletRequest request, HttpServletResponse response)
      throws IOException {
    Map<String, String> headers = new LinkedHashMap<>();
    for (Enumeration<String> names = request.getHeaderNames(); names.hasMoreElements(); ) {
      String name = names.nextElement();
      headers.putIfAbsent(name.toLowerCase(Locale.ROOT), request.getHeader(name));
    }
    String path = request.getRequestURI().substring(request.getContextPath().length());
    Routes.Request in =
        new Routes.Request(
            request.getMethod(),
            path,
            request.getQueryString(),
            headers,
            RawBodyFilter.body(request));
    Routes.Response out = egypay.serve(in, Ctx.BACKGROUND);
    response.setStatus(out.status());
    out.headers().forEach(response::setHeader);
    byte[] body = out.body();
    if (body.length > 0 && !request.getMethod().equalsIgnoreCase("HEAD")) {
      response.setContentLength(body.length);
      response.getOutputStream().write(body);
    }
  }
}
