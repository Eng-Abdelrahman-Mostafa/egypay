"""The store, the settings table and the routing rules table on every configured engine: unique-key
conflicts, conditional claims, row locks, the outbox and JSON round-trips."""

from __future__ import annotations

from collections.abc import Iterator
from datetime import UTC, datetime, timedelta

import pytest
from egypay.config import chain_env, clone_config, from_env, map_env
from egypay.db.database import Engine
from egypay.events import PaymentStatusChanged, PaymentSucceeded, Pending, listener_error
from egypay.gateway.checkout import redirect
from egypay.gateway.ctx import Ctx, with_database, with_time
from egypay.gateway.gateway import CardToken, WebhookEvent
from egypay.gateway.json import JsonNumber
from egypay.gateway.method import wallet
from egypay.gateway.money import Money
from egypay.gateway.status import Status
from egypay.migrations import central_migrations, migrate, settings_table_migrations
from egypay.routing.rules_json import parse_rule_set
from egypay.routing_state import admin_actor, with_admin_actor
from egypay.rules_sources import DatabaseRules
from egypay.scope import StaticTenants, current_owner, current_tenant, with_tenant
from egypay.settings_provider import DatabaseSettings
from egypay.settings_sources import CachedSettings, EnvSettings
from egypay.store import intents, store
from egypay.testing.testdb import ENGINES, fresh_database, server

NOW = datetime(2026, 3, 1, 12, 30, 45, 123000, tzinfo=UTC)


@pytest.fixture(params=ENGINES)
def ctx(request: pytest.FixtureRequest) -> Iterator[Ctx]:
    engine: Engine = request.param
    if server(engine) is None:
        pytest.skip(f"{engine} is not configured")
    fresh = fresh_database(engine)
    try:
        migrate(fresh.database, settings_table_migrations() + central_migrations())
        yield with_time(with_database(Ctx(), fresh.database), NOW)
    finally:
        fresh.cleanup()


def _new(reference: str, key: str | None = None, tenant: str = "") -> store.NewTransaction:
    return store.NewTransaction(
        tenant_id=tenant,
        provider="fake",
        driver="fake",
        reference=reference,
        idempotency_key=key,
        fingerprint="fp",
        amount=Money(2**40 + 7, "EGP"),
        method=wallet("vodafone_cash"),
        customer={"id": "c1", "email": "a@b.c"},
        metadata={"egypay_save_card": True},
        beneficiary_id="",
    )


def test_transactions(ctx: Ctx) -> None:
    first = store.insert_transaction(ctx, _new("pay_a", "k1"))
    assert first is not None and first > 0
    assert store.insert_transaction(ctx, _new("pay_a", "k2")) is None  # reference taken
    assert store.insert_transaction(ctx, _new("pay_b", "k1")) is None  # idempotency key taken
    assert store.insert_transaction(ctx, _new("pay_c")) is not None  # NULL keys never conflict
    assert store.insert_transaction(ctx, _new("pay_d")) is not None
    assert store.insert_transaction(ctx, _new("pay_a", "k1", tenant="acme")) is not None  # other owner

    p = store.find(ctx, "", "pay_a")
    assert p is not None
    assert p.id == first
    assert p.amount == Money(2**40 + 7, "EGP")
    assert p.status == Status.PENDING
    assert p.method == wallet("vodafone_cash")
    assert p.metadata == {"egypay_save_card": True}
    assert p.created_at == NOW.replace(microsecond=0)
    assert p.needs_review is False
    assert store.payment_ref(p).save_card_for == "c1"
    assert store.find_by_idempotency_key(ctx, "", "k1") == p
    assert store.find(ctx, "acme", "pay_b") is None

    store.update(
        ctx, p.id, {"provider_reference": "prov-1", "action": store.json_text(redirect("https://x"))}
    )
    found = store.find_for_provider(ctx, "", "fake", None, "prov-1", None)
    assert found is not None and found.id == p.id
    assert found.action == redirect("https://x")
    assert store.frontend(found)["link"] == "https://x"

    assert store.update_if_status(ctx, p.id, Status.PENDING, {"status": Status.PAID, "paid_at": NOW})
    assert not store.update_if_status(ctx, p.id, Status.PENDING, {"status": Status.FAILED})
    paid = store.find_id(ctx, p.id)
    assert paid is not None and paid.status == Status.PAID
    assert store.frontend(paid)["paid_at"] == "2026-03-01T12:30:45Z"

    def locked() -> Status:
        return store.lock(ctx, p.id).status

    assert store.transaction(ctx, locked) == Status.PAID

    store.flag_review(ctx, p.id, "twice")
    flagged = store.find_id(ctx, p.id)
    assert flagged is not None and flagged.needs_review and flagged.review_reason == "twice"

    event_id = store.record_event(ctx, p.id, Status.PENDING, Status.PAID, "webhook", "OK", None, {"a": 1})
    assert event_id > 0
    history = store.history(ctx, p.id)
    assert [(e.from_status, e.to_status, e.source, e.payload) for e in history] == [
        ("pending", "paid", "webhook", '{"a":1}')
    ]


