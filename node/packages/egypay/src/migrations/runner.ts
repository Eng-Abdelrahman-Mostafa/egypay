/**
 * Runs migrations and records them in Laravel's `migrations` table (`id`, `migration`, `batch`), so a
 * database migrated by Laravel or another egypay port is recognised as up to date.
 */
import type { Knex } from 'knex';
import { Blueprint, createSql } from './blueprint.js';
import { type Dialect, dialectOf, rawRows } from './dialect.js';
import type { Migration, MigrationContext } from './migrations.js';

/** The table that records which migrations have run. */
export const MIGRATIONS_TABLE = 'migrations';

/** Options of {@link migrate}. */
export interface MigrateOptions {
  /**
   * The tenant whose own database this is (database-per-tenant): rows written before tenant ids
   * existed become the tenant's.
   */
  tenant?: string | null;
  /** Called with each migration's name just before it runs. */
  starting?: (name: string) => void;
}

/** The PostgreSQL advisory lock migrations hold: `laravel` in ASCII. */
const PG_LOCK = '30506441374066028';

const HAS_TABLE: Record<Dialect, string> = {
  postgres: "select count(*) as n from information_schema.tables where table_schema = current_schema() and table_name = ? and table_type = 'BASE TABLE'",
  mysql: "select count(*) as n from information_schema.tables where table_schema = database() and table_name = ? and table_type = 'BASE TABLE'",
  sqlite: "select count(*) as n from sqlite_master where type = 'table' and name = ?",
};

async function hasTable(db: Knex | Knex.Transaction, table: string): Promise<boolean> {
  const rows = await rawRows(db, HAS_TABLE[dialectOf(db)], [table]);
  return Number(rows[0]?.n ?? 0) > 0;
}

function sorted(list: readonly Migration[]): Migration[] {
  const seen = new Set<string>();
  for (const m of list) {
    if (m.name === '') throw new Error('a migration has no name');
    if (seen.has(m.name)) throw new Error(`two migrations are named \`${m.name}\``);
    seen.add(m.name);
  }
  // Byte order, like Go's strings.Compare (names are ASCII).
  return [...list].sort((a, b) => (a.name < b.name ? -1 : a.name > b.name ? 1 : 0));
}

/** Creates the migrations table, with Laravel's columns, when it doesn't exist. */
async function createTable(knex: Knex): Promise<void> {
  await knex.transaction(async (tx) => {
    if (await hasTable(tx, MIGRATIONS_TABLE)) return;
    const t = new Blueprint(dialectOf(knex));
    t.increments('id');
    t.string('migration');
    t.integer('batch');
    for (const sql of createSql(MIGRATIONS_TABLE, t)) await tx.raw(sql);
  });
}

/** The migrations the database has run: name to batch. */
async function ran(db: Knex | Knex.Transaction): Promise<Map<string, number>> {
  const rows = await db(MIGRATIONS_TABLE).select('migration', 'batch').orderBy('id');
  const out = new Map<string, number>();
  for (const row of rows as Array<{ migration: unknown; batch: unknown }>) out.set(String(row.migration), Number(row.batch));
  return out;
}

/**
 * Takes the migration lock so concurrent deployments don't run one migration twice: an advisory
 * lock on PostgreSQL and a named lock on MySQL, each held by a transaction of its own (the pool
 * needs two or more connections). SQLite's write lock is taken per migration instead.
 */
async function lock(knex: Knex, dialect: Dialect): Promise<() => Promise<void>> {
  if (dialect === 'sqlite') return async () => {};
  const pool = (knex.client as { pool?: { max?: number } }).pool;
  if (pool?.max === 1) {
    throw new Error('migrations need two or more connections, one of them to hold the migration lock');
  }
  const holder = await knex.transaction();
  let release = '';
  try {
    if (dialect === 'postgres') {
      await holder.raw(`select 1 from set_config('idle_in_transaction_session_timeout', '0', true), pg_advisory_xact_lock(${PG_LOCK})`);
    } else {
      const name = "left(concat('laravel_migrations:', database()), 64)";
      const rows = await rawRows(holder, `select get_lock(${name}, 86400) as acquired`);
      if (Number(rows[0]?.acquired) !== 1) throw new Error('another migrate held the migration lock for a day');
      release = `select release_lock(${name})`;
    }
  } catch (error) {
    await holder.rollback().catch(() => {});
    throw error;
  }
  return async () => {
    try {
      if (release !== '') await holder.raw(release);
    } finally {
      await holder.rollback().catch(() => {});
    }
  };
}

/**
 * Runs every pending migration of list in ascending name order and returns how many ran. The
 * migrations of one call share one batch number; each runs in a transaction that also records it
 * (MySQL commits DDL implicitly, so a failing migration there can leave earlier statements
 * applied). A failure stops the run, keeping the migrations before it.
 */
export async function migrate(knex: Knex, list: readonly Migration[], options: MigrateOptions = {}): Promise<number> {
  const dialect = dialectOf(knex);
  const ordered = sorted(list);
  const unlock = await lock(knex, dialect);
  try {
    await createTable(knex);
    const done = await ran(knex);
    let batch = 1;
    for (const b of done.values()) batch = Math.max(batch, b + 1);
    const ctx: MigrationContext = { dialect, tenant: options.tenant ?? null };
    let count = 0;
    for (const migration of ordered) {
      if (done.has(migration.name)) continue;
      options.starting?.(migration.name);
      let applied = false;
      try {
        await knex.transaction(async (tx) => {
          // Read again under the transaction: on SQLite its write lock is what keeps two processes
          // from running one migration.
          const exists = await tx(MIGRATIONS_TABLE).where('migration', migration.name).first('id');
          if (exists !== undefined) return;
          await migration.run(tx, ctx);
          await tx(MIGRATIONS_TABLE).insert({ migration: migration.name, batch });
          applied = true;
        });
      } catch (error) {
        throw new Error(`migration \`${migration.name}\` failed: ${(error as Error)?.message ?? String(error)}`, { cause: error });
      }
      if (applied) count++;
    }
    return count;
  } finally {
    await unlock();
  }
}

/** The names of list's migrations the database hasn't run yet, in the order they would run. */
export async function pendingMigrations(knex: Knex, list: readonly Migration[]): Promise<string[]> {
  const ordered = sorted(list);
  const done = (await hasTable(knex, MIGRATIONS_TABLE)) ? await ran(knex) : new Map<string, number>();
  return ordered.filter((m) => !done.has(m.name)).map((m) => m.name);
}
