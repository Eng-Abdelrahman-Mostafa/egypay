/**
 * Fresh, throwaway databases for tests: SQLite always, MySQL and PostgreSQL when
 * EGYPAY_TEST_MYSQL_URL / EGYPAY_TEST_POSTGRES_URL name a server (a URL whose database part is
 * replaced by a new database per call). BIGINT columns read back losslessly: bigint on SQLite,
 * decimal strings on MySQL and PostgreSQL.
 */
import { mkdtempSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import knexFactory, { type Knex } from 'knex';

/** The engine names. */
export type Engine = 'sqlite' | 'mysql' | 'postgres';

/** The engines, in the order tests run them. */
export const ENGINES: readonly Engine[] = ['sqlite', 'mysql', 'postgres'];

/** A fresh database and the cleanup that drops it. */
export interface FreshDatabase {
  readonly knex: Knex;
  /** The database's name (the SQLite file's base name). */
  readonly name: string;
  readonly cleanup: () => Promise<void>;
}

/**
 * The server URL of an engine: '' for SQLite (always available), undefined when the engine is not
 * configured in this run.
 */
export function server(engine: Engine): string | undefined {
  switch (engine) {
    case 'sqlite':
      return '';
    case 'mysql':
      return process.env.EGYPAY_TEST_MYSQL_URL || undefined;
    case 'postgres':
      return process.env.EGYPAY_TEST_POSTGRES_URL || undefined;
  }
}

/** Replaces a URL's database. */
export function withDatabase(url: string, name: string): string {
  const q = url.indexOf('?');
  let base = q < 0 ? url : url.slice(0, q);
  const query = q < 0 ? '' : url.slice(q + 1);
  let i = base.lastIndexOf('/');
  if (i < 'postgres://'.length) {
    base += '/';
    i = base.length - 1;
  }
  return base.slice(0, i + 1) + name + (query === '' ? '' : '?' + query);
}

function mysqlConnection(url: string): Knex.MySql2ConnectionConfig {
  const u = new URL(url);
  const database = decodeURIComponent(u.pathname.replace(/^\//, ''));
  return {
    host: u.hostname,
    port: u.port === '' ? 3306 : Number(u.port),
    user: decodeURIComponent(u.username),
    password: decodeURIComponent(u.password),
    ...(database === '' ? {} : { database }),
    supportBigNumbers: true,
    bigNumberStrings: true,
    dateStrings: true,
  };
}

/** A Knex instance for an engine's URL ('' is not valid here; SQLite takes a file path). */
export function open(engine: Engine, target: string, pool: { min: number; max: number } = { min: 0, max: 10 }): Knex {
  switch (engine) {
    case 'sqlite':
      return knexFactory({
        client: 'better-sqlite3',
        connection: { filename: target, options: { safeIntegers: true } },
        useNullAsDefault: true,
      });
    case 'mysql':
      return knexFactory({ client: 'mysql2', connection: mysqlConnection(target), pool });
    case 'postgres':
      // pg reads int8 as a decimal string by default.
      return knexFactory({ client: 'pg', connection: { connectionString: target }, pool });
  }
}

let next = 0;

/** A new empty database on engine, and a cleanup that drops it. */
export async function fresh(engine: Engine): Promise<FreshDatabase> {
  const url = server(engine);
  if (url === undefined) throw new Error(`${engine} is not configured`);
  next++;
  const name = `egypay_node_${process.pid}_${next}`;
  if (engine === 'sqlite') {
    const dir = mkdtempSync(join(tmpdir(), 'egypay-db-'));
    const knex = open('sqlite', join(dir, `${name}.sqlite`));
    return {
      knex,
      name,
      cleanup: async () => {
        await knex.destroy();
        rmSync(dir, { recursive: true, force: true });
      },
    };
  }
  const admin = open(engine, url, { min: 0, max: 2 });
  try {
    await admin.raw(`CREATE DATABASE ${name}`);
  } catch (error) {
    await admin.destroy();
    throw error;
  }
  const knex = open(engine, withDatabase(url, name), { min: 0, max: 20 });
  return {
    knex,
    name,
    cleanup: async () => {
      await knex.destroy();
      try {
        await admin.raw(`DROP DATABASE ${name}`);
      } finally {
        await admin.destroy();
      }
    },
  };
}
