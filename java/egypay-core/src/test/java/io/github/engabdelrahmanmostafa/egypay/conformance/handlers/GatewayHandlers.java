package io.github.engabdelrahmanmostafa.egypay.conformance.handlers;

import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.bytes;
import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.money;
import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.obj;
import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.resultJson;
import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.str;

import io.github.engabdelrahmanmostafa.egypay.conformance.FakeTransport;
import io.github.engabdelrahmanmostafa.egypay.conformance.Registry;
import io.github.engabdelrahmanmostafa.egypay.conformance.Vectors;
import io.github.engabdelrahmanmostafa.egypay.drivers.Drivers;
import io.github.engabdelrahmanmostafa.egypay.gateway.CardToken;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.ConfigKeys;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.Gateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.IncomingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Mode;
import io.github.engabdelrahmanmostafa.egypay.gateway.OutgoingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.PaymentRef;
import io.github.engabdelrahmanmostafa.egypay.gateway.RefundRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.StaticKeyStore;
import io.github.engabdelrahmanmostafa.egypay.gateway.WebhookAck;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonText;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** The {@code gateway.*} operations: drivers against canned provider answers. */
public final class GatewayHandlers {
  private GatewayHandlers() {}

  public static final List<String> OPERATIONS =
      List.of(
          "gateway.capabilities",
          "gateway.checkout",
          "gateway.inquire",
          "gateway.refund",
          "gateway.void",
          "gateway.capture",
          "gateway.cancel",
          "gateway.complete",
          "gateway.charge_saved",
          "gateway.provider_methods",
          "gateway.parse_webhook",
          "gateway.verify_webhook",
          "gateway.claims_webhook",
          "gateway.verify_return");

  /** A driver config from its vector form. */
  public static DriverConfig configFromVector(Json.Obj value) {
    String driver = str(value, "driver");
    DriverConfig config = new DriverConfig(driver, value.string("name", driver));
    if ("live".equals(value.string("mode"))) {
      config.mode(Mode.LIVE);
    }
    for (Map.Entry<String, Json> e : obj(value, "credentials").entries()) {
      config.credential(e.getKey(), JsonText.valueText(e.getValue()));
    }
    for (Map.Entry<String, Json> e : obj(value, "options").entries()) {
      config.option(e.getKey(), JsonText.valueText(e.getValue()));
    }
    return config;
  }

  /** An incoming request from its vector form. */
  public static IncomingRequest incoming(Json.Obj value) {
    byte[] body =
        value.has("body") && !value.get("body").isNull() ? bytes(value.get("body")) : new byte[0];
    IncomingRequest r = IncomingRequest.post(body);
    if (value.string("method") != null) {
      r.method(value.string("method"));
    }
    for (Map.Entry<String, Json> e : obj(value, "headers").entries()) {
      r.withHeader(e.getKey(), JsonText.valueText(e.getValue()));
    }
    if (value.get("query") instanceof Json.Arr q) {
      for (Json p : q) {
        Json.Arr pair = (Json.Arr) p;
        r.withQuery(JsonText.valueText(pair.get(0)), JsonText.valueText(pair.get(1)));
      }
    }
    return r;
  }

  /** A payment reference from its vector form. */
  public static PaymentRef paymentFromVector(Json value) {
    Json.Obj v = value instanceof Json.Obj o ? o : Json.obj();
    return new PaymentRef(
        v.string("reference", ""),
        v.string("provider_reference"),
        v.string("transaction_id"),
        money(v.get("amount")),
        v.string("save_card_for"));
  }

  public static RefundRequest refundFromVector(Json value) {
    Json.Obj v = value instanceof Json.Obj o ? o : Json.obj();
    return new RefundRequest(
        money(v.get("amount")), v.string("reason"), v.string("refund_reference", ""));
  }

  public static CardToken cardFromVector(Json value) {
    Json.Obj v = value instanceof Json.Obj o ? o : Json.obj();
    return new CardToken(v.string("token", ""))
        .lastFour(v.string("last_four"))
        .brand(v.string("brand"))
        .expiryMonth(intOrNull(v.get("expiry_month")))
        .expiryYear(intOrNull(v.get("expiry_year")))
        .providerCustomer(v.string("provider_customer"))
        .kind(v.string("kind", "card"));
  }

  private static Integer intOrNull(Json v) {
    if (v == null || v.isNull()) {
      return null;
    }
    return Integer.parseInt(JsonText.valueText(v));
  }

