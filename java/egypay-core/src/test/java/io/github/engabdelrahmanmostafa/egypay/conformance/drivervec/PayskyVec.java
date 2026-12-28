package io.github.engabdelrahmanmostafa.egypay.conformance.drivervec;

import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.str;
import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.stringMap;

import io.github.engabdelrahmanmostafa.egypay.conformance.Registry;
import io.github.engabdelrahmanmostafa.egypay.drivers.PayskyGateway;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import java.util.Map;

/** The paysky driver's signature functions for the vector runner. */
public final class PayskyVec {
  private PayskyVec() {}

  public static void register() {
    Registry.registerFuncs(
        "signature.paysky",
        Map.of(
            "secure_hash",
            input ->
                Json.obj(
                    "signature",
                    PayskyGateway.secureHash(
                        str(input, "secret_hex"), stringMap(input, "fields")))));
  }
}
