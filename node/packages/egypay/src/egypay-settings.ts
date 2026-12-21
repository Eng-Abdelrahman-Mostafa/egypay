/** egypay's own settings group: the default gateway, the routing order, the mode and per-gateway options. */
import type { Config } from './config.js';
import { type DriverConfig, type Mode, commonOptions, list, parseMode } from './gateway/config.js';
import type { Ctx } from './gateway/ctx.js';
import { errConfig } from './gateway/errors.js';
import { JsonNumber, isObject } from './gateway/json.js';
import { CENTRAL_OWNER, type Owner } from './gateway/scope.js';
import type { Egypay } from './manager.js';
import { type Route, newRoute } from './routing/routing.js';
import type { Provider, Value } from './settings/credentials.js';
import { TenantDataSettings } from './settings-sources.js';

/** egypay's own settings group: default, route, mode and gateways. */
export const SettingsGroup = 'egypay';

/** The registered settings providers; with tenancy and none registered, each tenant's own data. */
export function settingsProviders(e: Egypay): Provider[] {
  const providers = [...e.routing.settings];
  if (providers.length === 0 && e.tenancy() !== null) return [new TenantDataSettings(e)];
  return providers;
}

/**
 * The values of group for owner merged over every provider: central values first, then (for a
 * tenant) the tenant's values except keys a central value locked.
 */
export async function resolveSettings(ctx: Ctx, providers: Provider[], owner: Owner, group: string): Promise<Map<string, unknown>> {
  const merged = new Map<string, unknown>();
  const locked = new Set<string>();
  for (const provider of providers) {
    const values = await provider.load(ctx, CENTRAL_OWNER, group);
    for (const [name, value] of values) {
      if (value.locked) locked.add(name);
      merged.set(name, value.value);
    }
  }
  if (owner !== CENTRAL_OWNER) {
    for (const provider of providers) {
      const values = await provider.load(ctx, owner, group);
      for (const [name, value] of values) {
        if (locked.has(name)) continue;
        merged.set(name, value.value);
      }
    }
  }
  return merged;
}

/** Every provider's own stored value of one setting for owner (not merged), in provider order. */
export async function settingValues(ctx: Ctx, providers: Provider[], owner: Owner, group: string, name: string): Promise<Value[]> {
  const out: Value[] = [];
  for (const provider of providers) {
    const values = await provider.load(ctx, owner, group);
    const value = values.get(name);
    if (value !== undefined) out.push(value);
  }
  return out;
}

function settingScalar(value: unknown): string | undefined {
  if (typeof value === 'string') return value;
  if (value instanceof JsonNumber) return value.text;
  if (typeof value === 'number' || typeof value === 'bigint') return String(value);
  if (typeof value === 'boolean') return value ? 'true' : 'false';
  if (Array.isArray(value)) {
    const parts: string[] = [];
    for (const item of value) {
      const text = settingScalar(item);
      if (text !== undefined) parts.push(text);
    }
    return parts.join(',');
  }
  return undefined;
}

/** egypay's settings for one owner, layered over the configuration. */
export class Settings {
  constructor(
    readonly owner: Owner,
    public defaultGateway: string,
    public route: string[],
    public mode: Mode,
    /** Per-gateway options (enabled, methods, …) as strings, merged over the configuration's. */
    public gateways: Map<string, Map<string, string>>,
  ) {}

  /** The routing order: route, else the default gateway alone. */
  routeOrder(): Route {
    return this.route.length === 0 ? newRoute(this.defaultGateway) : newRoute(...this.route);
  }

  /** Apply the owner's per-gateway options to a resolved driver config (availability and display only). */
  apply(config: DriverConfig): void {
    for (const [key, value] of this.gateways.get(config.name) ?? []) {
      if (commonOptions.includes(key)) config.option(key, value);
    }
  }
}

/** An owner's settings from merged values over base. */
export function settingsFromMap(owner: Owner, base: Config, merged: Map<string, unknown>): Settings {
  const gateways = new Map<string, Map<string, string>>();
  for (const [name, driver] of base.drivers) gateways.set(name, new Map(driver.options));
  const out = new Settings(owner, base.default, [...base.routing.route], base.mode, gateways);
  const name = merged.get('default');
  if (typeof name === 'string') out.defaultGateway = name;
  const route = merged.get('route');
  if (route === null || route === undefined) {
    // the configuration's
  } else if (Array.isArray(route)) {
    out.route = route.filter((item): item is string => typeof item === 'string');
  } else if (typeof route === 'string') {
    out.route = list(route);
  } else {
    throw errConfig('setting `egypay.route` must be a list');
  }
  const mode = merged.get('mode');
  if (typeof mode === 'string') out.mode = parseMode(mode);
  const configured = merged.get('gateways');
  if (configured === null || configured === undefined) {
    // the configuration's
  } else if (isObject(configured)) {
    for (const [gatewayName, options] of Object.entries(configured)) {
      if (!isObject(options)) throw errConfig(`setting \`egypay.gateways.${gatewayName}\` must be an object`);
      let entry = out.gateways.get(gatewayName);
      if (entry === undefined) {
        entry = new Map();
        out.gateways.set(gatewayName, entry);
      }
      for (const [key, value] of Object.entries(options)) {
        const text = settingScalar(value);
        if (text !== undefined) entry.set(key, text);
      }
    }
  } else {
    throw errConfig('setting `egypay.gateways` must be an object');
  }
  return out;
}

/** Owner's egypay settings, null when no settings provider is registered. */
export async function ownerSettings(e: Egypay, ctx: Ctx, owner: Owner): Promise<Settings | null> {
  const providers = settingsProviders(e);
  if (providers.length === 0) return null;
  const merged = await resolveSettings(e.bind(ctx), providers, owner, SettingsGroup);
  return settingsFromMap(owner, e.config(), merged);
}
