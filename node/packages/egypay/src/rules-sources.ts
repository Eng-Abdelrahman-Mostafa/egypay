/** Where routing rules come from: code, the configuration, settings, the payment_routing_rules table. */
import type { RoutingConfig } from './config.js';
import { toBigInt, toBool, toText, wrap } from './db/database.js';
import { SettingsGroup, settingValues } from './egypay-settings.js';
import type { Ctx } from './gateway/ctx.js';
import { errConfig, errInvalidRequest } from './gateway/errors.js';
import { decodeJson, encodeJson } from './gateway/json.js';
import { CENTRAL_OWNER, type Owner } from './gateway/scope.js';
import { type RuleLayer, centralLayer, layerWithLock, tenantLayer } from './routing/merge.js';
import { type RuleEntry, type RuleSet, newRuleSet, ruleCheckShape, ruleEntryId } from './routing/rules.js';
import { parseRuleSet, ruleEntryJsonValue, ruleSetFromValue } from './routing/rules_json.js';
import type { Provider as SettingsProvider } from './settings/credentials.js';
import { RoutingRules } from './store/intents.js';
import { dbOf, now } from './store/store.js';

/**
 * Where routing rules come from. rules returns the layers it holds for owner (the central
 * application, or one tenant's own).
 */
export interface RulesSource {
  rules(ctx: Ctx, owner: Owner): Promise<RuleLayer[]> | RuleLayer[];
  /** code, config, settings or database. */
  name(): string;
  /** rules reads egypay's own tables, so it runs with the owner's storage bound. */
  usesStorage(): boolean;
}

/** The layer of rules for owner. */
export function layerFor(owner: Owner, source: string, rules: RuleSet): RuleLayer {
  return owner === CENTRAL_OWNER ? centralLayer(source, rules) : tenantLayer(source, rules);
}

/** Rules set in code: central (optionally locked) and per tenant. */
export class StaticRules implements RulesSource {
  #central: RuleSet | null = null;
  #centralLocked = false;
  readonly #tenants: Array<{ tenant: string; rules: RuleSet }> = [];

  /** Set the central rules. */
  central(rules: RuleSet): this {
    this.#central = rules;
    this.#centralLocked = false;
    return this;
  }

  /** Set the central rules, every one locked. */
  centralLocked(rules: RuleSet): this {
    this.#central = rules;
    this.#centralLocked = true;
    return this;
  }

  /** Add a tenant's rules. */
  tenant(tenant: string, rules: RuleSet): this {
    this.#tenants.push({ tenant, rules });
    return this;
  }

