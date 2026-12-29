"""egypay's persistence: the payment tables' rows and the operations the payment service runs on
them.

Every function runs its queries on the database ctx carries (``ctx.db``); inside
:func:`transaction` the queries join the transaction. Every timestamp is taken from ``now(ctx)``,
so a test clock moves the whole store.
"""

from __future__ import annotations

import dataclasses
from collections.abc import Callable, Mapping, Sequence
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from enum import Enum
from typing import Any, Literal, TypeAlias, TypeVar, cast

from egypay.db.context import in_transaction as _db_in_transaction
from egypay.db.database import (
    Database,
    to_big_int,
    to_big_int_or_null,
    to_bool,
    to_date,
    to_text,
    wrap,
)
from egypay.gateway.checkout import Action, action_link, json_safe_integer, parse_action
from egypay.gateway.ctx import Ctx
from egypay.gateway.ctx import now as _ctx_now
from egypay.gateway.errors import Code, EgypayError, err_framework, err_not_found
from egypay.gateway.gateway import CardToken, Dispute, PaymentRef, WebhookEvent
from egypay.gateway.json import (
    JsonNumber,
    decode_json,
    encode_json,
    is_object,
    to_big_int_value,
    to_value,
)
from egypay.gateway.method import Method, method_json, parse_method
from egypay.gateway.money import Money, money_decimal, money_from_json, parse_currency
from egypay.gateway.scope import Owner
from egypay.gateway.status import Status, parse_status

T = TypeVar("T")

# The payment tables.
TRANSACTIONS = "payment_transactions"
EVENTS = "payment_transaction_events"
REFUNDS = "payment_refunds"
RECEIPTS = "payment_webhook_receipts"
OUTBOX = "payment_outbox"
INTENTS = "payment_intents"
SAVED_CARDS = "payment_saved_cards"
PAYOUTS = "payment_payouts"

ATTEMPTS = 8
"""How many times a transaction runs when the database cancels it (deadlock, lock timeout, busy)."""

Values: TypeAlias = dict[str, Any]
"""Column values to write."""


def id_param(id: int) -> int:
    """A row id bound as a query value (ids are ints already)."""
    return id


def db_of(ctx: Ctx) -> Database:
    """The database ctx carries."""
    if ctx.db is None:
        raise err_framework("egypay has no database connection")
    return ctx.db


def now(ctx: Ctx) -> datetime:
    """The store's clock: ``now(ctx)``."""
    return _ctx_now(ctx)


def in_transaction(ctx: Ctx) -> bool:
    """Whether ctx runs inside a database transaction (provider calls are refused there)."""
    return ctx.db.in_transaction() if ctx.db is not None else _db_in_transaction()


def transaction(ctx: Ctx, fn: Callable[[], T]) -> T:
    """Run fn in a transaction on ctx's database; queries made in fn join it. A transaction the
    database cancels runs again from the start (up to :data:`ATTEMPTS` times); nested, fn runs
    once as a savepoint and the outermost transaction retries."""
    db = db_of(ctx)
    try:
        return db.transaction(fn)
    except EgypayError:
        raise
    except Exception as error:
        raise wrap_error(error) from error


def wrap_error(error: object) -> EgypayError:
    """A database error as a gateway `database` error (egypay errors pass through)."""
    return wrap(error)


def json_text(value: Any) -> str | None:
    """The JSON text of value (None for None)."""
    if value is None:
        return None
    return encode_json(value)


def decode_stored(value: Any) -> Any:
    """A stored JSON column decoded (None when empty or not JSON)."""
    if value is None:
        return None
    if isinstance(value, str | bytes | bytearray | memoryview):
        text = value if isinstance(value, str) else bytes(value).decode("utf-8", errors="replace")
        if text == "":
            return None
        try:
            return decode_json(text)
        except Exception:
            return None
    return to_value(value)


def _plain(value: Any) -> Any:
    """A value bound as a query parameter: enums as their values."""
    if isinstance(value, Enum):
        return value.value
    return value


def _values(values: Mapping[str, Any]) -> dict[str, Any]:
    return {key: _plain(value) for key, value in values.items()}


def _q(db: Database, name: str) -> str:
    return db.quote(name)


def _where(db: Database, conditions: Sequence[tuple[str, Any]]) -> tuple[str, list[Any]]:
    """`a = ? AND b = ?` for column/value pairs."""
    parts: list[str] = []
    params: list[Any] = []
    for column, value in conditions:
        parts.append(f"{_q(db, column)} = ?")
        params.append(_plain(value))
    return " AND ".join(parts), params


def _select_first(
    db: Database,
    table: str,
    conditions: Sequence[tuple[str, Any]],
    *,
    columns: str = "*",
    order: str = "",
    lock: bool = False,
) -> dict[str, Any] | None:
    """The first row of table matching every column = value (LIMIT 1, like Knex's first())."""
    where, params = _where(db, conditions)
    sql = f"SELECT {columns} FROM {_q(db, table)} WHERE {where}"
    if order != "":
        sql += " ORDER BY " + order
    sql += " LIMIT 1"
    if lock:
        sql = db.lock_for_update(sql)
    return db.first(sql, params)


def _select_all(
    db: Database,
    table: str,
    conditions: Sequence[tuple[str, Any]],
    *,
    order: str = "",
) -> list[dict[str, Any]]:
    where, params = _where(db, conditions)
    sql = f"SELECT * FROM {_q(db, table)} WHERE {where}"
    if order != "":
        sql += " ORDER BY " + order
    return db.query(sql, params)


