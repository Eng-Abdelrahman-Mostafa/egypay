/** egypay's configuration: {@link defaultConfig} holds the defaults and {@link fromEnv} reads the environment. */
import { driverConfigKeys, driverNames } from './drivers/index.js';
import { type Settings as FxSettings, defaultSettings as fxDefaultSettings } from './fx/index.js';
import { DriverConfig, type Mode, type Storage, commonOptions, list, parseMode, parseStorage } from './gateway/config.js';
import { readRoutingEnv } from './routing-state.js';
import type { RuleSet } from './routing/rules.js';

/** Reads an environment variable: undefined when unset (or empty). */
export type Env = (key: string) => string | undefined;

/** How webhooks are processed. */
export interface WebhookConfig {
  /** Process verified webhooks on the queue instead of during the request. */
  queue: boolean;
  /** The queue webhook jobs run on. */
  queueName: string;
  /** The replay window in seconds for signed timestamps (0: each driver's own). */
  tolerance: number;
}

/** Where the return route sends the payer. */
export interface ReturnConfig {
  successUrl: string;
  failureUrl: string;
  pendingUrl: string;
}

/** The routed checkout's settings that the core reads. */
export interface RoutingConfig {
  /** The routed checkout's gateway order (primary first). */
  route: string[];
  /** How many outages in a row open a gateway's circuit. */
  circuitThreshold: number;
  /** How long (seconds) an open circuit stays open. */
  circuitCooldown: number;
  /** The central routing rules from the configuration; null without any. */
  rules: RuleSet | null;
  /** Why the configured rules couldn't be read: routing fails closed until it is fixed. */
  rulesError: string;
  /** Read rules from the payment_routing_rules table too (EGYPAY_ROUTING_RULES_TABLE). */
  rulesTable: boolean;
  /** Register the routing admin routes (EGYPAY_ROUTING_ADMIN_ROUTES). */
  adminRoutes: boolean;
  /** The FX rounding, markup and quote lifetime. */
  fx: FxSettings;
  /** Static exchange rates (EGYPAY_FX_RATES). */
  rates: string;
}

/** egypay's configuration. */
export interface Config {
  /** The gateway used when a call names none. */
  default: string;
  /** The default mode of every gateway. */
  mode: Mode;
  /** Where the routes are mounted (without slashes). */
  prefix: string;
  /** Mount the webhook, callback and return routes. */
  routes: boolean;
  /** Mount GET /{prefix}/transactions/{reference}. */
  statusRoute: boolean;
  /** The base of the webhook and return URLs sent to providers. */
  appUrl: string;
  webhook: WebhookConfig;
  returns: ReturnConfig;
  /** The provider call timeout in seconds. */
  httpTimeout: number;
  /** How many minutes a payment stays open before reconciliation inquires it. */
  reconcileAfter: number;
  /** How old (days) a payment reconciliation still inquires. */
  reconcileMaxAgeDays: number;
  /** Where the tables live (central or scoped). */
  storage: Storage;
  routing: RoutingConfig;
  /** The gateways the single callback URL tries (empty: every configured one). */
  callbackGateways: string[];
  /** The gateways' configs by name. */
  drivers: Map<string, DriverConfig>;
}

/** The configuration without any environment. */
export function defaultConfig(): Config {
  return {
    default: 'paymob',
    mode: 'sandbox',
    prefix: 'egypay',
    routes: true,
    statusRoute: false,
    appUrl: 'http://localhost',
    webhook: { queue: false, queueName: 'default', tolerance: 0 },
    returns: { successUrl: '/', failureUrl: '/', pendingUrl: '/' },
    httpTimeout: 30,
    reconcileAfter: 15,
    reconcileMaxAgeDays: 14,
    storage: 'central',
    routing: {
      route: [],
      circuitThreshold: 5,
      circuitCooldown: 60,
      rules: null,
      rulesError: '',
      rulesTable: false,
      adminRoutes: false,
      fx: fxDefaultSettings(),
      rates: '',
    },
    callbackGateways: [],
    drivers: new Map(),
  };
}

/** The process environment (unset and empty variables are absent). */
export const osEnv: Env = (key) => {
  const v = process.env[key];
  return v === undefined || v === '' ? undefined : v;
};

/** Variables from a map (for tests and embedding). */
export function mapEnv(vars: Record<string, string> | Map<string, string>): Env {
  const get = vars instanceof Map ? (k: string) => vars.get(k) : (k: string) => (Object.prototype.hasOwnProperty.call(vars, k) ? vars[k] : undefined);
  return (key) => {
    const v = get(key);
    return v === undefined || v === '' ? undefined : v;
  };
}

function envBool(env: Env, key: string): boolean | undefined {
  const v = env(key);
  if (v === undefined) return undefined;
  switch (v.trim().toLowerCase()) {
    case '1':
    case 'true':
    case 'yes':
    case 'on':
      return true;
    case '0':
    case 'false':
    case 'no':
    case 'off':
      return false;
  }
  return undefined;
}

