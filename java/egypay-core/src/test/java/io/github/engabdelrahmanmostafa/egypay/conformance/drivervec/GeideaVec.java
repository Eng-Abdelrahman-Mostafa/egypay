package io.github.engabdelrahmanmostafa.egypay.conformance.drivervec;

import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.signed;
import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.str;

import io.github.engabdelrahmanmostafa.egypay.conformance.Registry;
import io.github.engabdelrahmanmostafa.egypay.drivers.GeideaGateway;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.signature.Signatures;
import java.util.Map;

/** The geidea driver's signature and status_map functions for the vector runner. */
public final class GeideaVec {
  private GeideaVec() {}

  public static void register() {
    Registry.registerFuncs(
        "signature.geidea",
        Map.of(
            "session_signature",
            input ->
                Json.obj(
                    "signature",
                    GeideaGateway.sessionSignature(
                        str(input, "api_password"),
                        str(input, "public_key"),
                        str(input, "amount"),
                        str(input, "currency"),
                        str(input, "reference"),
                        str(input, "timestamp"))),
            "callback_string",
            input ->
                signed(
                    GeideaGateway.callbackString(
                        str(input, "public_key"),
                        input.has("order") ? input.get("order") : Json.NULL,
                        str(input, "timestamp")),
                    input,
                    Signatures::hmacSha256Base64)));
    Registry.registerFuncs(
        "status_map.geidea",
        Map.of(
            "status_of",
            input -> {
              Object[] r =
                  GeideaGateway.statusOf(input.has("order") ? input.get("order") : Json.NULL);
              return Json.obj("status", r[0], "raw", r[1]);
            }));
  }
}
