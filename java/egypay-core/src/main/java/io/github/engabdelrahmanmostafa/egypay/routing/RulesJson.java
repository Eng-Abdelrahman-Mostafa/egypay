package io.github.engabdelrahmanmostafa.egypay.routing;

import static io.github.engabdelrahmanmostafa.egypay.routing.Rules.*;

import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import java.util.ArrayList;
import java.util.List;

/**
 * The rule model's JSON. It is decoded by hand from generic values so it is exactly as strict as
 * the schema: unknown fields, missing required fields, null where a value is required, wrong types
 * and unknown enum values are all errors. Optional fields accept null as absent. A Java null stands
 * for an absent value.
 */
public final class RulesJson {
  private RulesJson() {}

  /** A decode error (the message names the field). */
  public static final class RulesDecodeError extends RuntimeException {
    private static final long serialVersionUID = 1L;

    public RulesDecodeError(String message) {
      super(message);
    }
  }

  private static RulesDecodeError fail(String message) {
    return new RulesDecodeError(message);
  }

  /** A JSON object with the name used in error messages. */
  public static final class JsonFields {
    public final Json.Obj m;
    public String what;

    public JsonFields(Json.Obj m, String what) {
      this.m = m;
      this.what = what;
    }

    /** Rejects keys outside allowed. */
    public void only(String... allowed) {
      List<String> list = List.of(allowed);
      for (String key : m.keys()) {
        if (!list.contains(key)) {
          throw fail(what + ": unknown field `" + key + "`");
        }
      }
    }

    public boolean has(String key) {
      return m.has(key);
    }

    /** The value of a field (null when absent). */
    public Json get(String key) {
      return m.get(key);
    }

    /** The value of an optional field (absent or JSON null: null). */
    public Json present(String key) {
      Json v = m.get(key);
      return v == null || v.isNull() ? null : v;
    }

    public String str(String key) {
      if (!has(key)) {
        throw fail(what + ": missing field `" + key + "`");
      }
      if (!(m.get(key) instanceof Json.Str s)) {
        throw fail(what + ": `" + key + "` must be a string");
      }
      return s.value();
    }

    public String optStr(String key) {
      Json v = present(key);
      if (v == null) {
        return null;
      }
      if (!(v instanceof Json.Str s)) {
        throw fail(what + ": `" + key + "` must be a string");
      }
      return s.value();
    }

    public boolean boolOr(String key, boolean def) {
      if (!has(key)) {
        return def;
      }
      if (!(m.get(key) instanceof Json.Bool b)) {
        throw fail(what + ": `" + key + "` must be a boolean");
      }
      return b.value();
    }

    /** A defaulted list: absent is empty, null is an error. */
    public List<String> strs(String key) {
      if (!has(key)) {
        return new ArrayList<>();
      }
      return stringList(m.get(key), what + "." + key);
    }

    /** An optional list: absent or null is null, otherwise a list. */
    public List<String> optStrs(String key) {
      Json v = present(key);
      if (v == null) {
        return null;
      }
      return stringList(v, what + "." + key);
    }
  }

  /** value as an object, or an error naming what. */
  public static JsonFields asObject(Json value, String what) {
    if (!(value instanceof Json.Obj o)) {
      throw fail(what + " must be an object");
    }
    return new JsonFields(o, what);
  }

  private static List<String> stringList(Json v, String what) {
    if (!(v instanceof Json.Arr a)) {
      throw fail(what + " must be an array");
    }
    List<String> out = new ArrayList<>();
    for (Json item : a) {
      if (!(item instanceof Json.Str s)) {
        throw fail(what + " must hold strings");
      }
      out.add(s.value());
    }
    return out;
  }

  /** A required enum field. */
  public static String enumOf(JsonFields o, String key, String... allowed) {
    String s = o.str(key);
    for (String a : allowed) {
      if (a.equals(s)) {
        return a;
      }
    }
    throw fail(o.what + ": unknown variant `" + s + "` for `" + key + "`");
  }

