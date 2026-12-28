package io.github.engabdelrahmanmostafa.egypay.routing;

import static io.github.engabdelrahmanmostafa.egypay.routing.Ascii.asciiEqualFold;
import static io.github.engabdelrahmanmostafa.egypay.routing.Ascii.asciiLower;
import static io.github.engabdelrahmanmostafa.egypay.routing.Ascii.asciiUpper;
import static io.github.engabdelrahmanmostafa.egypay.routing.Ascii.sortedSet;
import static io.github.engabdelrahmanmostafa.egypay.routing.Ascii.trimSpace;
import static io.github.engabdelrahmanmostafa.egypay.routing.Rules.*;

import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.routing.Evaluate.GatewayFact;
import io.github.engabdelrahmanmostafa.egypay.routing.Evaluate.GatewayFacts;
import io.github.engabdelrahmanmostafa.egypay.routing.Merge.Diagnostic;
import io.github.engabdelrahmanmostafa.egypay.routing.Merge.MergedRule;
import io.github.engabdelrahmanmostafa.egypay.routing.Merge.MergedRules;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Rule validation: the error and warning codes shared with the other ports.
 *
 * <pre>
 *   errors:   schema, duplicate_id, unknown_attribute, unknown_operator, bad_operand,
 *             post_hoc_attribute, invalid_country, invalid_currency, invalid_timezone, range_empty,
 *             unknown_gateway, currency_unsupported, method_unsupported, fx_unavailable,
 *             fixed_fee_without_currency, empty_route
 *   warnings: gateway_not_configured, unreachable_rule, conflicting_currency,
 *             locked_override_ignored, not_operator_on_missing, no_catch_all
 * </pre>
 */
public final class Validate {
  private Validate() {}

  /** Validation results. */
  public static final class Report {
    /** Problems that make the rules unusable. */
    public final List<Diagnostic> errors = new ArrayList<>();

    /** Things that are probably not what was meant. */
    public final List<Diagnostic> warnings = new ArrayList<>();

    /** No errors. */
    public boolean isOk() {
      return errors.isEmpty();
    }

    /** The error codes, sorted and unique. */
    public List<String> errorCodes() {
      return reportErrorCodes(this);
    }

    /** The warning codes, sorted and unique. */
    public List<String> warningCodes() {
      return reportWarningCodes(this);
    }
  }

  /** No errors. */
  public static boolean reportIsOk(Report r) {
    return r.isOk();
  }

  /** The error codes, sorted and unique. */
  public static List<String> reportErrorCodes(Report r) {
    List<String> codes = new ArrayList<>();
    for (Diagnostic d : r.errors) {
      codes.add(d.code());
    }
    return sortedSet(codes);
  }

  /** The warning codes, sorted and unique. */
  public static List<String> reportWarningCodes(Report r) {
    List<String> codes = new ArrayList<>();
    for (Diagnostic d : r.warnings) {
      codes.add(d.code());
    }
    return sortedSet(codes);
  }

  private static void addError(Report r, String code, String rule, String message) {
    r.errors.add(Merge.newDiagnostic(code, rule, message));
  }

  private static void addWarning(Report r, String code, String rule, String message) {
    r.warnings.add(Merge.newDiagnostic(code, rule, message));
  }

  /**
   * Validates a rule-set document as a generic JSON value (what an admin form or a config file
   * holds): the shape first, then everything validate checks.
   */
  public static Report validateJson(Json value, GatewayFacts facts, boolean fxAvailable) {
    Report report = new Report();
    // Codes a typed parse would fold into schema.
    if (value instanceof Json.Obj o && o.get("rules") instanceof Json.Arr rules) {
      Set<String> ids = new HashSet<>();
      for (Json rule : rules) {
        Json.Obj m = rule instanceof Json.Obj ro ? ro : Json.obj();
        String id = m.get("id") instanceof Json.Str s ? s.value() : "";
        if (!id.isEmpty()) {
          if (ids.contains(id)) {
            addError(report, "duplicate_id", id, "rule id `" + id + "` appears twice");
          }
          ids.add(id);
        }
        if (m.has("when")) {
          scanOperators(m.get("when"), id, report);
        }
      }
    }
    if (!report.errors.isEmpty()) {
      return report;
    }
    RuleSet set;
    try {
      set = RulesJson.decodeRuleSet(value);
    } catch (RulesJson.RulesDecodeError e) {
      addError(report, "schema", "", "invalid routing rules: " + e.getMessage());
      return report;
    }
    if (!"1".equals(set.version)) {
      addError(
          report, "schema", "", "version `" + set.version + "` is not supported (expected \"1\")");
      return report;
    }
    Report rest = validate(Merge.single(set), facts, fxAvailable);
    report.errors.addAll(rest.errors);
    report.warnings.addAll(rest.warnings);
    return report;
  }

