/**
 * Where an owner's rows live: the central database, or (scoped storage with database-per-tenant
 * isolation) the tenant's own database.
 */
import type { Database } from './db/database.js';
import { type Ctx, withDatabase } from './gateway/ctx.js';
import { CENTRAL_OWNER, type Owner } from './gateway/scope.js';
import type { Egypay } from './manager.js';
import type { TenantResolver } from './scope.js';

/**
 * Implemented by a TenantResolver whose tenants keep their data in databases of their own
 * (database-per-tenant isolation). With storage `scoped` (EGYPAY_STORAGE=scoped) a tenant's
 * payment rows are read and written on the database it returns; with storage `central` (the
 * default) every owner's rows stay in the central database.
 *
 * The tables must exist where the rows go: run egypay's migrations (tenantMigrations, with the
 * `tenant` option so rows from before tenant ids existed become the tenant's) in every tenant
 * database for scoped storage, centrally for central storage.
 */
export interface TenantDatabases {
  /**
   * Tenant id's own database, or null when the tenant shares the central one. egypay calls this
   * on every query and expects no I/O; return the same Database for a tenant every time.
   */
  tenantDatabase(ctx: Ctx, id: string): Database | null | undefined;
}

/** Whether a tenant resolver also gives each tenant's database. */
export function hasTenantDatabases(tenants: TenantResolver | null): tenants is TenantResolver & TenantDatabases {
  return tenants !== null && typeof (tenants as Partial<TenantDatabases>).tenantDatabase === 'function';
}

/**
 * The database owner's rows live in under the configured storage: the tenant's own database
 * with scoped storage and a TenantDatabases resolver, else the central database (null when none
 * was set: the caller's ctx decides).
 */
export function storageDatabase(e: Egypay, ctx: Ctx, owner: Owner): Database | null {
  const conn = e.database();
  if (e.config().storage !== 'scoped' || owner === CENTRAL_OWNER) return conn;
  const tenants = e.tenancy();
  if (hasTenantDatabases(tenants)) {
    const tenant = tenants.tenantDatabase(ctx, owner);
    if (tenant) return tenant;
  }
  return conn;
}

/** ctx bound to the database owner's rows live in (a transaction already running on it is joined). */
export function storage(e: Egypay, ctx: Ctx, owner: Owner): Ctx {
  const conn = storageDatabase(e, ctx, owner);
  if (conn === null) return ctx;
  return withDatabase(ctx, conn);
}