def _in_list(db: Database, column: str, values: Sequence[str]) -> str:
    """`col IN ('a', 'b')` for fixed status names (literals, never user input)."""
    return f"{_q(db, column)} IN ({', '.join(_sql_literal(v) for v in values)})"


def _sql_literal(value: str) -> str:
    """A fixed string as an SQL literal."""
    return "'" + value.replace("'", "''") + "'"


Source: TypeAlias = Literal[
    "checkout", "webhook", "inquiry", "refund", "void", "capture", "cancel", "manual", "mirror"
]
"""Where a status change came from."""

SOURCES: tuple[Source, ...] = (
    "checkout",
    "webhook",
    "inquiry",
    "refund",
    "void",
    "capture",
    "cancel",
    "manual",
    "mirror",
)


def parse_source(value: str) -> Source | None:
    """Parse a source name."""
    return value if value in SOURCES else None  # type: ignore[return-value]


# ---------------------------------------------------------------------------------------------
# Transactions


@dataclass
class PaymentTransaction:
    """A stored payment (a payment_transactions row)."""

    id: int
    tenant_id: str
    provider: str
    driver: str
    reference: str
    provider_reference: str | None
    transaction_id: str | None
    idempotency_key: str | None
    amount: Money
    refunded: Money
    status: Status
    raw_status: str | None
    method: Method | None
    description: str | None
    action: Action | None
    customer: Any
    metadata: dict[str, Any]
    raw_request: Any
    raw_response: Any
    last_error: str | None
    authorized_at: datetime | None
    paid_at: datetime | None
    failed_at: datetime | None
    refunded_at: datetime | None
    voided_at: datetime | None
    expired_at: datetime | None
    cancelled_at: datetime | None
    created_at: datetime | None
    updated_at: datetime | None
    intent_id: int | None
    collector: str
    beneficiary_id: str
    mirror_of: str | None
    needs_review: bool
    review_reason: str | None
    paid: Money | None
    base_amount: Money | None
    fx_quote_id: int | None
    routing_rule: str | None
    settled: Money | None
    payer_country: str | None
    customer_paid: Money | None
    completion_requested_at: datetime | None
    fingerprint: str | None


def _money_of(minor: Any, currency: Any) -> Money | None:
    if minor is None or currency is None:
        return None
    try:
        return Money(to_big_int(minor), parse_currency(str(to_text(currency))))
    except Exception:
        return None


def _stored_method(value: Any) -> Method | None:
    decoded = decode_stored(value)
    if decoded is None:
        return None
    try:
        return parse_method(decoded)
    except Exception:
        return None


def _stored_action(value: Any) -> Action | None:
    decoded = decode_stored(value)
    if decoded is None:
        return None
    try:
        return parse_action(decoded)
    except Exception:
        return None


def payment_of(row: Mapping[str, Any]) -> PaymentTransaction:
    """A payment_transactions row as a payment."""
    try:
        currency = parse_currency(to_text(row.get("currency")) or "")
    except EgypayError:
        raise
    except Exception as error:
        raise err_framework(str(error)) from error
    try:
        status = parse_status(to_text(row.get("status")) or "")
    except Exception:
        raise err_framework(f"unknown stored payment status `{to_text(row.get('status'))}`") from None
    metadata = decode_stored(row.get("metadata"))
    paid_minor = to_big_int_or_null(row.get("paid_minor"))
    return PaymentTransaction(
        id=to_big_int(row.get("id")),
        tenant_id=to_text(row.get("tenant_id")) or "",
        provider=to_text(row.get("provider")) or "",
        driver=to_text(row.get("driver")) or "",
        reference=to_text(row.get("reference")) or "",
        provider_reference=to_text(row.get("provider_reference")),
        transaction_id=to_text(row.get("transaction_id")),
        idempotency_key=to_text(row.get("idempotency_key")),
        amount=Money(to_big_int(row.get("amount_minor")), currency),
        refunded=Money(to_big_int(row.get("refunded_minor")), currency),
        status=status,
        raw_status=to_text(row.get("raw_status")),
        method=_stored_method(row.get("method")),
        description=to_text(row.get("description")),
        action=_stored_action(row.get("action")),
        customer=decode_stored(row.get("customer")),
        metadata=metadata if isinstance(metadata, dict) else {},
        raw_request=decode_stored(row.get("raw_request")),
        raw_response=decode_stored(row.get("raw_response")),
        last_error=to_text(row.get("last_error")),
        authorized_at=to_date(row.get("authorized_at")),
        paid_at=to_date(row.get("paid_at")),
        failed_at=to_date(row.get("failed_at")),
        refunded_at=to_date(row.get("refunded_at")),
        voided_at=to_date(row.get("voided_at")),
        expired_at=to_date(row.get("expired_at")),
        cancelled_at=to_date(row.get("cancelled_at")),
        created_at=to_date(row.get("created_at")),
        updated_at=to_date(row.get("updated_at")),
        intent_id=to_big_int_or_null(row.get("intent_id")),
        collector=to_text(row.get("collector")) or "",
        beneficiary_id=to_text(row.get("beneficiary_id")) or "",
        mirror_of=to_text(row.get("mirror_of")),
        needs_review=to_bool(row.get("needs_review")),
        review_reason=to_text(row.get("review_reason")),
        paid=None if paid_minor is None else Money(paid_minor, currency),
        base_amount=_money_of(row.get("base_amount_minor"), row.get("base_currency")),
        fx_quote_id=to_big_int_or_null(row.get("fx_quote_id")),
        routing_rule=to_text(row.get("routing_rule")),
        settled=_money_of(row.get("settled_minor"), row.get("settled_currency")),
        payer_country=to_text(row.get("payer_country")),
        customer_paid=_money_of(row.get("customer_paid_minor"), row.get("customer_paid_currency")),
        completion_requested_at=to_date(row.get("completion_requested_at")),
        fingerprint=to_text(row.get("fingerprint")),
    )