  private static void scanOperators(Json condition, String rule, Report report) {
    if (!(condition instanceof Json.Obj m)) {
      return;
    }
    for (String key : List.of("all", "any")) {
      if (m.get(key) instanceof Json.Arr children) {
        for (Json child : children) {
          scanOperators(child, rule, report);
        }
      }
    }
    if (m.has("not")) {
      scanOperators(m.get("not"), rule, report);
    }
    if (m.get("op") instanceof Json.Str op && !isOp(op.value())) {
      addError(report, "unknown_operator", rule, "unknown operator `" + op.value() + "`");
    }
  }

  private record Forced(String currency, String rule) {}

  /**
   * Validates merged rules against the owner's gateways. fxAvailable: a rate source is registered.
   */
  public static Report validate(MergedRules rules, GatewayFacts facts, boolean fxAvailable) {
    Report report = new Report();
    String routeCatchAll = "";
    List<Forced> forcedCurrencies = new ArrayList<>();
    boolean hasCatchAll = false;
    for (MergedRule merged : rules.rules()) {
      Rule rule = merged.rule();
      try {
        ruleCheckShape(rule);
      } catch (EgypayException e) {
        String code =
            KIND_ROUTE.equals(rule.kind) && rule.then.gateways.isEmpty()
                ? "empty_route"
                : "bad_operand";
        addError(report, code, rule.id, e.detail());
      }
      if (rule.when != null) {
        checkCondition(rule.when, rule, report);
      }
      checkAction(rule, facts, fxAvailable, report);
      if (!rule.enabled) {
        continue;
      }
      if (KIND_ROUTE.equals(rule.kind)) {
        if (!routeCatchAll.isEmpty()) {
          addWarning(
              report,
              "unreachable_rule",
              rule.id,
              "route rule `"
                  + rule.id
                  + "` never runs: `"
                  + routeCatchAll
                  + "` matches everything before it");
        }
        if (isCatchAll(rule.when)) {
          hasCatchAll = true;
          if (routeCatchAll.isEmpty()) {
            routeCatchAll = rule.id;
          }
        }
      } else if (KIND_CONSTRAIN.equals(rule.kind)) {
        if (rule.then.currency != null) {
          forcedCurrencies.add(new Forced(rule.then.currency, rule.id));
        }
      }
    }
    Set<String> distinct = new HashSet<>();
    for (Forced f : forcedCurrencies) {
      distinct.add(f.currency());
    }
    if (distinct.size() > 1) {
      for (Forced f : forcedCurrencies) {
        addWarning(
            report,
            "conflicting_currency",
            f.rule(),
            "constraints force different currencies; the first matching one wins");
      }
    }
    if (USE_NONE.equals(rules.defaultRoute().use) && !hasCatchAll) {
      addWarning(
          report,
          "no_catch_all",
          "",
          "the default is `none` and no route rule matches everything: some checkouts get no gateway");
    }
    for (RouteEntry entry : rules.defaultRoute().gateways) {
      checkEntry("default", entry, null, facts, fxAvailable, report);
    }
    return report;
  }

  private static boolean isCatchAll(Condition when) {
    if (when == null) {
      return true;
    }
    return switch (when.kind) {
      case COND_LEAF -> when.leaf != null && OP_ANY.equals(when.leaf.op);
      case COND_ALL -> when.children.stream().allMatch(Validate::isCatchAll);
      default -> false;
    };
  }

  /** Attributes that always have a value. */
  private static boolean alwaysPresent(String attribute) {
    return attribute.equals("currency")
        || attribute.equals("amount")
        || attribute.equals("now")
        || attribute.equals("ip.anonymous");
  }

  private static void checkCondition(Condition condition, Rule rule, Report report) {
    switch (condition.kind) {
      case COND_ALL, COND_ANY -> {
        for (Condition child : condition.children) {
          checkCondition(child, rule, report);
        }
      }
      case COND_NOT -> {
        if (condition.children.isEmpty()) {
          return;
        }
        Condition child = condition.children.get(0);
        if (COND_LEAF.equals(child.kind) && child.leaf != null && !alwaysPresent(child.leaf.attr)) {
          String op = child.leaf.op;
          if (!op.equals(OP_EXISTS) && !op.equals(OP_MISSING) && !op.equals(OP_ANY)) {
            addWarning(
                report,
                "not_operator_on_missing",
                rule.id,
                "`not` around `"
                    + op
                    + "` is also true when `"
                    + child.leaf.attr
                    + "` is missing; `not_in`/`ne` are false then");
          }
        }
        checkCondition(child, rule, report);
      }
      case COND_LEAF -> {
        if (condition.leaf != null) {
          checkLeaf(condition.leaf, rule, report);
        }
      }
      default -> {}
    }
  }

