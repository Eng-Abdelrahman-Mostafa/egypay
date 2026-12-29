"""Port of node/packages/egypay/test/scenarios/storage.test.ts (go/scenarios_storage_test.go)."""

from __future__ import annotations

from collections.abc import Callable
from dataclasses import dataclass, field
from datetime import UTC, datetime

import pytest
from egypay.config import from_env, map_env
from egypay.db.database import Database, to_big_int
from egypay.drivers.fake import paid_webhook, webhook
from egypay.events import EgypayEvent, PaymentSucceeded
from egypay.gateway.checkout import new_checkout_request
from egypay.gateway.ctx import Ctx, with_database
from egypay.gateway.money import egp
from egypay.manager import NOOP_LOGGER, Egypay
from egypay.migrations import central_migrations, migrate, tenant_migrations
from egypay.package import Package
from egypay.payments import Payments
from egypay.scope import SCOPE_CENTRAL, StaticTenants, TenantData, current_tenant, tenant_scope, with_tenant
from egypay.store import store
from egypay.testing.egypaytest import Harness, config, engines, env, new_clock
from egypay.testing.testdb import ENGINES, Engine, fresh_database, server

from scenarios.helpers import expect_code, expect_status, refund_of


class IsolatedTenants:
    """A tenancy with a database per tenant: each tenant's egypay data and its own database."""

    def __init__(self, data: dict[str, TenantData], databases: dict[str, Database]) -> None:
        self.data = data
        self.databases = databases

    def tenant(self, ctx: Ctx, id: str) -> TenantData | None:
        return self.data.get(id)

    def tenants(self, ctx: Ctx | None = None) -> list[str]:
        return sorted(self.data)

    def tenant_database(self, ctx: Ctx, id: str) -> Database | None:
        return self.databases.get(id)


@dataclass(frozen=True, order=True)
class Sighting:
    """Who saw a PaymentSucceeded: the payment's owner and the tenant the listener ran in ('' outside
    any tenant)."""

    owner: str
    scope: str


class ScopeListener:
    """Records the owner and tenant scope of every PaymentSucceeded."""

    def __init__(self) -> None:
        self.seen: dict[str, list[Sighting]] = {}

    def dispatch(self, event: EgypayEvent, ctx: Ctx) -> None:
        if isinstance(event, PaymentSucceeded):
            self.seen.setdefault(event.payment.reference, []).append(
                Sighting(event.payment.tenant_id, current_tenant(ctx) or "")
            )

    def of(self, reference: str) -> list[Sighting]:
        """Who saw reference succeed, sorted."""
        return sorted(self.seen.get(reference, []))


def table_rows(db: Database, table: str) -> int:
    return to_big_int(db.scalar(f"select count(*) as n from {db.quote(table)}"))


def has_table(db: Database, table: str) -> bool:
    try:
        db.scalar(f"select count(*) as n from {db.quote(table)}")
        return True
    except Exception:
        return False


@dataclass
class DatabasePerTenant:
    """A manager with a central database and tenant acme's own database (fake secret
    "tenant-secret")."""

    e: Egypay
    central: Database
    acme: Database
    listener: ScopeListener
    ctx: Ctx
    cleanups: list[Callable[[], None]] = field(default_factory=list)

    def cleanup(self) -> None:
        for fn in self.cleanups:
            fn()


