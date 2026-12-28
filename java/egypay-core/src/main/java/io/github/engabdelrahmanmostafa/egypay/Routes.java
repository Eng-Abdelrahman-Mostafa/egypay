package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Form;
import io.github.engabdelrahmanmostafa.egypay.gateway.IncomingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.ReturnOutcome;
import io.github.engabdelrahmanmostafa.egypay.gateway.Scope;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.store.PaymentTransaction;
import io.github.engabdelrahmanmostafa.egypay.store.Store;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * egypay's HTTP routes under /{prefix}: webhooks, the shared callback, the return page, the status
 * lookup (when enabled) and the routing admin routes (when enabled). They are framework-neutral: a
 * web framework turns its request into a {@link Request} (raw body bytes: webhooks need the exact
 * bytes the provider signed) and writes back the {@link Response}.
 */
public final class Routes {
  private Routes() {}

  /** The largest webhook or return body egypay reads. */
  public static final int MAX_BODY = 1 << 20;

  /**
   * An HTTP request to egypay's routes: the method, the path (without the query), the raw query
   * string (without "?"), the headers (names lower-cased; give the first value of a repeated one)
   * and the raw body.
   */
  public record Request(
      String method, String path, String rawQuery, Map<String, String> headers, byte[] body) {
    public Request {
      Map<String, String> lower = new LinkedHashMap<>();
      if (headers != null) {
        headers.forEach((k, v) -> lower.putIfAbsent(k.toLowerCase(Locale.ROOT), v));
      }
      headers = Map.copyOf(lower);
      rawQuery = rawQuery == null ? "" : rawQuery;
      body = body == null ? new byte[0] : body.clone();
    }

    /** A request for a URL with its query ("/payments/webhooks/fake?x=1"). */
    public static Request of(String method, String url, Map<String, String> headers, byte[] body) {
      int at = url.indexOf('?');
      return new Request(
          method,
          at < 0 ? url : url.substring(0, at),
          at < 0 ? "" : url.substring(at + 1),
          headers,
          body);
    }

    /** A request with a text body (UTF-8). */
    public static Request of(String method, String url, Map<String, String> headers, String body) {
      return of(method, url, headers, body == null ? null : body.getBytes(StandardCharsets.UTF_8));
    }

    /** A header's value ("" when absent). */
    public String header(String name) {
      String v = headers.get(name.toLowerCase(Locale.ROOT));
      return v == null ? "" : v;
    }

    @Override
    public byte[] body() {
      return body.clone();
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Request r
          && r.method.equals(method)
          && r.path.equals(path)
          && r.rawQuery.equals(rawQuery)
          && r.headers.equals(headers)
          && Arrays.equals(r.body, body);
    }

    @Override
    public int hashCode() {
      return 31 * java.util.Objects.hash(method, path, rawQuery, headers) + Arrays.hashCode(body);
    }

    @Override
    public String toString() {
      return "Request{" + method + " " + path + "}";
    }
  }

  /**
   * An HTTP response from egypay's routes: the status, headers by lower-cased name and the body.
   */
  public record Response(int status, Map<String, String> headers, byte[] body) {
    public Response {
      headers = Map.copyOf(headers);
      body = body == null ? new byte[0] : body.clone();
    }

    /** The body as text. */
    public String bodyText() {
      return new String(body, StandardCharsets.UTF_8);
    }

    /** A header's value (null when absent). */
    public String header(String name) {
      return headers.get(name.toLowerCase(Locale.ROOT));
    }

    @Override
    public byte[] body() {
      return body.clone();
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Response r
          && r.status == status
          && r.headers.equals(headers)
          && Arrays.equals(r.body, body);
    }

    @Override
    public int hashCode() {
      return 31 * java.util.Objects.hash(status, headers) + Arrays.hashCode(body);
    }

    @Override
    public String toString() {
      return "Response{" + status + " " + bodyText() + "}";
    }
  }

  /** A path egypay serves, for frameworks that register each one ({tenant?} optional). */
  public record RoutePath(String method, String path) {}

  /** A JSON response. */
  public static Response respondJson(int status, String body) {
    return new Response(
        status,
        Map.of("content-type", "application/json", "cache-control", "no-store"),
        body.getBytes(StandardCharsets.UTF_8));
  }

  /** A JSON error response: {"error": message}. */
  public static Response jsonError(int status, String message) {
    return respondJson(status, JsonCodec.encode(Json.obj("error", message)));
  }

