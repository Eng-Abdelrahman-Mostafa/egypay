package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.drivers.Drivers;
import io.github.engabdelrahmanmostafa.egypay.fx.FxSettings;
import io.github.engabdelrahmanmostafa.egypay.fx.Rounding;
import io.github.engabdelrahmanmostafa.egypay.gateway.ConfigKeys;
import io.github.engabdelrahmanmostafa.egypay.gateway.DriverConfig;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Mode;
import io.github.engabdelrahmanmostafa.egypay.gateway.Storage;
import io.github.engabdelrahmanmostafa.egypay.routing.Rules.RuleSet;
import io.github.engabdelrahmanmostafa.egypay.routing.RulesJson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Function;

/**
 * egypay's configuration: {@link #defaults()} holds the defaults and {@link #fromEnv} reads the
 * {@code EGYPAY_*} variables (the same names every egypay implementation reads). Do not change a
 * configuration once a manager uses it.
 */
public final class Config {
  /** How webhooks are processed. */
  public static final class WebhookConfig {
    /** Process verified webhooks on the queue instead of during the request. */
    public boolean queue = false;

    /** The queue webhook jobs run on. */
    public String queueName = "default";

    /** The replay window in seconds for signed timestamps (0: each driver's own). */
    public long tolerance = 0;

    WebhookConfig copy() {
      WebhookConfig c = new WebhookConfig();
      c.queue = queue;
      c.queueName = queueName;
      c.tolerance = tolerance;
      return c;
    }
  }

  /** Where the return route sends the payer. */
  public static final class ReturnConfig {
    public String successUrl = "/";
    public String failureUrl = "/";
    public String pendingUrl = "/";

    ReturnConfig copy() {
      ReturnConfig c = new ReturnConfig();
      c.successUrl = successUrl;
      c.failureUrl = failureUrl;
      c.pendingUrl = pendingUrl;
      return c;
    }
  }

  /** The routed checkout's settings. */
  public static final class RoutingConfig {
    /** The routed checkout's gateway order (primary first). */
    public List<String> route = new ArrayList<>();

    /** How many outages in a row open a gateway's circuit. */
    public long circuitThreshold = 5;

    /** How long (seconds) an open circuit stays open. */
    public long circuitCooldown = 60;

    /** The central routing rules from the configuration; null without any. */
    public RuleSet rules = null;

    /** Why the configured rules couldn't be read: routing fails closed until it is fixed. */
    public String rulesError = "";

    /** Read rules from the payment_routing_rules table too (EGYPAY_ROUTING_RULES_TABLE). */
    public boolean rulesTable = false;

    /** Register the routing admin routes (EGYPAY_ROUTING_ADMIN_ROUTES). */
    public boolean adminRoutes = false;

    /** The FX rounding, markup and quote lifetime. */
    public FxSettings fx = FxSettings.defaults();

    /** Static exchange rates (EGYPAY_FX_RATES). */
    public String rates = "";

    RoutingConfig copy() {
      RoutingConfig c = new RoutingConfig();
      c.route = new ArrayList<>(route);
      c.circuitThreshold = circuitThreshold;
      c.circuitCooldown = circuitCooldown;
      c.rules = rules;
      c.rulesError = rulesError;
      c.rulesTable = rulesTable;
      c.adminRoutes = adminRoutes;
      c.fx = fx;
      c.rates = rates;
      return c;
    }
  }

  /** The gateway used when a call names none. */
  public String defaultGateway = "paymob";

  /** The default mode of every gateway. */
  public Mode mode = Mode.SANDBOX;

  /** Where the routes are mounted (without slashes). */
  public String prefix = "egypay";

  /** Mount the webhook, callback and return routes. */
  public boolean routes = true;

  /** Mount GET /{prefix}/transactions/{reference}. */
  public boolean statusRoute = false;

  /** The base of the webhook and return URLs sent to providers. */
  public String appUrl = "http://localhost";

  public WebhookConfig webhook = new WebhookConfig();
  public ReturnConfig returns = new ReturnConfig();

  /** The provider call timeout in seconds. */
  public long httpTimeout = 30;

  /** How many minutes a payment stays open before reconciliation inquires it. */
  public long reconcileAfter = 15;

  /** How old (days) a payment reconciliation still inquires. */
  public long reconcileMaxAgeDays = 14;

  /** Where the tables live (central or scoped). */
  public Storage storage = Storage.CENTRAL;

  public RoutingConfig routing = new RoutingConfig();

  /** The gateways the single callback URL tries (empty: every configured one). */
  public List<String> callbackGateways = new ArrayList<>();

  /** The gateways' configs by name. */
  public Map<String, DriverConfig> drivers = new LinkedHashMap<>();

  /** The configuration without any environment. */
  public static Config defaults() {
    return new Config();
  }

  /** The process environment (unset and empty variables are absent). */
  public static Function<String, String> osEnv() {
    return key -> {
      String v = System.getenv(key);
      return v == null || v.isEmpty() ? null : v;
    };
  }