function envUint(env: Env, key: string): number | undefined {
  const v = env(key);
  if (v === undefined) return undefined;
  const t = v.trim();
  if (!/^\d+$/.test(t)) return undefined;
  return Number(t);
}

/**
 * The configuration read from env. Every built-in driver plus those EGYPAY_DRIVERS lists gets a
 * config read from EGYPAY_<NAME>_<KEY>.
 */
export function fromEnv(env: Env = osEnv): Config {
  const c = defaultConfig();
  let v: string | undefined;
  let b: boolean | undefined;
  let n: number | undefined;
  if ((v = env('EGYPAY_DEFAULT')) !== undefined) c.default = v.trim();
  if ((v = env('EGYPAY_MODE')) !== undefined) {
    try {
      c.mode = parseMode(v);
    } catch {
      // an unknown mode keeps the default
    }
  }
  if ((v = env('EGYPAY_PREFIX')) !== undefined) c.prefix = v.replace(/^\/+|\/+$/g, '');
  if ((b = envBool(env, 'EGYPAY_ROUTES')) !== undefined) c.routes = b;
  if ((b = envBool(env, 'EGYPAY_STATUS_ROUTE')) !== undefined) c.statusRoute = b;
  if ((v = env('APP_URL')) !== undefined) c.appUrl = v.replace(/\/+$/, '');
  if ((b = envBool(env, 'EGYPAY_WEBHOOK_QUEUE')) !== undefined) c.webhook.queue = b;
  if ((v = env('EGYPAY_WEBHOOK_QUEUE_NAME')) !== undefined) c.webhook.queueName = v;
  if ((n = envUint(env, 'EGYPAY_WEBHOOK_TOLERANCE')) !== undefined) c.webhook.tolerance = n;
  if ((v = env('EGYPAY_RETURN_SUCCESS_URL')) !== undefined) c.returns.successUrl = v;
  if ((v = env('EGYPAY_RETURN_FAILURE_URL')) !== undefined) c.returns.failureUrl = v;
  if ((v = env('EGYPAY_RETURN_PENDING_URL')) !== undefined) c.returns.pendingUrl = v;
  if ((n = envUint(env, 'EGYPAY_HTTP_TIMEOUT')) !== undefined) c.httpTimeout = n;
  if ((v = env('EGYPAY_STORAGE')) !== undefined) {
    const storage = parseStorage(v);
    if (storage !== undefined) c.storage = storage;
  }
  if ((v = env('EGYPAY_ROUTE')) !== undefined) c.routing.route = list(v);
  if ((n = envUint(env, 'EGYPAY_CIRCUIT_THRESHOLD')) !== undefined) c.routing.circuitThreshold = n % 2 ** 32;
  if ((n = envUint(env, 'EGYPAY_CIRCUIT_COOLDOWN')) !== undefined) c.routing.circuitCooldown = n;
  readRoutingEnv(env, c.routing);
  if ((v = env('EGYPAY_CALLBACK_GATEWAYS')) !== undefined) c.callbackGateways = list(v);
  if ((n = envUint(env, 'EGYPAY_RECONCILE_AFTER')) !== undefined) c.reconcileAfter = n;
  if ((n = envUint(env, 'EGYPAY_RECONCILE_MAX_AGE_DAYS')) !== undefined) c.reconcileMaxAgeDays = n;
  const names = [...driverNames];
  if ((v = env('EGYPAY_DRIVERS')) !== undefined) names.push(...list(v));
  for (const name of names) {
    const d = new DriverConfig(name).withMode(c.mode);
    d.readEnv(env, [], []);
    const keys = driverConfigKeys(d.driver);
    d.readEnv(env, keys.secrets, keys.options);
    d.readEnv(env, [], commonOptions);
    c.drivers.set(name, d);
  }
  return c;
}

/** A copy of the configuration (driver configs included). */
export function cloneConfig(c: Config): Config {
  const drivers = new Map<string, DriverConfig>();
  for (const [name, d] of c.drivers) drivers.set(name, d.clone());
  return {
    ...c,
    webhook: { ...c.webhook },
    returns: { ...c.returns },
    routing: { ...c.routing, route: [...c.routing.route], fx: { ...c.routing.fx } },
    callbackGateways: [...c.callbackGateways],
    drivers,
  };
}

/** Add or replace a gateway's config. */
export function withDriver(c: Config, d: DriverConfig): Config {
  c.drivers.set(d.name, d);
  return c;
}

/** The config of gateway name, or a bare config using the driver of the same name. */
export function configDriver(c: Config, name: string): DriverConfig {
  const d = c.drivers.get(name);
  if (d !== undefined) return d.clone();
  return new DriverConfig(name).withMode(c.mode);
}

/** The configured gateways' names, sorted. */
export function configDriverNames(c: Config): string[] {
  return [...c.drivers.keys()].sort((a, b) => (a < b ? -1 : a > b ? 1 : 0));
}
