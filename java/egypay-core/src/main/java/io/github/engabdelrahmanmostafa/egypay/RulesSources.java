package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.db.Database;
import io.github.engabdelrahmanmostafa.egypay.db.Row;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;
import io.github.engabdelrahmanmostafa.egypay.gateway.EgypayException;
import io.github.engabdelrahmanmostafa.egypay.json.Json;
import io.github.engabdelrahmanmostafa.egypay.json.JsonCodec;
import io.github.engabdelrahmanmostafa.egypay.routing.Merge;
import io.github.engabdelrahmanmostafa.egypay.routing.Merge.RuleLayer;
import io.github.engabdelrahmanmostafa.egypay.routing.Rules;
import io.github.engabdelrahmanmostafa.egypay.routing.Rules.RuleEntry;
import io.github.engabdelrahmanmostafa.egypay.routing.Rules.RuleSet;
import io.github.engabdelrahmanmostafa.egypay.routing.RulesJson;
import io.github.engabdelrahmanmostafa.egypay.settings.Value;
import io.github.engabdelrahmanmostafa.egypay.store.Intents;
import io.github.engabdelrahmanmostafa.egypay.store.Store;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * The built-in rule sources: code, the configuration, settings, the payment_routing_rules table.
 */
public final class RulesSources {
  private RulesSources() {}

  /** Rules set in code: central (optionally locked) and per tenant. */
  public static final class StaticRules implements RulesSource {
    private RuleSet central;
    private boolean centralLocked;
    private final List<Map.Entry<String, RuleSet>> tenants = new ArrayList<>();

    /** Set the central rules. */
    public StaticRules central(RuleSet rules) {
      central = rules;
      centralLocked = false;
      return this;
    }

    /** Set the central rules, every one locked. */
    public StaticRules centralLocked(RuleSet rules) {
      central = rules;
      centralLocked = true;
      return this;
    }

    /** Add a tenant's rules. */
    public StaticRules tenant(String tenant, RuleSet rules) {
      tenants.add(Map.entry(tenant, rules));
      return this;
    }

    @Override
    public List<RuleLayer> rules(Ctx ctx, String owner) {
      List<RuleLayer> out = new ArrayList<>();
      if (owner.equals(Tenancy.CENTRAL_OWNER)) {
        if (central != null) {
          RuleLayer layer = Merge.centralLayer("code", central);
          out.add(centralLocked ? Merge.layerWithLock(layer) : layer);
        }
        return out;
      }
      for (Map.Entry<String, RuleSet> t : tenants) {
        if (t.getKey().equals(owner)) {
          out.add(Merge.tenantLayer("code", t.getValue()));
        }
      }
      return out;
    }

    @Override
    public String name() {
      return "code";
    }

    @Override
    public boolean usesStorage() {
      return false;
    }
  }

  /** A source with no rules, to fill in code. */
  public static StaticRules staticRules() {
    return new StaticRules();
  }

  /**
   * The central rules of the configuration (EGYPAY_ROUTING_RULES or EGYPAY_ROUTING_RULES_PATH).
   * Rules that could not be read fail every routing decision with {@code config} until fixed.
   */
  public record ConfigRules(RuleSet ruleSet, String error) implements RulesSource {
    public ConfigRules(RuleSet ruleSet) {
      this(ruleSet, "");
    }

    @Override
    public List<RuleLayer> rules(Ctx ctx, String owner) {
      if (!error.isEmpty()) {
        throw EgypayException.config("routing rules: " + error);
      }
      if (ruleSet != null && owner.equals(Tenancy.CENTRAL_OWNER)) {
        return List.of(Merge.centralLayer("config", ruleSet));
      }
      return List.of();
    }

    @Override
    public String name() {
      return "config";
    }

    @Override
    public boolean usesStorage() {
      return false;
    }
  }

  /** The source of the routing configuration. */
  public static ConfigRules configRulesFrom(Config.RoutingConfig config) {
    return new ConfigRules(config.rules, config.rulesError);
  }

  /**
   * The rules in the egypay.routing_rules setting of every settings provider (a central value
   * stored locked locks its rules).
   */
  public static final class SettingsRules implements RulesSource {
    private final Egypay egypay;

    public SettingsRules(Egypay egypay) {
      this.egypay = egypay;
    }

    @Override
    public List<RuleLayer> rules(Ctx ctx, String owner) {
      List<RuleLayer> out = new ArrayList<>();
      if (egypay == null) {
        return out;
      }
      var providers = egypay.settingsProviders();
      if (providers.isEmpty()) {
        return out;
      }
      List<Value> values =
          EgypaySettings.settingValues(
              egypay.bind(ctx), providers, owner, EgypaySettings.GROUP, "routing_rules");
      for (Value value : values) {
        RuleSet rules = parseRulesDocument(value.value());
        if (rules == null) {
          continue;
        }
        RuleLayer layer = RulesSource.layerFor(owner, "settings", rules);
        if (value.locked() && owner.equals(Tenancy.CENTRAL_OWNER)) {
          layer = Merge.layerWithLock(layer);
        }
        out.add(layer);
      }
      return out;
    }

    @Override
    public String name() {
      return "settings";
    }

