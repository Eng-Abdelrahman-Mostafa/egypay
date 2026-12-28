package io.github.engabdelrahmanmostafa.egypay.routing;

import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

/**
 * The rule model: a rule set of route and constrain rules, their conditions and actions, and a
 * builder for rules written in code. Enumerations are their wire names (strings), as in the JSON
 * form (spec/schemas/routing-rule-set.schema.json).
 */
public final class Rules {
  private Rules() {}

  // ---- kinds, operators, enums ----------------------------------------------------------------

  /** Decides the ordered candidates; the first matching route rule wins. */
  public static final String KIND_ROUTE = "route";

  /** Narrows them; every matching constraint applies. */
  public static final String KIND_CONSTRAIN = "constrain";

  /** One comparison. */
  public static final String COND_LEAF = "leaf";

  /** Holds when every child holds (all: [] is true). */
  public static final String COND_ALL = "all";

  /** Holds when at least one child holds (any: [] is false). */
  public static final String COND_ANY = "any";

  /** Holds when its one child doesn't. */
  public static final String COND_NOT = "not";

  public static final String OP_EQ = "eq";
  public static final String OP_NE = "ne";
  public static final String OP_IN = "in";
  public static final String OP_NOT_IN = "not_in";
  public static final String OP_INTERSECTS = "intersects";
  public static final String OP_DISJOINT = "disjoint";
  public static final String OP_CONTAINS_ALL = "contains_all";
  public static final String OP_BETWEEN = "between";
  public static final String OP_EXISTS = "exists";
  public static final String OP_MISSING = "missing";
  public static final String OP_ANY = "any";
  public static final String OP_TIME = "time";

  /** The operator wire names. */
  public static final List<String> OPERATORS =
      List.of(
          OP_EQ,
          OP_NE,
          OP_IN,
          OP_NOT_IN,
          OP_INTERSECTS,
          OP_DISJOINT,
          OP_CONTAINS_ALL,
          OP_BETWEEN,
          OP_EXISTS,
          OP_MISSING,
          OP_ANY,
          OP_TIME);

  /** Whether text is an operator. */
  public static boolean isOp(String text) {
    return OPERATORS.contains(text);
  }

  /** The intent's currency: no conversion. */
  public static final String CURRENCY_BASE = "base";

  /** The currency of the customer's country (falls back to currency_fallback). */
  public static final String CURRENCY_LOCAL = "local";

  /** Fails with no_gateway. */
  public static final String FALLBACK_NONE = "none";

  /** Continues with the default route. */
  public static final String FALLBACK_DEFAULT = "default";

  /** Exactly the listed gateways. */
  public static final String PICKER_LISTED = "listed";

  /** The listed gateways, then every other configured gateway in the base currency (0.2). */
  public static final String PICKER_LISTED_THEN_CONFIGURED = "listed_then_configured";

  /** The owner's egypay.route setting, else EGYPAY_ROUTE, else the default gateway (0.2). */
  public static final String USE_SETTINGS_ROUTE = "settings_route";

  /** An explicit list. */
  public static final String USE_GATEWAYS = "gateways";

  /** No gateway: no_gateway. */
  public static final String USE_NONE = "none";

  // ---- the model ------------------------------------------------------------------------------

  /** A rule set: rules plus what happens when no route rule matches. */
  public static final class RuleSet {
    /** Always "1". */
    public String version = "1";

    /** The rules (and tenant patches), in source order. */
    public List<RuleEntry> rules = new ArrayList<>();

    /** What happens when no route rule matches (null: the settings route). */
    public DefaultRoute defaultRoute;

    /** The full rules (patches excluded). */
    public List<Rule> fullRules() {
      List<Rule> out = new ArrayList<>();
      for (RuleEntry e : rules) {
        if (e.rule != null) {
          out.add(e.rule);
        }
      }
      return out;
    }

    /** Runs the structural checks JSON Schema expresses; throws a config error. */
    public void checkShape() {
      ruleSetCheckShape(this);
    }
  }

  /** An empty rule set (0.2 behaviour). */
  public static RuleSet newRuleSet() {
    return new RuleSet();
  }

