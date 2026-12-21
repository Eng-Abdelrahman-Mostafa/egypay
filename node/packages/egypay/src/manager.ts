/**
 * The gateway manager: the configuration, the drivers, the credentials resolver, circuit
 * breakers, the event dispatcher and (optionally) the database egypay's tables live in.
 */
import { Breaker } from './circuit/index.js';
import { type Config, defaultConfig } from './config.js';
import { inTransaction as anyTransaction, outsideTransaction } from './db/context.js';
import type { Database } from './db/database.js';
import { builtInDrivers } from './drivers/index.js';
import { FakeGateway, newFake } from './drivers/fake.js';
import type { EgypayEvent, EventDispatcher } from './events.js';
import { type ExtrasState, newExtras } from './cards.js';
import type { Crypt } from './settings/crypt.js';
import { cryptFromEnv } from './settings/crypt.js';
import type { PayoutGateway } from './payouts.js';
import {
  type AdminGate,
  RoutingState,
  type RulesSourcesHost,
  rulesSources,
} from './routing-state.js';
import type { RulesSource } from './rules-sources.js';
import { type Settings, ownerSettings, settingsProviders } from './egypay-settings.js';
import type { Provider as SettingsProvider } from './settings/credentials.js';
import { type Checkout, type CheckoutRequest, validateCheckoutRequest } from './gateway/checkout.js';
import { type DriverConfig, missingKeys } from './gateway/config.js';
import { type Ctx, background, withDatabase } from './gateway/ctx.js';
import {
  errCircuitOpen,
  errFramework,
  errInvalidRequest,
  errNotConfigured,
  errUnavailable,
  errUnknownDriver,
} from './gateway/errors.js';
import {
  type Capabilities,
  type CardToken,
  type Gateway,
  type IncomingRequest,
  type Inquiry,
  type OperationResult,
  type PaymentRef,
  type RefundRequest,
  type ReturnOutcome,
  type WebhookAck,
  type WebhookEvent,
  verifyWebhook,
} from './gateway/gateway.js';
import { HttpKeyStore, type KeyStore } from './gateway/keys.js';
import { type Money, moneyDecimal, moneyString } from './gateway/money.js';
import { CENTRAL_OWNER, type Owner } from './gateway/scope.js';
import type { Rates, RateSource } from './fx/index.js';
import { newRates } from './fx/index.js';
import { Schedule, newSchedule } from './fees/index.js';
import { ConfigCredentials, type CredentialsResolver, TenantCredentials, type TenantResolver, currentOwner, currentTenant } from './scope.js';
import { storage, storageDatabase } from './storage.js';
import type { JobDispatcher } from './webhook.js';
import { Payments } from './payments.js';
import { type HttpRequest, type HttpResponse, serve } from './routes.js';
import { type Command, commands } from './commands.js';

/** Where egypay writes what it logs. */
export interface Logger {
  debug(message: string, attrs?: Record<string, unknown>): void;
  info(message: string, attrs?: Record<string, unknown>): void;
  warn(message: string, attrs?: Record<string, unknown>): void;
  error(message: string, attrs?: Record<string, unknown>): void;
}

/** A logger that discards everything (the default). */
export const noopLogger: Logger = Object.freeze({
  debug() {},
  info() {},
  warn() {},
  error() {},
});

/**
 * The gateway manager. Build payments with {@link Egypay.payments}.
 */
export class Egypay {
  readonly #config: Config;
  readonly #gateways = new Map<string, Gateway>();
  readonly #fakes = new Map<string, Gateway>();
  #resolver: CredentialsResolver = new ConfigCredentials();
  #keys: KeyStore = new HttpKeyStore();
  #events: EventDispatcher | null = null;
  #conn: Database | null = null;
  #tenants: TenantResolver | null = null;
  #queue: JobDispatcher | null = null;
  #logger: Logger = noopLogger;
  readonly #circuits: Breaker;
  /** @internal The routed checkout's state: fees, rates, rule sources, settings providers. */
  readonly routing: RoutingState;
  /** @internal The application encrypter and the payout drivers. */
  extras: ExtrasState | null = null;

  /** A manager for config with every built-in driver ({@link defaultConfig} when omitted). */
  constructor(config: Config = defaultConfig()) {
    this.#config = config;
    for (const g of builtInDrivers()) this.#gateways.set(g.name(), g);
    this.#circuits = new Breaker(config.routing.circuitThreshold, config.routing.circuitCooldown * 1000);
    this.routing = new RoutingState(config);
  }

