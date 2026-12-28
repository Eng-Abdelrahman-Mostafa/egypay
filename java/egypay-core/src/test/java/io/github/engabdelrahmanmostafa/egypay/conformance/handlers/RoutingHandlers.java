package io.github.engabdelrahmanmostafa.egypay.conformance.handlers;

import static io.github.engabdelrahmanmostafa.egypay.conformance.Vectors.str;

import io.github.engabdelrahmanmostafa.egypay.conformance.Registry;
import io.github.engabdelrahmanmostafa.egypay.conformance.Vectors;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.routing.Context;
import io.github.engabdelrahmanmostafa.egypay.routing.Context.CountryResolution;
import io.github.engabdelrahmanmostafa.egypay.routing.Context.RoutingContext;
import io.github.engabdelrahmanmostafa.egypay.routing.Evaluate;
import io.github.engabdelrahmanmostafa.egypay.routing.Evaluate.Candidate;
import io.github.engabdelrahmanmostafa.egypay.routing.Evaluate.Decision;
import io.github.engabdelrahmanmostafa.egypay.routing.Evaluate.GatewayFacts;
import io.github.engabdelrahmanmostafa.egypay.routing.Evaluate.Plan;
import io.github.engabdelrahmanmostafa.egypay.routing.Merge;
import io.github.engabdelrahmanmostafa.egypay.routing.Merge.Diagnostic;
import io.github.engabdelrahmanmostafa.egypay.routing.Merge.MergeResult;
import io.github.engabdelrahmanmostafa.egypay.routing.Merge.MergedRule;
import io.github.engabdelrahmanmostafa.egypay.routing.Merge.RuleLayer;
import io.github.engabdelrahmanmostafa.egypay.routing.Rules.RouteEntry;
import io.github.engabdelrahmanmostafa.egypay.routing.Validate;
import io.github.engabdelrahmanmostafa.egypay.routing.Validate.Report;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** The routing operations: evaluate, refilter, merge, validate, resolve_country. */
public final class RoutingHandlers {
  private RoutingHandlers() {}

  /** input.layers, else input.rules as the one central config layer. */
  private static List<RuleLayer> layers(Json.Obj input) {
    Json raw =
        input.has("layers")
            ? input.get("layers")
            : Json.arr(
                Json.obj(
                    "owner", "central",
                    "source", "config",
                    "rules", input.has("rules") ? input.get("rules") : Json.NULL));
    if (raw.isNull()) {
      return List.of();
    }
    if (!(raw instanceof Json.Arr a)) {
      throw new IllegalArgumentException("layers must be an array");
    }
    List<RuleLayer> out = new ArrayList<>();
    for (Json item : a) {
      out.add(Merge.ruleLayerFromValue(item));
    }
    return out;
  }

  private static Instant nowOf(Json.Obj input) {
    String text = str(input, "now");
    try {
      return Instant.parse(text);
    } catch (DateTimeParseException e) {
      return OffsetDateTime.parse(text).toInstant();
    }
  }

  private static Json orNull(Json v) {
    return v == null ? Json.NULL : v;
  }

  private static boolean sameMultiset(Json.Arr a, Json.Arr b) {
    if (a.size() != b.size()) {
      return false;
    }
    List<String> ka = new ArrayList<>();
    List<String> kb = new ArrayList<>();
    for (Json v : a) {
      ka.add(JsonCodec.encode(v));
    }
    for (Json v : b) {
      kb.add(JsonCodec.encode(v));
    }
    ka.sort(null);
    kb.sort(null);
    return ka.equals(kb);
  }

  private static List<String> codes(List<Diagnostic> list) {
    List<String> out = new ArrayList<>();
    for (Diagnostic d : list) {
      out.add(d.code());
    }
    return out;
  }

  private static Json.Obj expectedOf(Vectors.Case c) {
    return c.expected() instanceof Json.Obj o ? o : Json.obj();
  }

  /**
   * The decision as the vectors record it. methods appear only for gateways whose expected
   * candidate has them; constraints, fallback_used, legacy and diagnostics only when the case pins
   * them; dropped compares as a multiset.
   */
  private static Json.Obj summary(Decision decision, Json.Obj expected, List<String> diagnostics) {
    Set<String> wantsMethods = new HashSet<>();
    if (expected.get("candidates") instanceof Json.Arr list) {
      for (Json c : list) {
        if (c instanceof Json.Obj o && o.has("methods") && o.get("gateway") instanceof Json.Str g) {
          wantsMethods.add(g.value());
        }
      }
    }
    Json.Arr candidates = new Json.Arr();
    for (Candidate c : decision.candidates) {
      Json.Obj out =
          Json.obj(
              "gateway", c.gateway,
              "role", c.role,
              "currency", c.currency,
              "amount", c.amount == null ? null : Long.toString(c.amount.minor()));
      if (wantsMethods.contains(c.gateway)) {
        out.put("methods", new ArrayList<>(c.methods));
      }
      candidates.add(out);
    }
    Json.Arr dropped = new Json.Arr();
    for (Candidate c : decision.dropped) {
      dropped.add(Json.obj("gateway", c.gateway, "reason", c.reason));
    }
    Json droppedOut = dropped;
    if (expected.get("dropped") instanceof Json.Arr want && sameMultiset(dropped, want)) {
      droppedOut = want;
    }
    Json.Obj got =
        Json.obj(
            "route_rule",
            decision.routeRule,
            "error",
            decision.error,
            "candidates",
            candidates,
            "dropped",
            droppedOut);
    if (expected.has("constraints")) {
      got.put("constraints", new ArrayList<>(decision.constraints));
    }
    if (expected.has("fallback_used")) {
      got.put("fallback_used", decision.fallbackUsed);
    }
    if (expected.has("legacy")) {
      got.put("legacy", decision.legacy);
    }
    if (expected.has("diagnostics")) {
      got.put("diagnostics", diagnostics);
    }
    return got;
  }

