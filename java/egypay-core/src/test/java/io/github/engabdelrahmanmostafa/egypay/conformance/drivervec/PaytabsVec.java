package io.github.engabdelrahmanmostafa.egypay.conformance.drivervec;

import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.bytes;
import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.signed;
import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.str;
import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.stringMap;

import io.github.engabdelrahmanmostafa.egypay.conformance.Registry;
import io.github.engabdelrahmanmostafa.egypay.drivers.PaytabsGateway;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.signature.Signatures;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** The paytabs driver's signature and status_map functions for the vector runner. */
public final class PaytabsVec {
  private PaytabsVec() {}

  public static void register() {
    Registry.registerFuncs(
        "signature.paytabs",
        Map.of(
            "return_string",
            input ->
                signed(
                    PaytabsGateway.returnString(stringMap(input, "fields")),
                    input,
                    Signatures::hmacSha256Hex),
            "ipn",
            input ->
                Json.obj(
                    "signature",
                    Signatures.hmacSha256Hex(
                        str(input, "key").getBytes(StandardCharsets.UTF_8),
                        bytes(input.has("body") ? input.get("body") : Json.NULL)))));
    Registry.registerFuncs(
        "status_map.paytabs",
        Map.of(
            "status_of",
            input ->
                Json.obj(
                    "status",
                    PaytabsGateway.statusOf(
                        str(input, "response_status"), str(input, "tran_type")))));
  }
}