  /** The full rules of a set (patches excluded). */
  public static List<Rule> ruleSetFullRules(RuleSet s) {
    return s.fullRules();
  }

  /**
   * Runs the structural checks JSON Schema expresses and a typed parse can't; throws a config
   * error.
   */
  public static void ruleSetCheckShape(RuleSet s) {
    if (!"1".equals(s.version)) {
      throw EgypayException.config(
          "routing rules version `" + s.version + "` is not supported (expected \"1\")");
    }
    for (RuleEntry entry : s.rules) {
      if (entry.rule != null) {
        ruleCheckShape(entry.rule);
      }
    }
    if (s.defaultRoute != null
        && USE_GATEWAYS.equals(s.defaultRoute.use)
        && s.defaultRoute.gateways.isEmpty()) {
      throw EgypayException.config("a `default` with `use: gateways` needs `gateways`");
    }
  }

  /** A rule, or a tenant's patch that only switches a rule of the same id on or off. */
  public static final class RuleEntry {
    public Rule rule;
    public RulePatch patch;

    public RuleEntry(Rule rule, RulePatch patch) {
      this.rule = rule;
      this.patch = patch;
    }

    /** The rule's (or patch's) id. */
    public String id() {
      return ruleEntryId(this);
    }
  }

  /** The rule's (or patch's) id. */
  public static String ruleEntryId(RuleEntry e) {
    if (e.rule != null) {
      return e.rule.id;
    }
    if (e.patch != null) {
      return e.patch.id();
    }
    return "";
  }

  /** A tenant's switch for an inherited rule: {"id": "x", "enabled": false}. */
  public record RulePatch(String id, boolean enabled) {}

  /** One rule. */
  public static final class Rule {
    /** Matches [a-z0-9][a-z0-9._-]{0,63}. */
    public String id;

    public String description;

    /** route or constrain. */
    public String kind;

    /** Higher runs first. */
    public long priority;

    /** Whether it applies (default true). */
    public boolean enabled = true;

    /** On a central rule: tenants can't override or disable it, and it sorts before theirs. */
    public boolean locked;

    /** When it matches (null: always). */
    public Condition when;

    /** What it does. */
    public Action then = newAction();

    public Rule(String id, String kind) {
      this.id = id;
      this.kind = kind;
    }

    /** A shallow copy (the condition and action are shared). */
    public Rule copy() {
      Rule r = new Rule(id, kind);
      r.description = description;
      r.priority = priority;
      r.enabled = enabled;
      r.locked = locked;
      r.when = when;
      r.then = then;
      return r;
    }
  }

  /** An enabled rule of kind with no condition and no action. */
  public static Rule newRule(String id, String kind) {
    return new Rule(id, kind);
  }

  /** Runs the rule's structural checks; throws a config error. */
  public static void ruleCheckShape(Rule r) {
    if (!isRuleId(r.id)) {
      throw EgypayException.config(
          "routing rule id `" + r.id + "` must match [a-z0-9][a-z0-9._-]{0,63}");
    }
    Action then = r.then;
    List<String> names = new ArrayList<>();
    for (RouteEntry e : then.gateways) {
      names.add(e.gateway);
    }
    names.addAll(then.deny);
    names.addAll(then.allowOnly);
    for (String name : names) {
      if (!isGatewayName(name)) {
        throw EgypayException.config("rule `" + r.id + "`: `" + name + "` is not a gateway name");
      }
    }
    switch (r.kind) {
      case KIND_ROUTE -> {
        if (then.gateways.isEmpty()) {
          throw EgypayException.config("route rule `" + r.id + "` needs `then.gateways`");
        }
        if (!then.deny.isEmpty()
            || !then.allowOnly.isEmpty()
            || !then.denyMethods.isEmpty()
            || then.surcharge != null) {
          throw EgypayException.config(
              "route rule `"
                  + r.id
                  + "` can't use deny, allow_only, deny_methods or surcharge (use a constrain rule)");
        }
      }
      case KIND_CONSTRAIN -> {
        if (!then.gateways.isEmpty() || then.fallback != null || then.picker != null) {
          throw EgypayException.config(
              "constrain rule `"
                  + r.id
                  + "` can't use gateways, fallback or picker (use a route rule)");
        }
      }
      default -> {}
    }
    if (r.when != null) {
      conditionCheckShape(r.when);
    }
  }

