/**
 * Test helpers for code that takes payments with egypay: a manager on a migrated database with
 * the fake driver as the default gateway, an event recorder, a controllable clock and helpers to
 * post webhooks and returns through the HTTP routes.
 */
import type { Knex } from 'knex';
import { type CommandResult, runCommand } from '../commands.js';
import { type Config, fromEnv, mapEnv } from '../config.js';
import { Database, toBigInt } from '../db/database.js';
import { type FakeGateway, testSecret } from '../drivers/fake.js';
import type { EgypayEvent, EventDispatcher } from '../events.js';
import { newCheckoutRequest } from '../gateway/checkout.js';
import { type Ctx, background, withClock, withDatabase } from '../gateway/ctx.js';
import { EgypayError } from '../gateway/errors.js';
import type { IncomingRequest } from '../gateway/gateway.js';
import { Egypay, noopLogger } from '../manager.js';
import { allMigrations, migrate as runMigrations } from '../migrations/index.js';
import type { Payments, StartedPayment } from '../payments.js';
import type { HttpResponse } from '../routes.js';
import * as store from '../store/store.js';
import { type Engine, ENGINES, freshDatabase, server } from './testdb.js';

/** A test clock: it stands still until moved. */
export class Clock {
  #now: Date;

  constructor(start: Date) {
    this.#now = new Date(start.getTime());
  }

  /** The clock's time. */
  now(): Date {
    return new Date(this.#now.getTime());
  }

  /** Move the clock on by ms milliseconds. */
  advance(ms: number): void {
    this.#now = new Date(this.#now.getTime() + ms);
  }

  /** Move the clock to at. */
  set(at: Date): void {
    this.#now = new Date(at.getTime());
  }

  /** ctx reading time from the clock. */
  context(ctx: Ctx = background): Ctx {
    return withClock(ctx, () => this.now());
  }
}

/** A clock at start. */
export function newClock(start: Date): Clock {
  return new Clock(start);
}

type EventClass<T> = abstract new (...args: never[]) => T;

/**
 * Records the events egypay dispatches. It is an EventDispatcher; failOn makes it fail events of
 * a class, to test redelivery.
 */
export class Recorder implements EventDispatcher {
  #events: EgypayEvent[] = [];
  readonly #fail = new Map<string, unknown>();

  dispatch(event: EgypayEvent): void {
    const error = this.#fail.get(event.name);
    if (error !== undefined) throw error;
    this.#events.push(event);
  }

  /** Make events of type fail with error (null stops failing them). */
  failOn(type: EventClass<EgypayEvent> | string, error: unknown | null): void {
    const name = typeof type === 'string' ? type : type.name;
    if (error === null) this.#fail.delete(name);
    else this.#fail.set(name, error);
  }

  /** Every recorded event, in order. */
  all(): EgypayEvent[] {
    return [...this.#events];
  }

  /** Forget the recorded events. */
  reset(): void {
    this.#events = [];
  }

  /** The recorded events of type. */
  of<T extends EgypayEvent>(type: EventClass<T>): T[] {
    return this.#events.filter((e): e is T => e instanceof type);
  }

  /** How many events of type were recorded. */
  count<T extends EgypayEvent>(type: EventClass<T>): number {
    return this.of(type).length;
  }
}

/** An empty recorder. */
export function newRecorder(): Recorder {
  return new Recorder();
}

/** Run egypay's migrations on knex. */
export async function migrate(knex: Knex): Promise<void> {
  await runMigrations(knex, allMigrations());
}

/**
 * The test environment: the application at https://shop.test, the fake driver as the default
 * gateway with its test secret, the status route on and the return pages /paid, /failed and
 * /pending.
 */
export function env(): Record<string, string> {
  return {
    APP_URL: 'https://shop.test',
    EGYPAY_DEFAULT: 'fake',
    EGYPAY_FAKE_SECRET: testSecret,
    EGYPAY_STATUS_ROUTE: 'true',
    EGYPAY_RETURN_SUCCESS_URL: '/paid',
    EGYPAY_RETURN_FAILURE_URL: '/failed',
    EGYPAY_RETURN_PENDING_URL: '/pending',
  };
}

/** The test configuration (env()) with extra variables on top. */
export function config(...extra: Array<Record<string, string>>): Config {
  return fromEnv(mapEnv(Object.assign(env(), ...extra)));
}

/** A config function for engines() with extra variables. */
export function configWith(extra: Record<string, string>): () => Config {
  return () => config(extra);
}

/** An egypay manager on a migrated database, with the fake driver as the default gateway, an event recorder and a test clock. */
export class Harness {
  engine: Engine | '' = '';
  fake: FakeGateway;
  #cleanup: Array<() => Promise<void>> = [];

  constructor(
    readonly knex: Knex,
    readonly db: Database,
    public egypay: Egypay,
    readonly events: Recorder,
    readonly clock: Clock,
    public context: Ctx,
  ) {
    this.fake = egypay.fake('fake');
  }

  /** The payment service. */
  payments(): Payments {
    return this.egypay.payments();
  }

