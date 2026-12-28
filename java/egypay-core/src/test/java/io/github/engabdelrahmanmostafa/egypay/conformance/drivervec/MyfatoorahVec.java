package io.github.engabdelrahmanmostafa.egypay.conformance.drivervec;

import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.money;
import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.str;

import io.github.engabdelrahmanmostafa.egypay.conformance.Registry;
import io.github.engabdelrahmanmostafa.egypay.drivers.MyfatoorahGateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.Inquiry;
import io.github.engabdelrahmanmostafa.egypay.gateway.PaymentRef;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import java.util.Map;

/** The myfatoorah driver's signature and status_map functions for the vector runner. */
public final class MyfatoorahVec {
  private MyfatoorahVec() {}

  public static void register() {
    Registry.registerFuncs(
        "signature.myfatoorah",
        Map.of(
            "webhook_signature",
            input -> {
              Long code = input.get("code") instanceof Json.Num n ? n.asLong().orElse(null) : null;
              if (code == null) {
                throw new IllegalArgumentException("`input.code` must be an integer");
              }
              Json data = input.has("data") ? input.get("data") : Json.NULL;
              Json.Obj out =
                  Json.obj("message", MyfatoorahGateway.webhookSignatureString(code, data));
              if (input.get("key") instanceof Json.Str k) {
                out.put("signature", MyfatoorahGateway.webhookSignature(k.value(), code, data));
              }
              return out;
            }));
    Registry.registerFuncs(
        "status_map.myfatoorah",
        Map.of(
            "invoice_inquiry",
            input -> {
              PaymentRef payment =
                  new PaymentRef(
                      str(input, "reference"),
                      input.string("provider_reference"),
                      null,
                      money(input.get("amount")),
                      null);
              Inquiry inquiry =
                  MyfatoorahGateway.invoiceInquiry(
                      "myfatoorah",
                      input.has("invoice") ? input.get("invoice") : Json.NULL,
                      payment);
              return Json.obj("status", inquiry.status(), "raw", inquiry.rawStatus());
            }));
  }
}
