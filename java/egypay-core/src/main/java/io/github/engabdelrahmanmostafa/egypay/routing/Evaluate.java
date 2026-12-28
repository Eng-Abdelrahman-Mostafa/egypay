package io.github.engabdelrahmanmostafa.egypay.routing;

import static io.github.engabdelrahmanmostafa.egypay.routing.Ascii.asciiEqualFold;
import static io.github.engabdelrahmanmostafa.egypay.routing.Ascii.asciiLower;
import static io.github.engabdelrahmanmostafa.egypay.routing.Ascii.asciiUpper;
import static io.github.engabdelrahmanmostafa.egypay.routing.Ascii.sortedSet;
import static io.github.engabdelrahmanmostafa.egypay.routing.Ascii.trimSpace;
import static io.github.engabdelrahmanmostafa.egypay.routing.Rules.*;

import io.github.engabdelrahmanmostafa.egypay.fx.Fx;
import io.github.engabdelrahmanmostafa.egypay.fx.FxException;
import io.github.engabdelrahmanmostafa.egypay.fx.Rate;
import io.github.engabdelrahmanmostafa.egypay.fx.RateTable;
import io.github.engabdelrahmanmostafa.egypay.fx.Rounding;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.routing.Context.AttrValue;
import io.github.engabdelrahmanmostafa.egypay.routing.Context.CountryResolution;
import io.github.engabdelrahmanmostafa.egypay.routing.Context.RoutingContext;
import io.github.engabdelrahmanmostafa.egypay.routing.Merge.MergedRule;
import io.github.engabdelrahmanmostafa.egypay.routing.Merge.MergedRules;
import io.github.engabdelrahmanmostafa.egypay.routing.RulesJson.JsonFields;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.regex.Pattern;

/**
 * The pure evaluation: rules + context + clock → a Plan (what is snapshotted on an intent), and
 * plan + gateway facts → a Decision (re-run whenever the snapshot is used).
 *
 * <p>Nothing here does I/O (beyond loading the built-in country table once) or reads a clock or a
 * global: the same inputs give the same decision in every language port (the conformance vectors
 * under spec/vectors/egypay/routing pin it).
 */
public final class Evaluate {
  private Evaluate() {}

  // ---- facts ----------------------------------------------------------------------------------

  /** What evaluation knows about one gateway of the owner. */
  public static final class GatewayFact {
    /** The driver behind the config name. */
    public String driver = "";

    /** The owner has every required credential. */
    public boolean configured;

    /** Option enabled (default true). */
    public boolean enabled = true;

    /** The circuit breaker is open. */
    public boolean circuitOpen;

    /** The method kinds it offers; empty = unknown. */
    public List<String> methods = new ArrayList<>();

    /** The presentment currencies it takes; null = any. */
    public List<String> currencies;

    /** Methods available only in some currencies. */
    public Map<String, List<String>> methodCurrencies = new LinkedHashMap<>();

    /** Per-currency limits. */
    public Map<String, Limit> limits = new LinkedHashMap<>();

    /** The per-currency step ({"KWD": "10"}). */
    public Map<String, String> granularity = new LinkedHashMap<>();

    /** The currency it settles in by default, when it has one. */
    public String defaultCurrency;

    /** The display name. */
    public String label;

    public GatewayFact() {}

    public GatewayFact(String driver) {
      this.driver = driver;
    }
  }

  /** A fact with its defaults (enabled, the rest empty). */
  public static GatewayFact newGatewayFact(String driver) {
    return new GatewayFact(driver);
  }

  /** Whether the gateway takes currency. */
  public static boolean gatewayFactTakes(GatewayFact f, String currency) {
    if (f.currencies == null) {
      return true;
    }
    for (String c : f.currencies) {
      if (asciiEqualFold(c, currency)) {
        return true;
      }
    }
    return false;
  }

  /** The step amounts in currency must be a multiple of. */
  public static long gatewayFactStep(GatewayFact f, String currency) {
    String text = f.granularity.get(currency);
    if (text != null) {
      Long step = Ascii.parseInt64(text);
      if (step != null && step > 0) {
        return step;
      }
    }
    return 1;
  }

  /** A minimum and/or maximum in one currency (minor units as decimal strings; null: no bound). */
  public record Limit(String minMinor, String maxMinor) {
    /** The minimum, when set and well-formed. */
    public Long min() {
      return minMinor == null ? null : Ascii.parseInt64(minMinor);
    }

    /** The maximum, when set and well-formed. */
    public Long max() {
      return maxMinor == null ? null : Ascii.parseInt64(maxMinor);
    }

    /** The stricter of two limits. */
    public Limit stricter(Limit other) {
      return newLimit(pick(min(), other.min(), true), pick(max(), other.max(), false));
    }

    private static Long pick(Long a, Long b, boolean larger) {
      if (a != null && b != null) {
        return (a > b) == larger ? a : b;
      }
      return a != null ? a : b;
    }
  }

  /** A limit (null: no bound). */
  public static Limit newLimit(Long min, Long max) {
    return new Limit(min == null ? null : min.toString(), max == null ? null : max.toString());
  }

  /** The FX inputs of an evaluation. */
  public record FxFacts(Rounding rounding, long markupBps) {
    /** The JSON form (markup_bps as a string). */
    public Json.Obj toJson() {
      return Json.obj(
          "rounding",
          (rounding == null ? Rounding.HALF_UP : rounding).wire(),
          "markup_bps",
          Long.toString(markupBps));
    }
  }

  /**
   * Everything evaluation needs to know at the moment it runs: the owner's gateways, the rates, FX
   * settings, the settings route and the country → currency table.
   */
  public static final class GatewayFacts {
    /** By config name. */
    public Map<String, GatewayFact> gateways = new LinkedHashMap<>();

    public List<Rate> rates = new ArrayList<>();

    public FxFacts fx = new FxFacts(Rounding.HALF_UP, 0);

    /** The 0.2 route (egypay.route setting, EGYPAY_ROUTE, else the default gateway). */
    public List<String> settingsRoute = new ArrayList<>();

    /** Country → currency (empty: the built-in table). */
    public Map<String, String> countryCurrency = new LinkedHashMap<>();

    /** The currency of country; null when unknown. */
    public String localCurrency(String country) {
      return gatewayFactsLocalCurrency(this, country);
    }
  }

  /** No gateways, no rates. */
  public static GatewayFacts newGatewayFacts() {
    return new GatewayFacts();
  }

  private static volatile Map<String, String> builtin;

  /** The built-in country → currency table (a classpath resource). */
  public static Map<String, String> builtinCountryCurrency() {
    Map<String, String> table = builtin;
    if (table == null) {
      synchronized (Evaluate.class) {
        table = builtin;
        if (table == null) {
          table = loadCountryCurrency();
          builtin = table;
        }
      }
    }
    return table;
  }

