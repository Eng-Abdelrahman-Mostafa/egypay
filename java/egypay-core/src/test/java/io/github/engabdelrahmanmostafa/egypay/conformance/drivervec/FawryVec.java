package io.github.engabdelrahmanmostafa.egypay.conformance.drivervec;

import io.github.engabdelrahmanmostafa.egypay.conformance.Registry;
import io.github.engabdelrahmanmostafa.egypay.conformance.Vectors;
import io.github.engabdelrahmanmostafa.egypay.drivers.FawryGateway;
import io.github.engabdelrahmanmostafa.egypay.gateway.Item;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** The fawry driver's signature and status_map functions for the vector runner. */
public final class FawryVec {
  private FawryVec() {}

  public static void register() {
    Registry.registerFuncs(
        "signature.fawry",
        Map.of(
            "notification_string",
            input ->
                Json.obj(
                    "message",
                    FawryGateway.notificationString(
                        input.get("payload") == null ? Json.NULL : input.get("payload"))),
            "checkout_string",
            input -> {
              List<Item> items = new ArrayList<>();
              if (input.get("items") instanceof Json.Arr list) {
                for (Json raw : list) {
                  Json.Obj item = raw instanceof Json.Obj o ? o : new Json.Obj();
                  long quantity = Vectors.integer(item, "quantity") & 0xFFFFFFFFL;
                  items.add(
                      new Item(
                          Vectors.str(item, "id"),
                          Vectors.str(item, "name"),
                          null,
                          Vectors.money(item.get("unit_price")),
                          quantity));
                }
              }
              return Json.obj(
                  "message",
                  FawryGateway.checkoutString(
                      Vectors.str(input, "merchant_code"),
                      Vectors.str(input, "reference"),
                      Vectors.str(input, "profile"),
                      Vectors.str(input, "return_url"),
                      items));
            }));
    Registry.registerFuncs(
        "status_map.fawry",
        Map.of(
            "status_of",
            input -> Json.obj("status", FawryGateway.statusOf(Vectors.str(input, "raw")).wire())));
  }
}
