package egypay

import (
	"context"

	"go.laravel.com/db"

	"github.com/eng-abdelrahman-mostafa/egypay/go/gateway"
)

// TenantDatabases is implemented by a [TenantResolver] whose tenants keep their data in
// databases of their own (database-per-tenant isolation). With storage `scoped`
// (EGYPAY_STORAGE=scoped) a tenant's payment rows are read and written on the database it
// returns; with storage `central` (the default) every owner's rows stay in the central database
// (the one [Egypay.SetDatabase] set), whatever database the caller's context is bound to.
//
// The tables must exist where the rows go: run egypay's migrations ([migrations.Tenant], with
// [migrations.WithTenant] so rows from before tenant ids existed become the tenant's) in every
// tenant database for scoped storage, centrally for central storage.
type TenantDatabases interface {
	// TenantDatabase is tenant id's own database, or nil when the tenant shares the central
	// one. Implementations open (or look up) the database when the tenant is provisioned:
	// egypay calls this on every query and expects no I/O.
	TenantDatabase(ctx context.Context, id string) *db.DB
}

// StorageDatabase is the database owner's rows live in under the configured storage: the
// tenant's own database with scoped storage and a [TenantDatabases] resolver, else the central
// database (nil when none was set: the caller's context decides).
func (e *Egypay) StorageDatabase(ctx context.Context, owner gateway.Owner) *db.DB {
	_, _, _, conn, _, _ := e.snapshot()
	if e.config.Storage != gateway.StorageScoped || owner.IsCentral() {
		return conn
	}
	if databases, ok := e.Tenancy().(TenantDatabases); ok {
		if tenant := databases.TenantDatabase(ctx, owner.Key()); tenant != nil {
			return tenant
		}
	}
	return conn
}

// storage is ctx bound to the database owner's rows live in (see [Egypay.StorageDatabase]). A
// transaction ctx already runs on that database is kept.
func (e *Egypay) storage(ctx context.Context, owner gateway.Owner) context.Context {
	conn := e.StorageDatabase(ctx, owner)
	if conn == nil {
		return ctx
	}
	return conn.Within(ctx).Context(ctx)
}
