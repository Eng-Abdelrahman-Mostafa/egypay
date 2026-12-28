package io.github.engabdelrahmanmostafa.egypay.testing;

import io.github.engabdelrahmanmostafa.egypay.drivers.Drivers;
import io.github.engabdelrahmanmostafa.egypay.drivers.FakeGateway;
import io.github.engabdelrahmanmostafa.egypay.drivers.FawaterakGateway;
import io.github.engabdelrahmanmostafa.egypay.drivers.FawryGateway;
import io.github.engabdelrahmanmostafa.egypay.drivers.GeideaGateway;
import io.github.engabdelrahmanmostafa.egypay.drivers.KashierGateway;
import io.github.engabdelrahmanmostafa.egypay.drivers.MyfatoorahGateway;
import io.github.engabdelrahmanmostafa.egypay.drivers.OpayGateway;
import io.github.engabdelrahmanmostafa.egypay.drivers.PaymobGateway;
import io.github.engabdelrahmanmostafa.egypay.drivers.PayskyGateway;
import io.github.engabdelrahmanmostafa.egypay.drivers.PaytabsGateway;
import io.github.engabdelrahmanmostafa.egypay.drivers.StripeGateway;
import io.github.engabdelrahmanmostafa.egypay.drivers.XpayGateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.ConfigKeys;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.IncomingRequest;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.json.JsonText;
import io.github.engabdelrahmanmostafa.egypay.signature.Signatures;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Test configurations for the built-in drivers, and webhook signing for tests. */
public final class TestConfigs {
  private TestConfigs() {}

  /** A test config for a built-in driver with placeholder credentials. */
  public static DriverConfig testConfig(String driver) {
    DriverConfig config = new DriverConfig(driver);
    ConfigKeys keys = Drivers.configKeys(driver);
    for (String key : keys.secrets()) {
      String value = "test-" + key;
      if (driver.equals("paysky")) {
        value = "74657374";
      } else if (driver.equals("fake") && key.equals("secret")) {
        value = FakeGateway.TEST_SECRET;
      } else if (driver.equals("stripe") && key.equals("secret_key")) {
        value = "sk_test_egypay";
      } else if (driver.equals("stripe") && key.equals("webhook_secret")) {
        value = "whsec_test_secret";
      }
      config.credential(key, value);
    }
    if (driver.equals("paypal")) {
      config.option("webhook_id", "1JE4291016473214C");
    }
    for (String key : keys.required()) {
      if (config.get(key) != null || config.secretOrNull(key) != null) {
        continue;
      }
      config.option(key, "test-" + key);
    }
    return config;
  }

  /** The environment that configures driver like {@link #testConfig} plus options. */
  public static Map<String, String> testEnv(String driver, Map<String, String> options) {
    DriverConfig config = testConfig(driver);
    ConfigKeys keys = Drivers.configKeys(driver);
    String prefix = "EGYPAY_" + DriverConfig.envName(driver) + "_";
    Map<String, String> env = new LinkedHashMap<>();
    List<String> all = new ArrayList<>(keys.secrets());
    all.addAll(keys.options());
    for (String key : all) {
      String secret = config.secretOrNull(key);
      if (secret != null) {
        env.put(prefix + key.toUpperCase(Locale.ROOT), secret);
      } else {
        String value = config.get(key);
        if (value != null) {
          env.put(prefix + key.toUpperCase(Locale.ROOT), value);
        }
      }
    }
    if (options != null) {
      for (Map.Entry<String, String> e : options.entrySet()) {
        env.put(prefix + e.getKey().toUpperCase(Locale.ROOT), e.getValue());
      }
    }
    return env;
  }

