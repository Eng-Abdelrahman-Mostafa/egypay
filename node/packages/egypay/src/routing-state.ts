/** The manager's routing state: fees, exchange rates, rule sources, settings providers and the admin gate. */
import { readFileSync } from 'node:fs';
import type { Config, Env, RoutingConfig } from './config.js';
import { type Rates, newRates, parseStaticRates } from './fx/index.js';
import type { Rounding } from './fx/index.js';
import { Schedule, newSchedule } from './fees/index.js';
import type { Ctx } from './gateway/ctx.js';
import type { Provider as SettingsProvider } from './settings/credentials.js';
import { parseRuleSet } from './routing/rules_json.js';
import { DatabaseRules, type RulesSource, SettingsRules, configRulesFrom } from './rules-sources.js';

/** What the routing admin gate sees of a request. */
export interface AdminRequest {
  /** The HTTP method. */
  method: string;
  /** simulate, validate, rules.list or rules.put. */
  action: string;
  /** The tenant in the URL ('' for the central application). */
  tenant: string;
  /** The request headers, names lower-cased. */
  headers: Map<string, string>;
}

/** A header's value ('' when absent). */
export function adminHeader(r: AdminRequest, name: string): string {
  return r.headers.get(name.toLowerCase()) ?? '';
}

/** Request headers by lower-cased name (the first value of each). */
export function headerMap(headers: Record<string, string | string[] | undefined> | Map<string, string> | undefined): Map<string, string> {
  const out = new Map<string, string>();
  if (headers === undefined) return out;
  const entries = headers instanceof Map ? [...headers.entries()] : Object.entries(headers);
  for (const [name, value] of entries) {
    const first = Array.isArray(value) ? value[0] : value;
    if (first !== undefined) out.set(name.toLowerCase(), first);
  }
  return out;
}

const adminActorKey: unique symbol = Symbol.for('egypay.routing.adminActor');

/**
 * ctx carrying the routing admin actor a framework already authorized (its user's name): the
 * admin routes admit a request whose ctx carries one without asking the gate.
 */
export function withAdminActor(ctx: Ctx, actor: string): Ctx {
  return { ...ctx, [adminActorKey]: actor } as Ctx;
}

/** The routing admin actor ctx carries (null when none). */
export function adminActor(ctx: Ctx): string | null {
  const actor = (ctx as Ctx & { readonly [adminActorKey]?: unknown })[adminActorKey];
  return typeof actor === 'string' && actor !== '' ? actor : null;
}

/** Admits a routing admin request: the actor's name, or null to answer 403. */
export type AdminGate = (request: AdminRequest, ctx: Ctx) => Promise<string | null> | string | null;

/** The manager's routing state. */
export class RoutingState {
  fees: Schedule = newSchedule();
  rates: Rates = newRates(null);
  sources: RulesSource[] = [];
  explicit = false;
  settings: SettingsProvider[] = [];
  gate: AdminGate | null = null;

  constructor(config: Config) {
    if (config.routing.rates !== '') {
      try {
        this.rates = newRates(parseStaticRates(config.routing.rates));
      } catch {
        // unreadable rates: no rate source
      }
    }
  }
}

/** What rulesSources reads of the manager. */
export interface RulesSourcesHost {
  routing: RoutingState;
  config(): Config;
  settingsProviders(): SettingsProvider[];
  bind(ctx: Ctx): Ctx;
}

/**
 * Where routing rules come from: the sources set with setRulesSources, else the configured
 * rules (EGYPAY_ROUTING_RULES), the egypay.routing_rules setting, and the payment_routing_rules
 * table when EGYPAY_ROUTING_RULES_TABLE is on.
 */
export function rulesSources(e: RulesSourcesHost): RulesSource[] {
  if (e.routing.explicit) return [...e.routing.sources];
  const out: RulesSource[] = [];
  const config = e.config().routing;
  if (config.rules !== null || config.rulesError !== '') out.push(configRulesFrom(config));
  out.push(new SettingsRules(e));
  if (config.rulesTable) out.push(new DatabaseRules());
  return out;
}

function parseUint(text: string): number | undefined {
  const t = text.trim();
  if (t === '' || !/^\d+$/.test(t)) return undefined;
  return Number(t);
}

/** Read the routing rules and FX settings from the environment. */
export function readRoutingEnv(env: Env, routing: RoutingConfig): void {
  const readRules = (text: string) => {
    try {
      routing.rules = parseRuleSet(text);
      routing.rulesError = '';
    } catch (error) {
      routing.rules = null;
      routing.rulesError = error instanceof Error ? error.message : String(error);
    }
  };
  const inline = env('EGYPAY_ROUTING_RULES');
  const path = env('EGYPAY_ROUTING_RULES_PATH');
  if (inline !== undefined && inline.trim() !== '') {
    readRules(inline);
  } else if (path !== undefined && path.trim() !== '') {
    let text: string;
    try {
      text = readFileSync(path.trim(), 'utf8');
    } catch (error) {
      routing.rulesError = `cannot read ${path.trim()}: ${error instanceof Error ? error.message : String(error)}`;
      text = '';
    }
    if (routing.rulesError === '') readRules(text);
  }
  const truthy = (v: string) => ['1', 'true', 'yes', 'on'].includes(v.trim().toLowerCase());
  let v: string | undefined;
  if ((v = env('EGYPAY_ROUTING_RULES_TABLE')) !== undefined) routing.rulesTable = truthy(v);
  if ((v = env('EGYPAY_ROUTING_ADMIN_ROUTES')) !== undefined) routing.adminRoutes = truthy(v);
  if ((v = env('EGYPAY_FX_RATES')) !== undefined) routing.rates = v.trim();
  if ((v = env('EGYPAY_FX_ROUNDING')) !== undefined && v.trim() !== '') routing.fx.rounding = v.trim().toLowerCase() as Rounding;
  if ((v = env('EGYPAY_FX_MARKUP_BPS')) !== undefined) {
    const n = parseUint(v);
    if (n !== undefined && n <= 2 ** 32 - 1) routing.fx.markup_bps = n;
  }
  if ((v = env('EGYPAY_FX_QUOTE_TTL')) !== undefined) {
    const n = parseUint(v);
    if (n !== undefined) routing.fx.quote_ttl_seconds = Math.max(n, 60);
  }
}
