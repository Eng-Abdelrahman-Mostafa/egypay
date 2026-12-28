package io.github.engabdelrahmanmostafa.egypay.drivers;

import io.github.engabdelrahmanmostafa.egypay.gateway.ConfigKeys;
import io.github.engabdelrahmanmostafa.egypay.gateway.Gateway;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;

/**
 * The driver registry: the built-in drivers (each {@code <Name>Gateway} class in this package lists
 * its names in {@code constructors()}) plus any registered at runtime.
 */
public final class Drivers {
  private Drivers() {}

  /** The built-in drivers, in the order they are listed. */
  private static final List<String> NAMES =
      new CopyOnWriteArrayList<>(
          List.of(
              "paymob",
              "paymob_legacy",
              "fawry",
              "kashier",
              "geidea",
              "paysky",
              "opay",
              "fawaterak",
              "paytabs",
              "xpay",
              "myfatoorah",
              "stripe",
              "paypal",
              "fake"));

  private static final Map<String, Supplier<Gateway>> REGISTRY = load();

  private static Map<String, Supplier<Gateway>> load() {
    Map<String, Supplier<Gateway>> out = new LinkedHashMap<>();
    out.putAll(PaymobGateway.constructors());
    out.putAll(FawryGateway.constructors());
    out.putAll(KashierGateway.constructors());
    out.putAll(GeideaGateway.constructors());
    out.putAll(PayskyGateway.constructors());
    out.putAll(OpayGateway.constructors());
    out.putAll(FawaterakGateway.constructors());
    out.putAll(PaytabsGateway.constructors());
    out.putAll(XpayGateway.constructors());
    out.putAll(MyfatoorahGateway.constructors());
    out.putAll(StripeGateway.constructors());
    out.putAll(PaypalGateway.constructors());
    out.putAll(FakeGateway.constructors());
    return java.util.Collections.synchronizedMap(out);
  }

  /** The built-in driver names, in order (plus registered custom ones). */
  public static List<String> names() {
    return List.copyOf(NAMES);
  }

  /** Register a custom driver (or replace a built-in one). */
  public static void register(String name, Supplier<Gateway> build) {
    REGISTRY.put(name, build);
    if (!NAMES.contains(name)) {
      NAMES.add(name);
    }
  }

  /** Every registered driver, in order. */
  public static List<Gateway> all() {
    List<Gateway> out = new ArrayList<>();
    for (String name : NAMES) {
      Supplier<Gateway> b = REGISTRY.get(name);
      if (b != null) {
        out.add(b.get());
      }
    }
    return out;
  }

  /** A driver by name, or null. */
  public static Gateway lookup(String name) {
    Supplier<Gateway> b = REGISTRY.get(name);
    return b == null ? null : b.get();
  }

  /** The config keys a driver reads (empty for an unknown driver). */
  public static ConfigKeys configKeys(String name) {
    Gateway g = lookup(name);
    return g != null ? g.configKeys() : new ConfigKeys(List.of(), List.of(), List.of());
  }
}
