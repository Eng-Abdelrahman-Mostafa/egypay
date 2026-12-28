package io.github.engabdelrahmanmostafa.egypay.conformance.drivervec;

import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.bytes;
import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.str;

import io.github.engabdelrahmanmostafa.egypay.conformance.Registry;
import io.github.engabdelrahmanmostafa.egypay.drivers.XpayGateway;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** The xpay driver's signature and status_map functions for the vector runner. */
public final class XpayVec {
  private XpayVec() {}

  public static void register() {
    Registry.registerFuncs(
        "signature.xpay",
        Map.of(
            "signature_header",
            input -> {
              String t = str(input, "timestamp");
              if (!t.matches("[+-]?\\d+")) {
                throw new IllegalArgumentException("`timestamp` must be an integer");
              }
              return Json.obj(
                  "header",
                  XpayGateway.signatureHeaderFor(
                      str(input, "secret"), new BigInteger(t), bytes(input.get("body"))));
            },
            "signed_payload",
            input ->
                Json.obj(
                    "payload",
                    new String(
                        XpayGateway.signedPayload(
                            str(input, "timestamp"), bytes(input.get("body"))),
                        StandardCharsets.UTF_8)),
            "parse_signature_header",
            input -> {
              XpayGateway.SignatureHeader parsed =
                  XpayGateway.parseSignatureHeader(str(input, "header"));
              if (parsed == null) {
                return Json.obj("parsed", null);
              }
              return Json.obj(
                  "parsed", Json.obj("timestamp", parsed.timestamp(), "v1", parsed.signatures()));
            }));
    Registry.registerFuncs(
        "status_map.xpay",
        Map.of(
            "session_status",
            input ->
                Json.obj(
                    "status",
                    XpayGateway.sessionStatus(
                        str(input, "status"), str(input, "payment_status")))));
  }
}
