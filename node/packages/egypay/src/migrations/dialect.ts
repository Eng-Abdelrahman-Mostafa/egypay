import type { Knex } from 'knex';

/** The database engines egypay supports. */
export type Dialect = 'sqlite' | 'mysql' | 'postgres';

/** The engine of a Knex instance (or transaction), from its client. */
export function dialectOf(knex: Knex | Knex.Transaction): Dialect {
  const client = knex.client as { dialect?: string; driverName?: string };
  const name = client.dialect ?? client.driverName ?? '';
  switch (name) {
    case 'sqlite3':
    case 'better-sqlite3':
      return 'sqlite';
    case 'mysql':
    case 'mysql2':
    case 'mariadb':
      return 'mysql';
    case 'postgresql':
    case 'pg':
      return 'postgres';
  }
  throw new Error(`egypay supports SQLite, MySQL and PostgreSQL, not the Knex client \`${name}\``);
}

/** The rows of a raw query as objects, whatever the client's result shape. */
export async function rawRows(knex: Knex | Knex.Transaction, sql: string, bindings: readonly Knex.RawBinding[] = []): Promise<Record<string, unknown>[]> {
  const result: unknown = await knex.raw(sql, bindings as Knex.RawBinding[]);
  switch (dialectOf(knex)) {
    case 'postgres':
      return (result as { rows: Record<string, unknown>[] }).rows;
    case 'mysql':
      return (result as [Record<string, unknown>[]])[0];
    default:
      return result as Record<string, unknown>[];
  }
}