  /** The configuration (do not change it after the manager is in use). */
  config(): Config {
    return this.#config;
  }

  /** The per-(owner, gateway) circuit breakers. */
  circuits(): Breaker {
    return this.#circuits;
  }

  /**
   * Run egypay's queries on db (a transaction already running on it is joined: one Database per
   * Knex instance).
   */
  setDatabase(db: Database | null): this {
    this.#conn = db;
    return this;
  }

  /** The database set with setDatabase (null when none). */
  database(): Database | null {
    return this.#conn;
  }

  /** Where egypay's events are dispatched (null: nowhere). */
  setEvents(events: EventDispatcher | null): this {
    this.#events = events;
    return this;
  }

  /**
   * Enable tenants: URLs carry the tenant, and (unless resolveCredentialsWith chose otherwise)
   * each tenant's credentials come from its egypay data (no fallback to the central account).
   */
  setTenancy(tenants: TenantResolver | null): this {
    this.#tenants = tenants;
    if (this.#resolver instanceof ConfigCredentials && tenants !== null) {
      this.#resolver = new TenantCredentials(tenants);
    }
    return this;
  }

  /** The tenant resolver (null without tenancy). */
  tenancy(): TenantResolver | null {
    return this.#tenants;
  }

  /** How queued webhook processing is dispatched; without one it runs during the request. */
  setQueue(queue: JobDispatcher | null): this {
    this.#queue = queue;
    return this;
  }

  /** @internal The queue (null when none). */
  queue(): JobDispatcher | null {
    return this.#queue;
  }

  /** The logger (a no-op logger when unset). */
  setLogger(logger: Logger | null): this {
    this.#logger = logger ?? noopLogger;
    return this;
  }

  /** @internal */
  log(): Logger {
    return this.#logger;
  }

  /** Where drivers that verify with fetched public keys read them. */
  setKeyStore(keys: KeyStore): this {
    this.#keys = keys;
    return this;
  }

  /** How each owner's gateway configs are resolved. */
  resolveCredentialsWith(resolver: CredentialsResolver): this {
    this.#resolver = resolver;
    return this;
  }

  /** Add (or replace) a driver under its own name. */
  extend(g: Gateway): this {
    return this.extendAs(g.name(), g);
  }

  /** Add (or replace) a driver under name. */
  extendAs(name: string, g: Gateway): this {
    this.#gateways.set(name, g);
    return this;
  }

  /**
   * Make the gateway named name use a fresh fake driver (whatever driver its config names) and
   * return it, so a test can script the provider.
   */
  fake(name: string): FakeGateway {
    const g = newFake();
    this.#fakes.set(name, g);
    return g;
  }

  /** Whether a driver is named name. */
  has(name: string): boolean {
    return this.#gateways.has(name);
  }

