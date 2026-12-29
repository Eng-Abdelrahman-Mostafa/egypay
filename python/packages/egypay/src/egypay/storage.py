"""Where an owner's rows live: the central database, or (scoped storage with database-per-tenant
isolation) the tenant's own database."""

from __future__ import annotations

from typing import TYPE_CHECKING, Any, Protocol, TypeGuard, runtime_checkable

from egypay.gateway.ctx import Ctx, with_database
from egypay.gateway.scope import CENTRAL_OWNER, Owner

if TYPE_CHECKING:
    from egypay.db.database import Database
    from egypay.manager import Egypay
    from egypay.scope import TenantResolver


@runtime_checkable
class TenantDatabases(Protocol):
    """Implemented by a TenantResolver whose tenants keep their data in databases of their own
    (database-per-tenant isolation). With storage `scoped` (EGYPAY_STORAGE=scoped) a tenant's
    payment rows are read and written on the database it returns; with storage `central` (the
    default) every owner's rows stay in the central database.

    The tables must exist where the rows go: run egypay's migrations (the tenant set, with the
    `tenant` option so rows from before tenant ids existed become the tenant's) in every tenant
    database for scoped storage, centrally for central storage.
    """

    def tenant_database(self, ctx: Ctx, id: str) -> Database | None:
        """Tenant id's own database, or None when the tenant shares the central one. egypay calls
        this on every query and expects no I/O; return the same Database for a tenant every
        time."""
        ...


def has_tenant_databases(tenants: TenantResolver | Any | None) -> TypeGuard[TenantDatabases]:
    """Whether a tenant resolver also gives each tenant's database."""
    return tenants is not None and callable(getattr(tenants, "tenant_database", None))


def storage_database(e: Egypay, ctx: Ctx, owner: Owner) -> Database | None:
    """The database owner's rows live in under the configured storage: the tenant's own database
    with scoped storage and a TenantDatabases resolver, else the central database (None when none
    was set: the caller's ctx decides)."""
    conn = e.database()
    if e.config().storage != "scoped" or owner == CENTRAL_OWNER:
        return conn
    tenants = e.tenancy()
    if has_tenant_databases(tenants):
        tenant = tenants.tenant_database(ctx, owner)
        if tenant:
            return tenant
    return conn


def storage(e: Egypay, ctx: Ctx, owner: Owner) -> Ctx:
    """ctx bound to the database owner's rows live in (a transaction already running on it is
    joined)."""
    conn = storage_database(e, ctx, owner)
    if conn is None:
        return ctx
    return with_database(ctx, conn)


__all__ = ["TenantDatabases", "has_tenant_databases", "storage", "storage_database"]