  /** Variables from a map (unset and empty variables are absent). */
  public static Function<String, String> mapEnv(Map<String, String> vars) {
    Map<String, String> copy = Map.copyOf(vars);
    return key -> {
      String v = copy.get(key);
      return v == null || v.isEmpty() ? null : v;
    };
  }

  /** The configuration read from the process environment. */
  public static Config fromEnv() {
    return fromEnv(osEnv());
  }

  /** The configuration read from a map of {@code EGYPAY_*} variables. */
  public static Config fromEnv(Map<String, String> vars) {
    return fromEnv(mapEnv(vars));
  }

  private static Boolean envBool(Function<String, String> env, String key) {
    String v = env.apply(key);
    if (v == null) {
      return null;
    }
    return switch (v.trim().toLowerCase(Locale.ROOT)) {
      case "1", "true", "yes", "on" -> true;
      case "0", "false", "no", "off" -> false;
      default -> null;
    };
  }

  static Long parseUint(String v) {
    if (v == null) {
      return null;
    }
    String t = v.trim();
    if (t.isEmpty() || !t.chars().allMatch(c -> c >= '0' && c <= '9')) {
      return null;
    }
    try {
      return Long.parseLong(t);
    } catch (NumberFormatException e) {
      return Long.MAX_VALUE;
    }
  }

  private static Long envUint(Function<String, String> env, String key) {
    return parseUint(env.apply(key));
  }

  private static String trimSlashes(String v) {
    int a = 0;
    int b = v.length();
    while (a < b && v.charAt(a) == '/') {
      a++;
    }
    while (b > a && v.charAt(b - 1) == '/') {
      b--;
    }
    return v.substring(a, b);
  }

  static String trimTrailingSlashes(String v) {
    int b = v.length();
    while (b > 0 && v.charAt(b - 1) == '/') {
      b--;
    }
    return v.substring(0, b);
  }

  /**
   * The configuration read from env. Every built-in driver plus those EGYPAY_DRIVERS lists gets a
   * config read from EGYPAY_&lt;NAME&gt;_&lt;KEY&gt;.
   */
  public static Config fromEnv(Function<String, String> env) {
    Config c = defaults();
    String v;
    Boolean b;
    Long n;
    if ((v = env.apply("EGYPAY_DEFAULT")) != null) {
      c.defaultGateway = v.trim();
    }
    if ((v = env.apply("EGYPAY_MODE")) != null) {
      try {
        c.mode = Mode.parse(v);
      } catch (EgypayException e) {
        // an unknown mode keeps the default
      }
    }
    if ((v = env.apply("EGYPAY_PREFIX")) != null) {
      c.prefix = trimSlashes(v);
    }
    if ((b = envBool(env, "EGYPAY_ROUTES")) != null) {
      c.routes = b;
    }
    if ((b = envBool(env, "EGYPAY_STATUS_ROUTE")) != null) {
      c.statusRoute = b;
    }
    if ((v = env.apply("APP_URL")) != null) {
      c.appUrl = trimTrailingSlashes(v);
    }
    if ((b = envBool(env, "EGYPAY_WEBHOOK_QUEUE")) != null) {
      c.webhook.queue = b;
    }
    if ((v = env.apply("EGYPAY_WEBHOOK_QUEUE_NAME")) != null) {
      c.webhook.queueName = v;
    }
    if ((n = envUint(env, "EGYPAY_WEBHOOK_TOLERANCE")) != null) {
      c.webhook.tolerance = n;
    }
    if ((v = env.apply("EGYPAY_RETURN_SUCCESS_URL")) != null) {
      c.returns.successUrl = v;
    }
    if ((v = env.apply("EGYPAY_RETURN_FAILURE_URL")) != null) {
      c.returns.failureUrl = v;
    }
    if ((v = env.apply("EGYPAY_RETURN_PENDING_URL")) != null) {
      c.returns.pendingUrl = v;
    }
    if ((n = envUint(env, "EGYPAY_HTTP_TIMEOUT")) != null) {
      c.httpTimeout = n;
    }
    if ((v = env.apply("EGYPAY_STORAGE")) != null) {
      Storage s = Storage.parse(v);
      if (s != null) {
        c.storage = s;
      }
    }
    if ((v = env.apply("EGYPAY_ROUTE")) != null) {
      c.routing.route = new ArrayList<>(DriverConfig.list(v));
    }
    if ((n = envUint(env, "EGYPAY_CIRCUIT_THRESHOLD")) != null) {
      c.routing.circuitThreshold = n % (1L << 32);
    }
    if ((n = envUint(env, "EGYPAY_CIRCUIT_COOLDOWN")) != null) {
      c.routing.circuitCooldown = n;
    }
    readRoutingEnv(env, c.routing);
    if ((v = env.apply("EGYPAY_CALLBACK_GATEWAYS")) != null) {
      c.callbackGateways = new ArrayList<>(DriverConfig.list(v));
    }
    if ((n = envUint(env, "EGYPAY_RECONCILE_AFTER")) != null) {
      c.reconcileAfter = n;
    }
    if ((n = envUint(env, "EGYPAY_RECONCILE_MAX_AGE_DAYS")) != null) {
      c.reconcileMaxAgeDays = n;
    }
    List<String> names = new ArrayList<>(Drivers.names());
    if ((v = env.apply("EGYPAY_DRIVERS")) != null) {
      names.addAll(DriverConfig.list(v));
    }
    for (String name : names) {
      DriverConfig d = new DriverConfig(name).mode(c.mode);
      d.readEnv(env, List.of(), List.of());
      ConfigKeys keys = Drivers.configKeys(d.driver());
      d.readEnv(env, keys.secrets(), keys.options());
      d.readEnv(env, List.of(), ConfigKeys.COMMON_OPTIONS);
      c.drivers.put(name, d);
    }
    return c;
  }