  private static boolean isLowerDigit(char c) {
    return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
  }

  /** Whether id is a rule id. */
  public static boolean isRuleId(String id) {
    if (id.isEmpty() || Ascii.byteLength(id) > 64 || !isLowerDigit(id.charAt(0))) {
      return false;
    }
    for (int i = 1; i < id.length(); i++) {
      char c = id.charAt(i);
      if (!isLowerDigit(c) && c != '.' && c != '_' && c != '-') {
        return false;
      }
    }
    return true;
  }

  /** Whether name is a gateway (config) name. */
  public static boolean isGatewayName(String name) {
    if (name.isEmpty() || Ascii.byteLength(name) > 64 || !isLowerDigit(name.charAt(0))) {
      return false;
    }
    for (int i = 1; i < name.length(); i++) {
      char c = name.charAt(i);
      if (!isLowerDigit(c) && c != '_' && c != '-') {
        return false;
      }
    }
    return true;
  }

  /** A condition tree: all, any, not, or a leaf. */
  public static final class Condition {
    public String kind;

    /** Children of all / any, or the one child of not. */
    public List<Condition> children;

    /** The comparison of a leaf node. */
    public Leaf leaf;

    public Condition(String kind, List<Condition> children, Leaf leaf) {
      this.kind = kind;
      this.children = children;
      this.leaf = leaf;
    }
  }

  /** A condition that holds when every child holds. */
  public static Condition all(Condition... children) {
    return new Condition(COND_ALL, new ArrayList<>(Arrays.asList(children)), null);
  }

  /** A condition that holds when one child holds. */
  public static Condition anyOf(Condition... children) {
    return new Condition(COND_ANY, new ArrayList<>(Arrays.asList(children)), null);
  }

  /** A condition that holds when child doesn't. */
  public static Condition not(Condition child) {
    return new Condition(COND_NOT, new ArrayList<>(List.of(child)), null);
  }

  private static void conditionCheckShape(Condition c) {
    if (COND_LEAF.equals(c.kind)) {
      if (c.leaf != null) {
        leafCheckShape(c.leaf);
      }
      return;
    }
    for (Condition child : c.children) {
      conditionCheckShape(child);
    }
  }

  /** A comparison of one context attribute. Optional lists are null when absent. */
  public static final class Leaf {
    /** The attribute (customer.country, amount, metadata.&lt;key&gt;, …). */
    public String attr;

    public String op;

    /** For eq / ne: a string or a boolean (null: absent). */
    public Json value;

    /** For in, not_in, intersects, disjoint, contains_all. */
    public List<String> values;

    /** For between (inclusive). */
    public MoneySpec min;

    /** For between (exclusive). */
    public MoneySpec max;

    /** For time: mon … sun. */
    public List<String> days;

    /** For time: HH:MM, inclusive. */
    public String from;

    /** For time: HH:MM, exclusive (before from: the window spans midnight). */
    public String to;

    /** For time: an IANA zone. */
    public String tz;

    public Leaf(String attr, String op) {
      this.attr = attr;
      this.op = op;
    }
  }

  /** A leaf with only an attribute and an operator. */
  public static Leaf newLeaf(String attr, String op) {
    return new Leaf(attr, op);
  }

  private static void leafCheckShape(Leaf l) {
    String prefix = "condition on `" + l.attr + "` with `" + l.op + "`: ";
    switch (l.op) {
      case OP_EQ, OP_NE -> {
        if (!(l.value instanceof Json.Str) && !(l.value instanceof Json.Bool)) {
          throw EgypayException.config(prefix + "needs a string or boolean `value`");
        }
      }
      case OP_IN, OP_NOT_IN, OP_INTERSECTS, OP_DISJOINT, OP_CONTAINS_ALL -> {
        if (l.values == null || l.values.isEmpty()) {
          throw EgypayException.config(prefix + "needs a non-empty `values`");
        }
      }
      case OP_BETWEEN -> {
        if (l.min == null && l.max == null) {
          throw EgypayException.config(prefix + "needs `min` or `max`");
        }
      }
      case OP_TIME -> {
        if (l.tz == null) {
          throw EgypayException.config(prefix + "needs `tz`");
        }
        if (!"now".equals(l.attr)) {
          throw EgypayException.config(prefix + "applies only to `now`");
        }
      }
      default -> {}
    }
  }

