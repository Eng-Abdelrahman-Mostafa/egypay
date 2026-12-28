package io.github.engabdelrahmanmostafa.egypay.conformance.drivervec;

import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.signed;
import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.str;

import io.github.engabdelrahmanmostafa.egypay.conformance.Registry;
import io.github.engabdelrahmanmostafa.egypay.drivers.FawaterakGateway;
import io.github.engabdelrahmanmostafa.egypay.signature.Signatures;
import java.util.Map;

/** The fawaterak driver's signature functions for the vector runner. */
public final class FawaterakVec {
  private FawaterakVec() {}

  public static void register() {
    Registry.registerFuncs(
        "signature.fawaterak",
        Map.of(
            "paid_hash_string",
            input ->
                signed(
                    FawaterakGateway.paidHashString(
                        str(input, "invoice_id"),
                        str(input, "invoice_key"),
                        str(input, "payment_method")),
                    input,
                    Signatures::hmacSha256Hex),
            "expiry_hash_string",
            input ->
                signed(
                    FawaterakGateway.expiryHashString(
                        str(input, "reference_id"), str(input, "payment_method")),
                    input,
                    Signatures::hmacSha256Hex)));
  }
}
