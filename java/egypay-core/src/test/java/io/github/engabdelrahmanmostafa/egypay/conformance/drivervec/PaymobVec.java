package io.github.engabdelrahmanmostafa.egypay.conformance.drivervec;

import io.github.engabdelrahmanmostafa.egypay.conformance.Registry;
import io.github.engabdelrahmanmostafa.egypay.conformance.Vectors;
import io.github.engabdelrahmanmostafa.egypay.drivers.PaymobGateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.Status;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.signature.Signatures;
import java.util.Map;

/** The paymob driver's signature and status_map functions for the vector runner. */
public final class PaymobVec {
  private PaymobVec() {}

  public static void register() {
    Registry.registerFuncs(
        "signature.paymob",
        Map.of(
            "transaction_hmac_string",
            input ->
                Vectors.signed(
                    PaymobGateway.transactionHmacString(orNull(input.get("obj"))),
                    input,
                    Signatures::hmacSha512Hex),
            "return_hmac_string",
            input ->
                Vectors.signed(
                    PaymobGateway.returnHmacString(Vectors.stringMap(input, "query")),
                    input,
                    Signatures::hmacSha512Hex)));
    Registry.registerFuncs(
        "status_map.paymob",
        Map.of(
            "transaction_status",
            input -> {
              Map.Entry<Status, String> st =
                  PaymobGateway.transactionStatus(orNull(input.get("obj")));
              return Json.obj("status", st.getKey().wire(), "raw", st.getValue());
            }));
  }

  private static Json orNull(Json value) {
    return value == null ? Json.NULL : value;
  }
}
