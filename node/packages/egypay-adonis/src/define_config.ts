/** The `config/egypay.ts` file: {@link defineConfig} and what it resolves to. */
import type { HttpContext } from '@adonisjs/core/http';
import type { ApplicationService } from '@adonisjs/core/types';
import type { MiddlewareFn, ParsedNamedMiddleware } from '@adonisjs/core/types/http';
import type { Knex } from 'knex';
import {
  type AdminRequest,
  type Config,
  type CredentialsResolver,
  type Egypay,
  type Env,
  type JobDispatcher,
  type TenantResolver,
  fromEnv,
  osEnv,
} from '@eng-abdelrahman-mostafa/egypay';

/**
 * Where egypay's tables live: a Lucid connection (the default connection when the name is
 * omitted), a Knex instance or config of its own, or none.
 */
export type DatabaseOption = { connection?: string } | { knex: Knex | Knex.Config } | false;

/** Admits a routing admin request: the actor's name, or null/false to answer 403. */
export type AdminAuthorizer = (
  ctx: HttpContext,
  request: AdminRequest,
) => string | null | false | undefined | Promise<string | null | false | undefined>;

/** How egypay's routes are mounted. */
export interface RouteOptions {
  /** Middleware run before the webhook, callback, return and status routes. */
  middleware?: Array<MiddlewareFn | ParsedNamedMiddleware>;
  /**
   * The routing admin routes (mounted when EGYPAY_ROUTING_ADMIN_ROUTES is on). Without authorize
   * every admin request answers 403.
   */
  admin?: {
    authorize?: AdminAuthorizer;
    /** Middleware run before authorize (an auth guard, for example). */
    middleware?: Array<MiddlewareFn | ParsedNamedMiddleware>;
  };
}

/** What `config/egypay.ts` holds. */
export interface EgypayConfig {
  /** egypay's configuration (default: the EGYPAY_* environment variables). */
  config?: Config | ((env: Env) => Config);
  /** Where egypay's tables live (default: Lucid's default connection when Lucid is installed). */
  database?: DatabaseOption;
  /** Forward egypay's events to the application's emitter (default true). */
  events?: boolean;
  /** Write egypay's logs to the application's logger (default true). */
  logger?: boolean;
  /** Enables tenants (see Egypay.setTenancy). */
  tenancy?: TenantResolver;
  /** The tenant an HTTP request runs as, for {@link egypayContext} (undefined: central). */
  currentTenant?: (ctx: HttpContext) => string | null | undefined | Promise<string | null | undefined>;
  /** How each owner's gateway configs are resolved. */
  credentials?: CredentialsResolver;
  /** How queued webhook processing is dispatched. */
  queue?: JobDispatcher;
  /** Mount egypay's routes from the provider (default {}); false to mount them with registerEgypayRoutes. */
  routes?: RouteOptions | false;
  /** Adjusts the manager once it is built (extra drivers, fees, settings providers…). */
  configure?: (egypay: Egypay, app: ApplicationService) => void | Promise<void>;
}

/** Define the egypay configuration. */
export function defineConfig(config: EgypayConfig): EgypayConfig {
  return config;
}

/** The egypay configuration a `config/egypay.ts` stands for. */
export function resolveConfig(settings: EgypayConfig, env: Env = osEnv): Config {
  const c = settings.config;
  if (c === undefined) return fromEnv(env);
  return typeof c === 'function' ? c(env) : c;
}

interface Resolved {
  settings: EgypayConfig;
  config: Config;
}

let resolved: Resolved | null = null;

/** @internal Remember the application's configuration (the provider's register step). */
export function setResolved(settings: EgypayConfig, config: Config): void {
  resolved = { settings, config };
}

/** @internal The application's configuration (null before the provider registered). */
export function current(): Resolved | null {
  return resolved;
}