    @Override
    public boolean usesStorage() {
      return false;
    }
  }

  /** A rules document from a setting: JSON text or an already decoded value (null: none). */
  public static RuleSet parseRulesDocument(Json value) {
    if (value == null || value == Json.NULL) {
      return null;
    }
    if (value instanceof Json.Str s) {
      if (s.value().trim().isEmpty()) {
        return null;
      }
      return RulesJson.parseRuleSet(s.value());
    }
    try {
      return RulesJson.ruleSetFromValue(value);
    } catch (EgypayException e) {
      throw e;
    } catch (RuntimeException e) {
      throw EgypayException.config("invalid routing rules: " + e.getMessage());
    }
  }

  /** One rule (or patch) from its JSON value. */
  public static RuleEntry ruleEntryFrom(Json value) {
    RuleSet set = RulesJson.ruleSetFromValue(Json.obj("version", "1", "rules", Json.arr(value)));
    if (set.rules.size() != 1) {
      throw EgypayException.invalidRequest("a rule is required");
    }
    return set.rules.get(0);
  }

  /** The rules in the payment_routing_rules table, one row per rule (in the owner's storage). */
  public static final class DatabaseRules implements RulesSource {
    @Override
    public List<RuleLayer> rules(Ctx ctx, String owner) {
      List<Row> rows;
      try {
        rows =
            Store.db(ctx)
                .table(Intents.ROUTING_RULES)
                .where("tenant_id", owner)
                .orderBy("position")
                .orderBy("id")
                .get();
      } catch (RuntimeException e) {
        throw Database.wrap(e);
      }
      if (rows.isEmpty()) {
        return List.of();
      }
      RuleSet set = Rules.newRuleSet();
      for (Row row : rows) {
        String ruleId = row.text("rule_id", "");
        RuleEntry entry;
        try {
          entry = ruleEntryFrom(JsonCodec.decode(row.text("body", "")));
        } catch (RuntimeException e) {
          throw EgypayException.config("stored routing rule `" + ruleId + "`: " + e.getMessage());
        }
        if (entry.rule != null) {
          entry.rule.id = ruleId;
          entry.rule.priority = row.longValue("priority");
          entry.rule.enabled = row.bool("enabled");
          entry.rule.locked = row.bool("locked") && owner.equals(Tenancy.CENTRAL_OWNER);
          Rules.ruleCheckShape(entry.rule);
        } else if (entry.patch != null) {
          entry.patch = new Rules.RulePatch(ruleId, row.bool("enabled"));
        }
        set.rules.add(entry);
      }
      return List.of(RulesSource.layerFor(owner, "database", set));
    }

    @Override
    public String name() {
      return "database";
    }

    @Override
    public boolean usesStorage() {
      return true;
    }

    /**
     * Store (or replace) a rule of owner, at position (null: its current place, or last), recording
     * who changed it. Run it with the owner's storage bound.
     */
    public void put(Ctx ctx, String owner, RuleEntry entry, Long position, String updatedBy) {
      if (entry.rule != null) {
        Rules.ruleCheckShape(entry.rule);
      }
      String id = Rules.ruleEntryId(entry);
      long priority = 0;
      boolean enabled = true;
      boolean locked = false;
      if (entry.rule != null) {
        priority = entry.rule.priority;
        enabled = entry.rule.enabled;
        locked = entry.rule.locked && owner.equals(Tenancy.CENTRAL_OWNER);
      } else if (entry.patch != null) {
        enabled = entry.patch.enabled();
      }
      String body = JsonCodec.encode(RulesJson.ruleEntryJsonValue(entry));
      Instant at = Store.now(ctx);
      Database db = Store.db(ctx);
      try {
        Row existing =
            db.table(Intents.ROUTING_RULES)
                .where("tenant_id", owner)
                .where("rule_id", id)
                .first("version", "position");
        long place;
        if (position != null) {
          place = position;
        } else if (existing != null) {
          place = existing.longValue("position");
        } else {
          place = db.table(Intents.ROUTING_RULES).where("tenant_id", owner).count();
        }
        Map<String, Object> values = new HashMap<>();
        values.put("position", place);
        values.put("priority", priority);
        values.put("enabled", enabled);
        values.put("locked", locked);
        values.put("body", body);
        values.put("updated_by", updatedBy);
        values.put("updated_at", at);
        if (existing != null) {
          values.put("version", existing.longValue("version") + 1);
          db.table(Intents.ROUTING_RULES)
              .where("tenant_id", owner)
              .where("rule_id", id)
              .update(values);
          return;
        }
        values.put("tenant_id", owner);
        values.put("rule_id", id);
        values.put("version", 1L);
        values.put("created_at", at);
        db.insert(Intents.ROUTING_RULES, values);
      } catch (RuntimeException e) {
        throw Database.wrap(e);
      }
    }

    /** Remove a rule of owner; false when there was none. */
    public boolean delete(Ctx ctx, String owner, String id) {
      try {
        return Store.db(ctx)
                .table(Intents.ROUTING_RULES)
                .where("tenant_id", owner)
                .where("rule_id", id)
                .delete()
            > 0;
      } catch (RuntimeException e) {
        throw Database.wrap(e);
      }
    }
  }
}