  /** An amount in a rule: minor units as a decimal string, and the currency. */
  public record MoneySpec(String minor, String currency) {}

  /** Minor units of currency. */
  public static MoneySpec newMoneySpec(long minor, String currency) {
    return new MoneySpec(Long.toString(minor), currency);
  }

  /** The amount, when well-formed (digits only); null otherwise. */
  public static Long moneySpecMinorUnits(MoneySpec m) {
    String text = Ascii.trimSpace(m.minor());
    if (!Ascii.isDigits(text)) {
      return null;
    }
    BigInteger v = new BigInteger(text);
    return v.compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0 ? null : v.longValue();
  }

  /** What a rule does. Optional lists are null when absent. */
  public static final class Action {
    /** Route: the ordered gateways. */
    public List<RouteEntry> gateways = new ArrayList<>();

    /** Route: none (default) or default. */
    public String fallback;

    /** Route: listed (default for rules) or listed_then_configured. */
    public String picker;

    /** Route (default for entries) or constrain (forces): base, local or an ISO code. */
    public String currency;

    /** Constrain: gateways removed. */
    public List<String> deny = new ArrayList<>();

    /** Constrain: only these gateways remain. */
    public List<String> allowOnly = new ArrayList<>();

    /** Constrain: method allow-list (null: absent). */
    public List<String> methods;

    /** Constrain: methods removed. */
    public List<String> denyMethods = new ArrayList<>();

    /** Constrain: replaces the fee schedule's surcharge rules (null: absent). */
    public List<SurchargeSpec> surcharge;

    /** Route: the routed country decides the price. */
    public boolean countrySensitive;

    /** Route or constrain: an FX spread in basis points for conversions this rule causes. */
    public String markupBps;

    /** Labels copied into the decision. */
    public List<String> tags = new ArrayList<>();
  }

  /** An action that does nothing. */
  public static Action newAction() {
    return new Action();
  }

  /** The markup, when set and well-formed; null otherwise. */
  public static Long actionMarkup(Action a) {
    if (a.markupBps == null) {
      return null;
    }
    return parseU32(a.markupBps);
  }

  /** Parses like Rust's u32 FromStr: an optional '+' and ASCII digits; null when not. */
  public static Long parseU32(String input) {
    String text = input.startsWith("+") ? input.substring(1) : input;
    if (!Ascii.isDigits(text)) {
      return null;
    }
    BigInteger v = new BigInteger(text);
    return v.compareTo(BigInteger.valueOf(0xffffffffL)) > 0 ? null : v.longValue();
  }

  /** One gateway of a route. */
  public static final class RouteEntry {
    /** The gateway (driver config name). */
    public String gateway;

    /** The method kinds offered through it (null: the gateway's own). */
    public List<String> methods;

    /** The presentment currency. */
    public String currency;

    /** With currency local: what to use when the gateway doesn't take the local currency. */
    public String currencyFallback;

    /** The display name in the picker. */
    public String label;

    public RouteEntry(String gateway) {
      this.gateway = gateway;
    }

    private RouteEntry copy() {
      RouteEntry e = new RouteEntry(gateway);
      e.methods = methods;
      e.currency = currency;
      e.currencyFallback = currencyFallback;
      e.label = label;
      return e;
    }

    /** Offers only these method kinds. */
    public RouteEntry withMethods(String... methods) {
      RouteEntry e = copy();
      e.methods = new ArrayList<>(Arrays.asList(methods));
      return e;
    }

    /** Presents in currency (base, local, or an ISO code). */
    public RouteEntry withCurrency(String currency) {
      RouteEntry e = copy();
      e.currency = parseCurrencyChoice(currency);
      return e;
    }