def new_database_per_tenant(
    engine: Engine, extra: dict[str, str], migrate_central: bool, migrate_tenant: bool
) -> DatabasePerTenant | None:
    if server(engine) is None:
        return None
    ctx = new_clock(datetime(2026, 1, 15, 10, 0, 0, tzinfo=UTC)).context()
    central = fresh_database(engine)
    acme = fresh_database(engine)

    def cleanup() -> None:
        central.cleanup()
        acme.cleanup()

    try:
        if migrate_central:
            migrate(central.database, central_migrations())
        if migrate_tenant:
            migrate(acme.database, tenant_migrations(), tenant="acme")
    except BaseException:
        cleanup()
        raise
    listener = ScopeListener()
    tenants = IsolatedTenants(
        {"acme": {"default": "fake", "drivers": {"fake": {"secret": "tenant-secret"}}}},
        {"acme": acme.database},
    )
    e = (
        Egypay(config(extra))
        .set_database(central.database)
        .set_events(listener)
        .set_logger(NOOP_LOGGER)
        .set_tenancy(tenants)
    )
    e.fake("fake")
    return DatabasePerTenant(e, central.database, acme.database, listener, ctx, [cleanup])


def each_engine(
    extra: dict[str, str],
    migrate_central: bool,
    migrate_tenant: bool,
    fn: Callable[[DatabasePerTenant], None],
) -> None:
    for engine in ENGINES:
        d = new_database_per_tenant(engine, extra, migrate_central, migrate_tenant)
        if d is None:
            continue
        try:
            fn(d)
        except BaseException as error:
            error.add_note(f"[{engine}]")
            raise
        finally:
            d.cleanup()


def collect_for(ctx: Ctx, central: Payments) -> str:
    """Check out 40000 centrally on acme's behalf."""
    request = new_checkout_request(egp(40000))
    request.on_behalf_of = "acme"
    started = central.checkout("fake", request, ctx)
    assert started.payment.beneficiary_id == "acme"
    reference: str = started.payment.reference
    return reference


def expect_sightings(got: list[Sighting]) -> None:
    assert got == [Sighting("", ""), Sighting("acme", "acme")]


@pytest.mark.scenario("S-TEN-003")
def test_a_checkout_in_a_tenant_uses_the_central_tables() -> None:
    def body(d: DatabasePerTenant) -> None:
        assert d.e.config().storage == "central"
        # Inside acme, whose context is bound to acme's own database.
        acme = with_tenant(with_database(d.ctx, d.acme), "acme")
        payments = d.e.payments()
        started = payments.checkout("fake", new_checkout_request(egp(7500)), acme)
        assert started.payment.tenant_id == "acme"
        found = payments.find(started.payment.reference, acme)
        assert found is not None
        assert found.id == started.payment.id
        assert table_rows(d.central, store.TRANSACTIONS) == 1
        assert has_table(d.acme, store.TRANSACTIONS) is False

    each_engine({}, True, False, body)


@pytest.mark.scenario("S-TEN-004")
def test_scoped_storage_follows_the_tenant_connection() -> None:
    # Leaving the migrations out of the central ones selects scoped storage.
    pkg = Package(without_migrations=True, env=map_env(env()))
    assert pkg.egypay.config().storage == "scoped"

    def body(d: DatabasePerTenant) -> None:
        acme = with_tenant(d.ctx, "acme")
        started = d.e.payments().checkout("fake", new_checkout_request(egp(7500)), acme)
        assert started.payment.tenant_id == "acme"
        assert table_rows(d.acme, store.TRANSACTIONS) == 1
        assert has_table(d.central, store.TRANSACTIONS) is False
        # Its webhook settles it in acme's database.
        hook = webhook(
            "tenant-secret",
            {
                "event_id": "evt_" + started.payment.reference,
                "reference": started.payment.reference,
                "status": "paid",
                "amount_minor": 7500,
                "currency": "EGP",
            },
        )
        response = d.e.payments().scope(tenant_scope("acme")).handle_webhook("fake", hook, acme)
        expect_status(response.status, 200, "tenant webhook")
        assert d.e.payments().find_or_fail(started.payment.reference, acme).status == "paid"
        assert table_rows(d.acme, store.RECEIPTS) == 1

    each_engine({"EGYPAY_STORAGE": "scoped"}, False, True, body)


