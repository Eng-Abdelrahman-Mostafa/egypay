"""Payment intents, their attempts, and the exchange rates locked for them."""

from __future__ import annotations

from collections.abc import Mapping, Sequence
from dataclasses import dataclass
from datetime import UTC, datetime
from typing import Any

from egypay.db.database import to_big_int, to_big_int_or_null, to_date, to_text
from egypay.gateway.ctx import Ctx
from egypay.gateway.errors import err_not_found
from egypay.gateway.json import encode_json
from egypay.gateway.money import Money, money_decimal, parse_currency
from egypay.store.store import (
    INTENTS,
    REFUNDS,
    TRANSACTIONS,
    PaymentTransaction,
    Values,
    _q,
    _select_all,
    _select_first,
    _values,
    _where,
    db_of,
    decode_stored,
    json_text,
    now,
    payment_of,
)

QUOTES = "payment_fx_quotes"
"""The table of exchange rates locked for intents."""

ROUTING_RULES = "payment_routing_rules"
"""The table of routing rules, one row per rule."""


@dataclass
class PaymentIntent:
    """What is to be paid, before a gateway is chosen (a payment_intents row). Every gateway
    attempt is a payment transaction with this intent's id."""

    id: int
    tenant_id: str
    reference: str
    """The intent's reference (pi_…, unguessable)."""
    idempotency_key: str | None
    amount: Money
    status: str
    """open, paid or cancelled."""
    description: str | None
    customer: Any
    items: Any
    metadata: dict[str, Any]
    beneficiary_id: str
    """The tenant a central intent collects for ('' otherwise)."""
    paid_transaction_id: int | None
    paid_at: datetime | None
    created_at: datetime | None
    updated_at: datetime | None
    rules_hash: str | None
    """The hash of the routing rules its decision was taken with (None: no rules)."""
    country: str | None
    """The resolved customer country."""
    template: str
    """The checkout request every attempt starts from (JSON)."""
    routing_decision: str | None
    """The stored routing plan (JSON), None until rules decided it."""
    context: str | None
    """The redacted routing context (JSON)."""
    fingerprint: str | None


def intent_is_open(i: PaymentIntent) -> bool:
    """Whether more attempts may start (not paid, not cancelled)."""
    return i.status == "open"


def intent_frontend(i: PaymentIntent) -> dict[str, Any]:
    """The JSON a frontend reads."""
    return {
        "reference": i.reference,
        "status": i.status,
        "amount": money_decimal(i.amount),
        "amount_minor": i.amount.minor,
        "currency": i.amount.currency,
    }


def _stored_text(value: Any) -> str | None:
    if value is None:
        return None
    if isinstance(value, str):
        return value
    if isinstance(value, bytes | bytearray | memoryview):
        return bytes(value).decode("utf-8", errors="replace")
    return encode_json(value, sort_keys=False)


def _intent_of(row: Mapping[str, Any]) -> PaymentIntent:
    currency = parse_currency(to_text(row.get("currency")) or "")
    metadata = decode_stored(row.get("metadata"))
    return PaymentIntent(
        id=to_big_int(row.get("id")),
        tenant_id=to_text(row.get("tenant_id")) or "",
        reference=to_text(row.get("reference")) or "",
        idempotency_key=to_text(row.get("idempotency_key")),
        amount=Money(to_big_int(row.get("amount_minor")), currency),
        status=to_text(row.get("status")) or "",
        description=to_text(row.get("description")),
        customer=decode_stored(row.get("customer")),
        items=decode_stored(row.get("items")),
        metadata=metadata if isinstance(metadata, dict) else {},
        beneficiary_id=to_text(row.get("beneficiary_id")) or "",
        paid_transaction_id=to_big_int_or_null(row.get("paid_transaction_id")),
        paid_at=to_date(row.get("paid_at")),
        created_at=to_date(row.get("created_at")),
        updated_at=to_date(row.get("updated_at")),
        rules_hash=to_text(row.get("rules_hash")),
        country=to_text(row.get("country")),
        template=_stored_text(row.get("options")) or "",
        routing_decision=_stored_text(row.get("routing_decision")),
        context=_stored_text(row.get("context")),
        fingerprint=to_text(row.get("fingerprint")),
    )