  /** An optional enum field. */
  public static String optEnum(JsonFields o, String key, String... allowed) {
    if (o.present(key) == null) {
      return null;
    }
    return enumOf(o, key, allowed);
  }

  /** Parses a rule set from a generic JSON value strictly (without the shape checks). */
  public static RuleSet decodeRuleSet(Json value) {
    JsonFields o = asObject(value, "rule set");
    o.only("version", "rules", "default");
    RuleSet set = new RuleSet();
    set.version = o.str("version");
    if (!o.has("rules")) {
      throw fail("rule set: missing field `rules`");
    }
    if (!(o.get("rules") instanceof Json.Arr items)) {
      throw fail("rule set: `rules` must be an array");
    }
    List<RuleEntry> rules = new ArrayList<>();
    for (Json item : items) {
      rules.add(decodeRuleEntry(item));
    }
    set.rules = rules;
    Json d = o.present("default");
    set.defaultRoute = d == null ? null : decodeDefaultRoute(d);
    return set;
  }

  /** Parses a rule or a patch. */
  public static RuleEntry decodeRuleEntry(Json value) {
    boolean patch = value instanceof Json.Obj;
    if (value instanceof Json.Obj o) {
      for (String key : o.keys()) {
        if (!key.equals("id") && !key.equals("enabled")) {
          patch = false;
        }
      }
    }
    if (patch) {
      JsonFields o = new JsonFields((Json.Obj) value, "rule patch");
      String id = o.str("id");
      if (!o.has("enabled")) {
        throw fail("rule patch: missing field `enabled`");
      }
      boolean enabled = o.boolOr("enabled", false);
      return new RuleEntry(null, new RulePatch(id, enabled));
    }
    return new RuleEntry(decodeRule(value), null);
  }

  /** Parses a rule strictly. */
  public static Rule decodeRule(Json value) {
    JsonFields o = asObject(value, "rule");
    o.only("id", "description", "kind", "priority", "enabled", "locked", "when", "then");
    String id = o.str("id");
    o.what = "rule `" + id + "`";
    String description = o.optStr("description");
    String kind = enumOf(o, "kind", KIND_ROUTE, KIND_CONSTRAIN);
    Rule r = newRule(id, kind);
    r.description = description;
    if (o.has("priority")) {
      try {
        r.priority = decodeIntString(o.get("priority"));
      } catch (RulesDecodeError e) {
        throw fail(o.what + ": " + e.getMessage());
      }
    }
    r.enabled = o.boolOr("enabled", true);
    r.locked = o.boolOr("locked", false);
    Json when = o.present("when");
    if (when != null) {
      r.when = decodeCondition(when);
    }
    if (!o.has("then")) {
      throw fail(o.what + ": missing field `then`");
    }
    r.then = decodeAction(o.get("then"));
    return r;
  }

  /** An integer written as a decimal string (numbers accepted). */
  private static long decodeIntString(Json v) {
    if (v instanceof Json.Str s) {
      Long n = Ascii.parseInt64(s.value());
      if (n == null) {
        throw fail("`" + s.value() + "` is not an integer");
      }
      return n;
    }
    if (v instanceof Json.Num num) {
      Long n = Ascii.parseInt64(num.text());
      if (n == null) {
        throw fail("priority must be an integer");
      }
      return n;
    }
    throw fail("priority must be an integer string");
  }

  /** Parses a condition strictly. */
  public static Condition decodeCondition(Json value) {
    if (!(value instanceof Json.Obj m)) {
      throw fail("a condition must be an object");
    }
    boolean onlyAll = m.size() == 1 && m.has("all");
    boolean onlyAny = m.size() == 1 && m.has("any");
    if (onlyAll || onlyAny) {
      String key = onlyAny ? "any" : "all";
      String kind = onlyAny ? COND_ANY : COND_ALL;
      if (!(m.get(key) instanceof Json.Arr items)) {
        throw fail("`" + key + "` must be an array of conditions");
      }
      List<Condition> children = new ArrayList<>();
      for (Json item : items) {
        children.add(decodeCondition(item));
      }
      return new Condition(kind, children, null);
    }
    if (m.size() == 1 && m.has("not")) {
      return new Condition(COND_NOT, new ArrayList<>(List.of(decodeCondition(m.get("not")))), null);
    }
    return new Condition(COND_LEAF, new ArrayList<>(), decodeLeaf(m));
  }