  private static Map<String, String> loadCountryCurrency() {
    String path = "/io/github/engabdelrahmanmostafa/egypay/data/country-currency.json";
    try (InputStream in = Evaluate.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + path);
      }
      Json value = JsonCodec.decode(in.readAllBytes());
      Map<String, String> out = new LinkedHashMap<>();
      if (value instanceof Json.Obj o) {
        o.forEach(
            (k, v) -> {
              if (v instanceof Json.Str s) {
                out.put(k, s.value());
              }
            });
      }
      return Map.copyOf(out);
    } catch (IOException e) {
      throw new IllegalStateException("cannot read " + path, e);
    }
  }

  /** The currency of country; null when unknown. */
  public static String gatewayFactsLocalCurrency(GatewayFacts f, String country) {
    if (f.countryCurrency.containsKey(country)) {
      return f.countryCurrency.get(country);
    }
    return builtinCountryCurrency().get(country);
  }

  // ---- reading facts --------------------------------------------------------------------------

  private static Json field(Json.Obj o, String key) {
    return o.get(key);
  }

  private static boolean absent(Json v) {
    return v == null || v.isNull();
  }

  private static List<String> decodeStrings(Json v, String what) {
    if (absent(v)) {
      return null;
    }
    if (!(v instanceof Json.Arr a)) {
      throw new IllegalArgumentException(what + " must be an array of strings");
    }
    List<String> out = new ArrayList<>();
    for (Json item : a) {
      if (!(item instanceof Json.Str s)) {
        throw new IllegalArgumentException(what + " must be an array of strings");
      }
      out.add(s.value());
    }
    return out;
  }

  private static String decodeString(Json v, String what) {
    if (absent(v)) {
      return null;
    }
    if (!(v instanceof Json.Str s)) {
      throw new IllegalArgumentException(what + " must be a string");
    }
    return s.value();
  }

  private static boolean decodeBool(Json v, String what, boolean def) {
    if (absent(v)) {
      return def;
    }
    if (!(v instanceof Json.Bool b)) {
      throw new IllegalArgumentException(what + " must be a boolean");
    }
    return b.value();
  }

  private static <T> Map<String, T> decodeMap(
      Json v, String what, BiFunction<Json, String, T> item) {
    Map<String, T> out = new LinkedHashMap<>();
    if (absent(v)) {
      return out;
    }
    if (!(v instanceof Json.Obj o)) {
      throw new IllegalArgumentException(what + " must be an object");
    }
    for (Map.Entry<String, Json> e : o.entries()) {
      out.put(e.getKey(), item.apply(e.getValue(), what + "." + e.getKey()));
    }
    return out;
  }

  private static String orEmpty(String s) {
    return s == null ? "" : s;
  }

  /** Reads a gateway fact (enabled defaults to true, the rest to empty). */
  public static GatewayFact gatewayFactFromValue(Json value) {
    GatewayFact f = new GatewayFact();
    if (absent(value)) {
      return f;
    }
    if (!(value instanceof Json.Obj o)) {
      throw new IllegalArgumentException("a gateway fact must be an object");
    }
    f.driver = orEmpty(decodeString(field(o, "driver"), "driver"));
    f.configured = decodeBool(field(o, "configured"), "configured", false);
    f.enabled = decodeBool(field(o, "enabled"), "enabled", true);
    f.circuitOpen = decodeBool(field(o, "circuit_open"), "circuit_open", false);
    List<String> methods = decodeStrings(field(o, "methods"), "methods");
    f.methods = methods == null ? new ArrayList<>() : methods;
    f.currencies = decodeStrings(field(o, "currencies"), "currencies");
    f.methodCurrencies =
        decodeMap(
            field(o, "method_currencies"),
            "method_currencies",
            (x, w) -> {
              List<String> l = decodeStrings(x, w);
              return l == null ? new ArrayList<>() : l;
            });
    f.limits =
        decodeMap(
            field(o, "limits"),
            "limits",
            (x, w) -> {
              if (x.isNull()) {
                return newLimit(null, null);
              }
              if (!(x instanceof Json.Obj lo)) {
                throw new IllegalArgumentException(w + " must be an object");
              }
              return new Limit(
                  decodeString(lo.get("min_minor"), w + ".min_minor"),
                  decodeString(lo.get("max_minor"), w + ".max_minor"));
            });
    f.granularity =
        decodeMap(field(o, "granularity"), "granularity", (x, w) -> orEmpty(decodeString(x, w)));
    f.defaultCurrency = decodeString(field(o, "default_currency"), "default_currency");
    f.label = decodeString(field(o, "label"), "label");
    return f;
  }

  /** Reads a rate ({"from", "to", "rate", "per", "on", "provider"}). */
  public static Rate rateFromValue(Json value) {
    if (!(value instanceof Json.Obj o)) {
      throw new IllegalArgumentException("a rate must be an object");
    }
    return new Rate(
        Money.parseCurrency(orEmpty(decodeString(field(o, "from"), "from"))),
        Money.parseCurrency(orEmpty(decodeString(field(o, "to"), "to"))),
        orEmpty(decodeString(field(o, "rate"), "rate")),
        orEmpty(decodeString(field(o, "per"), "per")),
        decodeString(field(o, "on"), "on"),
        orEmpty(decodeString(field(o, "provider"), "provider")));
  }

  /** Reads FX facts: rounding (default half_up) and markup_bps (a string or a number). */
  public static FxFacts fxFactsFromValue(Json value) {
    Rounding rounding = Rounding.HALF_UP;
    long markupBps = 0;
    if (absent(value)) {
      return new FxFacts(rounding, markupBps);
    }
    if (!(value instanceof Json.Obj o)) {
      throw new IllegalArgumentException("fx must be an object");
    }
    Json r = field(o, "rounding");
    if (!absent(r)) {
      if (!(r instanceof Json.Str s) || !Rounding.isRounding(s.value())) {
        throw new IllegalArgumentException("unknown rounding mode `" + valueText(r) + "`");
      }
      rounding = Rounding.of(s.value());
    }
    Json markup = field(o, "markup_bps");
    if (markup instanceof Json.Str s) {
      Long n = Rules.parseU32(s.value());
      if (n == null) {
        throw new IllegalArgumentException("markup_bps: `" + s.value() + "` is not a u32");
      }
      markupBps = n;
    } else if (markup instanceof Json.Num num) {
      BigInteger n = Ascii.parseUint(num.text(), 32);
      if (n == null) {
        throw new IllegalArgumentException("markup_bps: not a u32");
      }
      markupBps = n.longValue();
    } else if (!absent(markup)) {
      throw new IllegalArgumentException("markup_bps: expected an integer string");
    }
    return new FxFacts(rounding, markupBps);
  }

  private static String valueText(Json v) {
    return v instanceof Json.Str s ? s.value() : JsonCodec.encode(v);
  }

  /** Reads gateway facts (absent fields are empty). */
  public static GatewayFacts gatewayFactsFromValue(Json value) {
    GatewayFacts f = newGatewayFacts();
    if (absent(value)) {
      return f;
    }
    if (!(value instanceof Json.Obj o)) {
      throw new IllegalArgumentException("facts must be an object");
    }
    f.gateways = decodeMap(field(o, "gateways"), "gateways", (x, w) -> gatewayFactFromValue(x));
    Json rates = field(o, "rates");
    if (!absent(rates)) {
      if (!(rates instanceof Json.Arr a)) {
        throw new IllegalArgumentException("rates must be an array");
      }
      List<Rate> list = new ArrayList<>();
      for (Json item : a) {
        list.add(rateFromValue(item));
      }
      f.rates = list;
    }
    if (o.has("fx")) {
      f.fx = fxFactsFromValue(o.get("fx"));
    }
    List<String> route = decodeStrings(field(o, "settings_route"), "settings_route");
    f.settingsRoute = route == null ? new ArrayList<>() : route;
    f.countryCurrency =
        decodeMap(
            field(o, "country_currency"),
            "country_currency",
            (x, w) -> orEmpty(decodeString(x, w)));
    return f;
  }

  // ---- plans and decisions --------------------------------------------------------------------

  /** Tried by a routed checkout, in order. */
  public static final String ROLE_ROUTE = "route";

  /** Offered by the picker only (picker listed_then_configured). */
  public static final String ROLE_PICKER_ONLY = "picker_only";

  /** The route of a matched route rule. */
  public record RouteRule(
      String id, List<RouteEntry> gateways, String currency, String fallback, String picker) {}

  /** Where the route of a plan comes from: a matched route rule, or (null) the default. */
  public record RouteSource(RouteRule rule) {
    /** The tagged JSON form: {"type": "rule", …} or {"type": "default"}. */
    public Json.Obj toJson() {
      return routeSourceJson(this);
    }
  }

  /** The tagged JSON form: {"type": "rule", …} or {"type": "default"}. */
  public static Json.Obj routeSourceJson(RouteSource s) {
    if (s.rule() == null) {
      return Json.obj("type", "default");
    }
    RouteRule r = s.rule();
    Json.Obj out =
        Json.obj(
            "type", "rule",
            "id", r.id(),
            "gateways", RulesJson.entriesJsonValue(r.gateways()),
            "fallback", r.fallback(),
            "picker", r.picker());
    out.putIfNotNull("currency", r.currency());
    return out;
  }

  /** Reads the tagged form. */
  public static RouteSource routeSourceFromValue(Json value) {
    JsonFields o = RulesJson.asObject(value, "route");
    String kind = o.str("type");
    if (kind.equals("default")) {
      return new RouteSource(null);
    }
    if (!kind.equals("rule")) {
      throw new IllegalArgumentException("route: unknown variant `" + kind + "`");
    }
    String id = o.str("id");
    List<RouteEntry> gateways = RulesJson.decodeRouteEntries(o.get("gateways"));
    String currency = RulesJson.decodeCurrencyChoice(o, "currency");
    String fallback = RulesJson.enumOf(o, "fallback", FALLBACK_NONE, FALLBACK_DEFAULT);
    String picker = RulesJson.enumOf(o, "picker", PICKER_LISTED, PICKER_LISTED_THEN_CONFIGURED);
    return new RouteSource(new RouteRule(id, gateways, currency, fallback, picker));
  }

  /** One condition's outcome, for the trace (actual omitted for customer.id and metadata.*). */
  public static final class TraceCondition {
    public String attr;
    public String op;

    /** The value it had (normalised), when not redacted (null: none). */
    public Json actual;

    public boolean result;

    public TraceCondition(String attr, String op, Json actual, boolean result) {
      this.attr = attr;
      this.op = op;
      this.actual = actual;
      this.result = result;
    }
  }

  /** One rule's outcome, for the trace. */
  public record TraceStep(
      String rule, String kind, boolean matched, String skipped, List<TraceCondition> conditions) {
    /** The JSON form (skipped and conditions omitted when empty). */
    public Json.Obj toJson() {
      return traceStepJson(this);
    }
  }

  /** A currency forced by a constraint, with its id (JSON: [choice, rule]). */
  public record ForcedCurrency(String choice, String rule) {}

  /** Steps 1–3 of the evaluation: what is stored on an intent. */
  public static final class Plan {
    /** The SHA-256 of the canonical merged rule set. */
    public String rulesHash;

    /** No rules and the settings route; routing behaves exactly as in 0.2. */
    public boolean legacy;

    /** The matched route rule, or the default. */
    public RouteSource route = new RouteSource(null);

    /** The default route (for fallback default and when no rule matched). */
    public DefaultRoute defaultRoute;

    /** The matched constraint ids, in evaluation order. */
    public List<String> constraints = new ArrayList<>();

    /** The gateways denied, with the first constraint that denied them. */
    public Map<String, String> deny = new LinkedHashMap<>();

    /** The intersection of allow_only lists (null: no constraint has one). */
    public List<String> allowOnly;

    /** The intersection of method allow-lists (null: none). */
    public List<String> allowMethods;

    /** The union of deny_methods. */
    public List<String> denyMethods = new ArrayList<>();

    public ForcedCurrency forcedCurrency;

    /** A surcharge override from the first matching constraint that has one. */
    public List<SurchargeSpec> surcharge;

    /** An FX markup from the matching rules (constraint first, then the route rule). */
    public Long markupBps;

    /** The route rule says the country decides the price. */
    public boolean countrySensitive;

    /** The tags of every matched rule. */
    public List<String> tags = new ArrayList<>();

    /** The resolved country. */
    public CountryResolution country;

    /** The redacted context. */
    public Json.Obj context = Json.obj();

    /** The rules' outcomes. */
    public List<TraceStep> steps = new ArrayList<>();

    /** The plan as stored (JSON value). */
    public Json.Obj toJson() {
      return planJson(this);
    }
  }

  /** The plan as stored (JSON value). */
  public static Json.Obj planJson(Plan p) {
    Json.Obj deny = Json.obj();
    p.deny.forEach(deny::put);
    Json surcharge = Json.NULL;
    if (p.surcharge != null) {
      Json.Arr list = new Json.Arr();
      for (SurchargeSpec s : p.surcharge) {
        list.add(RulesJson.surchargeJsonValue(s));
      }
      surcharge = list;
    }
    Json.Arr steps = new Json.Arr();
    for (TraceStep s : p.steps) {
      steps.add(traceStepJson(s));
    }
    return Json.obj(
        "rules_hash",
        p.rulesHash,
        "legacy",
        p.legacy,
        "route",
        routeSourceJson(p.route),
        "default",
        RulesJson.defaultRouteJsonValue(p.defaultRoute),
        "constraints",
        new ArrayList<>(p.constraints),
        "deny",
        deny,
        "allow_only",
        p.allowOnly == null ? null : new ArrayList<>(p.allowOnly),
        "allow_methods",
        p.allowMethods == null ? null : new ArrayList<>(p.allowMethods),
        "deny_methods",
        new ArrayList<>(p.denyMethods),
        "forced_currency",
        p.forcedCurrency == null
            ? null
            : Json.arr(p.forcedCurrency.choice(), p.forcedCurrency.rule()),
        "surcharge",
        surcharge,
        "markup_bps",
        p.markupBps,
        "country_sensitive",
        p.countrySensitive,
        "tags",
        new ArrayList<>(p.tags),
        "country",
        p.country.toJson(),
        "context",
        p.context,
        "steps",
        steps);
  }

  /** A trace step's JSON (skipped and conditions omitted when empty). */
  public static Json.Obj traceStepJson(TraceStep s) {
    Json.Obj out = Json.obj("rule", s.rule(), "kind", s.kind(), "matched", s.matched());
    out.putIfNotNull("skipped", s.skipped());
    if (!s.conditions().isEmpty()) {
      Json.Arr list = new Json.Arr();
      for (TraceCondition c : s.conditions()) {
        Json.Obj tc = Json.obj("attr", c.attr, "op", c.op, "result", c.result);
        if (c.actual != null) {
          tc.put("actual", c.actual);
        }
        list.add(tc);
      }
      out.put("conditions", list);
    }
    return out;
  }

  /** Reads a stored plan (surcharge specs are read leniently, as stored). */
  public static Plan planFromValue(Json value) {
    if (!(value instanceof Json.Obj o)) {
      throw new IllegalArgumentException("a plan must be an object");
    }
    Plan p = new Plan();
    Json forced = field(o, "forced_currency");
    if (!absent(forced)) {
      List<String> pair = decodeStrings(forced, "forced_currency");
      if (pair == null || pair.size() != 2) {
        throw new IllegalArgumentException("forced_currency must be [currency, rule]");
      }
      p.forcedCurrency = new ForcedCurrency(parseCurrencyChoice(pair.get(0)), pair.get(1));
    }
    Json markup = field(o, "markup_bps");
    if (!absent(markup)) {
      String text =
          switch (markup) {
            case Json.Num n -> n.text();
            case Json.Str s -> s.value();
            default -> markup.toString();
          };
      BigInteger n = Ascii.parseUint(text, 32);
      if (n == null) {
        throw new IllegalArgumentException("markup_bps must be a u32");
      }
      p.markupBps = n.longValue();
    }
    p.rulesHash = orEmpty(decodeString(field(o, "rules_hash"), "rules_hash"));
    p.legacy = decodeBool(field(o, "legacy"), "legacy", false);
    Json route = field(o, "route");
    p.route = absent(route) ? new RouteSource(null) : routeSourceFromValue(route);
    Json def = field(o, "default");
    if (absent(def)) {
      DefaultRoute d = newDefaultRoute();
      d.use = "";
      p.defaultRoute = d;
    } else {
      p.defaultRoute = RulesJson.decodeDefaultRoute(def);
    }
    List<String> constraints = decodeStrings(field(o, "constraints"), "constraints");
    p.constraints = constraints == null ? new ArrayList<>() : constraints;
    p.deny = decodeMap(field(o, "deny"), "deny", (x, w) -> orEmpty(decodeString(x, w)));
    p.allowOnly = decodeStrings(field(o, "allow_only"), "allow_only");
    p.allowMethods = decodeStrings(field(o, "allow_methods"), "allow_methods");
    List<String> denyMethods = decodeStrings(field(o, "deny_methods"), "deny_methods");
    p.denyMethods = denyMethods == null ? new ArrayList<>() : denyMethods;
    Json surcharge = field(o, "surcharge");
    p.surcharge =
        absent(surcharge)
            ? null
            : RulesJson.decodeAction(Json.obj("surcharge", surcharge)).surcharge;
    p.countrySensitive = decodeBool(field(o, "country_sensitive"), "country_sensitive", false);
    List<String> tags = decodeStrings(field(o, "tags"), "tags");
    p.tags = tags == null ? new ArrayList<>() : tags;
    p.country = countryResolutionFromValue(field(o, "country"));
    p.context = field(o, "context") instanceof Json.Obj ctx ? ctx : Json.obj();
    List<TraceStep> steps = new ArrayList<>();
    if (field(o, "steps") instanceof Json.Arr a) {
      for (Json item : a) {
        steps.add(traceStepFromValue(item));
      }
    }
    p.steps = steps;
    return p;
  }

  private static CountryResolution countryResolutionFromValue(Json value) {
    CountryResolution out = new CountryResolution();
    if (!(value instanceof Json.Obj o)) {
      return out;
    }
    out.value = decodeString(field(o, "value"), "country.value");
    String source = decodeString(field(o, "source"), "country.source");
    out.source = source == null ? null : Context.parseCountrySource(source);
    out.signals = decodeMap(field(o, "signals"), "country.signals", Evaluate::decodeString);
    out.ipAnonymous = decodeBool(field(o, "ip_anonymous"), "country.ip_anonymous", false);
    return out;
  }

  private static TraceStep traceStepFromValue(Json value) {
    if (!(value instanceof Json.Obj o)) {
      throw new IllegalArgumentException("a trace step must be an object");
    }
    List<TraceCondition> conditions = new ArrayList<>();
    if (field(o, "conditions") instanceof Json.Arr a) {
      for (Json c : a) {
        Json.Obj m = c instanceof Json.Obj co ? co : Json.obj();
        conditions.add(
            new TraceCondition(
                orEmpty(decodeString(m.get("attr"), "attr")),
                orEmpty(decodeString(m.get("op"), "op")),
                m.get("actual"),
                decodeBool(m.get("result"), "result", false)));
      }
    }
    return new TraceStep(
        orEmpty(decodeString(field(o, "rule"), "rule")),
        orEmpty(decodeString(field(o, "kind"), "kind")),
        decodeBool(field(o, "matched"), "matched", false),
        decodeString(field(o, "skipped"), "skipped"),
        conditions);
  }

  /** Every presentment currency the plan names explicitly (not base, not local), sorted. */
  public static List<String> planFixedCurrencies(Plan p) {
    List<String> out = new ArrayList<>();
    if (p.forcedCurrency != null) {
      addCode(out, p.forcedCurrency.choice());
    }
    if (p.route.rule() != null) {
      addCode(out, p.route.rule().currency());
      for (RouteEntry entry : p.route.rule().gateways()) {
        addCode(out, entry.currency);
        if (entry.currencyFallback != null) {
          out.add(asciiUpper(entry.currencyFallback));
        }
      }
    }
    for (RouteEntry entry : p.defaultRoute.gateways) {
      addCode(out, entry.currency);
    }
    return sortedSet(out);
  }

  private static void addCode(List<String> out, String choice) {
    if (choice == null) {
      return;
    }
    String code = currencyChoiceCode(choice);
    if (code != null) {
      out.add(code);
    }
  }

  /** A gateway of a decision. */
  public static final class Candidate {
    public String gateway;

    /** route or picker_only. */
    public String role;

    /** The method kinds offered through it (empty: the gateway's own, unknown here). */
    public List<String> methods = new ArrayList<>();

    /** The presentment currency. */
    public String currency;

    /** The presentment amount (before any surcharge), when computed. */
    public Money amount;

    /** The rate used, when converted. */
    public Rate rate;

    /** The locked quote's reference, for a stored intent. */
    public String quote;

    /** The route entry's label. */
    public String label;

    /** Whether it can be used. */
    public boolean available;

    /**
     * Why not (closed vocabulary: denied_by:&lt;rule&gt;, not_in_allow_only, not_configured,
     * disabled, circuit_open, currency_unsupported:&lt;CUR&gt;, method_unavailable, below_minimum,
     * above_maximum, rate_not_found, amount_too_small).
     */
    public String reason;

    /** The JSON form. */
    public Json.Obj toJson() {
      return Json.obj(
          "gateway", gateway,
          "role", role,
          "methods", new ArrayList<>(methods),
          "currency", currency,
          "amount",
              amount == null
                  ? null
                  : Json.obj("minor", Json.num(amount.minor()), "currency", amount.currency()),
          "rate", rate == null ? null : rate.toJson(),
          "quote", quote,
          "label", label,
          "available", available,
          "reason", reason);
    }
  }

  /** The routing decision: candidates in order, what was dropped and why, and the trace. */
  public static final class Decision {
    public String rulesHash;

    /** The matched route rule (null: the default route). */
    public String routeRule;

    /** The matched constraints. */
    public List<String> constraints = new ArrayList<>();

    /** The usable gateways, route role first. */
    public List<Candidate> candidates = new ArrayList<>();

    /** The gateways that were considered and dropped. */
    public List<Candidate> dropped = new ArrayList<>();

    /** The route's fallback default was used. */
    public boolean fallbackUsed;

    /** no_gateway when no route candidate is usable. */
    public String error;

    /** The route rule says the country decides the price. */
    public boolean countrySensitive;

    /** The tags of the matched rules. */
    public List<String> tags = new ArrayList<>();

    public CountryResolution country;

    /** The redacted context. */
    public Json.Obj context;

    public List<TraceStep> steps = new ArrayList<>();

    /** No rules; routing behaves exactly as in 0.2. */
    public boolean legacy;

    /** The candidates a routed checkout tries, in order. */
    public List<Candidate> route() {
      return decisionRoute(this);
    }

    /** The candidate for gateway, or null. */
    public Candidate candidate(String gatewayName) {
      return decisionCandidate(this, gatewayName);
    }

    /** The trace as JSON. */
    public Json.Obj trace() {
      return decisionTrace(this);
    }

    private Decision copyShallow() {
      Decision d = new Decision();
      d.rulesHash = rulesHash;
      d.routeRule = routeRule;
      d.constraints = constraints;
      d.candidates = candidates;
      d.dropped = dropped;
      d.fallbackUsed = fallbackUsed;
      d.error = error;
      d.countrySensitive = countrySensitive;
      d.tags = tags;
      d.country = country;
      d.context = context;
      d.steps = steps;
      d.legacy = legacy;
      return d;
    }
  }

  /** The candidates a routed checkout tries, in order. */
  public static List<Candidate> decisionRoute(Decision d) {
    List<Candidate> out = new ArrayList<>();
    for (Candidate c : d.candidates) {
      if (ROLE_ROUTE.equals(c.role)) {
        out.add(c);
      }
    }
    return out;
  }

  /** The candidate for gateway, or null. */
  public static Candidate decisionCandidate(Decision d, String gatewayName) {
    for (Candidate c : d.candidates) {
      if (c.gateway.equals(gatewayName)) {
        return c;
      }
    }
    return null;
  }

  /** The trace as JSON (the §5.7 shape). */
  public static Json.Obj decisionTrace(Decision d) {
    Json.Arr steps = new Json.Arr();
    for (TraceStep s : d.steps) {
      steps.add(traceStepJson(s));
    }
    Json.Arr candidates = new Json.Arr();
    for (Candidate c : d.candidates) {
      candidates.add(c.toJson());
    }
    Json.Arr dropped = new Json.Arr();
    for (Candidate c : d.dropped) {
      dropped.add(c.toJson());
    }
    return Json.obj(
        "rules_hash",
        d.rulesHash,
        "context",
        d.context,
        "country_resolution",
        d.country.toJson(),
        "steps",
        steps,
        "route",
        Json.obj("rule", d.routeRule, "fallback_used", d.fallbackUsed),
        "candidates",
        candidates,
        "dropped",
        dropped,
        "error",
        d.error);
  }

  /** The options of an evaluation. */
  public record EvaluateOptions(boolean verbose) {
    /** No verbose trace. */
    public static final EvaluateOptions DEFAULT = new EvaluateOptions(false);
  }

  private static List<String> intersect(List<String> existing, List<String> set) {
    if (existing == null) {
      return set;
    }
    List<String> out = new ArrayList<>();
    for (String item : existing) {
      if (set.contains(item)) {
        out.add(item);
      }
    }
    return out;
  }

  private static List<String> lowerAll(List<String> items) {
    List<String> out = new ArrayList<>(items.size());
    for (String s : items) {
      out.add(asciiLower(s));
    }
    return out;
  }

  /** Runs steps 1–3: match the rules against the context. */
  public static Plan planFor(MergedRules rules, RoutingContext context, Instant now) {
    return planFor(rules, context, now, EvaluateOptions.DEFAULT);
  }

  /** Runs steps 1–3: match the rules against the context. */
  public static Plan planFor(
      MergedRules rules, RoutingContext context, Instant now, EvaluateOptions options) {
    CountryResolution country = Context.contextResolveCountry(context);
    Plan plan = new Plan();
    plan.rulesHash = Merge.mergedRulesHash(rules);
    plan.legacy = Merge.mergedRulesIsLegacy(rules);
    plan.defaultRoute = rules.defaultRoute();
    plan.country = country;
    plan.context = Context.contextRedacted(context);
    Long constraintMarkup = null;
    Long routeMarkup = null;
    boolean routed = false;
    for (MergedRule merged : rules.rules()) {
      Rule rule = merged.rule();
      if (!rule.enabled) {
        if (options.verbose()) {
          plan.steps.add(new TraceStep(rule.id, rule.kind, false, "disabled", new ArrayList<>()));
        }
        continue;
      }
      if (KIND_ROUTE.equals(rule.kind) && routed) {
        if (options.verbose()) {
          plan.steps.add(
              new TraceStep(rule.id, "route", false, "earlier_route_matched", new ArrayList<>()));
        }
        continue;
      }
      List<TraceCondition> conditions = new ArrayList<>();
      boolean matched = rule.when == null || matches(rule.when, context, country, now, conditions);
      plan.steps.add(new TraceStep(rule.id, rule.kind, matched, null, conditions));
      if (!matched) {
        continue;
      }
      Action then = rule.then;
      plan.tags.addAll(then.tags);
      if (KIND_CONSTRAIN.equals(rule.kind)) {
        plan.constraints.add(rule.id);
        for (String g : then.deny) {
          plan.deny.putIfAbsent(g, rule.id);
        }
        if (!then.allowOnly.isEmpty()) {
          plan.allowOnly = intersect(plan.allowOnly, sortedSet(then.allowOnly));
        }
        if (then.methods != null) {
          plan.allowMethods = intersect(plan.allowMethods, sortedSet(lowerAll(then.methods)));
        }
        List<String> denied = new ArrayList<>(plan.denyMethods);
        denied.addAll(lowerAll(then.denyMethods));
        plan.denyMethods = sortedSet(denied);
        if (plan.forcedCurrency == null && then.currency != null) {
          plan.forcedCurrency = new ForcedCurrency(then.currency, rule.id);
        }
        if (plan.surcharge == null && then.surcharge != null) {
          plan.surcharge = new ArrayList<>(then.surcharge);
        }
        if (constraintMarkup == null) {
          constraintMarkup = actionMarkup(then);
        }
      } else if (KIND_ROUTE.equals(rule.kind)) {
        routed = true;
        plan.route =
            new RouteSource(
                new RouteRule(
                    rule.id,
                    new ArrayList<>(then.gateways),
                    then.currency,
                    then.fallback != null ? then.fallback : FALLBACK_NONE,
                    then.picker != null ? then.picker : PICKER_LISTED));
        plan.countrySensitive = then.countrySensitive;
        routeMarkup = actionMarkup(then);
      }
    }
    plan.markupBps = constraintMarkup != null ? constraintMarkup : routeMarkup;
    return plan;
  }

  /** Runs steps 4–6: filter the plan's candidates with the facts of the moment. */
  public static Decision refilter(Plan plan, RoutingContext context, GatewayFacts facts) {
    Decision decision = new Decision();
    decision.rulesHash = plan.rulesHash;
    decision.constraints = new ArrayList<>(plan.constraints);
    decision.countrySensitive = plan.countrySensitive;
    decision.tags = new ArrayList<>(plan.tags);
    decision.country = plan.country;
    decision.context = plan.context;
    decision.steps = new ArrayList<>(plan.steps);
    decision.legacy = plan.legacy;
    List<RouteEntry> entries;
    String routeCurrency = null;
    String fallback = FALLBACK_NONE;
    String picker;
    RouteRule r = plan.route.rule();
    if (r != null) {
      decision.routeRule = r.id();
      entries = r.gateways();
      routeCurrency = r.currency();
      fallback = r.fallback();
      picker = r.picker();
    } else {
      DefaultEntries d = defaultEntries(plan, facts);
      entries = d.entries();
      picker = d.picker();
    }
    Filter f = new Filter(plan, context, facts);
    f.run(entries, routeCurrency, picker, decision);
    if (!hasRoute(decision.candidates) && FALLBACK_DEFAULT.equals(fallback)) {
      decision.fallbackUsed = true;
      Decision fallbackDecision = decision.copyShallow();
      fallbackDecision.candidates = new ArrayList<>();
      fallbackDecision.dropped = new ArrayList<>(decision.dropped);
      DefaultEntries d = defaultEntries(plan, facts);
      f.run(d.entries(), null, d.picker(), fallbackDecision);
      decision.candidates = fallbackDecision.candidates;
      decision.dropped = fallbackDecision.dropped;
    }
    if (!hasRoute(decision.candidates)) {
      decision.error = "no_gateway";
    }
    return decision;
  }

  private static boolean hasRoute(List<Candidate> candidates) {
    for (Candidate c : candidates) {
      if (ROLE_ROUTE.equals(c.role)) {
        return true;
      }
    }
    return false;
  }

  /** Runs steps 1–6 in one go. */
  public static Decision evaluate(
      MergedRules rules, RoutingContext context, GatewayFacts facts, Instant now) {
    return evaluate(rules, context, facts, now, EvaluateOptions.DEFAULT);
  }

  /** Runs steps 1–6 in one go. */
  public static Decision evaluate(
      MergedRules rules,
      RoutingContext context,
      GatewayFacts facts,
      Instant now,
      EvaluateOptions options) {
    return refilter(planFor(rules, context, now, options), context, facts);
  }

  private record DefaultEntries(List<RouteEntry> entries, String picker) {}

  private static DefaultEntries defaultEntries(Plan plan, GatewayFacts facts) {
    DefaultRoute def = plan.defaultRoute;
    String picker = def.picker != null ? def.picker : PICKER_LISTED_THEN_CONFIGURED;
    return switch (def.use) {
      case USE_SETTINGS_ROUTE -> {
        List<RouteEntry> list = new ArrayList<>();
        for (String g : facts.settingsRoute) {
          list.add(newRouteEntry(g));
        }
        yield new DefaultEntries(list, picker);
      }
      case USE_GATEWAYS -> new DefaultEntries(def.gateways, picker);
      default -> new DefaultEntries(new ArrayList<>(), picker);
    };
  }

  private record Item(RouteEntry entry, String role, String currency) {}

  private static final class Filter {
    private final Plan plan;
    private final RoutingContext context;
    private final GatewayFacts facts;
    private final RateTable rates;

    Filter(Plan plan, RoutingContext context, GatewayFacts facts) {
      this.plan = plan;
      this.context = context;
      this.facts = facts;
      this.rates = new RateTable(facts.rates);
    }

    void run(List<RouteEntry> entries, String routeCurrency, String picker, Decision decision) {
      Set<String> seen = new HashSet<>();
      List<Item> all = new ArrayList<>();
      for (RouteEntry entry : entries) {
        if (seen.add(entry.gateway)) {
          all.add(
              new Item(entry, ROLE_ROUTE, entry.currency != null ? entry.currency : routeCurrency));
        }
      }
      if (PICKER_LISTED_THEN_CONFIGURED.equals(picker)) {
        List<String> names = new ArrayList<>(facts.gateways.keySet());
        Ascii.sortStrings(names);
        for (String name : names) {
          if (seen.add(name)) {
            all.add(new Item(newRouteEntry(name), ROLE_PICKER_ONLY, null));
          }
        }
      }
      for (Item it : all) {
        Candidate candidate = candidate(it.entry(), it.role(), it.currency());
        if (candidate.available) {
          decision.candidates.add(candidate);
        } else {
          decision.dropped.add(candidate);
        }
      }
    }

    private static Candidate drop(Candidate c, String reason) {
      c.reason = reason;
      return c;
    }

    Candidate candidate(RouteEntry entry, String role, String entryCurrency) {
      Money base = context.amount;
      Candidate candidate = new Candidate();
      candidate.gateway = entry.gateway;
      candidate.role = role;
      candidate.currency = base.currency();
      candidate.label = entry.label;
      if (plan.deny.containsKey(entry.gateway)) {
        return drop(candidate, "denied_by:" + plan.deny.get(entry.gateway));
      }
      if (plan.allowOnly != null && !plan.allowOnly.contains(entry.gateway)) {
        return drop(candidate, "not_in_allow_only");
      }
      GatewayFact fact = facts.gateways.get(entry.gateway);
      if (fact == null || !fact.configured) {
        return drop(candidate, "not_configured");
      }
      if (candidate.label == null) {
        candidate.label = fact.label;
      }
      if (!fact.enabled) {
        return drop(candidate, "disabled");
      }
      if (fact.circuitOpen) {
        return drop(candidate, "circuit_open");
      }
      // The presentment currency: a constraint forces, else the entry, else the route, else base.
      String choice = CURRENCY_BASE;
      if (plan.forcedCurrency != null) {
        choice = plan.forcedCurrency.choice();
      } else if (entryCurrency != null) {
        choice = entryCurrency;
      }
      String currency;
      if (CURRENCY_BASE.equals(choice)) {
        currency = base.currency();
      } else if (CURRENCY_LOCAL.equals(choice)) {
        String local = null;
        if (plan.country.value != null) {
          local = gatewayFactsLocalCurrency(facts, plan.country.value);
        }
        if (local != null && gatewayFactTakes(fact, local)) {
          currency = local;
        } else if (entry.currencyFallback != null) {
          currency = asciiUpper(entry.currencyFallback);
        } else if (local != null) {
          currency = local;
        } else {
          currency = base.currency();
        }
      } else {
        currency = choice;
      }
      candidate.currency = currency;
      if (!gatewayFactTakes(fact, currency)) {
        return drop(candidate, "currency_unsupported:" + currency);
      }
      // Methods: the entry's (else the gateway's) ∩ allow-lists − denials, in this currency, ∩
      // the requested ones. A gateway with no known methods and no listed ones offers its own.
      List<String> offered = lowerAll(fact.methods);
      List<String> requested = new ArrayList<>();
      for (String raw : context.methods) {
        String m = asciiLower(trimSpace(raw));
        if (!m.isEmpty()) {
          requested.add(m);
        }
      }
      boolean unknown = offered.isEmpty() && entry.methods == null;
      List<String> methods;
      if (unknown) {
        methods = new ArrayList<>(requested);
      } else if (entry.methods != null) {
        methods = new ArrayList<>();
        for (String m : lowerAll(entry.methods)) {
          if (offered.isEmpty() || offered.contains(m)) {
            methods.add(m);
          }
        }
      } else {
        methods = new ArrayList<>(offered);
      }
      if (plan.allowMethods != null) {
        methods.removeIf(m -> !plan.allowMethods.contains(m));
      }
      methods.removeIf(plan.denyMethods::contains);
      final String cur = currency;
      methods.removeIf(
          m -> {
            List<String> only = fact.methodCurrencies.get(m);
            if (only == null) {
              return false;
            }
            for (String c : only) {
              if (asciiEqualFold(c, cur)) {
                return false;
              }
            }
            return true;
          });
      if (!requested.isEmpty()) {
        methods.removeIf(m -> !requested.contains(m));
      }
      if (methods.isEmpty() && !(unknown && requested.isEmpty())) {
        return drop(candidate, "method_unavailable");
      }
      candidate.methods = methods;
      // The amount, converted once with the gateway's step.
      String to;
      try {
        to = Money.parseCurrency(currency);
      } catch (EgypayException e) {
        return drop(candidate, "currency_unsupported:" + currency);
      }
      Rate rate = rates.find(base.currency(), to);
      if (rate == null) {
        return drop(candidate, "rate_not_found");
      }
      long markup = 0;
      if (!to.equals(base.currency())) {
        markup = plan.markupBps != null ? plan.markupBps : facts.fx.markupBps();
      }
      Rounding rounding = facts.fx.rounding() == null ? Rounding.HALF_UP : facts.fx.rounding();
      Money amount;
      try {
        amount = Fx.convert(base, rate, rounding, markup, gatewayFactStep(fact, currency));
      } catch (FxException e) {
        return drop(candidate, e.code());
      }
      if (!to.equals(base.currency())) {
        candidate.rate = rate;
      }
      candidate.amount = amount;
      Limit limit = fact.limits.get(currency);
      if (limit != null) {
        Long min = limit.min();
        if (min != null && amount.minor() < min) {
          return drop(candidate, "below_minimum");
        }
        Long max = limit.max();
        if (max != null && amount.minor() > max) {
          return drop(candidate, "above_maximum");
        }
      }
      candidate.available = true;
      return candidate;
    }
  }

  /** Evaluates a condition tree, recording leaf outcomes. */
  private static boolean matches(
      Condition condition,
      RoutingContext context,
      CountryResolution country,
      Instant now,
      List<TraceCondition> trace) {
    switch (condition.kind) {
      case COND_ALL -> {
        for (Condition child : condition.children) {
          if (!matches(child, context, country, now, trace)) {
            return false;
          }
        }
        return true;
      }
      case COND_ANY -> {
        for (Condition child : condition.children) {
          if (matches(child, context, country, now, trace)) {
            return true;
          }
        }
        return false;
      }
      case COND_NOT -> {
        if (condition.children.isEmpty()) {
          return true;
        }
        return !matches(condition.children.get(0), context, country, now, trace);
      }
      default -> {}
    }
    Leaf leaf = condition.leaf;
    if (leaf == null) {
      return false;
    }
    AttrValue actual =
        !"now".equals(leaf.attr) ? Context.contextValue(context, leaf.attr, country) : null;
    boolean result = leafMatches(leaf, actual, now);
    TraceCondition tc = new TraceCondition(leaf.attr, leaf.op, null, result);
    if (Context.isRedactedAttribute(leaf.attr)) {
      // never recorded
    } else if ("now".equals(leaf.attr)) {
      tc.actual = Json.str(formatRfc3339Nano(now));
    } else if (actual != null) {
      tc.actual = attrJson(actual);
    }
    trace.add(tc);
    return result;
  }

  /** A UTC instant as Go's RFC3339Nano at millisecond precision (trailing zeros trimmed). */
  static String formatRfc3339Nano(Instant now) {
    Instant ms = Instant.ofEpochMilli(now.toEpochMilli());
    String iso = ms.toString();
    int dot = iso.indexOf('.');
    if (dot < 0) {
      return iso;
    }
    String digits = iso.substring(dot + 1, iso.length() - 1);
    int end = digits.length();
    while (end > 0 && digits.charAt(end - 1) == '0') {
      end--;
    }
    String head = iso.substring(0, dot);
    return end == 0 ? head + "Z" : head + "." + digits.substring(0, end) + "Z";
  }

  private static Json attrJson(AttrValue v) {
    return switch (v) {
      case AttrValue.Flag f -> Json.bool(f.flag());
      case AttrValue.Set s -> Json.of(new ArrayList<>(s.set()));
      case AttrValue.Amount a ->
          Json.obj("minor", Long.toString(a.money().minor()), "currency", a.money().currency());
      case AttrValue.Text t -> Json.str(t.text());
    };
  }

  /** Normalises a rule operand the way the attribute is normalised. */
  private static String operand(String attribute, String value) {
    if (Context.isCountryAttribute(attribute) || attribute.equals("currency")) {
      return asciiUpper(trimSpace(value));
    }
    if (Context.isLowercaseAttribute(attribute)) {
      return asciiLower(trimSpace(value));
    }
    return value;
  }

  private static boolean disjoint(List<String> a, List<String> b) {
    for (String item : a) {
      if (b.contains(item)) {
        return false;
      }
    }
    return true;
  }

  /**
   * Evaluates one leaf. A missing attribute makes every operator false except missing (and any).
   */
  private static boolean leafMatches(Leaf leaf, AttrValue actual, Instant now) {
    switch (leaf.op) {
      case OP_ANY -> {
        return true;
      }
      case OP_MISSING -> {
        return !"now".equals(leaf.attr) && actual == null;
      }
      case OP_TIME -> {
        return timeMatches(leaf, now);
      }
      default -> {}
    }
    if (actual == null) {
      return false;
    }
    List<String> raw = new ArrayList<>();
    if (leaf.values != null) {
      for (String v : leaf.values) {
        raw.add(operand(leaf.attr, v));
      }
    }
    List<String> values = sortedSet(raw);
    String op = leaf.op;
    if (op.equals(OP_EXISTS)) {
      return true;
    }
    boolean eqOrNe = op.equals(OP_EQ) || op.equals(OP_NE);
    if (eqOrNe && actual instanceof AttrValue.Text t) {
      boolean equal =
          leaf.value instanceof Json.Str s && operand(leaf.attr, s.value()).equals(t.text());
      return op.equals(OP_EQ) == equal;
    }
    if (eqOrNe && actual instanceof AttrValue.Flag f) {
      boolean equal = leaf.value instanceof Json.Bool b && b.value() == f.flag();
      return op.equals(OP_EQ) == equal;
    }
    if (op.equals(OP_IN) && actual instanceof AttrValue.Text t) {
      return values.contains(t.text());
    }
    if (op.equals(OP_NOT_IN) && actual instanceof AttrValue.Text t) {
      return !values.contains(t.text());
    }
    if ((op.equals(OP_IN) || op.equals(OP_INTERSECTS)) && actual instanceof AttrValue.Set s) {
      return !disjoint(s.set(), values);
    }
    if ((op.equals(OP_NOT_IN) || op.equals(OP_DISJOINT)) && actual instanceof AttrValue.Set s) {
      return disjoint(s.set(), values);
    }
    if (op.equals(OP_CONTAINS_ALL) && actual instanceof AttrValue.Set s) {
      return s.set().containsAll(values);
    }
    if (op.equals(OP_BETWEEN) && actual instanceof AttrValue.Amount a) {
      return between(leaf, a.money());
    }
    return false;
  }

  private static boolean between(Leaf leaf, Money amount) {
    String code = amount.currency();
    MoneySpec[] specs = {leaf.min, leaf.max};
    for (int i = 0; i < 2; i++) {
      MoneySpec spec = specs[i];
      if (spec == null) {
        continue;
      }
      if (!asciiEqualFold(trimSpace(spec.currency()), code)) {
        return false;
      }
      Long minor = moneySpecMinorUnits(spec);
      if (minor == null) {
        return false;
      }
      boolean inside = i == 0 ? amount.minor() >= minor : amount.minor() < minor;
      if (!inside) {
        return false;
      }
    }
    return true;
  }

  /** Go's strconv.ParseInt(text, 10, 32); null when not. */
  private static Integer parseInt32(String text) {
    Long v = Ascii.parseInt64(text);
    if (v == null || v > Integer.MAX_VALUE || v < Integer.MIN_VALUE) {
      return null;
    }
    return v.intValue();
  }

  private static Integer parseHHMM(String text) {
    int colon = text.indexOf(':');
    if (colon < 0) {
      return null;
    }
    Integer hours = parseInt32(text.substring(0, colon));
    Integer minutes = parseInt32(text.substring(colon + 1));
    if (hours == null || minutes == null) {
      return null;
    }
    if (hours < 0 || hours > 24 || minutes < 0 || minutes >= 60 || hours * 60 + minutes > 24 * 60) {
      return null;
    }
    return hours * 60 + minutes;
  }

  /** The day names, Sunday first. */
  public static final List<String> WEEKDAY_NAMES =
      List.of("sun", "mon", "tue", "wed", "thu", "fri", "sat");

  private static final Pattern ZONE_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9_+\\-/]*");

  /**
   * An IANA zone by name, or null (the empty name and "Local" are not zones; offsets are not zone
   * names either).
   */
  private static ZoneId loadZone(String name) {
    if (name.isEmpty() || name.equals("Local") || !ZONE_NAME.matcher(name).matches()) {
      return null;
    }
    if (!ZoneId.getAvailableZoneIds().contains(name)) {
      return null;
    }
    try {
      return ZoneId.of(name);
    } catch (RuntimeException e) {
      return null;
    }
  }

  /** Whether tz is a known IANA zone. */
  public static boolean isTimeZone(String tz) {
    return loadZone(tz) != null;
  }

  private static boolean timeMatches(Leaf leaf, Instant now) {
    if (leaf.tz == null) {
      return false;
    }
    ZoneId zone = loadZone(leaf.tz);
    if (zone == null) {
      return false;
    }
    ZonedDateTime local = now.atZone(zone);
    DayOfWeek dow = local.getDayOfWeek();
    int weekday = dow.getValue() % 7;
    int minute = local.getHour() * 60 + local.getMinute();
    int from = 0;
    int to = 24 * 60;
    if (leaf.from != null) {
      Integer v = parseHHMM(leaf.from);
      if (v == null) {
        return false;
      }
      from = v;
    }
    if (leaf.to != null) {
      Integer v = parseHHMM(leaf.to);
      if (v == null) {
        return false;
      }
      to = v;
    }
    String today = WEEKDAY_NAMES.get(weekday);
    String yesterday = WEEKDAY_NAMES.get((weekday + 6) % 7);
    if (from <= to) {
      return dayListed(leaf, today) && minute >= from && minute < to;
    }
    // Spans midnight: the window belongs to the day it starts.
    return (dayListed(leaf, today) && minute >= from)
        || (dayListed(leaf, yesterday) && minute < to);
  }

  private static boolean dayListed(Leaf leaf, String day) {
    return leaf.days == null || leaf.days.contains(day);
  }
}
