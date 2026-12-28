package io.github.engabdelrahmanmostafa.egypay.conformance;

import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.Form;
import io.github.engabdelrahmanmostafa.egypay.gateway.Header;
import io.github.engabdelrahmanmostafa.egypay.gateway.OutgoingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.QueryPair;
import io.github.engabdelrahmanmostafa.egypay.gateway.Transport;
import io.github.engabdelrahmanmostafa.egypay.gateway.TransportException;
import io.github.engabdelrahmanmostafa.egypay.gateway.TransportResponse;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.json.JsonText;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** The canned-provider transport the driver vectors run against. */
public final class FakeTransport implements Transport {
  private record Canned(Pattern pattern, int status, byte[] body) {}

  private final List<Canned> responses = new ArrayList<>();
  public final List<OutgoingRequest> sent = new ArrayList<>();

  /** {@code *} matches any run of characters; everything else literally. */
  public static Pattern pattern(String text) {
    StringBuilder sb = new StringBuilder("^");
    String[] parts = text.split("\\*", -1);
    for (int i = 0; i < parts.length; i++) {
      if (i > 0) {
        sb.append(".*");
      }
      sb.append(Pattern.quote(parts[i]));
    }
    return Pattern.compile(sb.append("$").toString(), Pattern.DOTALL);
  }

  public static FakeTransport fromVector(Json responses) {
    FakeTransport f = new FakeTransport();
    if (responses instanceof Json.Arr a) {
      for (Json item : a) {
        Json.Obj r = (Json.Obj) item;
        byte[] body;
        if (r.string("fixture") != null) {
          body = JsonCodec.encodeBytes(JsonCodec.decode(Vectors.fixture(r.string("fixture"))));
        } else {
          body = JsonCodec.encodeBytes(r.has("json") ? r.get("json") : Json.NULL);
        }
        Long status = r.has("status") ? JsonText.toLong(r.get("status")) : null;
        f.responses.add(
            new Canned(
                pattern(Vectors.str(r, "pattern")),
                status == null ? 200 : status.intValue(),
                body));
      }
    }
    return f;
  }

  @Override
  public TransportResponse send(Ctx ctx, OutgoingRequest request) throws TransportException {
    sent.add(request);
    for (Canned r : responses) {
      if (r.pattern.matcher(request.url()).matches()) {
        return new TransportResponse(r.status, r.body);
      }
    }
    throw new TransportException("stray request to " + request.url() + " (no fake answers it)");
  }

  private static final Set<String> CLIENT_HEADERS =
      Set.of("user-agent", "content-length", "accept-encoding", "host");

  /** A sent request in vector form. */
  public static Json.Obj sentJson(OutgoingRequest r) {
    Json.Obj headers = Json.obj();
    for (Header h : r.headers()) {
      String name = h.name().toLowerCase(Locale.ROOT);
      if (!CLIENT_HEADERS.contains(name)) {
        headers.put(name, h.value());
      }
    }
    if (!r.contentType().isEmpty()) {
      headers.put("content-type", r.contentType());
    }
    Json.Obj out = Json.obj("method", r.method(), "url", r.url(), "headers", headers);
    if (r.body() != null && r.body().length > 0) {
      String ct = headers.string("content-type", "");
      Optional<Json> json = JsonCodec.tryDecode(r.body());
      if (json.isPresent() && ct.contains("json")) {
        out.put("body", Json.obj("json", json.get()));
      } else if (ct.contains("x-www-form-urlencoded")) {
        Json.Arr form = new Json.Arr();
        for (QueryPair p : Form.parse(new String(r.body(), StandardCharsets.UTF_8))) {
          form.add(Json.arr(p.name(), p.value()));
        }
        out.put("body", Json.obj("form", form));
      } else {
        out.put("body", Vectors.bytesJson(r.body()));
      }
    }
    return out;
  }
}
