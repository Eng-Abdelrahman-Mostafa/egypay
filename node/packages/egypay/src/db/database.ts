/**
 * egypay's database access: a Knex instance (SQLite through better-sqlite3, MySQL through mysql2,
 * PostgreSQL through pg), its transactions tracked across awaits, and the conversions that keep
 * every engine's values the same (bigint amounts, UTC timestamps, booleans).
 */
import type { Knex } from 'knex';
import { EgypayError, asError, errDatabase } from '../gateway/errors.js';
import { currentTransaction, outsideTransaction, transactionStorage, type TransactionFrame } from './context.js';

export type Engine = 'sqlite' | 'mysql' | 'postgres';

/** How many times a transaction runs when the database cancels it (deadlock, lock timeout, busy). */
export const ATTEMPTS = 8;

let retries = 0;

/**
 * How many times, in this process, a transaction ran again because the database cancelled it.
 * The lock-order tests read it.
 */
export function transactionRetries(): number {
  return retries;
}

/** Why the database refused a statement, when it is one egypay treats specially. */
export type Failure = 'deadlock' | 'lock_timeout' | 'lost_connection' | '';

/** The kind of failure an error from a driver is. */
export function failureOf(error: unknown): Failure {
  const e = error as { code?: unknown; errno?: unknown; message?: unknown } | null;
  if (!e || typeof e !== 'object') return '';
  const code = typeof e.code === 'string' ? e.code : '';
  const errno = typeof e.errno === 'number' ? e.errno : 0;
  // PostgreSQL SQLSTATEs.
  if (code === '40P01' || code === '40001') return 'deadlock';
  if (code === '55P03') return 'lock_timeout';
  if (code === '57P01' || code === '57P02' || code === '57P03' || code === '08006' || code === '08003') {
    return 'lost_connection';
  }
  // MySQL.
  if (errno === 1213 || code === 'ER_LOCK_DEADLOCK') return 'deadlock';
  if (errno === 1205 || code === 'ER_LOCK_WAIT_TIMEOUT') return 'lock_timeout';
  if (errno === 2006 || errno === 2013 || code === 'PROTOCOL_CONNECTION_LOST') return 'lost_connection';
  // SQLite.
  if (code.startsWith('SQLITE_BUSY') || code.startsWith('SQLITE_LOCKED')) return 'lock_timeout';
  if (code === 'ECONNRESET' || code === 'EPIPE') return 'lost_connection';
  return '';
}

/** A database error as an egypay `database` error (egypay errors pass through). */
export function wrap(error: unknown): EgypayError {
  if (error instanceof EgypayError) return error;
  const failure = failureOf(error);
  return errDatabase(error, failure !== '');
}

function retryable(error: unknown): boolean {
  if (error instanceof EgypayError) {
    if (error.code !== 'database') return false;
    if (error.retryable) return true;
    return failureOf((error as { cause?: unknown }).cause) === 'deadlock' ||
      failureOf((error as { cause?: unknown }).cause) === 'lock_timeout';
  }
  const failure = failureOf(error);
  return failure === 'deadlock' || failure === 'lock_timeout';
}

function engineOf(knex: Knex): Engine {
  const client = (knex.client as { config?: { client?: unknown }; dialect?: string }).config?.client;
  const name = typeof client === 'string' ? client : String((knex.client as { dialect?: string }).dialect ?? '');
  if (/sqlite/i.test(name)) return 'sqlite';
  if (/mysql|maria/i.test(name)) return 'mysql';
  if (/pg|postgres/i.test(name)) return 'postgres';
  throw new EgypayError({ code: 'config', message: `egypay does not support the database client \`${name}\`` });
}

const sleep = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms));

/** A database egypay stores its tables in. */
export class Database {
  readonly knex: Knex;
  readonly engine: Engine;

  constructor(knex: Knex, engine?: Engine) {
    this.knex = knex;
    this.engine = engine ?? engineOf(knex);
    if (this.engine === 'mysql') {
      const connection = (knex.client as { config?: { connection?: unknown } }).config?.connection;
      const options = (typeof connection === 'object' && connection !== null ? connection : {}) as {
        timezone?: unknown;
        dateStrings?: unknown;
      };
      const zone = options.timezone;
      if (zone !== undefined && zone !== 'local' && options.dateStrings !== true) {
        // egypay stores UTC wall-clock timestamps; a driver that reads them in another zone
        // would shift every time it reads back.
        throw new EgypayError({
          code: 'config',
          message: 'egypay needs mysql2 with `dateStrings: true` (or the default `timezone: "local"`)',
        });
      }
    }
  }

