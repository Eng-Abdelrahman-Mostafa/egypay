package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.Commands.Command;
import io.github.engabdelrahmanmostafa.egypay.Commands.Console;
import io.github.engabdelrahmanmostafa.egypay.Commands.FlagSpec;
import io.github.engabdelrahmanmostafa.egypay.Commands.Flags;
import io.github.engabdelrahmanmostafa.egypay.Commands.Kind;
import io.github.engabdelrahmanmostafa.egypay.fx.Rate;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.routing.Context;
import io.github.engabdelrahmanmostafa.egypay.routing.Context.CountryResolution;
import io.github.engabdelrahmanmostafa.egypay.routing.Context.CountrySignals;
import io.github.engabdelrahmanmostafa.egypay.routing.Context.RoutingContext;
import io.github.engabdelrahmanmostafa.egypay.routing.Evaluate.Candidate;
import io.github.engabdelrahmanmostafa.egypay.routing.Evaluate.Decision;
import io.github.engabdelrahmanmostafa.egypay.routing.Evaluate.GatewayFacts;
import io.github.engabdelrahmanmostafa.egypay.routing.Evaluate.TraceCondition;
import io.github.engabdelrahmanmostafa.egypay.routing.Evaluate.TraceStep;
import io.github.engabdelrahmanmostafa.egypay.routing.Merge;
import io.github.engabdelrahmanmostafa.egypay.routing.Merge.Diagnostic;
import io.github.engabdelrahmanmostafa.egypay.routing.Merge.MergedRule;
import io.github.engabdelrahmanmostafa.egypay.routing.Merge.MergedRules;
import io.github.engabdelrahmanmostafa.egypay.routing.Rules;
import io.github.engabdelrahmanmostafa.egypay.routing.Rules.RuleEntry;
import io.github.engabdelrahmanmostafa.egypay.routing.Rules.RuleSet;
import io.github.engabdelrahmanmostafa.egypay.routing.RulesJson;
import io.github.engabdelrahmanmostafa.egypay.routing.Validate;
import io.github.engabdelrahmanmostafa.egypay.routing.Validate.Report;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.TreeMap;

/**
 * The routing admin: validating, storing and exporting a scope's routing rules, the opt-in admin
 * routes (/{prefix}/routing/simulate, validate, rules, rules/{id}) behind the {@link AdminGate},
 * and the routing commands (egypay:routing:simulate, egypay:routing:validate,
 * egypay:routing:export).
 */
public final class RoutingAdmin {
  private RoutingAdmin() {}

  private static String messageOf(Throwable error) {
    return String.valueOf(error.getMessage());
  }

  // The payment service's routing admin.

  static Report validateRoutingRules(Payments p, Ctx ctx) {
    String owner = p.owner(ctx);
    Merge.MergeResult merged = Merge.merge(Routed.ruleLayers(p, ctx, owner));
    GatewayFacts facts = Routed.gatewayFacts(p, ctx, owner);
    Report report = Validate.validate(merged.merged(), facts, p.egypay().rates().isAvailable());
    report.warnings.addAll(merged.diagnostics());
    return report;
  }

  static Report validateRuleSet(Payments p, Json document, Ctx ctx) {
    GatewayFacts facts = Routed.gatewayFacts(p, ctx, p.owner(ctx));
    return Validate.validateJson(document, facts, p.egypay().rates().isAvailable());
  }

  static Report putRoutingRule(
      Payments p, RuleEntry entry, Long position, String updatedBy, Ctx ctx) {
    Json document =
        Json.obj("version", "1", "rules", Json.arr(RulesJson.ruleEntryJsonValue(entry)));
    Report report = validateRuleSet(p, document, ctx);
    if (!report.isOk()) {
      return report;
    }
    String owner = p.owner(ctx);
    new RulesSources.DatabaseRules().put(p.in(ctx, owner), owner, entry, position, updatedBy);
    return report;
  }