  private static int statusOf(Throwable error) {
    return error instanceof EgypayException e ? e.webhookStatus() : 500;
  }

  private static String unescapeSegment(String s) {
    try {
      return URLDecoder.decode(s.replace("+", "%2B"), StandardCharsets.UTF_8);
    } catch (RuntimeException e) {
      return s;
    }
  }

  static String trimSlashes(String s) {
    int start = 0;
    int end = s.length();
    while (start < end && s.charAt(start) == '/') {
      start++;
    }
    while (end > start && s.charAt(end - 1) == '/') {
      end--;
    }
    return s.substring(start, end);
  }

  /** The paths egypay's routes take, for frameworks that register each one. */
  public static List<RoutePath> routePaths(Egypay e) {
    String prefix = "/" + trimSlashes(e.config().prefix);
    List<RoutePath> out = new ArrayList<>();
    out.add(new RoutePath("*", prefix + "/webhooks/{driver}/{tenant?}"));
    out.add(new RoutePath("*", prefix + "/callback/{tenant?}"));
    out.add(new RoutePath("*", prefix + "/return/{driver}/{tenant?}"));
    out.add(new RoutePath("GET", prefix + "/transactions/{reference}/{tenant?}"));
    if (e.config().routing.adminRoutes) {
      out.add(new RoutePath("POST", prefix + "/routing/simulate/{tenant?}"));
      out.add(new RoutePath("POST", prefix + "/routing/validate/{tenant?}"));
      out.add(new RoutePath("GET", prefix + "/routing/rules/{tenant?}"));
      out.add(new RoutePath("PUT", prefix + "/routing/rules/{id}/{tenant?}"));
    }
    return out;
  }

  /** Serve egypay's routes (paths under /{prefix}/). */
  static Response serve(Egypay e, Request r, Ctx ctx) {
    String prefix = "/" + trimSlashes(e.config().prefix) + "/";
    String path = r.path();
    if (!path.startsWith(prefix)) {
      return jsonError(404, "not found");
    }
    String rest = path.substring(prefix.length());
    List<String> segments = new ArrayList<>();
    for (String s : trimSlashes(rest).split("/", -1)) {
      segments.add(unescapeSegment(s));
    }
    String kind = segments.get(0);
    List<String> args = segments.subList(1, segments.size());
    if (kind.equals("routing")) {
      return RoutingAdmin.serve(e, r, args, ctx);
    }
    int need = kind.equals("callback") ? 0 : 1;
    if (args.size() < need || args.size() > need + 1 || (need == 1 && args.get(0).isEmpty())) {
      return jsonError(404, "not found");
    }
    String tenant = args.size() == need + 1 ? args.get(need) : "";
    Object entered = enter(e, ctx, tenant);
    if (entered instanceof Response response) {
      return response;
    }
    Commands.Owned owned = (Commands.Owned) entered;
    Ctx tctx = owned.ctx();
    Payments payments = owned.payments();
    switch (kind) {
      case "webhooks", "callback" -> {
        IncomingRequest request = incoming(r);
        Webhooks.Response response =
            kind.equals("callback")
                ? payments.handleAnyWebhook(request, tctx)
                : payments.handleWebhook(args.get(0), request, tctx);
        return new Response(
            response.status(),
            Map.of("content-type", response.contentType(), "cache-control", "no-store"),
            response.body().getBytes(StandardCharsets.UTF_8));
      }
      case "return" -> {
        String method = r.method().toUpperCase(Locale.ROOT);
        if (!method.equals("GET") && !method.equals("POST")) {
          return jsonError(405, "method not allowed");
        }
        String target;
        try {
          target = resolveReturn(payments, args.get(0), incoming(r), tctx);
        } catch (RuntimeException error) {
          return jsonError(statusOf(error), "return could not be handled");
        }
        return new Response(303, Map.of("location", target, "cache-control", "no-store"), null);
      }
      case "transactions" -> {
        String method = r.method().toUpperCase(Locale.ROOT);
        if (!method.equals("GET") && !method.equals("HEAD")) {
          return jsonError(405, "method not allowed");
        }
        if (!e.config().statusRoute) {
          return jsonError(404, "not found");
        }
        PaymentTransaction payment;
        try {
          payment = payments.find(args.get(0), tctx);
        } catch (RuntimeException error) {
          e.log()
              .error(
                  "egypay status lookup failed",
                  Map.of("error", String.valueOf(error.getMessage())));
          return jsonError(500, "status lookup failed");
        }
        if (payment == null) {
          return jsonError(404, "not found");
        }
        return respondJson(200, JsonCodec.encode(payment.frontend()));
      }
      default -> {
        return jsonError(404, "not found");
      }
    }
  }

