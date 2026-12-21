/** The module's options, injection tokens and option helpers. */
import type { ExecutionContext, InjectionToken, ModuleMetadata, OptionalFactoryDependency } from '@nestjs/common';
import type { Knex } from 'knex';
import {
  type AdminRequest,
  type Config,
  type CredentialsResolver,
  type Ctx,
  type Egypay,
  type EgypayEvent,
  type Env,
  type EventDispatcher,
  type JobDispatcher,
  type Logger,
  type TenantResolver,
  fromEnv,
  osEnv,
} from '@eng-abdelrahman-mostafa/egypay';

/** The token of the resolved {@link EgypayModuleOptions}. */
export const EGYPAY_OPTIONS = Symbol.for('egypay-nestjs.options');

/** The token of the Knex instance egypay runs on (null without a database). */
export const EGYPAY_KNEX = Symbol.for('egypay-nestjs.knex');

/** The token of the {@link Egypay} manager (the Egypay class is a token too). */
export const EGYPAY = Symbol.for('egypay-nestjs.egypay');

/** The token of the static options the module was declared with. */
export const EGYPAY_MODULE_SETTINGS = Symbol.for('egypay-nestjs.settings');

/**
 * Admits a request to the routing admin routes: the actor's name (true stands for `admin`), or
 * false/null/undefined to refuse it with 403. context is Nest's execution context (the request,
 * its user, the handler).
 */
export type AdminPermission = (
  request: AdminRequest,
  context: ExecutionContext,
) => string | boolean | null | undefined | Promise<string | boolean | null | undefined>;

/** Resolves the tenant a request runs as (null/undefined/'' for the central application). */
export type TenantOfRequest = (request: unknown) => string | null | undefined | Promise<string | null | undefined>;

/** How egypay is set up in a Nest application. */
export interface EgypayModuleOptions {
  /** The configuration (default: the EGYPAY_* variables of env). */
  config?: Config;
  /** Where the configuration is read from when config is not given (default: process.env). */
  env?: Env;
  /** The application's database: a Knex instance or a function returning one. */
  knex?: Knex | (() => Knex | Promise<Knex>);
  /** Run egypay's migrations on knex when the module starts (default false). */
  migrate?: boolean;
  /** Enables tenants (see Egypay.setTenancy). */
  tenancy?: TenantResolver;
  /** The tenant a request runs as, for EgypayService.context(request). */
  tenantOf?: TenantOfRequest;
  /** How each owner's gateway configs are resolved (default: the configuration, or each tenant's data). */
  credentials?: CredentialsResolver;
  /** Receives egypay's events (a dispatcher or a function), before they are re-emitted. */
  events?: EventDispatcher | ((event: EgypayEvent, ctx: Ctx) => void | Promise<void>);
  /**
   * Re-emit every event through @nestjs/event-emitter as `egypay.<EventName>` when its
   * EventEmitter2 is available (default true).
   */
  eventEmitter?: boolean;
  /** How queued webhook processing is dispatched. */
  queue?: JobDispatcher;
  /** Where egypay logs (default: Nest's Logger with the context `Egypay`; false: nowhere). */
  logger?: Logger | false;
  /** Admits requests to the routing admin routes; without it they answer 403. */
  adminPermission?: AdminPermission;
  /** Adjusts the manager once it is built (extra drivers, fees, rules sources…). */
  configure?: (e: Egypay) => void | Promise<void>;
}

/** What is fixed when the module is declared (it decides the routes). */
export interface EgypayModuleSettings {
  /** Register the module globally (default false). */
  global?: boolean;
  /**
   * Mount egypay's controllers (default true; with forRoot, also the configuration's `routes`).
   * Each route still answers 404 while the configuration's `routes` is false.
   */
  routes?: boolean;
  /**
   * The path the controllers are mounted at. forRoot sets the configuration's prefix to it
   * (default: the configuration's); forRootAsync needs it when it is not `egypay`, and it must
   * equal the resolved configuration's prefix.
   */
  prefix?: string;
}

/** Options for {@link EgypayModule.forRoot}. */
export type EgypayRootOptions = EgypayModuleOptions & EgypayModuleSettings;

/** Options for {@link EgypayModule.forRootAsync}. */
export interface EgypayAsyncOptions extends EgypayModuleSettings, Pick<ModuleMetadata, 'imports'> {
  /** Builds the options from the injected providers. */
  useFactory: (...args: any[]) => EgypayModuleOptions | Promise<EgypayModuleOptions>;
  /** The providers useFactory takes. */
  inject?: Array<InjectionToken | OptionalFactoryDependency>;
}

/** The prefix without surrounding slashes. */
export function trimPrefix(prefix: string): string {
  return prefix.replace(/^\/+|\/+$/g, '');
}

/** The configuration options stand for. */
export function resolveConfig(options: EgypayModuleOptions): Config {
  return options.config ?? fromEnv(options.env ?? osEnv);
}