  rules(_ctx: Ctx, owner: Owner): RuleLayer[] {
    const out: RuleLayer[] = [];
    if (owner === CENTRAL_OWNER) {
      if (this.#central !== null) {
        const layer = centralLayer('code', this.#central);
        out.push(this.#centralLocked ? layerWithLock(layer) : layer);
      }
      return out;
    }
    for (const t of this.#tenants) {
      if (t.tenant === owner) out.push(tenantLayer('code', t.rules));
    }
    return out;
  }

  name(): string {
    return 'code';
  }

  usesStorage(): boolean {
    return false;
  }
}

/** A source with no rules. */
export function newStaticRules(): StaticRules {
  return new StaticRules();
}

/**
 * The central rules of the configuration (EGYPAY_ROUTING_RULES or EGYPAY_ROUTING_RULES_PATH).
 * Rules that could not be read fail every routing decision with `config` until fixed.
 */
export class ConfigRules implements RulesSource {
  constructor(
    readonly ruleSet: RuleSet | null,
    readonly error = '',
  ) {}

  rules(_ctx: Ctx, owner: Owner): RuleLayer[] {
    if (this.error !== '') throw errConfig(`routing rules: ${this.error}`);
    if (this.ruleSet !== null && owner === CENTRAL_OWNER) return [centralLayer('config', this.ruleSet)];
    return [];
  }

  name(): string {
    return 'config';
  }

  usesStorage(): boolean {
    return false;
  }
}

/** A source holding rules (null: none). */
export function newConfigRules(rules: RuleSet | null): ConfigRules {
  return new ConfigRules(rules);
}

/** The source of the routing configuration. */
export function configRulesFrom(config: RoutingConfig): ConfigRules {
  return new ConfigRules(config.rules, config.rulesError);
}

/** What SettingsRules reads of the manager: its settings providers and its database. */
export interface SettingsRulesHost {
  settingsProviders(): SettingsProvider[];
  bind(ctx: Ctx): Ctx;
}

const messageOf = (error: unknown) => (error instanceof Error ? error.message : String(error));

/**
 * The rules in the egypay.routing_rules setting of every settings provider (a central value
 * stored locked locks its rules).
 */
export class SettingsRules implements RulesSource {
  constructor(readonly egypay: SettingsRulesHost | null) {}

  async rules(ctx: Ctx, owner: Owner): Promise<RuleLayer[]> {
    if (this.egypay === null) return [];
    const providers = this.egypay.settingsProviders();
    if (providers.length === 0) return [];
    const values = await settingValues(this.egypay.bind(ctx), providers, owner, SettingsGroup, 'routing_rules');
    const out: RuleLayer[] = [];
    for (const value of values) {
      const rules = parseRulesDocument(value.value);
      if (rules === null) continue;
      const layer = layerFor(owner, 'settings', rules);
      layer.locked = value.locked && owner === CENTRAL_OWNER;
      out.push(layer);
    }
    return out;
  }

  name(): string {
    return 'settings';
  }

  usesStorage(): boolean {
    return false;
  }
}

/** A source reading the settings providers registered on e. */
export function newSettingsRules(e: SettingsRulesHost): SettingsRules {
  return new SettingsRules(e);
}

/** A rules document from a setting: JSON text or an already decoded value (null: none). */
export function parseRulesDocument(value: unknown): RuleSet | null {
  if (value === null || value === undefined) return null;
  if (typeof value === 'string') {
    if (value.trim() === '') return null;
    return parseRuleSet(value);
  }
  try {
    return ruleSetFromValue(value);
  } catch (error) {
    throw errConfig(`invalid routing rules: ${messageOf(error)}`);
  }
}

/** @internal One rule (or patch) from its JSON value. */
export function ruleEntryFrom(value: unknown): RuleEntry {
  const set = ruleSetFromValue({ version: '1', rules: [value] });
  if (set.rules.length !== 1) throw errInvalidRequest('a rule is required');
  return set.rules[0]!;
}

/** The rules in the payment_routing_rules table, one row per rule (in the owner's storage). */
export class DatabaseRules implements RulesSource {
  async rules(ctx: Ctx, owner: Owner): Promise<RuleLayer[]> {
    let rows: Array<Record<string, unknown>>;
    try {
      rows = (await dbOf(ctx).table(RoutingRules).where('tenant_id', owner).orderBy('position').orderBy('id')) as Array<Record<string, unknown>>;
    } catch (error) {
      throw wrap(error);
    }
    if (rows.length === 0) return [];
    const set = newRuleSet();
    for (const row of rows) {
      const ruleId = toText(row.rule_id) ?? '';
      let entry: RuleEntry;
      try {
        entry = ruleEntryFrom(decodeJson(toText(row.body) ?? ''));
      } catch (error) {
        throw errConfig(`stored routing rule \`${ruleId}\`: ${messageOf(error)}`);
      }
      if (entry.rule !== null) {
        entry.rule.id = ruleId;
        entry.rule.priority = toBigInt(row.priority);
        entry.rule.enabled = toBool(row.enabled);
        entry.rule.locked = toBool(row.locked) && owner === CENTRAL_OWNER;
        ruleCheckShape(entry.rule);
      } else if (entry.patch !== null) {
        entry.patch.id = ruleId;
        entry.patch.enabled = toBool(row.enabled);
      }
      set.rules.push(entry);
    }
    return [layerFor(owner, 'database', set)];
  }

  name(): string {
    return 'database';
  }

  usesStorage(): boolean {
    return true;
  }

  /**
   * Store (or replace) a rule of owner, at position (null: its current place, or last), recording
   * who changed it. Run it with the owner's storage bound.
   */
  async put(ctx: Ctx, owner: Owner, entry: RuleEntry, position: bigint | null, updatedBy: string | null): Promise<void> {
    if (entry.rule !== null) ruleCheckShape(entry.rule);
    const id = ruleEntryId(entry);
    let priority = 0n;
    let enabled = true;
    let locked = false;
    if (entry.rule !== null) {
      priority = entry.rule.priority;
      enabled = entry.rule.enabled;
      locked = entry.rule.locked && owner === CENTRAL_OWNER;
    } else if (entry.patch !== null) {
      enabled = entry.patch.enabled;
    }
    const body = encodeJson(ruleEntryJsonValue(entry));
    const at = now(ctx);
    const db = dbOf(ctx);
    const scoped = () => db.table(RoutingRules).where('tenant_id', owner).where('rule_id', id);
    try {
      const versions = (await scoped().select('version', 'position')) as Array<Record<string, unknown>>;
      let place: bigint;
      if (position !== null) {
        place = position;
      } else if (versions.length > 0) {
        place = toBigInt(versions[0]!.position);
      } else {
        const row = (await db.table(RoutingRules).where('tenant_id', owner).count({ n: '*' }).first()) as { n: unknown } | undefined;
        place = toBigInt(row?.n ?? 0);
      }
      const values: Record<string, unknown> = {
        position: place,
        priority,
        enabled,
        locked,
        body,
        updated_by: updatedBy,
        updated_at: at,
      };
      if (versions.length > 0) {
        values.version = toBigInt(versions[0]!.version) + 1n;
        await db.update(scoped(), values);
        return;
      }
      values.tenant_id = owner;
      values.rule_id = id;
      values.version = 1n;
      values.created_at = at;
      await db.table(RoutingRules).insert(db.prepare(values));
    } catch (error) {
      throw wrap(error);
    }
  }

  /** Remove a rule of owner; false when there was none. */
  async delete(ctx: Ctx, owner: Owner, id: string): Promise<boolean> {
    try {
      const n = await dbOf(ctx).table(RoutingRules).where('tenant_id', owner).where('rule_id', id).delete();
      return Number(n) > 0;
    } catch (error) {
      throw wrap(error);
    }
  }
}