  public static Json.Obj capabilitiesJson(Gateway g) {
    ConfigKeys keys = g.configKeys();
    Json.Obj caps = (Json.Obj) Json.copy(Json.of(g.capabilities()));
    if (caps.get("currencies") instanceof Json.Obj cur) {
      for (String key : List.of("minimums", "granularity")) {
        if (cur.get(key) instanceof Json.Obj m) {
          for (String k : new ArrayList<>(m.keys())) {
            m.put(k, JsonText.valueText(m.get(k)));
          }
        }
      }
    }
    WebhookAck ack = g.webhookAck();
    return Json.obj(
        "name", g.name(),
        "config_keys",
            Json.obj(
                "secrets", keys.secrets(), "options", keys.options(), "required", keys.required()),
        "capabilities", caps,
        "webhook_tolerance", Long.toString(g.webhookTolerance()),
        "webhook_ack",
            Json.obj(
                "status", Integer.toString(ack.status()),
                "content_type", ack.contentType(),
                "body", ack.body()));
  }

  private static Gateway find(String name) {
    Gateway g = Drivers.lookup(name);
    if (g == null) {
      throw new Vectors.NotPorted("driver " + name + " is not ported yet");
    }
    return g;
  }

  private static Json execute(String op, Json.Obj input) {
    List<String> names = new ArrayList<>();
    if (input.string("driver") != null) {
      names.add(input.string("driver"));
    }
    if (input.object("config") != null && input.object("config").string("driver") != null) {
      names.add(input.object("config").string("driver"));
    }
    if (input.get("drivers") instanceof Json.Arr ds) {
      ds.forEach(d -> names.add(d.asString()));
    }
    names.forEach(GatewayHandlers::find);

    if (op.equals("gateway.capabilities")) {
      return capabilitiesJson(find(str(input, "driver")));
    }
    if (op.equals("gateway.claims_webhook")) {
      IncomingRequest request = incoming(obj(input, "request"));
      Json.Arr claimed = new Json.Arr();
      for (Json d : input.array("drivers")) {
        if (find(d.asString()).claimsWebhook(request)) {
          claimed.add(d);
        }
      }
      return Json.obj("claimed_by", claimed);
    }
    Ctx ctx0 = Ctx.BACKGROUND;
    if (input.string("now") != null) {
      Instant now = OffsetDateTime.parse(input.string("now")).toInstant();
      ctx0 = ctx0.withTime(now);
    }
    final Ctx timed = ctx0;
    DriverConfig config = configFromVector(obj(input, "config"));
    Gateway g = find(config.driver());
    switch (op) {
      case "gateway.parse_webhook":
        return resultJson(() -> g.parseWebhook(timed, config, incoming(obj(input, "request"))));
      case "gateway.verify_webhook":
        {
          StaticKeyStore keys = new StaticKeyStore();
          for (Map.Entry<String, Json> e : obj(input, "certificates").entries()) {
            keys.set(e.getKey(), Vectors.fixture(e.getValue().asString()));
          }
          return resultJson(
              () -> g.verifyWebhook(timed, config, incoming(obj(input, "request")), keys));
        }
      case "gateway.verify_return":
        return resultJson(() -> g.verifyReturn(timed, config, incoming(obj(input, "request"))));
      default:
        break;
    }
    FakeTransport fake = FakeTransport.fromVector(input.get("responses"));
    Ctx ctx = timed.withTransport(fake).withoutRetryWaits();
    Json.Obj out =
        switch (op) {
          case "gateway.checkout" ->
              resultJson(
                  () -> g.checkout(ctx, config, CheckoutRequest.parse(input.get("request"))));
          case "gateway.inquire" ->
              resultJson(() -> g.inquire(ctx, config, paymentFromVector(input.get("payment"))));
          case "gateway.refund" ->
              resultJson(
                  () ->
                      g.refund(
                          ctx,
                          config,
                          paymentFromVector(input.get("payment")),
                          refundFromVector(input.get("refund"))));
          case "gateway.void" ->
              resultJson(() -> g.voidPayment(ctx, config, paymentFromVector(input.get("payment"))));
          case "gateway.capture" ->
              resultJson(
                  () ->
                      g.capture(
                          ctx,
                          config,
                          paymentFromVector(input.get("payment")),
                          money(input.get("amount"))));
          case "gateway.cancel" ->
              resultJson(() -> g.cancel(ctx, config, paymentFromVector(input.get("payment"))));
          case "gateway.complete" ->
              resultJson(() -> g.complete(ctx, config, paymentFromVector(input.get("payment"))));
          case "gateway.charge_saved" ->
              resultJson(
                  () ->
                      g.chargeSaved(
                          ctx,
                          config,
                          CheckoutRequest.parse(input.get("request")),
                          cardFromVector(input.get("card"))));
          case "gateway.provider_methods" ->
              resultJson(() -> g.providerMethods(ctx, config, money(input.get("amount"))));
          default -> throw new IllegalArgumentException("unknown operation " + op);
        };
    Json.Arr requests = new Json.Arr();
    for (OutgoingRequest r : fake.sent) {
      if (!r.url().endsWith("/v1/oauth2/token")) {
        requests.add(FakeTransport.sentJson(r));
      }
    }
    out.put("requests", requests);
    return out;
  }

  public static void register() {
    for (String op : OPERATIONS) {
      Registry.register(op, c -> execute(op, c.input()));
    }
  }
}