def is_mirror(p: PaymentTransaction) -> bool:
    """Whether the row mirrors a payment the central application collected."""
    return p.collector != ""


def owner_of_payment(p: PaymentTransaction) -> Owner:
    """The row's owner ('' for central)."""
    return p.tenant_id


def refundable(p: PaymentTransaction) -> Money:
    """What can still be refunded (amount minus refunded, never negative)."""
    left = p.amount.minor - p.refunded.minor
    return Money(left if left > 0 else 0, p.amount.currency)


def payment_ref(p: PaymentTransaction) -> PaymentRef:
    """What a driver needs to act on the payment."""
    ref = PaymentRef(
        reference=p.reference,
        provider_reference=p.provider_reference,
        transaction_id=p.transaction_id,
        amount=p.amount,
        save_card_for=None,
    )
    if p.metadata.get("egypay_save_card") is True and isinstance(p.customer, dict):
        id = p.customer.get("id")
        if isinstance(id, str) and id != "":
            ref.save_card_for = id
    return ref


def rfc3339_nano(at: datetime) -> str:
    """Go's RFC 3339 with nanoseconds: no fraction when it is zero, trailing zeros trimmed (the
    time is taken to the millisecond, like the other implementations' stored timestamps)."""
    utc = at.astimezone(UTC) if at.tzinfo is not None else at
    head = utc.strftime("%Y-%m-%dT%H:%M:%S")
    fraction = f"{utc.microsecond // 1000:03d}".rstrip("0")
    return f"{head}Z" if fraction == "" else f"{head}.{fraction}Z"


def frontend(p: PaymentTransaction) -> dict[str, Any]:
    """The payment as a frontend may see it."""
    link: str | None = None
    action: Any = None
    if p.action is not None:
        link = action_link(p.action)
        action = to_value(p.action)
    return {
        "reference": p.reference,
        "provider": p.provider,
        "status": p.status,
        "amount": money_decimal(p.amount),
        "amount_minor": json_safe_integer(p.amount.minor),
        "refunded_minor": json_safe_integer(p.refunded.minor),
        "currency": p.amount.currency,
        "link": link,
        "action": action,
        "paid_at": None if p.paid_at is None else rfc3339_nano(p.paid_at),
        "needs_review": p.needs_review,
    }


@dataclass(kw_only=True)
class NewTransaction:
    """A payment row to reserve."""

    tenant_id: str
    provider: str
    driver: str
    reference: str
    idempotency_key: str | None = None
    fingerprint: str
    amount: Money
    method: Method | None = None
    description: str | None = None
    customer: Any = None
    metadata: dict[str, Any] | None = None
    intent_id: int | None = None
    beneficiary_id: str
    base_amount: Money | None = None
    fx_quote_id: int | None = None
    routing_rule: str | None = None


def insert_transaction(ctx: Ctx, n: NewTransaction) -> int | None:
    """Reserve a pending row; None when the reference or idempotency key is already taken."""
    db = db_of(ctx)
    at = now(ctx)
    values: Values = {
        "tenant_id": n.tenant_id,
        "provider": n.provider,
        "driver": n.driver,
        "reference": n.reference,
        "idempotency_key": n.idempotency_key,
        "fingerprint": n.fingerprint,
        "amount_minor": n.amount.minor,
        "refunded_minor": 0,
        "currency": n.amount.currency,
        "status": "pending",
        "method": json_text(method_json(n.method)) if n.method is not None else None,
        "description": n.description,
        "customer": json_text(n.customer),
        "metadata": json_text(n.metadata if n.metadata is not None else {}),
        "intent_id": n.intent_id,
        "collector": "",
        "beneficiary_id": n.beneficiary_id,
        "needs_review": False,
        "created_at": at,
        "updated_at": at,
    }
    if n.base_amount is not None:
        values["base_amount_minor"] = n.base_amount.minor
        values["base_currency"] = n.base_amount.currency
    if n.fx_quote_id is not None:
        values["fx_quote_id"] = n.fx_quote_id
    if n.routing_rule is not None:
        values["routing_rule"] = n.routing_rule
    inserted = db.insert_or_ignore(TRANSACTIONS, _values(values))
    if inserted == 0:
        return None
    row = _select_first(
        db, TRANSACTIONS, [("tenant_id", n.tenant_id), ("reference", n.reference)], columns=_q(db, "id")
    )
    return to_big_int(None if row is None else row.get("id"))


def _first_payment(
    ctx: Ctx, conditions: Sequence[tuple[str, Any]], *, lock: bool = False
) -> PaymentTransaction | None:
    row = _select_first(db_of(ctx), TRANSACTIONS, conditions, lock=lock)
    return None if row is None else payment_of(row)


def find(ctx: Ctx, tenant_id: str, reference: str) -> PaymentTransaction | None:
    """The payment of owner tenant_id with reference (None when there is none)."""
    return _first_payment(ctx, [("tenant_id", tenant_id), ("reference", reference)])


