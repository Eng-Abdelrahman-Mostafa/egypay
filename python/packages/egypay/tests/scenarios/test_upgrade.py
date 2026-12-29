"""Port of node/packages/egypay/test/scenarios/upgrade.test.ts (go/scenarios_upgrade_test.go)."""

from __future__ import annotations

from collections.abc import Callable
from datetime import UTC, datetime
from typing import Any

import pytest
from egypay.db.database import Database, to_big_int
from egypay.drivers.fake import paid_webhook
from egypay.gateway.money import egp
from egypay.intents import new_selection
from egypay.migrations import Migration, all_migrations, migrate
from egypay.routing.rules_json import parse_rule_set
from egypay.rules_sources import new_static_rules
from egypay.scope import tenant_scope
from egypay.store import store
from egypay.testing.egypaytest import new_harness
from egypay.testing.testdb import ENGINES, Engine, fresh_database, server

from scenarios.helpers import expect_status, find


def migrations_before(cutoff: str) -> list[Migration]:
    """The schema an earlier release shipped: the migrations named before cutoff. The migrations of
    each release are kept unchanged by name, so a release's schema is a prefix of the current
    list."""
    return [m for m in all_migrations() if m.name < cutoff]


def release_databases(cutoff: str, fn: Callable[[Database, Engine], None]) -> None:
    """Run fn on a fresh database of every configured engine, migrated as release cutoff left it."""
    for engine in ENGINES:
        if server(engine) is None:
            continue
        database = fresh_database(engine)
        try:
            migrate(database.database, migrations_before(cutoff))
            fn(database.database, engine)
        except BaseException as error:
            error.add_note(f"[{engine}]")
            raise
        finally:
            database.cleanup()


def id_of(db: Database, table: str, reference: str) -> int:
    row = db.first(f"select id from {db.quote(table)} where reference = ?", [reference])
    assert row is not None
    return to_big_int(row["id"])


def insert_old_payment(db: Database, owner_column: str, tenant: str, reference: str, status: str) -> int:
    """Store a 25000 EGP fake payment and its checkout event as an earlier release wrote them
    (owner_column is tenant_key before 0.2, tenant_id since)."""
    now = datetime.now(UTC)
    db.insert(
        store.TRANSACTIONS,
        {
            owner_column: tenant,
            "provider": "fake",
            "driver": "fake",
            "reference": reference,
            "amount_minor": 25000,
            "refunded_minor": 0,
            "currency": "EGP",
            "status": status,
            "metadata": "{}",
            "created_at": now,
            "updated_at": now,
        },
    )
    id = id_of(db, store.TRANSACTIONS, reference)
    event: dict[str, Any] = {
        "payment_transaction_id": str(id),
        "to_status": "pending",
        "source": "checkout",
        "created_at": now,
    }
    if owner_column == "tenant_id":
        event["tenant_id"] = tenant
    db.insert(store.EVENTS, event)
    return id


OLD_INTENT_REQUEST = (
    '{"reference":"","amount":{"minor":100000,"currency":"EGP"},"description":null,'
    '"customer":{"id":null,"first_name":"","last_name":"","email":"","phone":"","city":null,"street":null,'
    '"country":"DE"},'
    '"items":[],"methods":[],"return_url":null,"webhook_url":null,"language":"ar","expires_in":null,'
    '"metadata":{},"options":{},"idempotency_key":null,"on_behalf_of":null}'
)
"""CheckoutRequest::new(100000 EGP) with customer country DE and an empty reference, serialized as
the reference implementation stores an intent's request template."""

OLD_INTENT_CUSTOMER = '{"id":null,"first_name":"","last_name":"","email":"","phone":"","city":null,"street":null,"country":"DE"}'


def insert_old_intent(db: Database, reference: str) -> int:
    """Store an open intent as 0.2 wrote it (no routing decision)."""
    now = datetime.now(UTC)
    db.insert(
        store.INTENTS,
        {
            "tenant_id": "",
            "reference": reference,
            "amount_minor": 100000,
            "currency": "EGP",
            "status": "open",
            "customer": OLD_INTENT_CUSTOMER,
            "items": "[]",
            "metadata": "{}",
            "options": OLD_INTENT_REQUEST,
            "beneficiary_id": "",
            "created_at": now,
            "updated_at": now,
        },
    )
    return id_of(db, store.INTENTS, reference)


