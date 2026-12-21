// Remaining port: SettingsRules (the egypay.routing_rules setting), DatabaseRules (the
// payment_routing_rules table, with Put/Delete) and parseRulesDocument/ruleEntryFrom of
// rules_sources.go.
/** Where routing rules come from: code, the configuration, settings, the payment_routing_rules table. */
import type { RoutingConfig } from './config.js';
import type { Ctx } from './gateway/ctx.js';
import { errConfig } from './gateway/errors.js';
import { CENTRAL_OWNER, type Owner } from './gateway/scope.js';
import { type RuleLayer, centralLayer, layerWithLock, tenantLayer } from './routing/merge.js';
import type { RuleSet } from './routing/rules.js';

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