def test_claims_and_stale(ctx: Ctx) -> None:
    id = store.insert_transaction(ctx, _new("pay_c"))
    assert id is not None
    assert store.claim_completion(ctx, id, 60)
    assert not store.claim_completion(ctx, id, 60)
    later = with_time(ctx, NOW + timedelta(seconds=61))
    assert store.claim_completion(later, id, 60)

    old = with_time(ctx, NOW - timedelta(hours=1))
    stale_id = store.insert_transaction(old, _new("pay_old"))
    assert stale_id is not None
    rows = store.stale_open(ctx, NOW - timedelta(minutes=15), NOW - timedelta(days=14), 10, None)
    assert [r.reference for r in rows] == ["pay_old"]
    assert store.stale_open(ctx, NOW - timedelta(minutes=15), NOW - timedelta(days=14), 10, "acme") == []


def test_refunds_receipts_outbox(ctx: Ctx) -> None:
    id = store.insert_transaction(ctx, _new("pay_r"))
    assert id is not None
    p = store.find_id(ctx, id)
    assert p is not None
    refund = store.insert_refund(ctx, p, "ref_1", "rk", Money(100, "EGP"), "asked")
    assert refund is not None and refund.amount_minor == 100 and refund.status == "pending"
    assert store.insert_refund(ctx, p, "ref_1", "rk2", Money(100, "EGP"), None) is None
    store.update_refund(ctx, refund.id, {"status": "succeeded"})
    intents.set_refund_base(ctx, refund.id, 5)
    intents.set_refund_base(ctx, refund.id, 9)
    assert [(r.status, r.base_amount_minor) for r in store.refunds_of(ctx, id)] == [("succeeded", 5)]

    event = WebhookEvent(
        provider="fake",
        status=Status.PAID,
        raw_status="CAPTURED",
        event_key="e" * 300,
        reference="pay_r",
        amount=Money(5, "EGP"),
        method=wallet("we_pay"),
        signed_at=1700000000,
        card=CardToken(token="t", expiry_month=12, expiry_year=2030),
        raw={"n": 1.5},
    )
    assert store.insert_receipt(ctx, "", "fake", event, "json")
    assert not store.insert_receipt(ctx, "", "fake", event, "json")
    receipt = store.find_receipt(ctx, "", "fake", "e" * 300)
    assert receipt is not None and len(receipt.event_key) == 191
    decoded = store.receipt_event(receipt)
    assert decoded.amount == Money(5, "EGP")
    assert decoded.card is not None and decoded.card.expiry_month == 12
    assert decoded.method == wallet("we_pay")
    assert decoded.signed_at == 1700000000
    assert store.claim_receipt(ctx, receipt.id, 60)
    assert not store.claim_receipt(ctx, receipt.id, 60)
    store.mark_receipt(ctx, receipt.id, "failed", None, "boom")
    after = store.find_receipt_id(ctx, receipt.id)
    assert after is not None and after.attempts == 1 and after.status == "failed"
    later = with_time(ctx, NOW + timedelta(minutes=5))
    assert [r.id for r in store.retryable_receipts(later, "", NOW + timedelta(minutes=1), 10, 5)] == [
        receipt.id
    ]

    entry = store.insert_outbox(ctx, "", id, "status", "d1", {"x": 1})
    assert entry is not None
    assert store.insert_outbox(ctx, "", id, "status", "d1", {"x": 2}) is None
    claimed = store.claim_outbox(ctx, entry, 60)
    assert claimed is not None and store.outbox_payload(claimed) == {"x": JsonNumber("1")}
    assert store.claim_outbox(ctx, entry, 60) is None
    store.finish_outbox(ctx, entry, "nope", 2)
    assert [(e.status, e.attempts) for e in store.outbox_for(ctx, id)] == [("pending", 1)]
    assert [e.id for e in store.pending_outbox(later, None, NOW + timedelta(minutes=1), 10)] == [entry]
    store.finish_outbox(ctx, entry, None, 2)
    assert [(e.status, e.attempts) for e in store.outbox_for(ctx, id)] == [("delivered", 2)]

    store.insert_mirror(ctx, "acme", p)
    store.insert_mirror(ctx, "acme", p)
    mirror = store.find_mirror(ctx, "acme", "pay_r")
    assert mirror is not None and store.is_mirror(mirror) and mirror.mirror_of == "pay_r"
    store.remove(ctx, id)
    assert store.find_id(ctx, id) is None