def find_id(ctx: Ctx, id: int) -> PaymentTransaction | None:
    """The payment with id (None when there is none)."""
    return _first_payment(ctx, [("id", id)])


def lock(ctx: Ctx, id: int) -> PaymentTransaction:
    """Read the payment with id under a row lock (call it inside :func:`transaction`)."""
    p = _first_payment(ctx, [("id", id)], lock=True)
    if p is None:
        raise err_not_found(f"payment transaction #{id}")
    return p


def find_by_idempotency_key(ctx: Ctx, tenant_id: str, key: str) -> PaymentTransaction | None:
    """The payment of owner tenant_id with an idempotency key."""
    return _first_payment(ctx, [("tenant_id", tenant_id), ("idempotency_key", key)])


def find_for_provider(
    ctx: Ctx,
    tenant_id: str,
    provider: str,
    reference: str | None,
    provider_reference: str | None,
    transaction_id: str | None,
) -> PaymentTransaction | None:
    """The payment a provider names: by reference, then the provider's payment id, then its
    transaction id, among owner tenant_id's own payments on provider."""
    tries: list[tuple[str, str | None]] = [
        ("reference", reference),
        ("provider_reference", provider_reference),
        ("transaction_id", transaction_id),
    ]
    for column, value in tries:
        if value is None or value == "":
            continue
        found = _first_payment(
            ctx, [("tenant_id", tenant_id), ("provider", provider), ("collector", ""), (column, value)]
        )
        if found is not None:
            return found
    return None


def update_if_status(ctx: Ctx, id: int, from_: Status | str, values: Values) -> bool:
    """Update the payment only while its status is still from_; False when another writer moved
    it first."""
    db = db_of(ctx)
    where, params = _where(db, [("id", id), ("status", from_)])
    n = db.update(TRANSACTIONS, _values({**values, "updated_at": now(ctx)}), where, params)
    return n == 1


def claim_completion(ctx: Ctx, id: int, stale_seconds: int) -> bool:
    """Claim the right to ask the provider to complete an open payment (once per stale_seconds)."""
    db = db_of(ctx)
    at = now(ctx)
    stale = at - timedelta(seconds=stale_seconds)
    col = _q(db, "completion_requested_at")
    where = (
        f"{_q(db, 'id')} = ? AND {_in_list(db, 'status', ['pending', 'requires_action'])}"
        f" AND ({col} IS NULL OR {col} < ?)"
    )
    n = db.update(TRANSACTIONS, {"completion_requested_at": at, "updated_at": at}, where, [id, stale])
    return n == 1


def update(ctx: Ctx, id: int, values: Values | None = None) -> None:
    """Update the payment (and its updated_at)."""
    db = db_of(ctx)
    db.update(TRANSACTIONS, _values({**(values or {}), "updated_at": now(ctx)}), f"{_q(db, 'id')} = ?", [id])


def remove(ctx: Ctx, id: int) -> None:
    """Remove the payment and its history."""
    db = db_of(ctx)
    db.delete(EVENTS, f"{_q(db, 'payment_transaction_id')} = ?", [id])
    db.delete(TRANSACTIONS, f"{_q(db, 'id')} = ?", [id])


def remove_by_idempotency_key(ctx: Ctx, tenant_id: str, key: str) -> None:
    """Remove the payment that holds an idempotency key."""
    p = find_by_idempotency_key(ctx, tenant_id, key)
    if p is not None:
        remove(ctx, p.id)


def touch(ctx: Ctx, id: int) -> None:
    """Move the payment's updated_at to now."""
    update(ctx, id)


def flag_review(ctx: Ctx, id: int, reason: str) -> None:
    """Mark the payment for a person to look at."""
    update(ctx, id, {"needs_review": True, "review_reason": reason})


def stale_open(
    ctx: Ctx,
    before: datetime,
    not_before: datetime,
    limit: int,
    tenant_id: str | None,
) -> list[PaymentTransaction]:
    """Open payments last touched before before and created after not_before (oldest first)."""
    db = db_of(ctx)
    where = (
        f"{_in_list(db, 'status', ['pending', 'requires_action'])}"
        f" AND {_q(db, 'updated_at')} < ? AND {_q(db, 'created_at')} > ? AND {_q(db, 'collector')} = ?"
    )
    params: list[Any] = [before, not_before, ""]
    if tenant_id is not None:
        where += f" AND {_q(db, 'tenant_id')} = ?"
        params.append(tenant_id)
    sql = (
        f"SELECT * FROM {_q(db, TRANSACTIONS)} WHERE {where}"
        f" ORDER BY {_q(db, 'updated_at')}, {_q(db, 'id')} LIMIT {int(limit)}"
    )
    return [payment_of(row) for row in db.query(sql, params)]


# ---------------------------------------------------------------------------------------------
# History


@dataclass
class TransactionEvent:
    """One row of a payment's history."""

    id: int
    tenant_id: str
    payment_transaction_id: int
    from_status: str | None
    to_status: str
    source: str
    raw_status: str | None
    note: str | None
    payload: str | None
    created_at: datetime | None


def _stored_json_text(value: Any) -> str | None:
    """A stored JSON column as its text (a driver that parsed it gets it encoded again)."""
    if value is None:
        return None
    if isinstance(value, str):
        return value
    if isinstance(value, bytes | bytearray | memoryview):
        return bytes(value).decode("utf-8", errors="replace")
    return encode_json(value)