  static boolean deleteRoutingRule(Payments p, String id, Ctx ctx) {
    String owner = p.owner(ctx);
    return new RulesSources.DatabaseRules().delete(p.in(ctx, owner), owner, id);
  }

  static RuleSet exportRoutingRules(Payments p, Ctx ctx) {
    GatewayFacts facts = Routed.gatewayFacts(p, ctx, p.owner(ctx));
    return Rules.newRuleSetBuilder()
        .route(
            "current-route",
            rule -> {
              for (String name : facts.settingsRoute) {
                rule.gateway(Rules.newRouteEntry(name));
              }
              rule.picker(Rules.PICKER_LISTED_THEN_CONFIGURED)
                  .description("The route before rules (exported)");
            })
        .build();
  }

  // JSON (Go's encoding of the routing types).

  /** Objects with their keys sorted, recursively (Go marshals maps sorted). */
  static Json sortedMaps(Json value) {
    if (value instanceof Json.Arr a) {
      Json.Arr out = new Json.Arr();
      for (Json item : a) {
        out.add(sortedMaps(item));
      }
      return out;
    }
    if (value instanceof Json.Obj o) {
      TreeMap<String, Json> sorted = new TreeMap<>();
      o.forEach((k, v) -> sorted.put(k, sortedMaps(v)));
      Json.Obj out = Json.obj();
      sorted.forEach(out::put);
      return out;
    }
    return value == null ? Json.NULL : value;
  }

  private static Json moneyJson(Money m) {
    return Json.obj("minor", m.minor(), "currency", m.currency());
  }

  private static Json rateJson(Rate r) {
    Json.Obj out = Json.obj("from", r.from(), "to", r.to(), "rate", r.rate(), "per", r.per());
    if (r.on() != null) {
      out.put("on", r.on());
    }
    out.put("provider", r.provider());
    return out;
  }

  /** A diagnostic as Go writes it (rule omitted when none). */
  public static Json.Obj diagnosticJson(Diagnostic d) {
    Json.Obj out = Json.obj("code", d.code());
    if (d.rule() != null) {
      out.put("rule", d.rule());
    }
    out.put("message", d.message());
    return out;
  }

  private static Json textList(List<String> items) {
    Json.Arr out = new Json.Arr();
    for (String s : items) {
      out.add(s);
    }
    return out;
  }

  private static Json candidateJson(Candidate c) {
    Json.Obj out =
        Json.obj(
            "gateway", c.gateway,
            "role", c.role,
            "methods", textList(c.methods),
            "currency", c.currency);
    if (c.amount != null) {
      out.put("amount", moneyJson(c.amount));
    }
    if (c.rate != null) {
      out.put("rate", rateJson(c.rate));
    }
    if (c.quote != null) {
      out.put("quote", c.quote);
    }
    if (c.label != null) {
      out.put("label", c.label);
    }
    out.put("available", c.available);
    if (c.reason != null) {
      out.put("reason", c.reason);
    }
    return out;
  }

  private static Json countryJson(CountryResolution c) {
    if (c == null) {
      return Json.NULL;
    }
    Json.Obj signals = Json.obj();
    new TreeMap<>(c.signals).forEach(signals::put);
    return Json.obj(
        "value",
        c.value,
        "source",
        c.source == null ? null : c.source.wire(),
        "signals",
        signals,
        "ip_anonymous",
        c.ipAnonymous);
  }

  private static Json stepJson(TraceStep s) {
    Json.Obj out = Json.obj("rule", s.rule(), "kind", s.kind(), "matched", s.matched());
    if (s.skipped() != null) {
      out.put("skipped", s.skipped());
    }
    if (s.conditions() != null && !s.conditions().isEmpty()) {
      Json.Arr conditions = new Json.Arr();
      for (TraceCondition c : s.conditions()) {
        Json.Obj condition = Json.obj("attr", c.attr, "op", c.op);
        if (c.actual != null && c.actual != Json.NULL) {
          condition.put("actual", sortedMaps(c.actual));
        }
        condition.put("result", c.result);
        conditions.add(condition);
      }
      out.put("conditions", conditions);
    }
    return out;
  }