  /**
   * Resolve the URL's tenant segment: none is the central application; a tenant needs tenancy and a
   * known tenant (404 otherwise). An {@link Commands.Owned} or a {@link Response}.
   */
  static Object enter(Egypay e, Ctx ctx, String tenant) {
    if (tenant.isEmpty()) {
      return new Commands.Owned(Tenancy.withTenant(ctx, ""), e.payments().scope(Scope.CENTRAL));
    }
    TenantResolver tenants = e.tenancy();
    if (tenants == null) {
      return jsonError(404, "unknown tenant");
    }
    Json.Obj found;
    try {
      found = tenants.tenant(ctx, tenant);
    } catch (RuntimeException error) {
      e.log()
          .error(
              "egypay could not enter the tenant",
              Map.of("tenant", tenant, "error", String.valueOf(error.getMessage())));
      return jsonError(500, "tenant could not be entered");
    }
    if (found == null) {
      return jsonError(404, "unknown tenant");
    }
    return new Commands.Owned(
        Tenancy.withTenant(ctx, tenant), e.payments().scope(Scope.tenant(tenant)));
  }

  /**
   * The provider-facing view of an HTTP request: method, lower-cased headers, the query in order
   * and the raw body (at most {@link #MAX_BODY} bytes).
   */
  public static IncomingRequest incoming(Request r) {
    byte[] body = r.body();
    if (body.length > MAX_BODY) {
      body = Arrays.copyOf(body, MAX_BODY);
    }
    IncomingRequest request = new IncomingRequest(r.method().toUpperCase(Locale.ROOT), body);
    r.headers().forEach((k, v) -> request.withHeader(k, v));
    request.query(Form.parse(r.rawQuery()));
    return request;
  }

  private static String escape(String s) {
    return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("*", "%2A").replace("%7E", "~");
  }

  /** A return page with the payment's reference (when known) and status. */
  public static String pageUrl(String base, String reference, String status) {
    List<String> parts = new ArrayList<>();
    if (!reference.isEmpty()) {
      parts.add("reference=" + escape(reference));
    }
    parts.add("status=" + escape(status));
    return base + (base.contains("?") ? "&" : "?") + String.join("&", parts);
  }

  /**
   * Handle a customer coming back from provider's page: verify the return, inquire the payment (the
   * query is never trusted to settle it) and pick the success, failure or pending page.
   */
  public static String resolveReturn(
      Payments p, String provider, IncomingRequest request, Ctx ctx) {
    String owner = p.owner(ctx);
    Egypay e = p.egypay();
    Config.ReturnConfig pages = e.config().returns;
    Driver driver = p.driverFor(owner, provider, ctx);
    ReturnOutcome outcome;
    try {
      outcome = driver.verifyReturn(request, ctx);
    } catch (RuntimeException error) {
      e.log()
          .warn(
              "egypay return failed verification",
              Map.of("provider", provider, "error", String.valueOf(error.getMessage())));
      return pageUrl(pages.pendingUrl, "", "unverified");
    }
    PaymentTransaction payment =
        Store.findForProvider(
            p.in(ctx, owner),
            owner,
            provider,
            outcome.reference(),
            outcome.providerReference(),
            null);
    if (payment == null) {
      return pageUrl(pages.pendingUrl, "", "unknown");
    }
    Status status = payment.status();
    try {
      Payments.Applied result = p.syncPayment(ctx, payment);
      if (result.payment() != null) {
        status = result.payment().status();
      }
    } catch (RuntimeException error) {
      e.log()
          .warn(
              "egypay return inquiry failed",
              Map.of(
                  "provider", provider,
                  "reference", payment.reference(),
                  "error", String.valueOf(error.getMessage())));
    }
    String page = pages.pendingUrl;
    if (status.isPaid() || status == Status.AUTHORIZED) {
      page = pages.successUrl;
    } else if (status.isUnsuccessful()) {
      page = pages.failureUrl;
    }
    return pageUrl(page, payment.reference(), status.wire());
  }
}