  /** Parses a leaf condition strictly. */
  public static Leaf decodeLeaf(Json.Obj m) {
    JsonFields o = new JsonFields(m, "condition");
    o.only("attr", "op", "value", "values", "min", "max", "days", "from", "to", "tz");
    String attr = o.str("attr");
    Leaf l = newLeaf(attr, enumOf(o, "op", OPERATORS.toArray(new String[0])));
    l.value = o.present("value");
    l.values = o.optStrs("values");
    l.min = decodeOptMoneySpec(o, "min");
    l.max = decodeOptMoneySpec(o, "max");
    l.days = o.optStrs("days");
    l.from = o.optStr("from");
    l.to = o.optStr("to");
    l.tz = o.optStr("tz");
    return l;
  }

  private static MoneySpec decodeOptMoneySpec(JsonFields o, String key) {
    Json v = o.present(key);
    if (v == null) {
      return null;
    }
    JsonFields m = asObject(v, o.what + "." + key);
    m.only("minor", "currency");
    return new MoneySpec(m.str("minor"), m.str("currency"));
  }

  /** Parses an amount strictly ({"minor", "currency"}, both strings). */
  public static MoneySpec decodeMoneySpec(Json value) {
    MoneySpec spec =
        decodeOptMoneySpec(new JsonFields(Json.obj("amount", value), "money"), "amount");
    if (spec == null) {
      throw fail("money: expected an object");
    }
    return spec;
  }

  /** An optional currency choice field (base, local or a three-letter code). */
  public static String decodeCurrencyChoice(JsonFields o, String key) {
    String text = o.optStr(key);
    if (text == null) {
      return null;
    }
    String choice = parseCurrencyChoice(text);
    String code = currencyChoiceCode(choice);
    if (code != null && !isAlpha3(code)) {
      throw fail("`" + text + "` is not `base`, `local` or a currency code");
    }
    return choice;
  }

