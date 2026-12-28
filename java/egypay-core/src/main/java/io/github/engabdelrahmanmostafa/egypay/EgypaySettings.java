package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.gateway.ConfigKeys;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Mode;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.routing.Route;
import io.github.engabdelrahmanmostafa.egypay.settings.Provider;
import io.github.engabdelrahmanmostafa.egypay.settings.Value;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * egypay's own settings group ({@code egypay}): the default gateway, the routing order, the mode
 * and per-gateway options, per owner, layered over the configuration.
 */
public final class EgypaySettings {
  /** egypay's own settings group. */
  public static final String GROUP = "egypay";

  private final String owner;
  private String defaultGateway;
  private List<String> route;
  private Mode mode;
  private final Map<String, Map<String, String>> gateways;

  EgypaySettings(
      String owner,
      String defaultGateway,
      List<String> route,
      Mode mode,
      Map<String, Map<String, String>> gateways) {
    this.owner = owner;
    this.defaultGateway = defaultGateway;
    this.route = route;
    this.mode = mode;
    this.gateways = gateways;
  }

  public String owner() {
    return owner;
  }

  public String defaultGateway() {
    return defaultGateway;
  }

  public List<String> route() {
    return List.copyOf(route);
  }

  public Mode mode() {
    return mode;
  }

  /** Per-gateway options (enabled, methods, …) as strings, merged over the configuration's. */
  public Map<String, Map<String, String>> gateways() {
    return gateways;
  }

  /** The routing order: route, else the default gateway alone. */
  public Route routeOrder() {
    return route.isEmpty()
        ? Route.newRoute(defaultGateway)
        : Route.newRoute(route.toArray(String[]::new));
  }

  /**
   * Apply the owner's per-gateway options to a resolved driver config (availability and display
   * only).
   */
  public void apply(DriverConfig config) {
    Map<String, String> options = gateways.get(config.name());
    if (options == null) {
      return;
    }
    for (Map.Entry<String, String> e : options.entrySet()) {
      if (ConfigKeys.COMMON_OPTIONS.contains(e.getKey())) {
        config.option(e.getKey(), e.getValue());
      }
    }
  }

  /**
   * The values of group for owner merged over every provider: central values first, then (for a
   * tenant) the tenant's values except keys a central value locked.
   */
  public static Map<String, Json> resolve(
      Ctx ctx, List<Provider> providers, String owner, String group) {
    Map<String, Json> merged = new LinkedHashMap<>();
    Set<String> locked = new HashSet<>();
    for (Provider provider : providers) {
      for (Map.Entry<String, Value> e :
          provider.load(ctx, Tenancy.CENTRAL_OWNER, group).entrySet()) {
        if (e.getValue().locked()) {
          locked.add(e.getKey());
        }
        merged.put(e.getKey(), e.getValue().value());
      }
    }
    if (!owner.equals(Tenancy.CENTRAL_OWNER)) {
      for (Provider provider : providers) {
        for (Map.Entry<String, Value> e : provider.load(ctx, owner, group).entrySet()) {
          if (!locked.contains(e.getKey())) {
            merged.put(e.getKey(), e.getValue().value());
          }
        }
      }
    }
    return merged;
  }

  /** Every provider's own stored value of one setting for owner (not merged), in provider order. */
  public static List<Value> settingValues(
      Ctx ctx, List<Provider> providers, String owner, String group, String name) {
    List<Value> out = new ArrayList<>();
    for (Provider provider : providers) {
      Value v = provider.load(ctx, owner, group).get(name);
      if (v != null) {
        out.add(v);
      }
    }
    return out;
  }

  static String settingScalar(Json value) {
    if (value instanceof Json.Str s) {
      return s.value();
    }
    if (value instanceof Json.Num n) {
      return n.text();
    }
    if (value instanceof Json.Bool b) {
      return b.value() ? "true" : "false";
    }
    if (value instanceof Json.Arr a) {
      List<String> parts = new ArrayList<>();
      for (Json item : a) {
        String text = settingScalar(item);
        if (text != null) {
          parts.add(text);
        }
      }
      return String.join(",", parts);
    }
    return null;
  }

  /** An owner's settings from merged values over base. */
  public static EgypaySettings fromMap(String owner, Config base, Map<String, Json> merged) {
    Map<String, Map<String, String>> gateways = new LinkedHashMap<>();
    for (Map.Entry<String, DriverConfig> e : base.drivers.entrySet()) {
      gateways.put(e.getKey(), new LinkedHashMap<>(e.getValue().options()));
    }
    EgypaySettings out =
        new EgypaySettings(
            owner, base.defaultGateway, new ArrayList<>(base.routing.route), base.mode, gateways);
    if (merged.get("default") instanceof Json.Str s) {
      out.defaultGateway = s.value();
    }
    Json route = merged.get("route");
    if (route == null || route == Json.NULL) {
      // the configuration's
    } else if (route instanceof Json.Arr a) {
      List<String> r = new ArrayList<>();
      for (Json item : a) {
        if (item instanceof Json.Str s) {
          r.add(s.value());
        }
      }
      out.route = r;
    } else if (route instanceof Json.Str s) {
      out.route = new ArrayList<>(DriverConfig.list(s.value()));
    } else {
      throw EgypayException.config("setting `egypay.route` must be a list");
    }
    if (merged.get("mode") instanceof Json.Str s) {
      out.mode = Mode.parse(s.value());
    }
    Json configured = merged.get("gateways");
    if (configured == null || configured == Json.NULL) {
      // the configuration's
    } else if (configured instanceof Json.Obj o) {
      for (String gatewayName : o.keys()) {
        if (!(o.get(gatewayName) instanceof Json.Obj options)) {
          throw EgypayException.config(
              "setting `egypay.gateways." + gatewayName + "` must be an object");
        }
        Map<String, String> entry =
            out.gateways.computeIfAbsent(gatewayName, k -> new LinkedHashMap<>());
        for (String key : options.keys()) {
          String text = settingScalar(options.get(key));
          if (text != null) {
            entry.put(key, text);
          }
        }
      }
    } else {
      throw EgypayException.config("setting `egypay.gateways` must be an object");
    }
    return out;
  }
}
