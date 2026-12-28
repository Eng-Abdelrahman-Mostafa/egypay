package io.github.engabdelrahmanmostafa.egypay.conformance.drivervec;

import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.signed;
import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.str;

import io.github.engabdelrahmanmostafa.egypay.conformance.Registry;
import io.github.engabdelrahmanmostafa.egypay.drivers.OpayGateway;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.signature.Signatures;
import java.util.Map;

/** The opay driver's signature and status_map functions for the vector runner. */
public final class OpayVec {
  private OpayVec() {}

  private static Json field(Json.Obj input, String key) {
    return input.has(key) ? input.get(key) : Json.NULL;
  }

  public static void register() {
    Registry.registerFuncs(
        "signature.opay",
        Map.of(
            "callback_string",
            input ->
                signed(
                    OpayGateway.callbackString(field(input, "payload")),
                    input,
                    Signatures::hmacSha3512Hex),
            "sorted",
            input -> Json.obj("json", OpayGateway.sortedJson(field(input, "value")))));
    Registry.registerFuncs(
        "status_map.opay",
        Map.of("status_of", input -> Json.obj("status", OpayGateway.statusOf(str(input, "raw")))));
  }
}