  /** Go's strconv.ParseUint(text, 10, 8) after an optional '+'; null when not. */
  private static Integer parseU8(String text) {
    String t = text.startsWith("+") ? text.substring(1) : text;
    if (!Ascii.isDigits(t)) {
      return null;
    }
    if (t.length() > 3) {
      return null;
    }
    int v = Integer.parseInt(t);
    return v > 255 ? null : v;
  }

  private static boolean isHHMM(String text) {
    if (text == null) {
      return true;
    }
    if (text.length() != 5 || text.charAt(2) != ':') {
      return false;
    }
    Integer h = parseU8(text.substring(0, 2));
    Integer m = parseU8(text.substring(3));
    return h != null
        && m != null
        && h <= 24
        && m < 60
        && (!text.substring(0, 2).equals("24") || text.substring(3).equals("00"));
  }

  private static void checkLeaf(Leaf leaf, Rule rule, Report report) {
    String id = rule.id;
    if (Context.POST_HOC_ATTRIBUTES.contains(leaf.attr)) {
      addError(
          report,
          "post_hoc_attribute",
          id,
          "`" + leaf.attr + "` is known only after the payment; it can't route");
      return;
    }
    if (!Context.isAttribute(leaf.attr)) {
      addError(report, "unknown_attribute", id, "unknown attribute `" + leaf.attr + "`");
      return;
    }
    boolean setAttribute = leaf.attr.equals("customer.groups") || leaf.attr.equals("methods");
    switch (leaf.op) {
      case OP_EQ, OP_NE -> {
        if (setAttribute) {
          addError(
              report,
              "bad_operand",
              id,
              "`" + leaf.attr + "` is a set: use intersects / contains_all");
        }
      }
      case OP_INTERSECTS, OP_DISJOINT, OP_CONTAINS_ALL -> {
        if (!setAttribute) {
          addError(
              report, "bad_operand", id, "`" + leaf.op + "` on `" + leaf.attr + "` (not a set)");
        }
      }
      case OP_BETWEEN -> {
        if (!leaf.attr.equals("amount")) {
          addError(report, "bad_operand", id, "`between` applies only to `amount`");
        }
      }
      case OP_TIME -> {
        if (leaf.tz != null && !Evaluate.isTimeZone(leaf.tz)) {
          addError(report, "invalid_timezone", id, "unknown time zone `" + leaf.tz + "`");
        }
        boolean daysOk = true;
        if (leaf.days != null) {
          for (String day : leaf.days) {
            if (!Evaluate.WEEKDAY_NAMES.contains(day)) {
              daysOk = false;
            }
          }
        }
        if (!daysOk || !isHHMM(leaf.from) || !isHHMM(leaf.to)) {
          addError(report, "bad_operand", id, "`time` needs days mon…sun and HH:MM bounds");
        }
      }
      default -> {}
    }
    List<String> operands = new ArrayList<>();
    if (leaf.values != null) {
      operands.addAll(leaf.values);
    }
    if (leaf.value instanceof Json.Str s) {
      operands.add(s.value());
    }
    if (Context.isCountryAttribute(leaf.attr)) {
      for (String value : operands) {
        if (Context.normalizeCountry(value) == null) {
          addError(
              report, "invalid_country", id, "`" + value + "` is not an ISO 3166-1 alpha-2 code");
        }
      }
    }
    if (leaf.attr.equals("currency")) {
      for (String value : operands) {
        if (!isCurrency(value)) {
          addError(report, "invalid_currency", id, "`" + value + "` is not an ISO 4217 code");
        }
      }
    }
    if (leaf.op.equals(OP_BETWEEN)) {
      Set<String> currencies = new HashSet<>();
      List<Long> bounds = new ArrayList<>();
      for (MoneySpec bound : new MoneySpec[] {leaf.min, leaf.max}) {
        if (bound == null) {
          continue;
        }
        if (!isCurrency(bound.currency())) {
          addError(
              report, "invalid_currency", id, "`" + bound.currency() + "` is not an ISO 4217 code");
        }
        currencies.add(asciiUpper(trimSpace(bound.currency())));
        Long minor = moneySpecMinorUnits(bound);
        if (minor != null) {
          bounds.add(minor);
        } else {
          addError(report, "bad_operand", id, "`" + bound.minor() + "` is not minor units");
        }
      }
      boolean empty =
          currencies.size() > 1
              || (leaf.min != null
                  && leaf.max != null
                  && bounds.size() == 2
                  && bounds.get(0) >= bounds.get(1));
      if (empty) {
        addError(
            report,
            "range_empty",
            id,
            "`between` with min ≥ max, or bounds in different currencies");
      }
    }
  }