@dataclass(kw_only=True)
class NewIntent:
    """A new intent row."""

    tenant_id: str
    reference: str
    idempotency_key: str | None = None
    fingerprint: str
    amount: Money
    description: str | None = None
    customer: Any = None
    items: Any = None
    metadata: dict[str, Any] | None = None
    template: Any = None
    beneficiary_id: str


def insert_intent(ctx: Ctx, n: NewIntent) -> PaymentIntent | None:
    """Insert an open intent; None when the reference or idempotency key is taken."""
    at = now(ctx)
    inserted = db_of(ctx).insert_or_ignore(
        INTENTS,
        {
            "tenant_id": n.tenant_id,
            "reference": n.reference,
            "idempotency_key": n.idempotency_key,
            "fingerprint": n.fingerprint,
            "amount_minor": n.amount.minor,
            "currency": n.amount.currency,
            "status": "open",
            "description": n.description,
            "customer": json_text(n.customer),
            "items": json_text(n.items),
            "metadata": json_text(n.metadata if n.metadata is not None else {}),
            "options": json_text(n.template),
            "beneficiary_id": n.beneficiary_id,
            "created_at": at,
            "updated_at": at,
        },
    )
    if inserted == 0:
        return None
    return find_intent(ctx, n.tenant_id, n.reference)


def _first_intent(
    ctx: Ctx, conditions: Sequence[tuple[str, Any]], *, lock: bool = False
) -> PaymentIntent | None:
    row = _select_first(db_of(ctx), INTENTS, conditions, lock=lock)
    return None if row is None else _intent_of(row)


def find_intent(ctx: Ctx, tenant_id: str, reference: str) -> PaymentIntent | None:
    """The intent of owner tenant_id with reference (None when there is none)."""
    return _first_intent(ctx, [("tenant_id", tenant_id), ("reference", reference)])


def find_intent_id(ctx: Ctx, id: int) -> PaymentIntent | None:
    """The intent with id (None when there is none)."""
    return _first_intent(ctx, [("id", id)])


def find_intent_by_key(ctx: Ctx, tenant_id: str, key: str) -> PaymentIntent | None:
    """The intent of owner tenant_id with an idempotency key."""
    return _first_intent(ctx, [("tenant_id", tenant_id), ("idempotency_key", key)])


def lock_intent(ctx: Ctx, id: int) -> PaymentIntent:
    """Read the intent with id under a row lock (call it inside a transaction)."""
    intent = _first_intent(ctx, [("id", id)], lock=True)
    if intent is None:
        raise err_not_found(f"payment intent #{id}")
    return intent


def claim_intent_paid(ctx: Ctx, id: int, transaction_id: int) -> bool:
    """Record transaction_id as the attempt that paid intent id, unless another attempt already
    did (a conditional update, so concurrent attempts can't both win); whether this one won."""
    db = db_of(ctx)
    at = now(ctx)
    n = db.update(
        INTENTS,
        {"status": "paid", "paid_transaction_id": transaction_id, "paid_at": at, "updated_at": at},
        f"{_q(db, 'id')} = ? AND {_q(db, 'paid_transaction_id')} IS NULL",
        [id],
    )
    return n > 0


def update_intent(ctx: Ctx, id: int, values: Values | None = None) -> None:
    """Update the intent (and its updated_at)."""
    db = db_of(ctx)
    db.update(INTENTS, _values({**(values or {}), "updated_at": now(ctx)}), f"{_q(db, 'id')} = ?", [id])


def store_plan(
    ctx: Ctx,
    id: int,
    plan: str,
    rules_hash: str,
    country: str | None,
    routing_context: str,
) -> PaymentIntent | None:
    """Store a routing plan on intent id unless one is stored already (the first one wins), then
    read the intent back."""
    db = db_of(ctx)
    db.update(
        INTENTS,
        {
            "routing_decision": plan,
            "rules_hash": rules_hash,
            "country": country,
            "context": routing_context,
            "updated_at": now(ctx),
        },
        f"{_q(db, 'id')} = ? AND {_q(db, 'routing_decision')} IS NULL",
        [id],
    )
    return find_intent_id(ctx, id)


def intent_attempts(ctx: Ctx, intent_id: int) -> list[PaymentTransaction]:
    """The attempts of intent id, oldest first."""
    db = db_of(ctx)
    rows = _select_all(db, TRANSACTIONS, [("intent_id", intent_id)], order=_q(db, "id"))
    return [payment_of(row) for row in rows]