  /**
   * Sign payload (the provider's own webhook body, see the {@code * /webhook_paid.json} fixtures)
   * the way the config's driver signs webhooks (every built-in driver but PayPal, which signs with
   * its own private key). XPay and Stripe webhooks are signed at the current time.
   */
  public static IncomingRequest signedWebhook(DriverConfig config, Object payload) {
    Json value = Json.of(payload);
    switch (config.driver()) {
      case "fake":
        return FakeGateway.webhook(config.secret("secret"), payload);
      case "paymob", "paymob_legacy":
        {
          Json obj = JsonText.pointer(value, "/obj");
          if (obj == null) {
            throw EgypayException.invalidRequest("a Paymob webhook needs `obj`");
          }
          String hmac =
              Signatures.hmacSha512Hex(
                  config.secret("hmac_secret"), PaymobGateway.transactionHmacString(obj));
          return jsonPost(value).withQuery("hmac", hmac);
        }
      case "fawry":
        {
          Json.Obj body = objectOf(value, "a Fawry notification is an object");
          body.put(
              "messageSignature",
              Signatures.sha256Hex(
                  FawryGateway.notificationString(body) + config.secret("secure_key")));
          return jsonPost(body);
        }
      case "kashier":
        {
          Json data = JsonText.pointer(value, "/data");
          if (data == null) {
            throw EgypayException.invalidRequest("a Kashier webhook needs `data`");
          }
          String sig =
              Signatures.hmacSha256Hex(
                  config.secret("api_key"), KashierGateway.webhookSignatureString(data));
          return jsonPost(value).withHeader(KashierGateway.SIGNATURE_HEADER, sig);
        }
      case "geidea":
        {
          Json.Obj body = objectOf(value, "a Geidea callback needs `order`");
          Json order = body.get("order");
          if (order == null || order == Json.NULL) {
            throw EgypayException.invalidRequest("a Geidea callback needs `order`");
          }
          String timestamp = JsonText.firstText(body, "/timeStamp", "/timestamp");
          String publicKey = config.require("public_key");
          body.put(
              "signature",
              Signatures.hmacSha256Base64(
                  config.secret("api_password"),
                  GeideaGateway.callbackString(
                      publicKey, order, timestamp == null ? "" : timestamp)));
          return jsonPost(body);
        }
      case "paysky":
        {
          List<String[]> fields = new ArrayList<>();
          if (value instanceof Json.Obj o) {
            o.forEach(
                (k, v) -> {
                  if (!k.equals("SecureHash")) {
                    fields.add(new String[] {k, JsonText.valueText(v)});
                  }
                });
          }
          return jsonPost(PayskyGateway.signedNotification(config.secret("secret_key"), fields));
        }
      case "opay":
        {
          Json.Obj body = objectOf(value, "an OPay callback needs `payload`");
          Json inner = body.get("payload");
          if (inner == null || inner == Json.NULL) {
            throw EgypayException.invalidRequest("an OPay callback needs `payload`");
          }
          body.put(
              "sha512",
              Signatures.hmacSha3512Hex(
                  config.secret("secret_key"), OpayGateway.callbackString(inner)));
          return jsonPost(body);
        }
      case "fawaterak":
        {
          Json.Obj body = value instanceof Json.Obj o ? o.copy() : Json.obj();
          String message;
          if (body.has("invoice_id")) {
            message =
                FawaterakGateway.paidHashString(
                    field(body, "invoice_id"),
                    field(body, "invoice_key"),
                    field(body, "payment_method"));
          } else {
            String method =
                body.has("paymentMethod")
                    ? field(body, "paymentMethod")
                    : field(body, "payment_method");
            message = FawaterakGateway.expiryHashString(field(body, "referenceId"), method);
          }
          body.put("hashKey", Signatures.hmacSha256Hex(config.secret("api_key"), message));
          return jsonPost(body);
        }
      case "paytabs":
        {
          byte[] body = JsonCodec.encodeBytes(value);
          return IncomingRequest.post(body)
              .withHeader("content-type", "application/json")
              .withHeader(
                  PaytabsGateway.SIGNATURE_HEADER,
                  Signatures.hmacSha256Hex(
                      config.secret("server_key").getBytes(StandardCharsets.UTF_8), body));
        }
      case "xpay":
        {
          byte[] body = JsonCodec.encodeBytes(value);
          return IncomingRequest.post(body)
              .withHeader("content-type", "application/json")
              .withHeader(
                  XpayGateway.SIGNATURE_HEADER,
                  XpayGateway.signatureHeaderFor(
                      config.secret("webhook_secret"), BigInteger.valueOf(nowSeconds()), body));
        }
      case "stripe":
        {
          String key = config.secret("webhook_secret").split(",")[0].trim();
          byte[] body = JsonCodec.encodeBytes(value);
          return IncomingRequest.post(body)
              .withHeader("content-type", "application/json")
              .withHeader(
                  StripeGateway.SIGNATURE_HEADER,
                  StripeGateway.signatureHeaderValue(key, nowSeconds(), body));
        }
      case "myfatoorah":
        {
          Long code = JsonText.toLong(JsonText.pointer(value, "/Event/Code"));
          if (!(JsonText.pointer(value, "/Event/Code") instanceof Json.Num) || code == null) {
            throw EgypayException.invalidRequest("a MyFatoorah webhook needs `Event.Code`");
          }
          Json data = JsonText.pointer(value, "/Data");
          if (data == null) {
            throw EgypayException.invalidRequest("a MyFatoorah webhook needs `Data`");
          }
          String sig =
              MyfatoorahGateway.webhookSignature(config.secret("webhook_secret"), code, data);
          if (sig == null) {
            throw EgypayException.invalidRequest("no MyFatoorah event code " + code);
          }
          return jsonPost(value)
              .withHeader(MyfatoorahGateway.SIGNATURE_HEADER, sig)
              .withHeader(MyfatoorahGateway.VERSION_HEADER, "v2");
        }
      default:
        throw EgypayException.config(
            "no webhook signing helper for driver `" + config.driver() + "`");
    }
  }

  private static IncomingRequest jsonPost(Json payload) {
    return IncomingRequest.post(JsonCodec.encodeBytes(payload))
        .withHeader("content-type", "application/json");
  }

  private static Json.Obj objectOf(Json value, String error) {
    if (!(value instanceof Json.Obj o)) {
      throw EgypayException.invalidRequest(error);
    }
    return o.copy();
  }

  private static String field(Json.Obj body, String key) {
    return body.has(key) ? JsonText.valueText(body.get(key)) : "";
  }

  private static long nowSeconds() {
    return System.currentTimeMillis() / 1000;
  }
}
