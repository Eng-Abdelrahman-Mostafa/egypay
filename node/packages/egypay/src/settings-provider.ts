/** Settings read from a spatie/laravel-settings table, and the credentials resolver over them. */
import { type Config, configDriver } from './config.js';
import { type Database, wrap } from './db/database.js';
import type { DriverConfig } from './gateway/config.js';
import type { Ctx } from './gateway/ctx.js';
import { errConfig, errNotFound } from './gateway/errors.js';
import { decodeJson, encodeJson } from './gateway/json.js';
import { CENTRAL_OWNER, type Owner } from './gateway/scope.js';
import type { CredentialsResolver } from './scope.js';
import { Credentials, type Provider, type Values } from './settings/credentials.js';
import type { TenantDatabases } from './storage.js';

/** Where DatabaseSettings keeps a tenant's rows. */
export type TenantRows =
  /** `tenant_database` when the settings were given TenantDatabases that return a database for the tenant, `central_table` otherwise. */
  | 'auto'
  /** The `settings` table of the tenant's own database, under the plain group name (stancl/tenancy + spatie/laravel-settings). */
  | 'tenant_database'
  /** The central table, under the group name made from the tenant template (`tenant:{tenant}:{group}` by default). */
  | 'central_table';

/**
 * Setting values in a spatie/laravel-settings table: one row per property (`group`, `name`,
 * `locked`, `payload`), `payload` holding the JSON-encoded value as spatie writes it. Central
 * values are the rows of the group in the central database. A tenant's values are, per
 * TenantRows, the rows of the group in its own database or the rows of group
 * `tenant:<id>:<group>` in the central table. A row's `locked` makes a central value final for
 * tenants.
 *
 * An application migrated from PHP keeps using its table; a new one can create it with
 * settingsTableMigrations.
 */
export class DatabaseSettings implements Provider {
  #table = 'settings';
  #conn: Database | null = null;
  #tenants: TenantDatabases | null = null;
  #tenantRows: TenantRows = 'auto';
  #tenantGroup = 'tenant:{tenant}:{group}';

  /** Read another table (letters, digits, `_` and `.`); throws on an invalid name. */
  table(table: string): this {
    if (!/^[A-Za-z0-9_.]+$/.test(table)) throw new Error('invalid settings table name `' + table + '`');
    this.#table = table;
    return this;
  }

  /** Read central rows (and central-table tenant rows) on conn instead of the caller's connection. */
  connection(conn: Database): this {
    this.#conn = conn;
    return this;
  }

  /** Each tenant's own database (database-per-tenant isolation); with `auto` a tenant it returns a database for keeps its rows there. */
  tenantDatabases(tenants: TenantDatabases): this {
    this.#tenants = tenants;
    return this;
  }

  /** Where tenants' rows are. */
  tenantRows(rows: TenantRows): this {
    this.#tenantRows = rows;
    return this;
  }

  /** The group name of a tenant's rows in the central table; {tenant} and {group} are replaced. Default `tenant:{tenant}:{group}`. */
  tenantGroup(template: string): this {
    this.#tenantGroup = template;
    return this;
  }

  /** The connection holding owner's rows of group and their group name there. */
  #place(ctx: Ctx, owner: Owner, group: string): [Database, string] {
    const central = (): Database => {
      const conn = this.#conn ?? ctx.db;
      if (conn === undefined || conn === null) throw errConfig('the settings table needs a database connection');
      return conn;
    };
    if (owner === CENTRAL_OWNER) return [central(), group];
    if (this.#tenantRows !== 'central_table' && this.#tenants !== null) {
      const conn = this.#tenants.tenantDatabase(ctx, owner);
      if (conn) return [conn, group];
    }
    if (this.#tenantRows === 'tenant_database') throw errNotFound('the database of tenant `' + owner + '`');
    const name = this.#tenantGroup.split('{tenant}').join(owner).split('{group}').join(group);
    return [central(), name];
  }

  /** The values of group stored for owner. */
  async load(ctx: Ctx, owner: Owner, group: string): Promise<Values> {
    const [conn, name] = this.#place(ctx, owner, group);
    const knex = conn.connection();
    let rows: { name: string; payload: string | null; locked: unknown }[];
    try {
      rows = await knex(this.#table)
        .select('name', knex.raw(payloadText(conn) + ' AS payload'), knex.raw('CASE WHEN locked THEN 1 ELSE 0 END AS locked'))
        .where('group', name);
    } catch (error) {
      throw wrap(error);
    }
    const out: Values = new Map();
    for (const row of rows) {
      let value: unknown = null;
      if (row.payload !== null && row.payload !== undefined) {
        try {
          value = decodeJson(String(row.payload));
        } catch (error) {
          throw errConfig(`settings row ${name}.${row.name}: payload isn't JSON: ${error instanceof Error ? error.message : String(error)}`);
        }
      }
      out.set(row.name, { value, locked: Number(row.locked) !== 0 });
    }
    return out;
  }

  /** Store group.name for owner (insert or replace), as an admin screen would. */
  async put(ctx: Ctx, owner: Owner, group: string, name: string, value: unknown, locked: boolean): Promise<void> {
    const [conn, groupName] = this.#place(ctx, owner, group);
    const knex = conn.connection();
    const payload = encodeJson(value);
    const flag = conn.engine === 'sqlite' ? (locked ? 1 : 0) : locked;
    try {
      const changed = await knex(this.#table)
        .where('group', groupName)
        .where('name', name)
        .update({ payload: knex.raw(jsonParam(conn), [payload]), locked: flag, updated_at: knex.fn.now() });
      if (Number(changed) > 0) return;
      // MySQL counts changed rows only: an unchanged value updates nothing but exists.
      const found = await knex(this.#table).select(knex.raw('1 AS found')).where('group', groupName).where('name', name);
      if (found.length > 0) return;
      await knex(this.#table).insert({
        group: groupName,
        name,
        locked: flag,
        payload: knex.raw(jsonParam(conn), [payload]),
        created_at: knex.fn.now(),
        updated_at: knex.fn.now(),
      });
    } catch (error) {
      throw wrap(error);
    }
  }

  /** Delete group.name of owner. */
  async forget(ctx: Ctx, owner: Owner, group: string, name: string): Promise<void> {
    const [conn, groupName] = this.#place(ctx, owner, group);
    try {
      await conn.connection()(this.#table).where('group', groupName).where('name', name).delete();
    } catch (error) {
      throw wrap(error);
    }
  }
}

/** Reads the `settings` table; central rows on the connection the caller's context carries. */
export function newDatabaseSettings(): DatabaseSettings {
  return new DatabaseSettings();
}

function jsonParam(conn: Database): string {
  return conn.engine === 'sqlite' ? '?' : 'CAST(? AS JSON)';
}

function payloadText(conn: Database): string {
  return conn.engine === 'mysql' ? 'CAST(payload AS CHAR)' : 'CAST(payload AS TEXT)';
}

/**
 * Resolves each owner's gateway configs from settings groups (see Credentials); the
 * configuration supplies each gateway's driver, mode and common options.
 */
export class SettingsCredentials extends Credentials implements CredentialsResolver {
  /** Implements CredentialsResolver. */
  resolve(ctx: Ctx, owner: Owner, name: string, base: Config): Promise<DriverConfig> {
    return this.read(ctx, owner, name, { driver: (n: string) => configDriver(base, n) });
  }
}

/** A resolver reading credentials through provider (normally newDatabaseSettings()); map each gateway with map. */
export function newSettingsCredentials(provider: Provider): SettingsCredentials {
  return new SettingsCredentials(provider);
}