_EPOCH = datetime(1970, 1, 1, tzinfo=UTC)


@dataclass(kw_only=True)
class Quote:
    """An exchange rate locked for an intent (a payment_fx_quotes row). ``id`` is 0 for a quote not
    stored yet (what :func:`insert_quote` takes)."""

    id: int = 0
    tenant_id: str
    reference: str
    intent_id: int
    generation: int
    base_minor: int
    base_currency: str
    presentment_currency: str
    rate: str
    per: str
    rate_date: str | None
    rate_provider: str
    rounding: str
    markup_bps: int
    expires_at: datetime


def _quote_of(row: Mapping[str, Any]) -> Quote:
    return Quote(
        id=to_big_int(row.get("id")),
        tenant_id=to_text(row.get("tenant_id")) or "",
        reference=to_text(row.get("reference")) or "",
        intent_id=to_big_int(row.get("intent_id")),
        generation=to_big_int(row.get("generation")),
        base_minor=to_big_int(row.get("base_minor")),
        base_currency=to_text(row.get("base_currency")) or "",
        presentment_currency=to_text(row.get("presentment_currency")) or "",
        rate=to_text(row.get("rate")) or "",
        per=to_text(row.get("per")) or "",
        rate_date=to_text(row.get("rate_date")),
        rate_provider=to_text(row.get("rate_provider")) or "",
        rounding=to_text(row.get("rounding")) or "",
        markup_bps=to_big_int(row.get("markup_bps")),
        expires_at=to_date(row.get("expires_at")) or _EPOCH,
    )


def _first_quote(ctx: Ctx, conditions: Sequence[tuple[str, Any]], order: str = "") -> Quote | None:
    row = _select_first(db_of(ctx), QUOTES, conditions, order=order)
    return None if row is None else _quote_of(row)


def latest_quote(ctx: Ctx, tenant_id: str, intent_id: int, currency: str) -> Quote | None:
    """The newest quote of intent id into currency (None when there is none)."""
    db = db_of(ctx)
    return _first_quote(
        ctx,
        [("tenant_id", tenant_id), ("intent_id", intent_id), ("presentment_currency", currency)],
        order=f"{_q(db, 'generation')} DESC",
    )


def insert_quote(ctx: Ctx, q: Quote) -> Quote | None:
    """Store a quote unless one of the same generation exists (a concurrent request's quote wins),
    then read the stored one back (q.id is ignored)."""
    db = db_of(ctx)
    at = now(ctx)
    db.insert_or_ignore(
        QUOTES,
        {
            "tenant_id": q.tenant_id,
            "reference": q.reference,
            "intent_id": q.intent_id,
            "generation": q.generation,
            "base_minor": q.base_minor,
            "base_currency": q.base_currency,
            "presentment_currency": q.presentment_currency,
            "rate": q.rate,
            "per": q.per,
            "rate_date": q.rate_date,
            "rate_provider": q.rate_provider,
            "rounding": q.rounding,
            "markup_bps": q.markup_bps,
            "expires_at": q.expires_at,
            "created_at": at,
            "updated_at": at,
        },
    )
    return _first_quote(
        ctx,
        [
            ("tenant_id", q.tenant_id),
            ("intent_id", q.intent_id),
            ("presentment_currency", q.presentment_currency),
            ("generation", q.generation),
        ],
    )


def set_refund_base(ctx: Ctx, id: int, base_minor: int) -> None:
    """Record the base-currency amount of a refund (once)."""
    db = db_of(ctx)
    where, params = _where(db, [("id", id)])
    db.update(
        REFUNDS,
        {"base_amount_minor": base_minor},
        f"{where} AND {_q(db, 'base_amount_minor')} IS NULL",
        params,
    )


__all__ = [
    "QUOTES",
    "ROUTING_RULES",
    "NewIntent",
    "PaymentIntent",
    "Quote",
    "claim_intent_paid",
    "find_intent",
    "find_intent_by_key",
    "find_intent_id",
    "insert_intent",
    "insert_quote",
    "intent_attempts",
    "intent_frontend",
    "intent_is_open",
    "latest_quote",
    "lock_intent",
    "set_refund_base",
    "store_plan",
    "update_intent",
]