    /** With local: the currency used when the gateway doesn't take the local one. */
    public RouteEntry withCurrencyFallback(String currency) {
      RouteEntry e = copy();
      e.currencyFallback = currency;
      return e;
    }

    /** Sets the picker label. */
    public RouteEntry withLabel(String label) {
      RouteEntry e = copy();
      e.label = label;
      return e;
    }
  }

  /** A gateway with its defaults. */
  public static RouteEntry newRouteEntry(String gatewayName) {
    return new RouteEntry(gatewayName);
  }

  /** Parses base, local or a code (trimmed and upper-cased). */
  public static String parseCurrencyChoice(String text) {
    if (CURRENCY_BASE.equals(text)) {
      return CURRENCY_BASE;
    }
    if (CURRENCY_LOCAL.equals(text)) {
      return CURRENCY_LOCAL;
    }
    return Ascii.asciiUpper(Ascii.trimSpace(text));
  }

  /** The ISO code, when the choice is one; null for base and local. */
  public static String currencyChoiceCode(String c) {
    return CURRENCY_BASE.equals(c) || CURRENCY_LOCAL.equals(c) ? null : c;
  }

  /** A surcharge rule inside a constraint (amounts name their currency). */
  public static final class SurchargeSpec {
    public String name;

    /** Basis points of the amount. */
    public String bps;

    public MoneySpec fixed;
    public MoneySpec min;
    public MoneySpec max;

    /** Restricts it to this gateway. */
    public String gateway;

    /** Restricts it to this method kind. */
    public String method;

    /** Restricts it to this presentment currency. */
    public String currency;
  }

  /** An empty surcharge rule. */
  public static SurchargeSpec newSurchargeSpec() {
    return new SurchargeSpec();
  }

  /** The rule set's default route. */
  public static final class DefaultRoute {
    /** settings_route (0.2), gateways or none. */
    public String use = USE_SETTINGS_ROUTE;

    /** With use gateways. */
    public List<RouteEntry> gateways = new ArrayList<>();

    /** What the picker shows (null: listed_then_configured). */
    public String picker;
  }

  /** The settings route. */
  public static DefaultRoute newDefaultRoute() {
    return new DefaultRoute();
  }

  // ---- builder --------------------------------------------------------------------------------

  /** Builds a leaf condition on one attribute. */
  public static final class AttrBuilder {
    private final String attribute;

    public AttrBuilder(String attribute) {
      this.attribute = attribute;
    }

    private Condition leaf(String op, Consumer<Leaf> fields) {
      Leaf l = newLeaf(attribute, op);
      fields.accept(l);
      return new Condition(COND_LEAF, new ArrayList<>(), l);
    }

    /** Equal to a string. */
    public Condition eq(String value) {
      return leaf(OP_EQ, l -> l.value = Json.str(value));
    }

    /** Equal to a boolean. */
    public Condition is(boolean value) {
      return leaf(OP_EQ, l -> l.value = Json.bool(value));
    }

    /** Present and not equal. */
    public Condition ne(String value) {
      return leaf(OP_NE, l -> l.value = Json.str(value));
    }

    /** One of values. */
    public Condition oneOf(String... values) {
      return leaf(OP_IN, l -> l.values = new ArrayList<>(Arrays.asList(values)));
    }

    /** Present and none of values. */
    public Condition notIn(String... values) {
      return leaf(OP_NOT_IN, l -> l.values = new ArrayList<>(Arrays.asList(values)));
    }

    /** A set sharing an element with values. */
    public Condition intersects(String... values) {
      return leaf(OP_INTERSECTS, l -> l.values = new ArrayList<>(Arrays.asList(values)));
    }

    /** min ≤ amount &lt; max (either bound optional; same currency only). */
    public Condition between(MoneySpec min, MoneySpec max) {
      return leaf(
          OP_BETWEEN,
          l -> {
            l.min = min;
            l.max = max;
          });
    }

    /** Has a value. */
    public Condition exists() {
      return leaf(OP_EXISTS, l -> {});
    }

    /** Has no value. */
    public Condition missing() {
      return leaf(OP_MISSING, l -> {});
    }
  }

