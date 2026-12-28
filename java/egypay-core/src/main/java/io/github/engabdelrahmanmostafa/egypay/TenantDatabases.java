package io.github.engabdelrahmanmostafa.egypay;

import io.github.engabdelrahmanmostafa.egypay.db.Database;
import io.github.engabdelrahmanmostafa.egypay.gateway.Ctx;

/**
 * Implemented by a {@link TenantResolver} whose tenants keep their data in databases of their own
 * (database-per-tenant isolation). With storage {@code scoped} (EGYPAY_STORAGE=scoped) a tenant's
 * payment rows are read and written on the database it returns; with storage {@code central} (the
 * default) every owner's rows stay in the central database.
 *
 * <p>The tables must exist where the rows go: run egypay's migrations (tenantMigrations, with the
 * tenant option so rows from before tenant ids existed become the tenant's) in every tenant
 * database for scoped storage, centrally for central storage.
 */
@FunctionalInterface
public interface TenantDatabases {
  /**
   * Tenant id's own database, or null when the tenant shares the central one. egypay calls this on
   * every query and expects no I/O; return the same Database for a tenant every time.
   */
  Database tenantDatabase(Ctx ctx, String id);
}
