package io.github.engabdelrahmanmostafa.egypay.conformance.drivervec;

import io.github.engabdelrahmanmostafa.egypay.conformance.Registry;
import io.github.engabdelrahmanmostafa.egypay.conformance.Vectors;
import io.github.engabdelrahmanmostafa.egypay.drivers.StripeGateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

/** The stripe driver's signature function for the vector runner. */
public final class StripeVec {
  private StripeVec() {}

  /** A verification outcome named the way the signature suites do. */
  static String verificationResult(RuntimeException error) {
    if (error == null) {
      return "verified";
    }
    if (error instanceof EgypayException e) {
      switch (e.code()) {
        case MISSING_SIGNATURE:
          return "missing_signature";
        case INVALID_SIGNATURE:
          return "invalid_signature";
        case STALE_CALLBACK:
          return "stale";
        default:
          break;
      }
    }
    return "unexpected error: " + error.getMessage();
  }

  public static void register() {
    Registry.register(
        "signature.stripe",
        c -> {
          Json.Obj input = c.input();
          List<String> secrets = new ArrayList<>();
          for (Json s : input.array("secrets")) {
            secrets.add(((Json.Str) s).value());
          }
          String header = input.get("header") instanceof Json.Str h ? h.value() : null;
          long now = Long.parseLong(Vectors.str(input, "now"));
          BigInteger tolerance = new BigInteger(Vectors.str(input, "tolerance"));
          long signedAt = 0;
          RuntimeException error = null;
          try {
            signedAt =
                StripeGateway.verifySignature(
                    "stripe",
                    header,
                    Vectors.bytes(input.get("payload_base64")),
                    secrets,
                    now,
                    tolerance);
          } catch (RuntimeException e) {
            error = e;
          }
          Json.Obj out = Json.obj("result", verificationResult(error));
          if (error == null && c.expected() instanceof Json.Obj ex && ex.has("signed_at")) {
            out.put("signed_at", Long.toString(signedAt));
          }
          return out;
        });
  }
}
