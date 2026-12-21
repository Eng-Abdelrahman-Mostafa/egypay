/** Setting values from the environment, from each tenant's own data, and a cache over any provider. */
import type { Ctx } from './gateway/ctx.js';
import { errFramework } from './gateway/errors.js';
import { decodeJson } from './gateway/json.js';
import { CENTRAL_OWNER, type Owner } from './gateway/scope.js';
import type { Egypay } from './manager.js';
import type { Provider, Values } from './settings/credentials.js';

const SettingsGroup = 'egypay';

function envSettingValue(raw: string): unknown {
  try {
    return decodeJson(raw);
  } catch {
    return raw;
  }
}

/**
 * Setting values from environment variables: EGYPAY__CURRENCY=SAR for the central application,
 * EGYPAY__TENANT_7__CURRENCY=SAR for tenant 7 (group uppercased, double underscores, the setting
 * name lowercased). A value that parses as JSON is used as JSON, anything else as a string.
 * EGYPAY__LOCKED__MODE sets a locked central value.
 */
export class EnvSettings implements Provider {
  readonly #vars: Map<string, string> | null;

  /** vars instead of the process environment (tests, dotenv maps). */
  constructor(vars: Record<string, string> | Map<string, string> | null = null) {
    this.#vars = vars === null ? null : vars instanceof Map ? new Map(vars) : new Map(Object.entries(vars));
  }

  #environment(): Map<string, string> {
    if (this.#vars !== null) return this.#vars;
    const out = new Map<string, string>();
    for (const [k, v] of Object.entries(process.env)) if (v !== undefined) out.set(k, v);
    return out;
  }

  load(_ctx: Ctx, owner: Owner, group: string): Values {
    const prefix = group.toUpperCase() + '__';
    const values: Values = new Map();
    for (const [key, raw] of this.#environment()) {
      if (!key.startsWith(prefix)) continue;
      const rest = key.slice(prefix.length);
      if (owner === CENTRAL_OWNER) {
        if (rest.startsWith('LOCKED__')) {
          values.set(rest.slice(8).toLowerCase(), { value: envSettingValue(raw), locked: true });
        } else if (!rest.startsWith('TENANT_')) {
          const name = rest.toLowerCase();
          if (!values.has(name)) values.set(name, { value: envSettingValue(raw), locked: false });
        }
        continue;
      }
      const tenantPrefix = 'TENANT_' + owner.toUpperCase() + '__';
      if (rest.startsWith(tenantPrefix)) {
        values.set(rest.slice(tenantPrefix.length).toLowerCase(), { value: envSettingValue(raw), locked: false });
      }
    }
    return values;
  }
}

/** Settings read from the process environment on every lookup. */
export function newEnvSettings(): EnvSettings {
  return new EnvSettings();
}

/** Settings read from vars instead of the process environment (tests, dotenv maps). */
export function envSettingsFrom(vars: Record<string, string> | Map<string, string>): EnvSettings {
  return new EnvSettings(vars);
}

/**
 * A tenant's values from its own record: the egypay data the TenantResolver returns for it.
 * Central lookups, and groups other than egypay's, get nothing. It is the provider an
 * application gets when tenancy is on and it registers none.
 */
export class TenantDataSettings implements Provider {
  constructor(readonly egypay: Egypay) {}

  async load(ctx: Ctx, owner: Owner, group: string): Promise<Values> {
    const values: Values = new Map();
    if (owner === CENTRAL_OWNER || group !== SettingsGroup) return values;
    const tenants = this.egypay.tenancy();
    if (tenants === null) return values;
    let data;
    try {
      data = await tenants.tenant(ctx, owner);
    } catch (error) {
      throw errFramework(error instanceof Error ? error.message : String(error), error);
    }
    if (data === undefined || data === null) return values;
    for (const [name, value] of Object.entries(data)) values.set(name, { value, locked: false });
    return values;
  }
}

/** Tenant data read through e's TenantResolver. */
export function newTenantDataSettings(e: Egypay): TenantDataSettings {
  return new TenantDataSettings(e);
}

/** A provider's answers cached per owner and group for a TTL (60 seconds unless set). */
export class CachedSettings implements Provider {
  #ttlMs = 60_000;
  #entries = new Map<string, { at: number; values: Values }>();

  constructor(readonly inner: Provider) {}

  /** How long an answer is reused, in milliseconds. */
  ttl(ms: number): this {
    this.#ttlMs = ms;
    return this;
  }

  /** Drop every cached answer (call after changing stored values). */
  forgetAll(): void {
    this.#entries = new Map();
  }

  /** Drop the cached answers of owner. */
  forget(owner: Owner): void {
    for (const key of [...this.#entries.keys()]) {
      if ((JSON.parse(key) as [string, string])[0] === owner) this.#entries.delete(key);
    }
  }

  async load(ctx: Ctx, owner: Owner, group: string): Promise<Values> {
    const key = JSON.stringify([owner, group]);
    const entry = this.#entries.get(key);
    if (entry !== undefined && Date.now() - entry.at < this.#ttlMs) return new Map(entry.values);
    const values = await this.inner.load(ctx, owner, group);
    this.#entries.set(key, { at: Date.now(), values: new Map(values) });
    return values;
  }
}

/** inner's answers cached for 60 seconds. */
export function newCachedSettings(inner: Provider): CachedSettings {
  return new CachedSettings(inner);
}