  private static Json candidates(List<Candidate> list) {
    Json.Arr out = new Json.Arr();
    for (Candidate c : list) {
      out.add(candidateJson(c));
    }
    return out;
  }

  /** A decision as Go writes it (its fields in order, empty optional fields omitted). */
  public static Json.Obj decisionJson(Decision d) {
    Json.Arr steps = new Json.Arr();
    for (TraceStep s : d.steps) {
      steps.add(stepJson(s));
    }
    return Json.obj(
        "rules_hash",
        d.rulesHash,
        "route_rule",
        d.routeRule,
        "constraints",
        textList(d.constraints),
        "candidates",
        candidates(d.candidates),
        "dropped",
        candidates(d.dropped),
        "fallback_used",
        d.fallbackUsed,
        "error",
        d.error,
        "country_sensitive",
        d.countrySensitive,
        "tags",
        textList(d.tags),
        "country",
        countryJson(d.country),
        "context",
        d.context == null ? Json.NULL : sortedMaps(d.context),
        "steps",
        steps,
        "legacy",
        d.legacy);
  }

  /** Merged rules as Go writes them. */
  public static Json.Obj mergedRulesJson(MergedRules m) {
    Json.Arr rules = new Json.Arr();
    for (MergedRule r : m.rules()) {
      rules.add(
          Json.obj(
              "rule", sortedMaps(RulesJson.ruleJsonValue(r.rule())),
              "layer_rank", r.layerRank(),
              "source_order", r.sourceOrder(),
              "position", r.position(),
              "source", r.source()));
    }
    return Json.obj(
        "rules",
        rules,
        "default",
        m.defaultRoute() == null
            ? Json.NULL
            : sortedMaps(RulesJson.defaultRouteJsonValue(m.defaultRoute())));
  }

  /** A validation report as the admin routes answer it: ok, errors and warnings. */
  public static Json.Obj reportJson(Report report) {
    Json.Arr errors = new Json.Arr();
    for (Diagnostic d : report.errors) {
      errors.add(diagnosticJson(d));
    }
    Json.Arr warnings = new Json.Arr();
    for (Diagnostic d : report.warnings) {
      warnings.add(diagnosticJson(d));
    }
    return Json.obj("ok", report.isOk(), "errors", errors, "warnings", warnings);
  }

  /** Go's json.Marshal text of value: order kept, {@code <}, {@code >} and {@code &} escaped. */
  static String marshal(Json value) {
    return JsonCodec.encode(value, false)
        .replace("<", "\\u003c")
        .replace(">", "\\u003e")
        .replace("&", "\\u0026");
  }

  /** Go's json.MarshalIndent(value, "", " ") text. */
  public static String marshalIndent(Json value) {
    String text = marshal(value);
    StringBuilder out = new StringBuilder();
    int depth = 0;
    boolean inString = false;
    for (int i = 0; i < text.length(); i++) {
      char c = text.charAt(i);
      if (inString) {
        out.append(c);
        if (c == '\\') {
          out.append(text.charAt(++i));
        } else if (c == '"') {
          inString = false;
        }
        continue;
      }
      switch (c) {
        case '"' -> {
          inString = true;
          out.append(c);
        }
        case '{', '[' -> {
          char close = c == '{' ? '}' : ']';
          if (i + 1 < text.length() && text.charAt(i + 1) == close) {
            out.append(c).append(close);
            i++;
            break;
          }
          depth++;
          out.append(c).append('\n').append("  ".repeat(depth));
        }
        case '}', ']' -> {
          depth--;
          out.append('\n').append("  ".repeat(depth)).append(c);
        }
        case ',' -> out.append(c).append('\n').append("  ".repeat(depth));
        case ':' -> out.append(": ");
        default -> out.append(c);
      }
    }
    return out.toString();
  }