def _event_of(row: Mapping[str, Any]) -> TransactionEvent:
    return TransactionEvent(
        id=to_big_int(row.get("id")),
        tenant_id=to_text(row.get("tenant_id")) or "",
        payment_transaction_id=to_big_int(row.get("payment_transaction_id")),
        from_status=to_text(row.get("from_status")),
        to_status=to_text(row.get("to_status")) or "",
        source=to_text(row.get("source")) or "",
        raw_status=to_text(row.get("raw_status")),
        note=to_text(row.get("note")),
        payload=_stored_json_text(row.get("payload")),
        created_at=to_date(row.get("created_at")),
    )


def record_event(
    ctx: Ctx,
    id: int,
    from_: Status | str | None,
    to: Status | str,
    source: Source | str,
    raw_status: str | None,
    note: str | None,
    payload: Any,
) -> int:
    """Append a history row; its id."""
    db = db_of(ctx)
    owner = _select_first(db, TRANSACTIONS, [("id", id)], columns=_q(db, "tenant_id"))
    db.insert(
        EVENTS,
        _values(
            {
                "tenant_id": (to_text(owner.get("tenant_id")) if owner is not None else None) or "",
                "payment_transaction_id": id,
                "from_status": from_,
                "to_status": to,
                "source": source,
                "raw_status": raw_status,
                "note": note,
                "payload": None if payload is None else json_text(payload),
                "created_at": now(ctx),
            }
        ),
    )
    last = _select_first(
        db,
        EVENTS,
        [("payment_transaction_id", id)],
        columns=_q(db, "id"),
        order=f"{_q(db, 'id')} DESC",
    )
    return to_big_int(None if last is None else last.get("id"))


def history(ctx: Ctx, id: int) -> list[TransactionEvent]:
    """A payment's history, oldest first."""
    db = db_of(ctx)
    rows = _select_all(db, EVENTS, [("payment_transaction_id", id)], order=_q(db, "id"))
    return [_event_of(row) for row in rows]


# ---------------------------------------------------------------------------------------------
# Refunds


@dataclass
class PaymentRefund:
    """A refund of a payment (a payment_refunds row)."""

    id: int
    payment_transaction_id: int
    tenant_id: str
    refund_reference: str
    idempotency_key: str | None
    amount_minor: int
    currency: str
    status: str
    reason: str | None
    provider_id: str | None
    raw: str | None
    last_error: str | None
    created_at: datetime | None
    updated_at: datetime | None
    base_amount_minor: int | None


def _refund_of(row: Mapping[str, Any]) -> PaymentRefund:
    return PaymentRefund(
        id=to_big_int(row.get("id")),
        payment_transaction_id=to_big_int(row.get("payment_transaction_id")),
        tenant_id=to_text(row.get("tenant_id")) or "",
        refund_reference=to_text(row.get("refund_reference")) or "",
        idempotency_key=to_text(row.get("idempotency_key")),
        amount_minor=to_big_int(row.get("amount_minor")),
        currency=to_text(row.get("currency")) or "",
        status=to_text(row.get("status")) or "",
        reason=to_text(row.get("reason")),
        provider_id=to_text(row.get("provider_id")),
        raw=_stored_json_text(row.get("raw")),
        last_error=to_text(row.get("last_error")),
        created_at=to_date(row.get("created_at")),
        updated_at=to_date(row.get("updated_at")),
        base_amount_minor=to_big_int_or_null(row.get("base_amount_minor")),
    )


def refund_amount(r: PaymentRefund) -> Money:
    """The refund's amount."""
    return Money(r.amount_minor, parse_currency(r.currency))


def insert_refund(
    ctx: Ctx,
    p: PaymentTransaction,
    refund_reference: str,
    idempotency_key: str | None,
    amount: Money,
    reason: str | None,
) -> PaymentRefund | None:
    """Reserve a pending refund; None when the refund reference is already taken."""
    at = now(ctx)
    inserted = db_of(ctx).insert_or_ignore(
        REFUNDS,
        {
            "payment_transaction_id": p.id,
            "tenant_id": p.tenant_id,
            "refund_reference": refund_reference,
            "idempotency_key": idempotency_key,
            "amount_minor": amount.minor,
            "currency": amount.currency,
            "status": "pending",
            "reason": reason,
            "created_at": at,
            "updated_at": at,
        },
    )
    if inserted == 0:
        return None
    return find_refund(ctx, p.tenant_id, refund_reference)


def find_refund(ctx: Ctx, tenant_id: str, refund_reference: str) -> PaymentRefund | None:
    """Owner tenant_id's refund with a refund reference (None when there is none)."""
    row = _select_first(
        db_of(ctx), REFUNDS, [("tenant_id", tenant_id), ("refund_reference", refund_reference)]
    )
    return None if row is None else _refund_of(row)


def refunds_of(ctx: Ctx, payment_id: int) -> list[PaymentRefund]:
    """A payment's refunds, oldest first."""
    db = db_of(ctx)
    rows = _select_all(db, REFUNDS, [("payment_transaction_id", payment_id)], order=_q(db, "id"))
    return [_refund_of(row) for row in rows]


def update_refund(ctx: Ctx, id: int, values: Values) -> None:
    """Update a refund (and its updated_at)."""
    db = db_of(ctx)
    db.update(REFUNDS, _values({**values, "updated_at": now(ctx)}), f"{_q(db, 'id')} = ?", [id])


# ---------------------------------------------------------------------------------------------
# Webhook receipts


