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
 * The driver registry. Every built-in driver class ({@code <Name>Gateway} in this package) exposes
 * {@code public static Map<String, Supplier<Gateway>> constructors()}.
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

  private static final String[] CLASSES = {
    "Paymob",
    "Fawry",
    "Kashier",
    "Geidea",
    "Paysky",
    "Opay",
    "Fawaterak",
    "Paytabs",
    "Xpay",
    "Myfatoorah",
    "Stripe",
    "Paypal",
    "Fake"
  };

  private static final Map<String, Supplier<Gateway>> REGISTRY = load();

  @SuppressWarnings("unchecked")
  private static Map<String, Supplier<Gateway>> load() {
    Map<String, Supplier<Gateway>> out = new LinkedHashMap<>();
    for (String c : CLASSES) {
      try {
        Class<?> k = Class.forName(Drivers.class.getPackageName() + "." + c + "Gateway");
        out.putAll((Map<String, Supplier<Gateway>>) k.getMethod("constructors").invoke(null));
      } catch (ClassNotFoundException e) {
        // not built in
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException("cannot load the " + c + " driver", e);
      }
    }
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
