package io.github.engabdelrahmanmostafa.egypay.conformance.drivervec;

import io.github.engabdelrahmanmostafa.egypay.conformance.Registry;
import io.github.engabdelrahmanmostafa.egypay.conformance.Vectors;
import io.github.engabdelrahmanmostafa.egypay.drivers.KashierGateway;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.signature.Signatures;
import java.util.Map;

/** The kashier driver's signature and status_map functions for the vector runner. */
public final class KashierVec {
  private KashierVec() {}

  public static void register() {
    Registry.registerFuncs(
        "signature.kashier",
        Map.of(
            "order_hash",
            input ->
                Json.obj(
                    "signature",
                    KashierGateway.orderHash(
                        Vectors.str(input, "api_key"),
                        Vectors.str(input, "merchant_id"),
                        Vectors.str(input, "order"),
                        Vectors.str(input, "amount"),
                        Vectors.str(input, "currency"),
                        Vectors.optStr(input, "customer_reference"))),
            "tokenization_hash",
            input ->
                Json.obj(
                    "signature",
                    KashierGateway.tokenizationHash(
                        Vectors.str(input, "api_key"),
                        Vectors.str(input, "merchant_id"),
                        Vectors.str(input, "customer_reference"))),
            "webhook_signature_string",
            input ->
                Vectors.signed(
                    KashierGateway.webhookSignatureString(orNull(input.get("data"))),
                    input,
                    Signatures::hmacSha256Hex)));
    Registry.registerFuncs(
        "status_map.kashier",
        Map.of(
            "status_of",
            input -> Json.obj("status", KashierGateway.statusOf(Vectors.str(input, "raw")).wire()),
            "operation_status",
            input ->
                Json.obj(
                    "operation_status",
                    KashierGateway.operationStatus(orNull(input.get("body"))).wire())));
  }

  private static Json orNull(Json value) {
    return value == null ? Json.NULL : value;
  }
}