@dataclass
class WebhookReceipt:
    """A verified webhook egypay received (a payment_webhook_receipts row)."""

    id: int
    tenant_id: str
    provider: str
    event_key: str
    status: str
    reference: str | None
    attempts: int
    event: str
    last_error: str | None
    processed_at: datetime | None
    created_at: datetime | None
    updated_at: datetime | None
    claimed_at: datetime | None
    format: str | None


def _receipt_of(row: Mapping[str, Any]) -> WebhookReceipt:
    return WebhookReceipt(
        id=to_big_int(row.get("id")),
        tenant_id=to_text(row.get("tenant_id")) or "",
        provider=to_text(row.get("provider")) or "",
        event_key=to_text(row.get("event_key")) or "",
        status=to_text(row.get("status")) or "",
        reference=to_text(row.get("reference")),
        attempts=to_big_int(row.get("attempts")),
        event=_stored_json_text(row.get("event")) or "",
        last_error=to_text(row.get("last_error")),
        processed_at=to_date(row.get("processed_at")),
        created_at=to_date(row.get("created_at")),
        updated_at=to_date(row.get("updated_at")),
        claimed_at=to_date(row.get("claimed_at")),
        format=to_text(row.get("format")),
    )


def _text_or_null(value: Any) -> str | None:
    return value if isinstance(value, str) else None


def _money_or_null(value: Any) -> Money | None:
    if value is None:
        return None
    return money_from_json(value)


def _int_or_null(value: Any) -> int | None:
    if isinstance(value, bool):
        return None
    if isinstance(value, JsonNumber):
        whole = value.to_big_int()
        return whole if whole is not None else int(value.to_number())
    if isinstance(value, int):
        return value
    if isinstance(value, float):
        return int(value)
    return None


def _card_of(value: Any) -> CardToken | None:
    if not isinstance(value, dict):
        return None
    return CardToken(
        token=_text_or_null(value.get("token")) or "",
        last_four=_text_or_null(value.get("last_four")),
        brand=_text_or_null(value.get("brand")),
        expiry_month=_int_or_null(value.get("expiry_month")),
        expiry_year=_int_or_null(value.get("expiry_year")),
        provider_customer=_text_or_null(value.get("provider_customer")),
        kind=_text_or_null(value.get("kind")) or "card",
    )


def _dispute_of(value: Any) -> Dispute | None:
    if not isinstance(value, dict):
        return None
    return Dispute(
        id=_text_or_null(value.get("id")) or "",
        state=_text_or_null(value.get("state")) or "",
        reason=_text_or_null(value.get("reason")),
    )


def webhook_event_from_json(value: Any) -> WebhookEvent:
    """A webhook event from its stored JSON."""
    if not is_object(value):
        raise err_framework("stored webhook event: not an object")
    try:
        signed = value.get("signed_at")
        method = value.get("method")
        return WebhookEvent(
            provider=_text_or_null(value.get("provider")) or "",
            kind=cast(Any, _text_or_null(value.get("kind")) or "payment"),
            reference=_text_or_null(value.get("reference")),
            provider_reference=_text_or_null(value.get("provider_reference")),
            transaction_id=_text_or_null(value.get("transaction_id")),
            status=parse_status(_text_or_null(value.get("status")) or ""),
            raw_status=_text_or_null(value.get("raw_status")) or "",
            amount=_money_or_null(value.get("amount")),
            method=None if method is None else parse_method(method),
            event_key=_text_or_null(value.get("event_key")) or "",
            signed_at=None if signed is None else to_big_int_value(signed),
            card=_card_of(value.get("card")),
            completion=cast(Any, _text_or_null(value.get("completion"))),
            payer_country=_text_or_null(value.get("payer_country")),
            dispute=_dispute_of(value.get("dispute")),
            raw=value.get("raw"),
        )
    except EgypayError as error:
        if error.code == Code.FRAMEWORK:
            raise
        raise err_framework(f"stored webhook event: {error}") from error
    except Exception as error:
        raise err_framework(f"stored webhook event: {error}") from error


def webhook_event_json(event: WebhookEvent) -> str:
    """The JSON form of a webhook event."""
    fields = {f.name: getattr(event, f.name) for f in dataclasses.fields(event)}
    fields["method"] = None if event.method is None else method_json(event.method)
    return encode_json(fields)


def receipt_event(r: WebhookReceipt) -> WebhookEvent:
    """Decode the receipt's stored event."""
    try:
        value = decode_json(r.event)
    except Exception as error:
        raise err_framework(f"stored webhook event: {error}") from error
    return webhook_event_from_json(value)


def event_key(key: str) -> str:
    """An event key as stored (at most 191 characters)."""
    return key[:191] if len(key) > 191 else key


def insert_receipt(ctx: Ctx, tenant_id: str, provider: str, event: WebhookEvent, format: str) -> bool:
    """Store a verified event; False when its event key was received before."""
    at = now(ctx)
    inserted = db_of(ctx).insert_or_ignore(
        RECEIPTS,
        {
            "tenant_id": tenant_id,
            "provider": provider,
            "event_key": event_key(event.event_key),
            "status": "received",
            "reference": event.reference,
            "attempts": 0,
            "event": webhook_event_json(event),
            "format": format,
            "created_at": at,
            "updated_at": at,
        },
    )
    return inserted > 0


def _first_receipt(ctx: Ctx, conditions: Sequence[tuple[str, Any]]) -> WebhookReceipt | None:
    row = _select_first(db_of(ctx), RECEIPTS, conditions)
    return None if row is None else _receipt_of(row)