@pytest.mark.scenario("S-TEN-005")
def test_storage_comes_from_the_environment() -> None:
    assert from_env(map_env({"EGYPAY_STORAGE": "scoped"})).storage == "scoped"
    # And through an application: the package reads the application's environment.
    pkg = Package(env=map_env({**env(), "EGYPAY_STORAGE": "scoped"}))
    assert pkg.egypay.config().storage == "scoped"


@pytest.mark.scenario("S-TEN-006")
def test_central_storage_is_the_default() -> None:
    assert from_env(map_env({})).storage == "central"
    assert config().storage == "central"
    pkg = Package(env=map_env(env()))
    assert pkg.egypay.config().storage == "central"


@pytest.mark.scenario("S-BEHALF-001")
def test_mirrored_and_announced_in_the_tenant_scope() -> None:
    def body(h: Harness) -> None:
        listener = ScopeListener()
        h.egypay.set_events(listener).set_tenancy(StaticTenants({"acme": None}))
        central = h.payments().scope(SCOPE_CENTRAL)
        reference = collect_for(h.context, central)
        theirs = central.scope(tenant_scope("acme"))
        mirror = theirs.find_or_fail(reference, h.context)
        assert store.is_mirror(mirror) is True
        assert mirror.status == "pending"
        assert mirror.mirror_of == reference

        paid = paid_webhook(reference, egp(40000))
        expect_status(central.handle_webhook("fake", paid, h.context).status, 200, "central webhook")
        assert central.find_or_fail(reference, h.context).status == "paid"
        assert theirs.find_or_fail(reference, h.context).status == "paid"
        expect_sightings(listener.of(reference))

        # The mirror can't be settled, refunded or marked on its own.
        tenant_status = theirs.handle_webhook("fake", paid, h.context).status
        expect_status(tenant_status, 401, "tenant webhook (no fake account)")
        expect_code(lambda: theirs.refund(reference, refund_of(100, ""), h.context), "invalid_state")
        expect_code(lambda: theirs.mark(reference, "refunded", "no", h.context), "invalid_state")

        # A central refund reaches the mirror.
        central.refund(reference, refund_of(40000, ""), h.context)
        assert theirs.find_or_fail(reference, h.context).status == "refunded"
        expect_sightings(listener.of(reference))

    engines(None, body)


@pytest.mark.scenario("S-BEHALF-002")
def test_only_the_central_application_collects() -> None:
    def body(h: Harness) -> None:
        h.egypay.set_tenancy(StaticTenants({"acme": None}))
        central = h.payments().scope(SCOPE_CENTRAL)
        request = new_checkout_request(egp(1000))
        request.on_behalf_of = "999999"
        expect_code(lambda: central.checkout("fake", request, h.context), "not_found")

        request2 = new_checkout_request(egp(1000))
        request2.on_behalf_of = "acme"
        expect_code(
            lambda: central.scope(tenant_scope("acme")).checkout(
                "fake", request2, with_tenant(h.context, "acme")
            ),
            "invalid_request",
        )
        assert h.count(store.TRANSACTIONS) == 0

    engines(None, body)


@pytest.mark.scenario("S-BEHALF-004")
def test_the_mirror_lives_in_the_tenant_database() -> None:
    def body(d: DatabasePerTenant) -> None:
        central = d.e.payments().scope(SCOPE_CENTRAL)
        reference = collect_for(d.ctx, central)
        theirs = central.scope(tenant_scope("acme"))
        assert store.is_mirror(theirs.find_or_fail(reference, d.ctx)) is True
        response = central.handle_webhook("fake", paid_webhook(reference, egp(40000)), d.ctx)
        expect_status(response.status, 200, "central webhook")
        assert theirs.find_or_fail(reference, d.ctx).status == "paid"
        # Two databases, one row each.
        assert table_rows(d.acme, store.TRANSACTIONS) == 1
        assert table_rows(d.central, store.TRANSACTIONS) == 1
        expect_sightings(d.listener.of(reference))

    each_engine({"EGYPAY_STORAGE": "scoped"}, True, True, body)