  /** Whether code is three ASCII letters. */
  public static boolean isAlpha3(String code) {
    if (code.length() != 3) {
      return false;
    }
    for (int i = 0; i < 3; i++) {
      char c = code.charAt(i);
      if (!((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z'))) {
        return false;
      }
    }
    return true;
  }

  /** Parses an action strictly. */
  public static Action decodeAction(Json value) {
    JsonFields o = asObject(value, "then");
    o.only(
        "gateways",
        "fallback",
        "picker",
        "currency",
        "deny",
        "allow_only",
        "methods",
        "deny_methods",
        "surcharge",
        "country_sensitive",
        "markup_bps",
        "tags");
    Action a = newAction();
    if (o.has("gateways")) {
      a.gateways = decodeRouteEntries(o.get("gateways"));
    }
    a.fallback = optEnum(o, "fallback", FALLBACK_NONE, FALLBACK_DEFAULT);
    a.picker = optEnum(o, "picker", PICKER_LISTED, PICKER_LISTED_THEN_CONFIGURED);
    a.currency = decodeCurrencyChoice(o, "currency");
    a.deny = o.strs("deny");
    a.allowOnly = o.strs("allow_only");
    a.methods = o.optStrs("methods");
    a.denyMethods = o.strs("deny_methods");
    Json surcharge = o.present("surcharge");
    if (surcharge != null) {
      if (!(surcharge instanceof Json.Arr items)) {
        throw fail("`surcharge` must be an array");
      }
      List<SurchargeSpec> list = new ArrayList<>();
      for (Json item : items) {
        list.add(decodeSurcharge(item));
      }
      a.surcharge = list;
    }
    a.countrySensitive = o.boolOr("country_sensitive", false);
    a.markupBps = o.optStr("markup_bps");
    a.tags = o.strs("tags");
    return a;
  }

  /** Parses a list of route entries strictly. */
  public static List<RouteEntry> decodeRouteEntries(Json v) {
    if (!(v instanceof Json.Arr items)) {
      throw fail("`gateways` must be an array");
    }
    List<RouteEntry> out = new ArrayList<>();
    for (Json item : items) {
      JsonFields o = asObject(item, "route entry");
      o.only("gateway", "methods", "currency", "currency_fallback", "label");
      RouteEntry e = new RouteEntry(o.str("gateway"));
      e.methods = o.optStrs("methods");
      e.currency = decodeCurrencyChoice(o, "currency");
      e.currencyFallback = o.optStr("currency_fallback");
      e.label = o.optStr("label");
      out.add(e);
    }
    return out;
  }

  /** Parses a surcharge rule strictly. */
  public static SurchargeSpec decodeSurcharge(Json v) {
    JsonFields o = asObject(v, "surcharge");
    o.only("name", "bps", "fixed", "min", "max", "gateway", "method", "currency");
    SurchargeSpec s = newSurchargeSpec();
    s.name = o.optStr("name");
    s.bps = o.optStr("bps");
    s.gateway = o.optStr("gateway");
    s.method = o.optStr("method");
    s.currency = o.optStr("currency");
    s.fixed = decodeOptMoneySpec(o, "fixed");
    s.min = decodeOptMoneySpec(o, "min");
    s.max = decodeOptMoneySpec(o, "max");
    return s;
  }

  /** Parses a default route strictly. */
  public static DefaultRoute decodeDefaultRoute(Json v) {
    JsonFields o = asObject(v, "default");
    o.only("use", "gateways", "picker");
    DefaultRoute d = newDefaultRoute();
    if (o.has("use")) {
      d.use = enumOf(o, "use", USE_SETTINGS_ROUTE, USE_GATEWAYS, USE_NONE);
    }
    if (o.has("gateways")) {
      d.gateways = decodeRouteEntries(o.get("gateways"));
    }
    d.picker = optEnum(o, "picker", PICKER_LISTED, PICKER_LISTED_THEN_CONFIGURED);
    return d;
  }

  /**
   * Parses a rule set from JSON text and checks its shape; a config error when it doesn't match.
   */
  public static RuleSet parseRuleSet(String text) {
    Json value;
    try {
      value = JsonCodec.decode(text);
    } catch (RuntimeException e) {
      throw EgypayException.config("invalid routing rules: " + e.getMessage());
    }
    return ruleSetFromValue(value);
  }

  /** Parses a rule set from JSON bytes and checks its shape. */
  public static RuleSet parseRuleSet(byte[] text) {
    Json value;
    try {
      value = JsonCodec.decode(text);
    } catch (RuntimeException e) {
      throw EgypayException.config("invalid routing rules: " + e.getMessage());
    }
    return ruleSetFromValue(value);
  }

  /** Parses a rule set from a generic JSON value and checks its shape. */
  public static RuleSet ruleSetFromValue(Json value) {
    RuleSet set;
    try {
      set = decodeRuleSet(value);
    } catch (RulesDecodeError e) {
      throw EgypayException.config("invalid routing rules: " + e.getMessage());
    }
    ruleSetCheckShape(set);
    return set;
  }

  // ---- encoding -------------------------------------------------------------------------------

  /**
   * The rule set as a generic JSON value (the shape the decoder reads: optional fields omitted when
   * absent, empty lists omitted where the schema defaults them, priority as a string).
   */
  public static Json.Obj ruleSetJsonValue(RuleSet s) {
    Json.Arr rules = new Json.Arr();
    for (RuleEntry e : s.rules) {
      rules.add(ruleEntryJsonValue(e));
    }
    Json.Obj out = Json.obj("version", s.version, "rules", rules);
    if (s.defaultRoute != null) {
      out.put("default", defaultRouteJsonValue(s.defaultRoute));
    }
    return out;
  }

  /** The entry as a generic JSON value. */
  public static Json.Obj ruleEntryJsonValue(RuleEntry e) {
    if (e.patch != null) {
      return Json.obj("id", e.patch.id(), "enabled", e.patch.enabled());
    }
    if (e.rule != null) {
      return ruleJsonValue(e.rule);
    }
    return Json.obj();
  }

  /** The rule as a generic JSON value. */
  public static Json.Obj ruleJsonValue(Rule r) {
    Json.Obj out =
        Json.obj(
            "id", r.id,
            "kind", r.kind,
            "priority", Long.toString(r.priority),
            "enabled", r.enabled,
            "locked", r.locked,
            "then", actionJsonValue(r.then));
    if (r.description != null) {
      out.put("description", r.description);
    }
    if (r.when != null) {
      out.put("when", conditionJsonValue(r.when));
    }
    return out;
  }

  /** The condition as a generic JSON value. */
  public static Json.Obj conditionJsonValue(Condition c) {
    switch (c.kind) {
      case COND_ALL, COND_ANY -> {
        Json.Arr children = new Json.Arr();
        for (Condition child : c.children) {
          children.add(conditionJsonValue(child));
        }
        return Json.obj(c.kind, children);
      }
      case COND_NOT -> {
        return Json.obj(
            "not", c.children.isEmpty() ? Json.NULL : conditionJsonValue(c.children.get(0)));
      }
      default -> {
        return c.leaf != null ? leafJsonValue(c.leaf) : Json.obj();
      }
    }
  }

  /** The leaf as a generic JSON value. */
  public static Json.Obj leafJsonValue(Leaf l) {
    Json.Obj out = Json.obj("attr", l.attr, "op", l.op);
    if (l.value != null) {
      out.put("value", l.value);
    }
    if (l.values != null) {
      out.put("values", new ArrayList<>(l.values));
    }
    if (l.min != null) {
      out.put("min", moneySpecJsonValue(l.min));
    }
    if (l.max != null) {
      out.put("max", moneySpecJsonValue(l.max));
    }
    if (l.days != null) {
      out.put("days", new ArrayList<>(l.days));
    }
    out.putIfNotNull("from", l.from);
    out.putIfNotNull("to", l.to);
    out.putIfNotNull("tz", l.tz);
    return out;
  }

  /** The amount as a generic JSON value. */
  public static Json.Obj moneySpecJsonValue(MoneySpec m) {
    return Json.obj("minor", m.minor(), "currency", m.currency());
  }

  /** The action as a generic JSON value. */
  public static Json.Obj actionJsonValue(Action a) {
    Json.Obj out = Json.obj();
    if (!a.gateways.isEmpty()) {
      out.put("gateways", entriesJsonValue(a.gateways));
    }
    out.putIfNotNull("fallback", a.fallback);
    out.putIfNotNull("picker", a.picker);
    out.putIfNotNull("currency", a.currency);
    if (!a.deny.isEmpty()) {
      out.put("deny", new ArrayList<>(a.deny));
    }
    if (!a.allowOnly.isEmpty()) {
      out.put("allow_only", new ArrayList<>(a.allowOnly));
    }
    if (!a.denyMethods.isEmpty()) {
      out.put("deny_methods", new ArrayList<>(a.denyMethods));
    }
    if (!a.tags.isEmpty()) {
      out.put("tags", new ArrayList<>(a.tags));
    }
    if (a.methods != null) {
      out.put("methods", new ArrayList<>(a.methods));
    }
    if (a.surcharge != null) {
      Json.Arr list = new Json.Arr();
      for (SurchargeSpec s : a.surcharge) {
        list.add(surchargeJsonValue(s));
      }
      out.put("surcharge", list);
    }
    if (a.countrySensitive) {
      out.put("country_sensitive", true);
    }
    out.putIfNotNull("markup_bps", a.markupBps);
    return out;
  }

  /** Route entries as generic JSON values. */
  public static Json.Arr entriesJsonValue(List<RouteEntry> entries) {
    Json.Arr out = new Json.Arr();
    for (RouteEntry e : entries) {
      out.add(routeEntryJsonValue(e));
    }
    return out;
  }

  /** The route entry as a generic JSON value. */
  public static Json.Obj routeEntryJsonValue(RouteEntry e) {
    Json.Obj out = Json.obj("gateway", e.gateway);
    if (e.methods != null) {
      out.put("methods", new ArrayList<>(e.methods));
    }
    out.putIfNotNull("currency", e.currency);
    out.putIfNotNull("currency_fallback", e.currencyFallback);
    out.putIfNotNull("label", e.label);
    return out;
  }

  /** The surcharge as a generic JSON value. */
  public static Json.Obj surchargeJsonValue(SurchargeSpec s) {
    Json.Obj out = Json.obj();
    out.putIfNotNull("name", s.name);
    out.putIfNotNull("bps", s.bps);
    out.putIfNotNull("gateway", s.gateway);
    out.putIfNotNull("method", s.method);
    out.putIfNotNull("currency", s.currency);
    if (s.fixed != null) {
      out.put("fixed", moneySpecJsonValue(s.fixed));
    }
    if (s.min != null) {
      out.put("min", moneySpecJsonValue(s.min));
    }
    if (s.max != null) {
      out.put("max", moneySpecJsonValue(s.max));
    }
    return out;
  }

  /** The default route as a generic JSON value. */
  public static Json.Obj defaultRouteJsonValue(DefaultRoute d) {
    Json.Obj out = Json.obj("use", d.use);
    if (!d.gateways.isEmpty()) {
      out.put("gateways", entriesJsonValue(d.gateways));
    }
    out.putIfNotNull("picker", d.picker);
    return out;
  }

  // ---- canonical JSON -------------------------------------------------------------------------

  /**
   * The canonical JSON text of a generic value: object keys sorted by their UTF-8 bytes, no white
   * space, numbers written as strings.
   */
  public static String canonical(Json value) {
    StringBuilder out = new StringBuilder();
    writeCanonical(out, value == null ? Json.NULL : value);
    return out.toString();
  }

  private static void writeCanonical(StringBuilder out, Json value) {
    switch (value) {
      case Json.Null n -> out.append("null");
      case Json.Bool b -> out.append(b.value() ? "true" : "false");
      case Json.Num n -> writeString(out, n.text());
      case Json.Str s -> writeString(out, s.value());
      case Json.Arr a -> {
        out.append('[');
        for (int i = 0; i < a.size(); i++) {
          if (i > 0) {
            out.append(',');
          }
          writeCanonical(out, a.get(i));
        }
        out.append(']');
      }
      case Json.Obj o -> {
        List<String> keys = new ArrayList<>(o.keys());
        Ascii.sortStrings(keys);
        out.append('{');
        for (int i = 0; i < keys.size(); i++) {
          if (i > 0) {
            out.append(',');
          }
          writeString(out, keys.get(i));
          out.append(':');
          writeCanonical(out, o.get(keys.get(i)));
        }
        out.append('}');
      }
    }
  }

  private static final char[] HEX = "0123456789abcdef".toCharArray();

  /** Escapes like serde_json: quote, backslash and control characters only. */
  private static void writeString(StringBuilder out, String s) {
    out.append('"');
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> out.append("\\\"");
        case '\\' -> out.append("\\\\");
        case '\b' -> out.append("\\b");
        case '\f' -> out.append("\\f");
        case '\n' -> out.append("\\n");
        case '\r' -> out.append("\\r");
        case '\t' -> out.append("\\t");
        default -> {
          if (c < 0x20) {
            out.append("\\u00").append(HEX[c >> 4]).append(HEX[c & 0xf]);
          } else {
            out.append(c);
          }
        }
      }
    }
    out.append('"');
  }
}