  /** Send request (its method, headers and body) to egypay's routes at path with the harness's context. */
  send(method: string, path: string, request?: IncomingRequest | null): Promise<HttpResponse> {
    const headers: Record<string, string> = {};
    if (request) for (const [name, value] of request.headers) headers[name] = value;
    return this.egypay.serve({ method, url: path, headers, body: request ? request.body : undefined }, this.context);
  }

  /** Post a webhook to path. */
  post(path: string, request: IncomingRequest): Promise<HttpResponse> {
    return this.send('POST', path, request);
  }

  /** Request path. */
  get(path: string): Promise<HttpResponse> {
    return this.send('GET', path);
  }

  /** Start a payment of minor EGP piastres on the default gateway. */
  checkout(minor: number | bigint): Promise<StartedPayment> {
    return this.payments().checkout('', newCheckoutRequest({ minor: BigInt(minor), currency: 'EGP' }), this.context);
  }

  /** The harness's context bound to its database. */
  dbContext(): Ctx {
    return withDatabase(this.context, this.db);
  }

  /** How many rows table holds. */
  async count(table: string): Promise<number> {
    const row = await this.db.table(table).count({ n: '*' }).first();
    return Number(toBigInt((row as { n: unknown } | undefined)?.n ?? 0));
  }

  /** Every stored webhook receipt, oldest first. */
  async receipts(): Promise<store.WebhookReceipt[]> {
    const rows = (await this.db.table(store.Receipts).orderBy('id')) as Array<{ id: unknown }>;
    const out: store.WebhookReceipt[] = [];
    for (const row of rows) {
      const receipt = await store.findReceiptId(this.dbContext(), toBigInt(row.id));
      if (receipt !== null) out.push(receipt);
    }
    return out;
  }

  /** Every outbox row, oldest first. */
  async outboxRows(): Promise<store.OutboxEntry[]> {
    const rows = (await this.db.table(store.Transactions).orderBy('id').select('id')) as Array<{ id: unknown }>;
    const out: store.OutboxEntry[] = [];
    for (const row of rows) out.push(...(await store.outboxFor(this.dbContext(), toBigInt(row.id))));
    return out.sort((a, b) => (a.id < b.id ? -1 : a.id > b.id ? 1 : 0));
  }

  /** Run one of egypay's console commands with the harness's context (its clock and database). */
  command(line: string): Promise<CommandResult> {
    return runCommand(this.egypay, line, this.dbContext());
  }

  /** Run fn when the harness is closed. */
  onClose(fn: () => Promise<void>): void {
    this.#cleanup.push(fn);
  }

  /** Release the database. */
  async close(): Promise<void> {
    const cleanup = this.#cleanup;
    this.#cleanup = [];
    for (const fn of cleanup.reverse()) await fn();
  }
}

/** A harness on knex (migrated here) with config (config() when null). */
export async function newHarness(knex: Knex, c: Config | null = null): Promise<Harness> {
  await migrate(knex);
  const clock = newClock(new Date(Date.UTC(2026, 0, 15, 10, 0, 0)));
  const events = newRecorder();
  const db = new Database(knex);
  const e = new Egypay(c ?? config()).setDatabase(db).setEvents(events).setLogger(noopLogger);
  return new Harness(knex, db, e, events, clock, clock.context(background));
}

/**
 * A harness on a fresh database of engine (null when the engine is not configured); close it
 * when done.
 */
export async function fresh(engine: Engine, c: (() => Config) | null = null): Promise<Harness | null> {
  if (server(engine) === undefined) return null;
  const database = await freshDatabase(engine);
  let h: Harness;
  try {
    h = await newHarness(database.knex, c === null ? null : c());
  } catch (error) {
    await database.cleanup();
    throw error;
  }
  h.engine = engine;
  h.onClose(database.cleanup);
  return h;
}

/**
 * Run fn once per configured engine (sqlite always; mysql and postgres when
 * EGYPAY_TEST_MYSQL_URL / EGYPAY_TEST_POSTGRES_URL are set), each on a fresh migrated database.
 * A failure names the engine.
 */
export async function engines(c: (() => Config) | null, fn: (h: Harness) => Promise<void>): Promise<void> {
  for (const engine of ENGINES) {
    const h = await fresh(engine, c);
    if (h === null) continue;
    try {
      await fn(h);
    } catch (error) {
      if (error instanceof Error) error.message = `[${engine}] ${error.message}`;
      throw error;
    } finally {
      await h.close();
    }
  }
}

/** The egypay error code of what promise rejects with ('' when it resolves; `foreign: …` for another error). */
export async function code(promise: Promise<unknown>): Promise<string> {
  try {
    await promise;
    return '';
  } catch (error) {
    return codeOf(error);
  }
}

/** error's egypay error code ('' for null; `foreign: …` for another error). */
export function codeOf(error: unknown): string {
  if (error instanceof EgypayError) return error.code;
  if (error === null || error === undefined) return '';
  return `foreign: ${error instanceof Error ? error.message : String(error)}`;
}

/** What promise rejects with (throws when it resolves). */
export async function rejection(promise: Promise<unknown>): Promise<unknown> {
  try {
    await promise;
  } catch (error) {
    return error;
  }
  throw new Error('expected an error');
}