@pytest.mark.scenario("S-UPG-001")
def test_a_0_1_database_upgrades_with_its_payments() -> None:
    def body(db: Database, engine: Engine) -> None:
        central = insert_old_payment(db, "tenant_key", "", "pay_old_central", "pending")
        tenant = insert_old_payment(db, "tenant_key", "7", "pay_old_tenant", "paid")
        now = datetime.now(UTC)
        db.insert(
            store.RECEIPTS,
            {
                "tenant_key": "",
                "provider": "fake",
                "event_key": "evt_old",
                "status": "processed",
                "attempts": 1,
                "event": "{}",
                "created_at": now,
                "updated_at": now,
            },
        )

        # Upgrade: the harness runs the current migrations; only the newer ones are pending.
        h = new_harness(db)
        owners = h.db.query(f"select tenant_id from {h.db.quote(store.EVENTS)} order by id")
        assert [o["tenant_id"] for o in owners] == ["", "7"]

        payments = h.payments()
        old = find(h, "pay_old_central")
        assert old.id == central
        assert old.tenant_id == ""
        assert old.needs_review is False
        theirs = payments.scope(tenant_scope("7")).find_or_fail("pay_old_tenant", h.context)
        assert theirs.id == tenant
        assert theirs.status == "paid"
        assert payments.find("pay_old_tenant", h.context) is None, "the central scope sees tenant 7's payment"

        # A 0.1 payment still settles through a webhook.
        response = payments.handle_webhook("fake", paid_webhook("pay_old_central", egp(25000)), h.context)
        expect_status(response.status, 200, "webhook")
        settled = find(h, "pay_old_central")
        assert settled.status == "paid"
        assert settled.paid == egp(25000)
        assert len(payments.history("pay_old_central", h.context)) == 2
        assert len(payments.outbox("pay_old_central", h.context)) == 1

        # A new payment works next to them.
        assert h.checkout(1000).payment.tenant_id == ""
        assert h.receipts()[0].event_key.startswith("evt_old")

    release_databases("2026_12_18", body)


@pytest.mark.scenario("S-UPG-002")
def test_a_0_2_database_upgrades_with_its_open_intents() -> None:
    def body(db: Database, engine: Engine) -> None:
        id = insert_old_intent(db, "pi_old_open")
        insert_old_payment(db, "tenant_id", "", "pay_old_02", "pending")

        # Upgrade: the harness runs the current migrations; only the 0.3 ones are pending.
        h = new_harness(db)
        payments = h.payments()
        intent = payments.intent("pi_old_open", h.context)
        assert intent is not None
        assert intent.id == id
        assert intent.rules_hash is None
        old = find(h, "pay_old_02")
        assert old.base_amount is None
        assert old.routing_rule is None

        # With no rules, the old intent routes exactly as before.
        assert payments.decision("pi_old_open", h.context) is None
        for option in payments.options("pi_old_open", h.context):
            assert option.role is None
            assert option.rate is None

        # With rules, it is decided the next time it is used (its stored snapshot was NULL).
        rules = parse_rule_set(
            """{ "version": "1", "rules": [
        { "id": "abroad", "kind": "route",
          "when": { "all": [ { "attr": "customer.country", "op": "ne", "value": "EG" } ] },
          "then": { "gateways": [ { "gateway": "fake" } ] } } ] }"""
        )
        h.egypay.set_rules_sources(new_static_rules().central(rules))
        started = payments.execute("pi_old_open", new_selection("fake"), h.context)
        assert started.payment.routing_rule == "abroad"
        intent = payments.intent("pi_old_open", h.context)
        assert intent is not None
        assert intent.country == "DE"
        assert intent.rules_hash is not None

    release_databases("2026_12_19", body)