  /** Starts a leaf condition on attribute. */
  public static AttrBuilder attr(String attribute) {
    return new AttrBuilder(attribute);
  }

  /** Builds a RuleSet in code. */
  public static final class RuleSetBuilder {
    private final List<RuleEntry> rules = new ArrayList<>();
    private DefaultRoute def;

    /** Adds a route rule. */
    public RuleSetBuilder route(String id, Consumer<RuleBuilder> build) {
      return add(id, KIND_ROUTE, build);
    }

    /** Adds a constrain rule. */
    public RuleSetBuilder constrain(String id, Consumer<RuleBuilder> build) {
      return add(id, KIND_CONSTRAIN, build);
    }

    private RuleSetBuilder add(String id, String kind, Consumer<RuleBuilder> build) {
      Rule rule = newRule(id, kind);
      if (build != null) {
        build.accept(new RuleBuilder(rule));
      }
      rules.add(new RuleEntry(rule, null));
      return this;
    }

    /** Adds a rule as it is. */
    public RuleSetBuilder rule(Rule rule) {
      rules.add(new RuleEntry(rule, null));
      return this;
    }

    /** Sets the default route. */
    public RuleSetBuilder defaultRoute(DefaultRoute def) {
      this.def = def;
      return this;
    }

    /** The rule set; throws a config error when a rule is malformed. */
    public RuleSet build() {
      RuleSet set = new RuleSet();
      set.rules = new ArrayList<>(rules);
      set.defaultRoute = def;
      ruleSetCheckShape(set);
      return set;
    }
  }

  /** Starts building a rule set. */
  public static RuleSetBuilder newRuleSetBuilder() {
    return new RuleSetBuilder();
  }

  /** Builds one rule. */
  public static final class RuleBuilder {
    private final Rule target;

    public RuleBuilder(Rule target) {
      this.target = target;
    }

    /** Sets the priority (higher runs first). */
    public RuleBuilder priority(long priority) {
      target.priority = priority;
      return this;
    }

    /** Sets the condition. */
    public RuleBuilder when(Condition condition) {
      target.when = condition;
      return this;
    }

    /** Sets the description. */
    public RuleBuilder description(String text) {
      target.description = text;
      return this;
    }

    /** Locks the rule (central rules only). */
    public RuleBuilder locked() {
      target.locked = true;
      return this;
    }

    /** Adds a gateway to a route. */
    public RuleBuilder gateway(RouteEntry entry) {
      target.then.gateways.add(entry);
      return this;
    }

    /** Sets the fallback of a route. */
    public RuleBuilder fallback(String fallback) {
      target.then.fallback = fallback;
      return this;
    }

    /** Sets the picker of a route. */
    public RuleBuilder picker(String picker) {
      target.then.picker = picker;
      return this;
    }

    /** Sets the currency (route default, or forced by a constraint). */
    public RuleBuilder currency(String currency) {
      target.then.currency = parseCurrencyChoice(currency);
      return this;
    }

    /** Removes gateways. */
    public RuleBuilder deny(String... gateways) {
      target.then.deny = new ArrayList<>(Arrays.asList(gateways));
      return this;
    }

    /** Keeps only these gateways. */
    public RuleBuilder allowOnly(String... gateways) {
      target.then.allowOnly = new ArrayList<>(Arrays.asList(gateways));
      return this;
    }

    /** Removes methods. */
    public RuleBuilder denyMethods(String... methods) {
      target.then.denyMethods = new ArrayList<>(Arrays.asList(methods));
      return this;
    }

    /** Allows only these methods. */
    public RuleBuilder methods(String... methods) {
      target.then.methods = new ArrayList<>(Arrays.asList(methods));
      return this;
    }

    /** Sets an FX spread for this rule's conversions. */
    public RuleBuilder markupBps(long bps) {
      target.then.markupBps = Long.toString(bps);
      return this;
    }

    /** Flags a payer from another country for review. */
    public RuleBuilder countrySensitive() {
      target.then.countrySensitive = true;
      return this;
    }

    /** Adds tags. */
    public RuleBuilder tags(String... tags) {
      target.then.tags = new ArrayList<>(Arrays.asList(tags));
      return this;
    }
  }
}
