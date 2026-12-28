package io.github.engabdelrahmanmostafa.egypay.gateway;

import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.json.JsonText;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * An HTTP request a provider sent: method, lower-cased headers, query pairs in order and the raw
 * body bytes (signatures are computed over those exact bytes).
 */
public final class IncomingRequest {
  private String method;
  private final Map<String, String> headers = new LinkedHashMap<>();
  private List<QueryPair> query = new ArrayList<>();
  private byte[] body;

  public IncomingRequest(String method, byte[] body) {
    this.method = method;
    this.body = body == null ? new byte[0] : body;
  }

  /** A POST with a body. */
  public static IncomingRequest post(byte[] body) {
    return new IncomingRequest("POST", body);
  }

  /** A POST with a UTF-8 body. */
  public static IncomingRequest post(String body) {
    return new IncomingRequest("POST", body.getBytes(StandardCharsets.UTF_8));
  }

  /** A GET with a query string ({@code a=1&b=2}). */
  public static IncomingRequest get(String query) {
    IncomingRequest r = new IncomingRequest("GET", new byte[0]);
    r.query = Form.parse(query.startsWith("?") ? query.substring(1) : query);
    return r;
  }

  public String method() {
    return method;
  }

  public IncomingRequest method(String v) {
    method = v;
    return this;
  }

  /** Headers, names lower-cased. */
  public Map<String, String> headers() {
    return headers;
  }

  public List<QueryPair> query() {
    return query;
  }

  public IncomingRequest query(List<QueryPair> pairs) {
    query = new ArrayList<>(pairs);
    return this;
  }

  public byte[] body() {
    return body;
  }

  public IncomingRequest body(byte[] v) {
    body = v == null ? new byte[0] : v;
    return this;
  }

  /** The body as UTF-8 text. */
  public String bodyText() {
    return new String(body, StandardCharsets.UTF_8);
  }

  public IncomingRequest withHeader(String name, String value) {
    headers.put(name.toLowerCase(Locale.ROOT), value);
    return this;
  }

  public IncomingRequest withQuery(String name, String value) {
    query.add(new QueryPair(name, value));
    return this;
  }

  /** A header, or null. */
  public String header(String name) {
    return headers.get(name.toLowerCase(Locale.ROOT));
  }

  /** The first query parameter with this name, or null. */
  public String queryValue(String name) {
    for (QueryPair p : query) {
      if (p.name().equals(name)) {
        return p.value();
      }
    }
    return null;
  }

  /** The body as JSON (decode error when it isn't). */
  public Json json(String driver) {
    try {
      return JsonCodec.decode(body);
    } catch (JsonCodec.JsonDecodeException e) {
      throw EgypayException.decode(driver, "the callback body is not JSON: " + e.getMessage());
    }
  }

  /** The body as a URL-encoded form, in order. */
  public List<QueryPair> form() {
    return Form.parse(bodyText());
  }

  /**
   * A callback's fields from a JSON object body (strings kept, other values as JSON text), else the
   * form body (POST), else the query.
   */
  public Map<String, String> fields() {
    Optional<Json> v = JsonCodec.tryDecode(body);
    if (v.isPresent() && v.get() instanceof Json.Obj o) {
      Map<String, String> out = new LinkedHashMap<>();
      o.forEach((k, val) -> out.put(k, JsonText.valueText(val)));
      return out;
    }
    Map<String, String> out = new LinkedHashMap<>();
    List<QueryPair> form = form();
    if (!form.isEmpty() && method.equalsIgnoreCase("POST")) {
      for (QueryPair p : form) {
        out.put(p.name(), p.value());
      }
      return out;
    }
    for (QueryPair p : query) {
      out.put(p.name(), p.value());
    }
    return out;
  }
}
