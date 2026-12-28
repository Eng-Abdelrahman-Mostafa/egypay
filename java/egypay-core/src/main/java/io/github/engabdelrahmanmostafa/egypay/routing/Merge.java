package io.github.engabdelrahmanmostafa.egypay.routing;

import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.routing.Rules.DefaultRoute;
import io.github.engabdelrahmanmostafa.egypay.routing.Rules.Rule;
import io.github.engabdelrahmanmostafa.egypay.routing.Rules.RuleEntry;
import io.github.engabdelrahmanmostafa.egypay.routing.Rules.RuleSet;
import io.github.engabdelrahmanmostafa.egypay.routing.RulesJson.JsonFields;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * Layering merges central and tenant rules into one ordered list:
 *
 * <ol>
 *   <li>Central rules, every source: later sources replace earlier ones by id.
 *   <li>The tenant's rules: replace unlocked central rules of the same id, or switch them off with
 *       {"id": "x", "enabled": false}; a tenant rule naming a locked central rule is ignored
 *       (locked_override_ignored).
 *   <li>Order: (layer, -priority, source order, position), layer 0 = central locked, 1 = tenant, 2
 *       = central unlocked.
 * </ol>
 *
 * <p>A central layer marked locked as a whole (a settings row's own lock) locks every rule in it
 * and keeps tenants from adding rules at all.
 */
public final class Merge {
  private Merge() {}

  /** The platform's. */
  public static final String OWNER_CENTRAL = "central";

  /** The tenant's (only inside a tenant scope). */
  public static final String OWNER_TENANT = "tenant";

  /** The rules one source holds for one owner. */
  public record RuleLayer(String owner, String source, RuleSet rules, boolean locked) {
    /** The layer, locked as a whole. */
    public RuleLayer withLock() {
      return new RuleLayer(owner, source, rules, true);
    }
  }

  /** A central layer. */
  public static RuleLayer centralLayer(String source, RuleSet rules) {
    return new RuleLayer(OWNER_CENTRAL, source, rules, false);
  }

  /** A tenant layer. */
  public static RuleLayer tenantLayer(String source, RuleSet rules) {
    return new RuleLayer(OWNER_TENANT, source, rules, false);
  }

  /** The layer, locked as a whole. */
  public static RuleLayer layerWithLock(RuleLayer l) {
    return l.withLock();
  }

  /** Reads a layer: owner, source and rules are required, locked defaults to false. */
  public static RuleLayer ruleLayerFromValue(Json value) {
    JsonFields o = RulesJson.asObject(value, "layer");
    String owner = RulesJson.enumOf(o, "owner", OWNER_CENTRAL, OWNER_TENANT);
    String source = o.str("source");
    if (!o.has("rules")) {
      throw new IllegalArgumentException("layer: missing field `rules`");
    }
    RuleSet rules = RulesJson.decodeRuleSet(o.get("rules"));
    boolean locked = o.boolOr("locked", false);
    return new RuleLayer(owner, source, rules, locked);
  }

  /** A rule in the merged order. */
  public record MergedRule(
      Rule rule, int layerRank, int sourceOrder, int position, String source) {}

  /** The merged, ordered rules and the default route. */
  public record MergedRules(List<MergedRule> rules, DefaultRoute defaultRoute) {
    /** No rules at all and the 0.2 default route. */
    public boolean isLegacy() {
      return mergedRulesIsLegacy(this);
    }

    /** The SHA-256 of the canonical JSON, hex. */
    public String hash() {
      return mergedRulesHash(this);
    }
  }

  /** A note from merging or validation. */
  public record Diagnostic(String code, String rule, String message) {}

  /** A diagnostic ("" rule: none). */
  public static Diagnostic newDiagnostic(String code, String rule, String message) {
    return new Diagnostic(code, rule.isEmpty() ? null : rule, message);
  }

  /** The merged rules and the merge's diagnostics. */
  public record MergeResult(MergedRules merged, List<Diagnostic> diagnostics) {}

  /** No rules at all and the 0.2 default route. */
  public static boolean mergedRulesIsLegacy(MergedRules m) {
    return m.rules().isEmpty()
        && Rules.USE_SETTINGS_ROUTE.equals(m.defaultRoute().use)
        && m.defaultRoute().picker == null;
  }

  /** The merged rules as one rule set (for export and display). */
  public static RuleSet mergedRulesToRuleSet(MergedRules m) {
    RuleSet set = Rules.newRuleSet();
    for (MergedRule r : m.rules()) {
      set.rules.add(new RuleEntry(r.rule(), null));
    }
    set.defaultRoute = m.defaultRoute();
    return set;
  }

  /** The rule set document with keys sorted, no white space, every integer as a string. */
  public static String mergedRulesCanonicalJson(MergedRules m) {
    return RulesJson.canonical(RulesJson.ruleSetJsonValue(mergedRulesToRuleSet(m)));
  }

  /** The SHA-256 of the canonical JSON, hex. */
  public static String mergedRulesHash(MergedRules m) {
    try {
      MessageDigest sha = MessageDigest.getInstance("SHA-256");
      byte[] digest = sha.digest(mergedRulesCanonicalJson(m).getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(digest);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  private static final class Slot {
    Rule rule;
    boolean locked;
    int sourceOrder;
    int position;
    String source;
    boolean tenant;

    Slot(Rule rule, boolean locked, int sourceOrder, int position, String source, boolean tenant) {
      this.rule = rule;
      this.locked = locked;
      this.sourceOrder = sourceOrder;
      this.position = position;
      this.source = source;
      this.tenant = tenant;
    }
  }

  /** Merges layers (in source order) into one ordered list, with diagnostics. */
  public static MergeResult merge(List<RuleLayer> layers) {
    List<Diagnostic> diagnostics = new ArrayList<>();
    Map<String, Slot> slots = new HashMap<>();
    List<String> order = new ArrayList<>();
    DefaultRoute centralDefault = null;
    DefaultRoute tenantDefault = null;
    boolean centralLocked = false;
    for (int sourceOrder = 0; sourceOrder < layers.size(); sourceOrder++) {
      RuleLayer layer = layers.get(sourceOrder);
      if (!OWNER_CENTRAL.equals(layer.owner())) {
        continue;
      }
      centralLocked = centralLocked || layer.locked();
      if (layer.rules().defaultRoute != null) {
        centralDefault = layer.rules().defaultRoute;
      }
      List<RuleEntry> entries = layer.rules().rules;
      for (int position = 0; position < entries.size(); position++) {
        RuleEntry entry = entries.get(position);
        if (entry.rule != null) {
          Rule rule = entry.rule.copy();
          if (!slots.containsKey(rule.id)) {
            order.add(rule.id);
          }
          slots.put(
              rule.id,
              new Slot(
                  rule,
                  rule.locked || layer.locked(),
                  sourceOrder,
                  position,
                  layer.source(),
                  false));
        } else if (entry.patch != null) {
          Slot s = slots.get(entry.patch.id());
          if (s != null) {
            s.rule.enabled = entry.patch.enabled();
          }
        }
      }
    }
    for (int sourceOrder = 0; sourceOrder < layers.size(); sourceOrder++) {
      RuleLayer layer = layers.get(sourceOrder);
      if (!OWNER_TENANT.equals(layer.owner())) {
        continue;
      }
      if (layer.rules().defaultRoute != null && !centralLocked) {
        tenantDefault = layer.rules().defaultRoute;
      }
      List<RuleEntry> entries = layer.rules().rules;
      for (int position = 0; position < entries.size(); position++) {
        RuleEntry entry = entries.get(position);
        String id = Rules.ruleEntryId(entry);
        Slot existing = slots.get(id);
        if (existing != null && existing.locked && !existing.tenant) {
          diagnostics.add(
              newDiagnostic(
                  "locked_override_ignored",
                  id,
                  "rule `" + id + "` is locked centrally; the tenant's version is ignored"));
          continue;
        }
        if (centralLocked) {
          diagnostics.add(
              newDiagnostic(
                  "locked_override_ignored",
                  id,
                  "the central rules are locked; tenants can't add rules"));
          continue;
        }
        if (entry.patch != null) {
          if (existing != null) {
            existing.rule.enabled = entry.patch.enabled();
          }
        } else if (entry.rule != null) {
          if (existing == null) {
            order.add(id);
          }
          // locked means something on central rules only.
          Rule rule = entry.rule.copy();
          rule.locked = false;
          slots.put(id, new Slot(rule, false, sourceOrder, position, layer.source(), true));
        }
      }
    }
    List<MergedRule> rules = new ArrayList<>();
    for (String id : order) {
      Slot s = slots.remove(id);
      if (s == null) {
        continue;
      }
      int rank = !s.tenant && s.locked ? 0 : s.tenant ? 1 : 2;
      Rule rule = s.rule;
      if (!s.tenant) {
        rule = s.rule.copy();
        rule.locked = s.locked;
      }
      rules.add(new MergedRule(rule, rank, s.sourceOrder, s.position, s.source));
    }
    rules.sort(
        (a, b) -> {
          if (a.layerRank() != b.layerRank()) {
            return Integer.compare(a.layerRank(), b.layerRank());
          }
          if (a.rule().priority != b.rule().priority) {
            return a.rule().priority > b.rule().priority ? -1 : 1;
          }
          if (a.sourceOrder() != b.sourceOrder()) {
            return Integer.compare(a.sourceOrder(), b.sourceOrder());
          }
          return Integer.compare(a.position(), b.position());
        });
    DefaultRoute def =
        tenantDefault != null
            ? tenantDefault
            : centralDefault != null ? centralDefault : Rules.newDefaultRoute();
    return new MergeResult(new MergedRules(rules, def), diagnostics);
  }

  /** Merges a single rule set as the only (central) layer. */
  public static MergedRules single(RuleSet rules) {
    return merge(List.of(centralLayer("code", rules))).merged();
  }
}