def find_receipt(ctx: Ctx, tenant_id: str, provider: str, key: str) -> WebhookReceipt | None:
    """The receipt of an event key."""
    return _first_receipt(
        ctx, [("tenant_id", tenant_id), ("provider", provider), ("event_key", event_key(key))]
    )


def find_receipt_id(ctx: Ctx, id: int) -> WebhookReceipt | None:
    """The receipt with id."""
    return _first_receipt(ctx, [("id", id)])


def retryable_receipts(
    ctx: Ctx,
    tenant_id: str,
    before: datetime,
    limit: int,
    max_attempts: int,
) -> list[WebhookReceipt]:
    """Receipts to process again: failed or never processed, or stuck in processing, last touched
    before before, with fewer than max_attempts attempts."""
    db = db_of(ctx)
    status = _q(db, "status")
    where = (
        f"{_q(db, 'tenant_id')} = ?"
        f" AND ({_in_list(db, 'status', ['failed', 'received'])}"
        f" OR ({status} = 'processing' AND {_q(db, 'claimed_at')} < ?))"
        f" AND {_q(db, 'updated_at')} < ? AND {_q(db, 'attempts')} < ?"
    )
    sql = f"SELECT * FROM {_q(db, RECEIPTS)} WHERE {where} ORDER BY {_q(db, 'id')} LIMIT {int(limit)}"
    rows = db.query(sql, [tenant_id, before, before, max_attempts])
    return [_receipt_of(row) for row in rows]


def claim_receipt(ctx: Ctx, id: int, stale_seconds: int) -> bool:
    """Claim a receipt for processing; False when another worker holds it."""
    db = db_of(ctx)
    at = now(ctx)
    stale = at - timedelta(seconds=stale_seconds)
    status = _q(db, "status")
    where = (
        f"{_q(db, 'id')} = ? AND ({_in_list(db, 'status', ['received', 'failed'])}"
        f" OR ({status} = 'processing' AND {_q(db, 'claimed_at')} < ?))"
    )
    n = db.update(RECEIPTS, {"status": "processing", "claimed_at": at, "updated_at": at}, where, [id, stale])
    return n == 1


def mark_receipt(ctx: Ctx, id: int, status: str, reference: str | None, last_error: str | None) -> None:
    """Record how processing a receipt ended, and count the attempt."""
    db = db_of(ctx)
    at = now(ctx)
    values: Values = {"status": status, "last_error": last_error, "updated_at": at}
    if reference is not None:
        values["reference"] = reference
    if status in ("processed", "ignored"):
        values["processed_at"] = at
    where = f"{_q(db, 'id')} = ?"
    db.update(RECEIPTS, _values(values), where, [id])
    db.increment(RECEIPTS, "attempts", 1, where, [id])


# ---------------------------------------------------------------------------------------------
# Outbox


@dataclass
class OutboxEntry:
    """An event waiting to be delivered after its transaction committed (a payment_outbox row)."""

    id: int
    tenant_id: str
    payment_transaction_id: int
    kind: str
    dedupe_key: str
    payload: str
    status: str
    attempts: int
    last_error: str | None
    claimed_at: datetime | None
    delivered_at: datetime | None
    created_at: datetime | None
    updated_at: datetime | None


def _outbox_of(row: Mapping[str, Any]) -> OutboxEntry:
    return OutboxEntry(
        id=to_big_int(row.get("id")),
        tenant_id=to_text(row.get("tenant_id")) or "",
        payment_transaction_id=to_big_int(row.get("payment_transaction_id")),
        kind=to_text(row.get("kind")) or "",
        dedupe_key=to_text(row.get("dedupe_key")) or "",
        payload=_stored_json_text(row.get("payload")) or "",
        status=to_text(row.get("status")) or "",
        attempts=to_big_int(row.get("attempts")),
        last_error=to_text(row.get("last_error")),
        claimed_at=to_date(row.get("claimed_at")),
        delivered_at=to_date(row.get("delivered_at")),
        created_at=to_date(row.get("created_at")),
        updated_at=to_date(row.get("updated_at")),
    )


def outbox_payload(e: OutboxEntry) -> dict[str, Any]:
    """The entry's payload decoded (an empty dict when it isn't an object)."""
    value = decode_stored(e.payload)
    return value if isinstance(value, dict) else {}


def insert_outbox(
    ctx: Ctx,
    tenant_id: str,
    payment_id: int,
    kind: str,
    dedupe_key: str,
    payload: Any,
) -> int | None:
    """Queue an event; None when the dedupe key was queued before."""
    db = db_of(ctx)
    at = now(ctx)
    inserted = db.insert_or_ignore(
        OUTBOX,
        {
            "tenant_id": tenant_id,
            "payment_transaction_id": payment_id,
            "kind": kind,
            "dedupe_key": dedupe_key,
            "payload": encode_json(payload),
            "status": "pending",
            "attempts": 0,
            "created_at": at,
            "updated_at": at,
        },
    )
    if inserted == 0:
        return None
    row = _select_first(
        db, OUTBOX, [("tenant_id", tenant_id), ("dedupe_key", dedupe_key)], columns=_q(db, "id")
    )
    return to_big_int(None if row is None else row.get("id"))


def _first_outbox(ctx: Ctx, id: int) -> OutboxEntry | None:
    row = _select_first(db_of(ctx), OUTBOX, [("id", id)])
    return None if row is None else _outbox_of(row)