  // The routing admin routes.

  private static Routes.Response adminError(Throwable error) {
    int status = 500;
    if (error instanceof EgypayException e) {
      switch (e.code()) {
        case NOT_FOUND -> status = 404;
        case INVALID_REQUEST, CONFIG -> status = 422;
        default -> {}
      }
    }
    String message = status != 500 ? messageOf(error) : "request failed";
    return Routes.respondJson(status, marshal(Json.obj("error", message)));
  }

  private static Routes.Response adminJson(int status, Json value) {
    return Routes.respondJson(status, marshal(value));
  }

  private static Json parseAdminBody(byte[] body) {
    try {
      return JsonCodec.decode(new String(body, StandardCharsets.UTF_8));
    } catch (RuntimeException e) {
      throw EgypayException.invalidRequest("the body is not JSON: " + e.getMessage());
    }
  }

  /**
   * Serve /{prefix}/routing/...: simulate, validate, rules (list) and rules/{id} (put). Off unless
   * EGYPAY_ROUTING_ADMIN_ROUTES; every request goes through the gate (none installed: 403).
   */
  static Routes.Response serve(Egypay e, Routes.Request r, List<String> segments, Ctx ctx) {
    if (!e.config().routing.adminRoutes || segments.isEmpty()) {
      return Routes.jsonError(404, "not found");
    }
    String method = r.method().toUpperCase(java.util.Locale.ROOT);
    String action = segments.get(0);
    List<String> args = segments.subList(1, segments.size());
    String name;
    String id = "";
    String allowed = "POST";
    if (action.equals("simulate") && args.size() <= 1) {
      name = "simulate";
    } else if (action.equals("validate") && args.size() <= 1) {
      name = "validate";
    } else if (action.equals("rules") && method.equals("GET") && args.size() <= 1) {
      name = "rules.list";
      allowed = "GET";
    } else if (action.equals("rules")
        && method.equals("PUT")
        && args.size() >= 1
        && args.size() <= 2
        && !args.get(0).isEmpty()) {
      name = "rules.put";
      allowed = "PUT";
      id = args.get(0);
      args = args.subList(1, args.size());
    } else {
      return Routes.jsonError(404, "not found");
    }
    if (!method.equals(allowed)) {
      return Routes.jsonError(405, "method not allowed");
    }
    String tenant = args.size() == 1 ? args.get(0) : "";
    byte[] raw = r.body();
    byte[] body = raw.length > Routes.MAX_BODY ? Arrays.copyOf(raw, Routes.MAX_BODY) : raw;
    String actor = AdminGate.actor(ctx);
    boolean admitted = actor != null;
    AdminGate gate = e.routingAdminGate();
    if (!admitted && gate != null) {
      String result = gate.admit(new AdminGate.Request(method, name, tenant, r.headers()), ctx);
      if (result != null) {
        actor = result;
        admitted = true;
      }
    }
    if (!admitted) {
      return Routes.respondJson(403, "{\"error\":\"forbidden\"}");
    }
    Object entered = Routes.enter(e, ctx, tenant);
    if (entered instanceof Routes.Response response) {
      return response;
    }
    Commands.Owned owned = (Commands.Owned) entered;
    Ctx tctx = owned.ctx();
    Payments payments = owned.payments();
    try {
      switch (name) {
        case "simulate" -> {
          Json value = parseAdminBody(body);
          RoutingContext routingContext;
          try {
            routingContext = Context.contextFromSpec(value);
          } catch (EgypayException err) {
            throw EgypayException.invalidRequest(err.getMessage());
          } catch (RuntimeException err) {
            throw EgypayException.invalidRequest(messageOf(err));
          }
          return adminJson(200, decisionJson(payments.simulate(routingContext, tctx)));
        }
        case "validate" -> {
          Report report =
              new String(body, StandardCharsets.UTF_8).trim().isEmpty()
                  ? payments.validateRoutingRules(tctx)
                  : payments.validateRuleSet(parseAdminBody(body), tctx);
          return adminJson(report.isOk() ? 200 : 422, reportJson(report));
        }
        case "rules.list" -> {
          return adminJson(200, mergedRulesJson(payments.routingRules(tctx)));
        }
        default -> {
          Json value = parseAdminBody(body);
          if (!(value instanceof Json.Obj given)) {
            throw EgypayException.invalidRequest("rule `" + id + "`: expected an object");
          }
          Json.Obj document = given.copy();
          Long position = null;
          if (document.has("position")) {
            if (document.get("position") instanceof Json.Num n) {
              position = int64Of(n);
            }
            document.remove("position");
          }
          document.put("id", id);
          RuleEntry entry;
          try {
            entry = RulesSources.ruleEntryFrom(document);
          } catch (RuntimeException err) {
            throw EgypayException.invalidRequest("rule `" + id + "`: " + messageOf(err));
          }
          Report report = payments.putRoutingRule(entry, position, actor, tctx);
          return adminJson(report.isOk() ? 200 : 422, reportJson(report));
        }
      }
    } catch (RuntimeException error) {
      return adminError(error);
    }
  }