  /** The connection queries run on now: the current transaction on this database, or the pool. */
  connection(): Knex | Knex.Transaction {
    const frame = this.frame();
    return frame ? (frame.trx as Knex.Transaction) : this.knex;
  }

  /** A query on table, joining the current transaction. */
  table(name: string): Knex.QueryBuilder {
    return this.connection()(name);
  }

  /** Whether code runs inside a transaction on this database. */
  inTransaction(): boolean {
    return this.frame() !== undefined;
  }

  private frame(): TransactionFrame | undefined {
    for (let frame = currentTransaction(); frame; frame = frame.parent) {
      if (frame.database === this) return frame;
    }
    return undefined;
  }

  /**
   * Run fn in a transaction; queries made in fn join it. A transaction the database cancels
   * (deadlock, lock timeout, busy) runs again from the start, up to ATTEMPTS times; nested, fn
   * runs once as a savepoint and only the outermost transaction runs again.
   */
  async transaction<T>(fn: () => Promise<T>): Promise<T> {
    const outer = this.frame();
    if (outer) {
      try {
        return await (outer.trx as Knex.Transaction).transaction((trx) =>
          transactionStorage.run(
            { trx, database: this, foreign: outer.foreign, afterCommit: outer.afterCommit, parent: currentTransaction() },
            fn,
          ),
        );
      } catch (error) {
        throw wrap(error);
      }
    }
    for (let attempt = 1; ; attempt++) {
      const hooks: Array<() => Promise<void> | void> = [];
      try {
        const result = await this.knex.transaction((trx) =>
          transactionStorage.run(
            { trx, database: this, foreign: false, afterCommit: hooks, parent: currentTransaction() },
            fn,
          ),
        );
        await runHooks(hooks);
        return result;
      } catch (error) {
        if (attempt < ATTEMPTS && retryable(error)) {
          retries++;
          await sleep(5 * attempt + Math.floor(Math.random() * 7));
          continue;
        }
        throw wrap(error);
      }
    }
  }

  /**
   * Run fn inside the application's transaction trx (a Knex transaction on this database):
   * egypay's queries join it, provider calls are refused inside it, and outbox deliveries wait
   * until it commits (they never happen when it rolls back).
   */
  async withinTransaction<T>(trx: Knex.Transaction, fn: () => Promise<T>): Promise<T> {
    const hooks: Array<() => Promise<void> | void> = [];
    const result = await transactionStorage.run(
      { trx, database: this, foreign: true, afterCommit: hooks, parent: currentTransaction() },
      fn,
    );
    if (hooks.length > 0) {
      const execution = (trx as unknown as { executionPromise?: Promise<unknown> }).executionPromise;
      if (execution) {
        execution.then(
          () => runHooks(hooks),
          () => undefined,
        );
      } else if (trx.isCompleted()) {
        await runHooks(hooks);
      }
    }
    return result;
  }

  /**
   * Run cb after the current transaction on this database commits (now when there is none).
   */
  async afterCommit(cb: () => Promise<void> | void): Promise<void> {
    const frame = this.frame();
    if (!frame) {
      await cb();
      return;
    }
    frame.afterCommit.push(cb);
  }

  /** Insert a row unless a unique index already holds it; the number of rows inserted. */
  async insertOrIgnore(table: string, values: Record<string, unknown>): Promise<number> {
    const query = this.table(table).insert(this.prepare(values)).onConflict().ignore().toSQL();
    const result = await this.connection().raw(query.sql, query.bindings as readonly Knex.Value[] as Knex.Value[]);
    return affected(this.engine, result);
  }

  /** Insert a row; its id. */
  async insertGetId(table: string, values: Record<string, unknown>): Promise<bigint> {
    const prepared = this.prepare(values);
    if (this.engine === 'postgres') {
      const rows = (await this.table(table).insert(prepared).returning('id')) as Array<{ id: unknown }>;
      return toBigInt(rows[0]?.id);
    }
    const ids = (await this.table(table).insert(prepared)) as unknown[];
    return toBigInt(ids[0]);
  }

  /** Update rows matched by query; the number updated. */
  async update(query: Knex.QueryBuilder, values: Record<string, unknown>): Promise<number> {
    return Number(await query.update(this.prepare(values)));
  }

