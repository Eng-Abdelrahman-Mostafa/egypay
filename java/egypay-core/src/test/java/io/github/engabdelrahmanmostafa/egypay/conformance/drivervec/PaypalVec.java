package io.github.engabdelrahmanmostafa.egypay.conformance.drivervec;

import io.github.engabdelrahmanmostafa.egypay.conformance.Registry;
import io.github.engabdelrahmanmostafa.egypay.conformance.Vectors;
import io.github.engabdelrahmanmostafa.egypay.drivers.PaypalGateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.IncomingRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.KeyStore;
import io.github.engabdelrahmanmostafa.egypay.gateway.Mode;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** The paypal driver's signature functions for the vector runner. */
public final class PaypalVec {
  private PaypalVec() {}

  /** Serves one certificate for any URL and records what was fetched. */
  private static final class RecordingKeys implements KeyStore {
    final List<String> fetched = new ArrayList<>();
    private final byte[] certificate;

    RecordingKeys(byte[] certificate) {
      this.certificate = certificate;
    }

    @Override
    public byte[] fetch(Ctx ctx, String driver, String url) {
      fetched.add(url);
      return certificate;
    }
  }

  public static void register() {
    // Verifies a delivery's transmission: {result, fetched, message?}.
    Registry.register(
        "signature.paypal",
        c -> {
          Json.Obj input = c.input();
          RecordingKeys keys =
              new RecordingKeys(
                  Files.readAllBytes(Vectors.REPO.resolve(Vectors.str(input, "certificate"))));
          String webhookId = Vectors.str(input, "webhook_id");
          DriverConfig config = new DriverConfig("paypal").option("webhook_id", webhookId);
          if ("live".equals(input.string("mode"))) {
            config.mode(Mode.LIVE);
          }
          if (input.get("accept_simulator") instanceof Json.Bool b && b.value()) {
            config.option("accept_simulator", "true");
          }
          byte[] body = Vectors.bytes(input.get("body_base64"));
          IncomingRequest request = IncomingRequest.post(body);
          Map<String, String> headers = Vectors.stringMap(input, "headers");
          headers.forEach(request::withHeader);
          long now = Long.parseLong(Vectors.str(input, "now"));
          RuntimeException error = null;
          try {
            PaypalGateway.verifyTransmission(Ctx.BACKGROUND, config, request, keys, now);
          } catch (RuntimeException e) {
            error = e;
          }
          Json.Obj out =
              Json.obj(
                  "result",
                  StripeVec.verificationResult(error),
                  "fetched",
                  !keys.fetched.isEmpty());
          if (c.expected() instanceof Json.Obj ex && ex.has("message")) {
            out.put(
                "message",
                PaypalGateway.signedMessage(
                    headers.getOrDefault("paypal-transmission-id", ""),
                    headers.getOrDefault("paypal-transmission-time", ""),
                    webhookId,
                    body));
          }
          return out;
        });
    // The CRC-32 of a body: {crc32}.
    Registry.register(
        "signature.paypal_crc32",
        c ->
            Json.obj(
                "crc32",
                Long.toString(PaypalGateway.crc32Of(Vectors.bytes(c.input().get("body"))))));
  }
}
