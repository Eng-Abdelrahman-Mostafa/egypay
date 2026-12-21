/**
 * Owners and tenants: whose records a call works on, the tenant a call runs as, tenant data
 * resolvers and per-owner credentials.
 */
import type { Config } from './config.js';
import { configDriver } from './config.js';
import { driverConfigKeys } from './drivers/index.js';
import { DriverConfig, parseMode } from './gateway/config.js';
import type { Ctx } from './gateway/ctx.js';
import { errConfig, errFramework, errNotFound } from './gateway/errors.js';
import { JsonNumber, isObject } from './gateway/json.js';
import { CENTRAL_OWNER, type Owner, Scope } from './gateway/scope.js';

export { CENTRAL_OWNER, type Owner, Scope };

/** The scope of the owner the call runs as. */
export const ScopeCurrent = Scope.current;
/** The central application's records. */
export const ScopeCentral = Scope.central;

/** Tenant id's records. */
export function tenantScope(id: string): Scope {
  return Scope.tenant(id);
}

const tenantKey: unique symbol = Symbol.for('egypay.tenant');

type TenantCtx = Ctx & { readonly [tenantKey]?: string };

/** ctx running as tenant id ('' leaves every tenant: central). */
export function withTenant(ctx: Ctx, id: string): Ctx {
  return { ...ctx, [tenantKey]: id } as TenantCtx;
}

/** The tenant ctx runs as (undefined outside a tenant). */
export function currentTenant(ctx: Ctx): string | undefined {
  const id = (ctx as TenantCtx)[tenantKey];
  return typeof id === 'string' && id !== '' ? id : undefined;
}

/** The owner ctx runs as. */
export function currentOwner(ctx: Ctx): Owner {
  return currentTenant(ctx) ?? CENTRAL_OWNER;
}

/** The owner a scope stands for in ctx. */
export function ownerOf(ctx: Ctx, scope: Scope): Owner {
  if (scope.isCentral()) return CENTRAL_OWNER;
  if (!scope.isCurrent()) return scope.tenantId() ?? CENTRAL_OWNER;
  return currentOwner(ctx);
}

/** A tenant's egypay data: `{"default": …, "drivers": {name: {…}}}` and its settings. */
export type TenantData = Record<string, unknown>;

/**
 * What egypay needs from a tenancy implementation: each tenant's egypay data and every tenant's
 * id. egypay depends on no tenancy package.
 */
export interface TenantResolver {
  /**
   * Tenant id's egypay data: undefined when there is no such tenant (null when the tenant has
   * no egypay data).
   */
  tenant(ctx: Ctx, id: string): Promise<TenantData | null | undefined> | TenantData | null | undefined;
  /** Every tenant's id (for commands that run per tenant). */
  tenants(ctx: Ctx): Promise<string[]> | string[];
}

/** An in-memory TenantResolver: tenant id → its egypay data. */
export class StaticTenants implements TenantResolver {
  readonly data: Map<string, TenantData | null>;

  constructor(data: Map<string, TenantData | null> | Record<string, TenantData | null> = {}) {
    this.data = data instanceof Map ? new Map(data) : new Map(Object.entries(data));
  }

  tenant(_ctx: Ctx, id: string): TenantData | null | undefined {
    return this.data.has(id) ? this.data.get(id) : undefined;
  }

  tenants(): string[] {
    return [...this.data.keys()];
  }
}

/** Resolves one owner's config of a gateway. */
export interface CredentialsResolver {
  resolve(ctx: Ctx, owner: Owner, name: string, base: Config): Promise<DriverConfig> | DriverConfig;
}

/** A function as a CredentialsResolver. */
export function credentialsFunc(
  fn: (ctx: Ctx, owner: Owner, name: string, base: Config) => Promise<DriverConfig> | DriverConfig,
): CredentialsResolver {
  return { resolve: fn };
}

/** Resolves every owner to the configured gateway (one merchant account). */
export class ConfigCredentials implements CredentialsResolver {
  resolve(_ctx: Ctx, _owner: Owner, name: string, base: Config): DriverConfig {
    return configDriver(base, name);
  }
}

/**
 * Reads each tenant's own merchant accounts from its egypay data (the central config outside a
 * tenant). A tenant without settings for a gateway has the gateway unconfigured: it never
 * silently uses the central account, so a webhook signed with the central secret can't settle a
 * tenant's payment. Set fallback when tenants share the central account.
 */
export class TenantCredentials implements CredentialsResolver {
  constructor(
    readonly tenants: TenantResolver | null,
    readonly fallback = false,
  ) {}

  async resolve(ctx: Ctx, owner: Owner, name: string, base: Config): Promise<DriverConfig> {
    if (owner === CENTRAL_OWNER || this.tenants === null) return configDriver(base, name);
    let data: TenantData | null | undefined;
    try {
      data = await this.tenants.tenant(ctx, owner);
    } catch (error) {
      throw errFramework(error instanceof Error ? error.message : String(error), error);
    }
    if (data === undefined) throw errNotFound(`tenant \`${owner}\``);
    let settings: Record<string, unknown> | null = null;
    const driversData = data?.drivers;
    if (isObject(driversData)) {
      const entry = (driversData as Record<string, unknown>)[name];
      if (isObject(entry)) settings = entry as Record<string, unknown>;
    }
    const central = configDriver(base, name);
    if (settings === null) {
      if (this.fallback) return central;
      return new DriverConfig(central.driver).named(name).withMode(base.mode);
    }
    const config = this.fallback ? central : new DriverConfig(central.driver).named(name).withMode(base.mode);
    return mergeTenantSettings(config, settings);
  }
}

/**
 * Merge a tenant's settings for one gateway onto base: "driver" and "mode" are recognised, the
 * keys the driver declares as secrets become credentials, everything else an option.
 */
export function mergeTenantSettings(base: DriverConfig, settings: Record<string, unknown>): DriverConfig {
  const driver = settings.driver;
  if (typeof driver === 'string' && driver !== '') base.driver = driver;
  const keys = driverConfigKeys(base.driver);
  for (const [key, value] of Object.entries(settings)) {
    let text: string;
    if (value === null || value === undefined) continue;
    if (typeof value === 'string') text = value;
    else if (typeof value === 'boolean') text = value ? 'true' : 'false';
    else if (typeof value === 'number' || typeof value === 'bigint') text = String(value);
    else if (value instanceof JsonNumber) text = value.text;
    else throw errConfig(`tenant setting \`${key}\` must be a scalar`);
    if (key === 'driver') continue;
    if (key === 'mode') {
      base.mode = parseMode(text);
    } else if (keys.secrets.includes(key)) {
      base.credential(key, text);
    } else {
      base.option(key, text);
    }
  }
  return base;
}