  /** A query locking the rows it reads until the transaction ends (SQLite serializes writers). */
  lockForUpdate(query: Knex.QueryBuilder): Knex.QueryBuilder {
    return this.engine === 'sqlite' ? query : query.forUpdate();
  }

  /** Values as the engine stores them (timestamps as UTC text, booleans as the engine's). */
  prepare(values: Record<string, unknown>): Record<string, unknown> {
    const out: Record<string, unknown> = {};
    for (const [key, value] of Object.entries(values)) {
      if (value === undefined) continue;
      out[key] = this.value(value);
    }
    return out;
  }

  /** One value as the engine stores it. */
  value(value: unknown): unknown {
    if (value instanceof Date) return timestampText(value);
    if (typeof value === 'boolean' && this.engine !== 'postgres') return value ? 1 : 0;
    return value;
  }
}

async function runHooks(hooks: Array<() => Promise<void> | void>): Promise<void> {
  for (const hook of hooks) {
    await outsideTransaction(async () => {
      await hook();
    });
  }
}

function affected(engine: Engine, result: unknown): number {
  if (engine === 'postgres') return Number((result as { rowCount?: number }).rowCount ?? 0);
  if (engine === 'mysql') {
    const first = Array.isArray(result) ? result[0] : result;
    return Number((first as { affectedRows?: number }).affectedRows ?? 0);
  }
  return Number((result as { changes?: number | bigint }).changes ?? 0);
}

const pad = (n: number, width = 2) => String(n).padStart(width, '0');

/** A UTC timestamp as stored: `YYYY-MM-DD HH:MM:SS`. */
export function timestampText(at: Date): string {
  return (
    `${pad(at.getUTCFullYear(), 4)}-${pad(at.getUTCMonth() + 1)}-${pad(at.getUTCDate())} ` +
    `${pad(at.getUTCHours())}:${pad(at.getUTCMinutes())}:${pad(at.getUTCSeconds())}`
  );
}

/** A stored timestamp (text, or a Date a driver parsed as local time) as a UTC Date. */
export function toDate(value: unknown): Date | null {
  if (value === null || value === undefined || value === '') return null;
  if (value instanceof Date) {
    // Drivers parse a zone-less timestamp as local time: read the wall clock back as UTC.
    return new Date(
      Date.UTC(
        value.getFullYear(),
        value.getMonth(),
        value.getDate(),
        value.getHours(),
        value.getMinutes(),
        value.getSeconds(),
        value.getMilliseconds(),
      ),
    );
  }
  const text = String(value).trim();
  const match = /^(\d{4})-(\d{2})-(\d{2})[ T](\d{2}):(\d{2}):(\d{2})(?:\.(\d+))?/.exec(text);
  if (!match) {
    const parsed = new Date(text);
    return Number.isNaN(parsed.getTime()) ? null : parsed;
  }
  const ms = match[7] ? Number(match[7].slice(0, 3).padEnd(3, '0')) : 0;
  return new Date(
    Date.UTC(+match[1]!, +match[2]! - 1, +match[3]!, +match[4]!, +match[5]!, +match[6]!, ms),
  );
}

/** A stored integer (number, bigint or decimal text) as a bigint. */
export function toBigInt(value: unknown): bigint {
  if (typeof value === 'bigint') return value;
  if (typeof value === 'number') return BigInt(Math.trunc(value));
  if (typeof value === 'string' && /^-?\d+$/.test(value.trim())) return BigInt(value.trim());
  if (typeof value === 'boolean') return value ? 1n : 0n;
  return 0n;
}

/** A stored integer as a bigint, or null. */
export function toBigIntOrNull(value: unknown): bigint | null {
  return value === null || value === undefined ? null : toBigInt(value);
}

/** A stored integer as a number. */
export function toNumber(value: unknown): number {
  return Number(toBigInt(value));
}

/** A stored boolean (true/false, 0/1, '0'/'1'). */
export function toBool(value: unknown): boolean {
  if (typeof value === 'boolean') return value;
  if (typeof value === 'bigint') return value !== 0n;
  if (typeof value === 'number') return value !== 0;
  if (typeof value === 'string') return value !== '' && value !== '0' && value.toLowerCase() !== 'false';
  return false;
}

/** A stored string, or null. */
export function toText(value: unknown): string | null {
  if (value === null || value === undefined) return null;
  if (Buffer.isBuffer(value)) return value.toString('utf8');
  return String(value);
}

export { asError };