def claim_outbox(ctx: Ctx, id: int, stale_seconds: int) -> OutboxEntry | None:
    """Claim an entry for delivery; None when another worker holds it or it is done."""
    db = db_of(ctx)
    at = now(ctx)
    stale = at - timedelta(seconds=stale_seconds)
    status = _q(db, "status")
    where = (
        f"{_q(db, 'id')} = ? AND ({status} = 'pending'"
        f" OR ({status} = 'delivering' AND {_q(db, 'claimed_at')} < ?))"
    )
    n = db.update(OUTBOX, {"status": "delivering", "claimed_at": at, "updated_at": at}, where, [id, stale])
    if n != 1:
        return None
    return _first_outbox(ctx, id)


def finish_outbox(ctx: Ctx, id: int, delivery_error: str | None, max_attempts: int) -> None:
    """Record a delivery: delivered, or back to pending with the error (failed after
    max_attempts)."""
    db = db_of(ctx)
    at = now(ctx)
    row = _first_outbox(ctx, id)
    attempts = 1 if row is None else row.attempts + 1
    values: Values
    if delivery_error is None:
        values = {"status": "delivered", "delivered_at": at, "last_error": None}
    else:
        values = {"status": "failed" if attempts >= max_attempts else "pending", "last_error": delivery_error}
    values["attempts"] = attempts
    values["updated_at"] = at
    db.update(OUTBOX, values, f"{_q(db, 'id')} = ?", [id])


def pending_outbox(ctx: Ctx, tenant_id: str | None, before: datetime, limit: int) -> list[OutboxEntry]:
    """Undelivered entries last touched before before, oldest first."""
    db = db_of(ctx)
    where = f"{_in_list(db, 'status', ['pending', 'delivering'])} AND {_q(db, 'updated_at')} < ?"
    params: list[Any] = [before]
    if tenant_id is not None:
        where += f" AND {_q(db, 'tenant_id')} = ?"
        params.append(tenant_id)
    sql = f"SELECT * FROM {_q(db, OUTBOX)} WHERE {where} ORDER BY {_q(db, 'id')} LIMIT {int(limit)}"
    return [_outbox_of(row) for row in db.query(sql, params)]


def outbox_for(ctx: Ctx, payment_id: int) -> list[OutboxEntry]:
    """A payment's outbox entries, oldest first."""
    db = db_of(ctx)
    rows = _select_all(db, OUTBOX, [("payment_transaction_id", payment_id)], order=_q(db, "id"))
    return [_outbox_of(row) for row in rows]


# ---------------------------------------------------------------------------------------------
# Mirrors


def find_mirror(ctx: Ctx, tenant_id: str, reference: str) -> PaymentTransaction | None:
    """Owner tenant_id's mirror of a centrally collected payment."""
    return _first_payment(ctx, [("tenant_id", tenant_id), ("reference", reference), ("collector", "central")])


def insert_mirror(ctx: Ctx, tenant_id: str, central: PaymentTransaction) -> None:
    """Store owner tenant_id's mirror of a central payment (once)."""
    at = now(ctx)
    db_of(ctx).insert_or_ignore(
        TRANSACTIONS,
        {
            "tenant_id": tenant_id,
            "provider": central.provider,
            "driver": central.driver,
            "reference": central.reference,
            "provider_reference": central.provider_reference,
            "transaction_id": central.transaction_id,
            "amount_minor": central.amount.minor,
            "refunded_minor": 0,
            "currency": central.amount.currency,
            "status": "pending",
            "method": json_text(method_json(central.method)) if central.method is not None else None,
            "description": central.description,
            "action": json_text(central.action) if central.action is not None else None,
            "customer": json_text(central.customer),
            "metadata": json_text(central.metadata),
            "collector": "central",
            "beneficiary_id": "",
            "mirror_of": central.reference,
            "needs_review": False,
            "created_at": at,
            "updated_at": at,
        },
    )


__all__ = [
    "ATTEMPTS",
    "EVENTS",
    "INTENTS",
    "OUTBOX",
    "PAYOUTS",
    "RECEIPTS",
    "REFUNDS",
    "SAVED_CARDS",
    "SOURCES",
    "TRANSACTIONS",
    "NewTransaction",
    "OutboxEntry",
    "PaymentRefund",
    "PaymentTransaction",
    "Source",
    "TransactionEvent",
    "Values",
    "WebhookReceipt",
    "claim_completion",
    "claim_outbox",
    "claim_receipt",
    "db_of",
    "decode_stored",
    "event_key",
    "find",
    "find_by_idempotency_key",
    "find_for_provider",
    "find_id",
    "find_mirror",
    "find_receipt",
    "find_receipt_id",
    "find_refund",
    "finish_outbox",
    "flag_review",
    "frontend",
    "history",
    "id_param",
    "in_transaction",
    "insert_mirror",
    "insert_outbox",
    "insert_receipt",
    "insert_refund",
    "insert_transaction",
    "is_mirror",
    "json_text",
    "lock",
    "mark_receipt",
    "now",
    "outbox_for",
    "outbox_payload",
    "owner_of_payment",
    "parse_source",
    "payment_of",
    "payment_ref",
    "pending_outbox",
    "receipt_event",
    "record_event",
    "refund_amount",
    "refundable",
    "refunds_of",
    "remove",
    "remove_by_idempotency_key",
    "retryable_receipts",
    "rfc3339_nano",
    "stale_open",
    "touch",
    "transaction",
    "update",
    "update_if_status",
    "update_refund",
    "webhook_event_from_json",
    "webhook_event_json",
    "wrap_error",
]