  public static void register() {
    Registry.register(
        "routing.evaluate",
        c -> {
          Json.Obj input = c.input();
          MergeResult merged = Merge.merge(layers(input));
          RoutingContext rc = Context.contextFromSpec(input.get("context"));
          Instant now = nowOf(input);
          GatewayFacts facts = Evaluate.gatewayFactsFromValue(orNull(input.get("facts")));
          Plan plan = Evaluate.planFor(merged.merged(), rc, now);
          return summary(
              Evaluate.refilter(plan, rc, facts), expectedOf(c), codes(merged.diagnostics()));
        });

    Registry.register(
        "routing.refilter",
        c -> {
          Json.Obj input = c.input();
          MergeResult merged = Merge.merge(layers(input));
          RoutingContext rc = Context.contextFromSpec(input.get("context"));
          Instant now = nowOf(input);
          Plan snapshot = Evaluate.planFor(merged.merged(), rc, now);
          // The snapshot is stored as JSON and read back.
          Plan stored =
              Evaluate.planFromValue(
                  JsonCodec.decode(JsonCodec.encode(Evaluate.planJson(snapshot))));
          Json.Obj expected = expectedOf(c);
          Json.Obj out = Json.obj();
          String[][] pairs = {{"facts_at_snapshot", "at_snapshot"}, {"facts", "after"}};
          for (String[] pair : pairs) {
            GatewayFacts facts = Evaluate.gatewayFactsFromValue(orNull(input.get(pair[0])));
            Json.Obj want = expected.get(pair[1]) instanceof Json.Obj w ? w : Json.obj();
            out.put(pair[1], summary(Evaluate.refilter(stored, rc, facts), want, null));
          }
          return out;
        });

    Registry.register(
        "routing.merge",
        c -> {
          MergeResult result = Merge.merge(layers(c.input()));
          Json.Obj expected = expectedOf(c);
          Json.Obj out = Json.obj();
          if (expected.has("order")) {
            List<String> order = new ArrayList<>();
            for (MergedRule r : result.merged().rules()) {
              order.add(r.rule().id);
            }
            out.put("order", order);
          }
          if (expected.get("gateways") instanceof Json.Obj wanted) {
            Json.Obj gateways = Json.obj();
            for (String id : wanted.keys()) {
              List<String> names = new ArrayList<>();
              for (MergedRule r : result.merged().rules()) {
                if (r.rule().id.equals(id)) {
                  for (RouteEntry g : r.rule().then.gateways) {
                    names.add(g.gateway);
                  }
                  break;
                }
              }
              gateways.put(id, names);
            }
            out.put("gateways", gateways);
          }
          if (expected.has("diagnostics")) {
            out.put("diagnostics", codes(result.diagnostics()));
          }
          if (expected.has("canonical")) {
            out.put("canonical", Merge.mergedRulesCanonicalJson(result.merged()));
          }
          if (expected.has("rules_hash")) {
            out.put("rules_hash", Merge.mergedRulesHash(result.merged()));
          }
          return out;
        });

    Registry.register(
        "routing.validate",
        c -> {
          Json.Obj input = c.input();
          GatewayFacts facts = Evaluate.gatewayFactsFromValue(orNull(input.get("facts")));
          boolean fxAvailable = input.isTrue("fx_available");
          Report report;
          if (input.has("document")) {
            report = Validate.validateJson(input.get("document"), facts, fxAvailable);
          } else {
            MergeResult merged = Merge.merge(layers(input));
            report = Validate.validate(merged.merged(), facts, fxAvailable);
            report.warnings.addAll(merged.diagnostics());
          }
          return Json.obj(
              "errors", Validate.reportErrorCodes(report),
              "warnings", Validate.reportWarningCodes(report));
        });

    Registry.register(
        "routing.resolve_country",
        c -> {
          Json.Obj input = c.input();
          Json.Obj spec =
              Json.obj(
                  "amount", Json.obj("minor", "100", "currency", "EGP"),
                  "country_signals", orNull(input.get("signals")));
          if (input.has("precedence")) {
            spec.put("country_precedence", input.get("precedence"));
          }
          CountryResolution resolution =
              Context.contextResolveCountry(Context.contextFromSpec(spec));
          return Json.obj(
              "value", resolution.value,
              "source", resolution.source == null ? null : resolution.source.wire(),
              "ip_anonymous", resolution.ipAnonymous);
        });
  }
}