  /** The drivers' names, sorted. */
  names(): string[] {
    return [...this.#gateways.keys()].sort((a, b) => (a < b ? -1 : a > b ? 1 : 0));
  }

  /** The driver named name. */
  gateway(name: string): Gateway {
    const g = this.#gateways.get(name);
    if (g === undefined) throw errUnknownDriver(name);
    return g;
  }

  /** ctx bound to egypay's database (as it is when no database was set). */
  bind(ctx: Ctx = background): Ctx {
    if (this.#conn === null) return ctx;
    return withDatabase(ctx, this.#conn);
  }

  /** Send an event to the dispatcher (nothing without one), outside any transaction. */
  async dispatch(event: EgypayEvent, ctx: Ctx = background): Promise<void> {
    const events = this.#events;
    if (events === null) return;
    await outsideTransaction(async () => {
      await events.dispatch(event, ctx);
    });
  }

  /** @internal Send an event, logging a listener's error. */
  async dispatchLogged(ctx: Ctx, event: EgypayEvent): Promise<void> {
    try {
      await this.dispatch(event, ctx);
    } catch (error) {
      this.#logger.error('an egypay event listener failed', { error: String(error) });
    }
  }

  /** The payment service on the current owner's records. */
  payments(): Payments {
    return new Payments(this);
  }

  /** Gateway name of the owner ctx stands for. */
  driver(name: string, ctx: Ctx = background): Promise<Driver> {
    return this.driverFor(currentOwner(ctx), name, ctx);
  }

  /** Gateway name with owner's credentials. */
  async driverFor(owner: Owner, name: string, ctx: Ctx = background): Promise<Driver> {
    // Bound to egypay's database, so a resolver reading a settings table finds its connection.
    const config = await this.#resolver.resolve(this.bind(ctx), owner, name, this.#config);
    if (config.name === '') config.name = name;
    if (config.driver === '') config.driver = config.name;
    let g = this.#fakes.get(name);
    if (g === undefined) {
      g = this.#gateways.get(config.driver) ?? this.#gateways.get(name);
      if (g === undefined) throw errUnknownDriver(config.driver);
    }
    return new Driver(g, config, owner, this.#circuits, this.#keys);
  }

  /**
   * The gateway a call without one uses: the tenant's own default (its egypay data's "default")
   * inside a tenant, else the configured default.
   */
  async defaultDriverName(ctx: Ctx = background): Promise<string> {
    const tenant = currentTenant(ctx);
    if (tenant !== undefined && this.#tenants !== null) {
      try {
        const data = await this.#tenants.tenant(ctx, tenant);
        const name = data?.default;
        if (typeof name === 'string' && name !== '') return name;
      } catch {
        // the configured default
      }
    }
    return this.#config.default;
  }

  /** A driver for an explicit config (no owner, no circuit). */
  driverWith(config: DriverConfig): Driver {
    return new Driver(this.gateway(config.driver), config, CENTRAL_OWNER, null, this.#keys);
  }

  // Routes and commands (routes.ts, commands.ts).

  /** Serve one request to egypay's routes (paths under /{prefix}/). */
  serve(request: HttpRequest, ctx: Ctx = background): Promise<HttpResponse> {
    return serve(this, request, this.bind(ctx));
  }

  /** egypay's console commands. */
  commands(): Command[] {
    return commands(this);
  }

  // Storage (storage.ts).

  /** The database owner's rows live in under the configured storage (null: the caller's ctx decides). */
  storageDatabase(owner: Owner, ctx: Ctx = background): Database | null {
    return storageDatabase(this, ctx, owner);
  }

  /** @internal ctx bound to the database owner's rows live in. */
  storage(ctx: Ctx, owner: Owner): Ctx {
    return storage(this, ctx, owner);
  }

  // Routing state (routing-state.ts).

  /** The fee schedule (gateway costs, commissions, customer surcharges). */
  fees(): Schedule {
    return this.routing.fees;
  }

  /** Replace the fee schedule. */
  setFees(schedule: Schedule | null): this {
    this.routing.fees = schedule ?? newSchedule();
    return this;
  }

  /** The exchange-rate source (static rates from EGYPAY_FX_RATES unless replaced). */
  rates(): Rates {
    return this.routing.rates;
  }

  /** Replace the exchange-rate source. */
  setRates(source: RateSource | null): this {
    this.routing.rates = newRates(source);
    return this;
  }

  /** Replace where routing rules come from, in order. */
  setRulesSources(...sources: RulesSource[]): this {
    this.routing.sources = [...sources];
    this.routing.explicit = true;
    return this;
  }

  /** Where routing rules come from. */
  rulesSources(): RulesSource[] {
    return rulesSources(this as RulesSourcesHost);
  }

  /** Install the gate of the routing admin routes (without one they answer 403). */
  setRoutingAdminGate(gate: AdminGate | null): this {
    this.routing.gate = gate;
    return this;
  }

  /** @internal */
  routingAdminGate(): AdminGate | null {
    return this.routing.gate;
  }

  /** @internal Apply owner's egypay settings (per-gateway availability options) to a driver. */
  async withOwnerSettings(ctx: Ctx, owner: Owner, driver: Driver): Promise<Driver> {
    const s = await this.ownerSettings(owner, ctx);
    if (s === null) return driver;
    const config = driver.config().clone();
    s.apply(config);
    return driver.withConfig(config);
  }

  // Settings (egypay-settings.ts).

  /** Where per-owner settings come from, in order: a later provider wins over an earlier one. */
  setSettingsProviders(...providers: SettingsProvider[]): this {
    this.routing.settings = [...providers];
    return this;
  }

  /** The registered settings providers (with tenancy and none registered: each tenant's data). */
  settingsProviders(): SettingsProvider[] {
    return settingsProviders(this);
  }

  /** Owner's egypay settings, null when no settings provider is registered. */
  ownerSettings(owner: Owner, ctx: Ctx = background): Promise<Settings | null> {
    return ownerSettings(this, ctx, owner);
  }

  // Extras (cards.ts, payouts.ts).

  /** @internal The extras state, created on first use. */
  extrasState(): ExtrasState {
    if (this.extras === null) this.extras = newExtras();
    return this.extras;
  }

  /** The encrypter of saved card tokens and payout destinations (null: APP_KEY from the environment). */
  setEncrypter(crypt: Crypt | null): this {
    this.extrasState().crypt = crypt;
    return this;
  }

  /** The application encrypter: the one set with setEncrypter, else APP_KEY from the environment. */
  encrypter(): Crypt {
    return this.extrasState().crypt ?? cryptFromEnv();
  }

  /** Add (or replace) a payout driver under its name. */
  extendPayouts(g: PayoutGateway): this {
    this.extrasState().payouts.set(g.name(), g);
    return this;
  }

  /** The payout driver named driver. */
  payoutGateway(driver: string): PayoutGateway {
    const g = this.extrasState().payouts.get(driver);
    if (g === undefined) throw errUnknownDriver(driver);
    return g;
  }
}

/** A manager for config. */
export function newEgypay(config: Config = defaultConfig()): Egypay {
  return new Egypay(config);
}

/**
 * A gateway with one owner's resolved config. Every provider call goes through it: it refuses
 * to call a provider inside a database transaction and keeps the circuit breaker.
 */
export class Driver {
  constructor(
    readonly gatewayImpl: Gateway,
    readonly driverConfig: DriverConfig,
    readonly owner: Owner,
    readonly breaker: Breaker | null,
    readonly keys: KeyStore,
  ) {}

  /** The same driver with another config. */
  withConfig(config: DriverConfig): Driver {
    return new Driver(this.gatewayImpl, config, this.owner, this.breaker, this.keys);
  }

  /** The gateway's name. */
  name(): string {
    return this.driverConfig.name;
  }

  /** The resolved config. */
  config(): DriverConfig {
    return this.driverConfig;
  }

  /** The driver implementation. */
  gateway(): Gateway {
    return this.gatewayImpl;
  }

  /** The driver's capabilities. */
  capabilities(): Capabilities {
    return this.gatewayImpl.capabilities();
  }

  /** Whether the gateway's circuit lets calls through. */
  async circuitClosed(ctx: Ctx = background): Promise<boolean> {
    return this.breaker === null || (await this.breaker.isClosed(ctx, this.owner, this.driverConfig.name));
  }

  async #record(ctx: Ctx, error: unknown): Promise<void> {
    if (this.breaker !== null) await this.breaker.record(ctx, this.owner, this.driverConfig.name, error);
  }

  /**
   * Refuse provider calls inside a database transaction: a slow provider would hold the
   * transaction's locks, and a rolled back transaction would forget what the provider did.
   */
  #outside(): void {
    if (anyTransaction()) {
      throw errFramework(`egypay refused to call provider \`${this.driverConfig.name}\` inside a database transaction`);
    }
  }

  /** @internal Refuse a provider call made inside a database transaction (payouts). */
  outside(): void {
    this.#outside();
  }

  async #recorded<T>(ctx: Ctx, call: () => Promise<T>): Promise<T> {
    let result: T;
    try {
      result = await call();
    } catch (error) {
      await this.#record(ctx, error);
      throw error;
    }
    await this.#record(ctx, null);
    return result;
  }

  /** Start a payment with the provider. */
  async checkout(request: CheckoutRequest, ctx: Ctx = background): Promise<Checkout> {
    validateCheckoutRequest(request);
    this.#outside();
    if (!(await this.circuitClosed(ctx))) throw errCircuitOpen(this.driverConfig.name);
    return this.#recorded(ctx, () => this.gatewayImpl.checkout(ctx, this.driverConfig, request));
  }

  /** Charge a saved card. */
  async chargeSaved(request: CheckoutRequest, card: CardToken, ctx: Ctx = background): Promise<Checkout> {
    validateCheckoutRequest(request);
    this.#outside();
    if (!(await this.circuitClosed(ctx))) throw errCircuitOpen(this.driverConfig.name);
    return this.#recorded(ctx, () => this.gatewayImpl.chargeSaved(ctx, this.driverConfig, request, card));
  }

  /** Ask the provider to complete a payment that needs it. */
  async complete(payment: PaymentRef, ctx: Ctx = background): Promise<Inquiry> {
    this.#outside();
    return this.gatewayImpl.complete(ctx, this.driverConfig, payment);
  }

  /** Ask the provider for a payment's state. */
  async inquire(payment: PaymentRef, ctx: Ctx = background): Promise<Inquiry> {
    this.#outside();
    return this.#recorded(ctx, () => this.gatewayImpl.inquire(ctx, this.driverConfig, payment));
  }

  /** Refund (part of) a payment. */
  async refund(payment: PaymentRef, request: RefundRequest, ctx: Ctx = background): Promise<OperationResult> {
    if (request.amount.minor <= 0n || request.amount.currency !== payment.amount.currency) {
      throw errInvalidRequest(`cannot refund ${moneyString(request.amount)} of a ${moneyString(payment.amount)} payment`);
    }
    this.#outside();
    return this.gatewayImpl.refund(ctx, this.driverConfig, payment, request);
  }

  /** Void a payment. */
  async void(payment: PaymentRef, ctx: Ctx = background): Promise<OperationResult> {
    this.#outside();
    return this.gatewayImpl.void(ctx, this.driverConfig, payment);
  }

  /** Capture an authorized payment. */
  async capture(payment: PaymentRef, amount: Money, ctx: Ctx = background): Promise<OperationResult> {
    this.#outside();
    return this.gatewayImpl.capture(ctx, this.driverConfig, payment, amount);
  }

  /** Cancel an open payment. */
  async cancel(payment: PaymentRef, ctx: Ctx = background): Promise<OperationResult> {
    this.#outside();
    return this.gatewayImpl.cancel(ctx, this.driverConfig, payment);
  }

  /** Verify a webhook's signature and parse it. */
  verifyWebhook(request: IncomingRequest, ctx: Ctx = background): Promise<WebhookEvent> {
    return verifyWebhook(ctx, this.gatewayImpl, this.driverConfig, request, this.keys);
  }

  /** Whether the request looks like this provider's webhook. */
  claimsWebhook(request: IncomingRequest): boolean {
    return this.gatewayImpl.claimsWebhook(request);
  }

  /**
   * The replay window in seconds: the gateway's webhook_tolerance option, else global when set,
   * else the driver's own.
   */
  webhookTolerance(global: number): number {
    const v = this.driverConfig.get('webhook_tolerance');
    if (v !== undefined && /^\d+$/.test(v)) return Number(v);
    if (global > 0) return global;
    return Number(this.gatewayImpl.webhookTolerance());
  }

  /** Verify a return redirect. */
  verifyReturn(request: IncomingRequest, ctx: Ctx = background): Promise<ReturnOutcome> {
    return this.gatewayImpl.verifyReturn(ctx, this.driverConfig, request);
  }

  /** What the provider expects back from a webhook. */
  webhookAck(): WebhookAck {
    return this.gatewayImpl.webhookAck();
  }
}

/**
 * Check that a gateway may take a checkout: enabled, configured, offering the methods, taking the
 * currency, within its limits.
 */
export function availability(d: Driver, amount: Money, methods: string[], checkLimits: boolean): void {
  const config = d.config();
  const unavailable = (reason: string) => errUnavailable(config.name, reason);
  if (!config.isEnabled()) throw unavailable('disabled');
  const missing = missingKeys(d.gateway().configKeys(), config);
  if (missing.length > 0) throw errNotConfigured(config.name, missing.join(', '));
  const caps = d.capabilities();
  const allowed = config.methods() ?? [];
  for (const method of methods) {
    if (method === 'other') continue;
    if (caps.methods.length > 0 && !caps.methods.includes(method)) throw unavailable('does not offer ' + method);
    if (allowed.length > 0 && !allowed.includes(method)) throw unavailable(method + ' is not enabled');
  }
  const code = amount.currency;
  const currencies = config.currencies() ?? [];
  if (currencies.length > 0 && !currencies.includes(code)) throw unavailable('does not take ' + code);
  if (caps.currencies.currencies !== null && !caps.currencies.currencies.includes(code)) throw unavailable('does not take ' + code);
  const providerMin = caps.currencies.minimums[code];
  if (providerMin !== undefined && amount.minor < providerMin) {
    throw unavailable("below the provider's minimum of " + moneyDecimal({ minor: providerMin, currency: amount.currency }));
  }
  if (!checkLimits) return;
  const min = config.minMinor();
  if (min !== undefined && amount.minor < min) {
    throw unavailable('below the minimum of ' + moneyDecimal({ minor: min, currency: amount.currency }));
  }
  const max = config.maxMinor();
  if (max !== undefined && amount.minor > max) {
    throw unavailable('above the maximum of ' + moneyDecimal({ minor: max, currency: amount.currency }));
  }
}