  private static boolean isCurrency(String code) {
    return RulesJson.isAlpha3(trimSpace(code));
  }

  private static void checkAction(
      Rule rule, GatewayFacts facts, boolean fxAvailable, Report report) {
    Action then = rule.then;
    List<String> names = new ArrayList<>(then.deny);
    names.addAll(then.allowOnly);
    for (String name : names) {
      if (!facts.gateways.containsKey(name)) {
        addError(report, "unknown_gateway", rule.id, "unknown gateway `" + name + "`");
      }
    }
    if (then.currency != null) {
      checkChoice(rule.id, then.currency, null, fxAvailable, report);
    }
    for (RouteEntry entry : then.gateways) {
      checkEntry(rule.id, entry, then.currency, facts, fxAvailable, report);
    }
    if (then.markupBps != null && actionMarkup(then) == null) {
      addError(
          report, "bad_operand", rule.id, "`markup_bps` must be a non-negative integer string");
    }
    if (then.surcharge != null) {
      for (SurchargeSpec surcharge : then.surcharge) {
        if (surcharge.fixed != null && !isCurrency(surcharge.fixed.currency())) {
          addError(
              report,
              "fixed_fee_without_currency",
              rule.id,
              "a fixed surcharge must name its currency");
        }
      }
    }
  }

  private static void checkChoice(
      String rule, String choice, GatewayFact fact, boolean fxAvailable, Report report) {
    if (CURRENCY_BASE.equals(choice)) {
      return;
    }
    if (CURRENCY_LOCAL.equals(choice)) {
      if (!fxAvailable) {
        addError(
            report,
            "fx_unavailable",
            rule,
            "`currency: local` converts, but no exchange-rate source is registered");
      }
      return;
    }
    if (!isCurrency(choice)) {
      addError(report, "invalid_currency", rule, "`" + choice + "` is not an ISO 4217 code");
      return;
    }
    if (!fxAvailable) {
      addError(
          report,
          "fx_unavailable",
          rule,
          "presenting in " + choice + " converts, but no exchange-rate source is registered");
    }
    if (fact != null && !Evaluate.gatewayFactTakes(fact, choice)) {
      addError(report, "currency_unsupported", rule, "the gateway doesn't take " + choice);
    }
  }

  private static void checkEntry(
      String rule,
      RouteEntry entry,
      String routeCurrency,
      GatewayFacts facts,
      boolean fxAvailable,
      Report report) {
    GatewayFact fact = facts.gateways.get(entry.gateway);
    if (fact == null) {
      addError(report, "unknown_gateway", rule, "unknown gateway `" + entry.gateway + "`");
      return;
    }
    if (!fact.configured) {
      addWarning(
          report,
          "gateway_not_configured",
          rule,
          "`" + entry.gateway + "` has no credentials for this owner");
    }
    String choice = entry.currency != null ? entry.currency : routeCurrency;
    if (choice != null) {
      if (entry.currency != null) {
        checkChoice(rule, entry.currency, fact, fxAvailable, report);
      } else {
        String code = currencyChoiceCode(choice);
        if (code != null && !Evaluate.gatewayFactTakes(fact, code)) {
          addError(
              report, "currency_unsupported", rule, "`" + entry.gateway + "` doesn't take " + code);
        }
      }
    }
    if (entry.currencyFallback != null) {
      checkChoice(rule, asciiUpper(entry.currencyFallback), fact, fxAvailable, report);
    }
    String fixed = "";
    if (choice != null) {
      String code = currencyChoiceCode(choice);
      fixed = code == null ? "" : code;
    }
    if (entry.methods != null) {
      for (String raw : entry.methods) {
        String method = asciiLower(raw);
        boolean offered = fact.methods.isEmpty();
        for (String m : fact.methods) {
          if (asciiEqualFold(m, method)) {
            offered = true;
          }
        }
        if (!offered) {
          addError(
              report,
              "method_unsupported",
              rule,
              "`" + entry.gateway + "` doesn't offer `" + method + "`");
          continue;
        }
        List<String> only = fact.methodCurrencies.get(method);
        if (only != null && !fixed.isEmpty()) {
          boolean found = false;
          for (String c : only) {
            if (asciiEqualFold(c, fixed)) {
              found = true;
            }
          }
          if (!found) {
            addError(
                report,
                "method_unsupported",
                rule,
                "`" + method + "` on `" + entry.gateway + "` isn't available in " + fixed);
          }
        }
      }
    }
  }
}