def test_intents_and_quotes(ctx: Ctx) -> None:
    new = intents.NewIntent(
        tenant_id="",
        reference="pi_1",
        idempotency_key="ik",
        fingerprint="f",
        amount=Money(1000, "EGP"),
        template={"amount": {"minor": 1000, "currency": "EGP"}},
        beneficiary_id="",
    )
    intent = intents.insert_intent(ctx, new)
    assert intent is not None and intents.intent_is_open(intent)
    assert intents.insert_intent(ctx, new) is None
    assert intents.find_intent_by_key(ctx, "", "ik") == intent
    attempt = store.insert_transaction(ctx, _new("pay_i"))
    assert attempt is not None
    assert intents.claim_intent_paid(ctx, intent.id, attempt)
    assert not intents.claim_intent_paid(ctx, intent.id, attempt + 1)
    stored = intents.store_plan(ctx, intent.id, '{"plan":1}', "h", "EG", "{}")
    again = intents.store_plan(ctx, intent.id, '{"plan":2}', "h2", None, "{}")
    assert stored is not None and again is not None and again.routing_decision == '{"plan":1}'
    assert store.transaction(ctx, lambda: intents.lock_intent(ctx, intent.id).status) == "paid"

    quote = intents.Quote(
        tenant_id="",
        reference="fxq_1",
        intent_id=intent.id,
        generation=1,
        base_minor=1000,
        base_currency="EGP",
        presentment_currency="USD",
        rate="1",
        per="48.25",
        rate_date=None,
        rate_provider="static",
        rounding="half_up",
        markup_bps=0,
        expires_at=NOW + timedelta(minutes=30),
    )
    saved = intents.insert_quote(ctx, quote)
    assert (
        saved is not None
        and saved.id > 0
        and saved.expires_at == (NOW + timedelta(minutes=30)).replace(microsecond=0)
    )
    intents.insert_quote(ctx, intents.Quote(**{**quote.__dict__, "reference": "fxq_2", "generation": 2}))
    latest = intents.latest_quote(ctx, "", intent.id, "USD")
    assert latest is not None and latest.generation == 2


def test_settings_table_and_rules(ctx: Ctx) -> None:
    settings = DatabaseSettings()
    settings.put(ctx, "", "egypay", "mode", "live", True)
    settings.put(ctx, "", "egypay", "route", ["a", "b"], False)
    settings.put(ctx, "", "egypay", "route", ["a", "b"], False)  # unchanged value
    settings.put(ctx, "acme", "egypay", "limit", 12.5, False)
    values = settings.load(ctx, "", "egypay")
    assert values["mode"].value == "live" and values["mode"].locked
    assert values["route"].value == ["a", "b"] and not values["route"].locked
    assert str(settings.load(ctx, "acme", "egypay")["limit"].value) == "12.5"
    settings.forget(ctx, "", "egypay", "mode")
    assert "mode" not in settings.load(ctx, "", "egypay")

    rules = DatabaseRules()
    rule_set = parse_rule_set(
        '{"version":"1","rules":[{"id":"r1","kind":"route","priority":"5","then":{"gateways":[{"gateway":"fake"}]}}]}'
    )
    rules.put(ctx, "", rule_set.rules[0], None, "admin")
    rules.put(ctx, "", rule_set.rules[0], None, "admin")
    layers = rules.rules(ctx, "")
    assert len(layers) == 1 and layers[0].rules.rules[0].rule is not None
    assert layers[0].rules.rules[0].rule.priority == 5
    assert rules.delete(ctx, "", "r1")
    assert not rules.delete(ctx, "", "r1")


def test_config_ctx_and_events() -> None:
    env = chain_env(
        map_env({"EGYPAY_DEFAULT": "kashier"}), map_env({"EGYPAY_DEFAULT": "fawry", "EGYPAY_MODE": "live"})
    )
    c = from_env(env)
    assert c.default == "kashier" and c.mode == "live" and c.drivers["paymob"].mode == "live"
    copy = clone_config(c)
    copy.routing.route.append("x")
    assert c.routing.route == []

    tenant_ctx = with_admin_actor(with_tenant(Ctx(), "acme"), "root")
    assert current_tenant(with_time(tenant_ctx, NOW)) == "acme" and current_owner(Ctx()) == ""
    assert admin_actor(tenant_ctx) == "root" and admin_actor(Ctx()) is None

    tenants = StaticTenants({"acme": None})
    assert tenants.tenant(Ctx(), "acme") == {} and tenants.tenant(Ctx(), "other") is None

    env_settings = EnvSettings(
        {"EGYPAY__MODE": "live", "EGYPAY__TENANT_ACME__ROUTE": '["a"]', "EGYPAY__LOCKED__X": "1"}
    )
    cached = CachedSettings(env_settings)
    assert cached.load(Ctx(), "", "egypay")["x"].locked
    assert cached.load(Ctx(), "acme", "egypay")["route"].value == ["a"]

    assert listener_error(None) is None
    assert listener_error(ValueError("x")) is not None


def test_pending_events(ctx: Ctx) -> None:
    id = store.insert_transaction(ctx, _new("pay_e"))
    assert id is not None
    store.update(ctx, id, {"status": Status.PAID})
    p = store.find_id(ctx, id)
    assert p is not None
    pending = Pending()
    pending.status_changed(p, Status.PENDING, "webhook", None, None)
    assert [type(e) for e in pending.events] == [PaymentSucceeded, PaymentStatusChanged]
    seen: list[str] = []

    def dispatch(_ctx: Ctx, event: object) -> None:
        seen.append(type(event).__name__)
        raise RuntimeError("listener")

    errors: list[BaseException] = []
    first = pending.dispatch(ctx, dispatch, errors.append)
    assert (
        isinstance(first, RuntimeError)
        and len(errors) == 2
        and seen == ["PaymentSucceeded", "PaymentStatusChanged"]
    )