  /** A JSON number that is a whole int64, else null. */
  private static Long int64Of(Json.Num n) {
    if (!n.text().matches("^-?\\d+$")) {
      return null;
    }
    try {
      return Long.parseLong(n.text());
    } catch (NumberFormatException e) {
      return null;
    }
  }

  // The routing commands.

  /** egypay:routing:simulate shows which gateways the routing rules pick for a payment, and why. */
  static final class SimulateRoutingCommand implements Command {
    private final Egypay e;

    SimulateRoutingCommand(Egypay e) {
      this.e = e;
    }

    @Override
    public String name() {
      return "egypay:routing:simulate";
    }

    @Override
    public String description() {
      return "Show which gateways the routing rules pick for a payment, and why";
    }

    @Override
    public List<FlagSpec> flags() {
      return List.of(
          new FlagSpec("amount", Kind.STRING),
          new FlagSpec("currency", Kind.STRING, "EGP"),
          new FlagSpec("country", Kind.STRING),
          new FlagSpec("billing-country", Kind.STRING),
          new FlagSpec("ip-country", Kind.STRING),
          new FlagSpec("group", Kind.LIST),
          new FlagSpec("channel", Kind.STRING),
          new FlagSpec("purpose", Kind.STRING),
          new FlagSpec("method", Kind.LIST),
          new FlagSpec("tenant", Kind.STRING),
          new FlagSpec("json", Kind.BOOL));
    }