  /** Read the routing rules and FX settings from the environment. */
  public static void readRoutingEnv(Function<String, String> env, RoutingConfig routing) {
    String inline = env.apply("EGYPAY_ROUTING_RULES");
    String path = env.apply("EGYPAY_ROUTING_RULES_PATH");
    String text = null;
    if (inline != null && !inline.trim().isEmpty()) {
      text = inline;
    } else if (path != null && !path.trim().isEmpty()) {
      try {
        text = Files.readString(Path.of(path.trim()), StandardCharsets.UTF_8);
      } catch (IOException | RuntimeException e) {
        routing.rulesError = "cannot read " + path.trim() + ": " + e.getMessage();
      }
    }
    if (text != null) {
      try {
        routing.rules = RulesJson.parseRuleSet(text);
        routing.rulesError = "";
      } catch (RuntimeException e) {
        routing.rules = null;
        routing.rulesError = e.getMessage();
      }
    }
    String v;
    if ((v = env.apply("EGYPAY_ROUTING_RULES_TABLE")) != null) {
      routing.rulesTable = truthy(v);
    }
    if ((v = env.apply("EGYPAY_ROUTING_ADMIN_ROUTES")) != null) {
      routing.adminRoutes = truthy(v);
    }
    if ((v = env.apply("EGYPAY_FX_RATES")) != null) {
      routing.rates = v.trim();
    }
    FxSettings fx = routing.fx;
    if ((v = env.apply("EGYPAY_FX_ROUNDING")) != null && !v.trim().isEmpty()) {
      Rounding r = Rounding.of(v.trim().toLowerCase(Locale.ROOT));
      if (r != null) {
        fx = new FxSettings(r, fx.markupBps(), fx.quoteTtlSeconds());
      }
    }
    if ((v = env.apply("EGYPAY_FX_MARKUP_BPS")) != null) {
      Long n = parseUint(v);
      if (n != null && n <= 0xFFFFFFFFL) {
        fx = new FxSettings(fx.rounding(), n, fx.quoteTtlSeconds());
      }
    }
    if ((v = env.apply("EGYPAY_FX_QUOTE_TTL")) != null) {
      Long n = parseUint(v);
      if (n != null) {
        fx = new FxSettings(fx.rounding(), fx.markupBps(), Math.max(n, 60));
      }
    }
    routing.fx = fx;
  }

  private static boolean truthy(String v) {
    return switch (v.trim().toLowerCase(Locale.ROOT)) {
      case "1", "true", "yes", "on" -> true;
      default -> false;
    };
  }

  /** A copy of the configuration (driver configs included). */
  public Config copy() {
    Config c = new Config();
    c.defaultGateway = defaultGateway;
    c.mode = mode;
    c.prefix = prefix;
    c.routes = routes;
    c.statusRoute = statusRoute;
    c.appUrl = appUrl;
    c.webhook = webhook.copy();
    c.returns = returns.copy();
    c.httpTimeout = httpTimeout;
    c.reconcileAfter = reconcileAfter;
    c.reconcileMaxAgeDays = reconcileMaxAgeDays;
    c.storage = storage;
    c.routing = routing.copy();
    c.callbackGateways = new ArrayList<>(callbackGateways);
    for (Map.Entry<String, DriverConfig> e : drivers.entrySet()) {
      c.drivers.put(e.getKey(), e.getValue().copy());
    }
    return c;
  }

  /** Add or replace a gateway's config. */
  public Config withDriver(DriverConfig d) {
    drivers.put(d.name(), d);
    return this;
  }

  /** The config of gateway name, or a bare config using the driver of the same name. */
  public DriverConfig driver(String name) {
    DriverConfig d = drivers.get(name);
    if (d != null) {
      return d.copy();
    }
    return new DriverConfig(name).mode(mode);
  }

  /** The configured gateways' names, sorted. */
  public List<String> driverNames() {
    return new ArrayList<>(new TreeMap<>(drivers).keySet());
  }
}