    @Override
    public int run(Ctx ctx, Flags flags, Console out) {
      String currency =
          Money.parseCurrency(flags.string("currency").toUpperCase(java.util.Locale.ROOT));
      Money amount = Money.fromDecimal(flags.string("amount"), currency);
      RoutingContext routingContext =
          Context.newContext(amount).withMethods(flags.list("method").toArray(String[]::new));
      CountrySignals s = routingContext.countrySignals;
      String explicit = flags.string("country").isEmpty() ? s.explicit() : flags.string("country");
      String billing =
          flags.string("billing-country").isEmpty() ? s.billing() : flags.string("billing-country");
      String ip = flags.string("ip-country").isEmpty() ? s.ip() : flags.string("ip-country");
      routingContext.countrySignals = new CountrySignals(explicit, billing, ip, s.phone());
      for (String group : flags.list("group")) {
        routingContext.withGroup(group);
      }
      if (!flags.string("channel").isEmpty()) {
        routingContext.withChannel(flags.string("channel"));
      }
      if (!flags.string("purpose").isEmpty()) {
        routingContext.withPurpose(flags.string("purpose"));
      }
      String tenant = flags.string("tenant");
      Commands.Owned o = Commands.inOwner(e, ctx, tenant);
      Decision decision = o.payments().simulate(routingContext, o.ctx());
      if (flags.bool("json")) {
        out.line(marshalIndent(decisionJson(decision)));
        return decision.error != null ? 1 : 0;
      }
      String rule = decision.routeRule != null ? decision.routeRule : "(default route)";
      String hash =
          decision.rulesHash != null && decision.rulesHash.length() > 12
              ? decision.rulesHash.substring(0, 12)
              : decision.rulesHash;
      String country =
          decision.country != null && decision.country.value != null
              ? decision.country.value
              : "unknown";
      out.line(
          Commands.scopeLabel(tenant)
              + ": rule "
              + rule
              + " (rules "
              + hash
              + "), country "
              + country);
      List<List<String>> rows = new ArrayList<>();
      for (Candidate candidate : decision.candidates) {
        String shown =
            candidate.amount != null
                ? candidate.amount.decimal() + " " + candidate.amount.currency()
                : "";
        rows.add(List.of(candidate.gateway, candidate.role, shown));
      }
      out.table(List.of("Gateway", "Role", "Amount"), rows);
      for (Candidate dropped : decision.dropped) {
        out.warn(
            "dropped " + dropped.gateway + ": " + (dropped.reason == null ? "" : dropped.reason));
      }
      if (decision.error != null) {
        out.error(decision.error);
        return 1;
      }
      return 0;
    }
  }

  /** egypay:routing:validate validates the routing rules against each scope's live gateways. */
  static final class ValidateRoutingCommand implements Command {
    private final Egypay e;

    ValidateRoutingCommand(Egypay e) {
      this.e = e;
    }

    @Override
    public String name() {
      return "egypay:routing:validate";
    }

    @Override
    public String description() {
      return "Validate the routing rules against each scope's live gateways";
    }

    @Override
    public List<FlagSpec> flags() {
      return Commands.SCOPE_FLAGS;
    }

    @Override
    public int run(Ctx ctx, Flags flags, Console out) {
      long failures = 0;
      for (String key : Commands.scopeKeys(e, ctx, flags)) {
        Commands.Owned o = Commands.inOwner(e, ctx, key);
        Report report;
        try {
          report = o.payments().validateRoutingRules(o.ctx());
        } catch (RuntimeException err) {
          out.error(Commands.scopeLabel(key) + ": " + messageOf(err));
          failures++;
          continue;
        }
        for (Diagnostic d : report.errors) {
          out.error(describe(key, d));
        }
        for (Diagnostic d : report.warnings) {
          out.warn(describe(key, d));
        }
        if (report.isOk()) {
          out.line(Commands.scopeLabel(key) + ": ok (" + report.warnings.size() + " warnings)");
        } else {
          failures++;
        }
      }
      return failures > 0 ? 1 : 0;
    }

    private static String describe(String key, Diagnostic d) {
      return Commands.scopeLabel(key)
          + ": "
          + d.code()
          + " "
          + (d.rule() == null ? "-" : d.rule())
          + ": "
          + d.message();
    }
  }

  /** egypay:routing:export prints the rule set that routes exactly as the current route does. */
  static final class ExportRoutingCommand implements Command {
    private final Egypay e;

    ExportRoutingCommand(Egypay e) {
      this.e = e;
    }

    @Override
    public String name() {
      return "egypay:routing:export";
    }

    @Override
    public String description() {
      return "Print the rule set that routes exactly as the current route does";
    }

    @Override
    public List<FlagSpec> flags() {
      return List.of(new FlagSpec("tenant", Kind.STRING));
    }

    @Override
    public int run(Ctx ctx, Flags flags, Console out) {
      Commands.Owned o = Commands.inOwner(e, ctx, flags.string("tenant"));
      RuleSet rules = o.payments().exportRoutingRules(o.ctx());
      out.line(marshalIndent(sortedMaps(RulesJson.ruleSetJsonValue(rules))));
      return 0;
    }
  }
}
