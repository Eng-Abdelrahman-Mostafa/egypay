"""Saved cards: a checkout with the `save_card` option asks the gateway to keep the card; when the
payment settles with a verified card token (signed webhook or inquiry), egypay stores it
(payment_saved_cards, token encrypted with the application key, one row per token) for the
customer (the request's customer id). Later charges go through Payments.charge_saved_card, on
the gateway that saved the card, with the same checks and events as any payment.
"""

from __future__ import annotations

import hashlib
from collections.abc import Callable
from dataclasses import dataclass, field
from datetime import datetime
from typing import TYPE_CHECKING, Any, TypeVar

from egypay.db.database import to_big_int, to_bool, to_date, to_number, to_text
from egypay.gateway.checkout import CheckoutRequest
from egypay.gateway.ctx import Ctx, background
from egypay.gateway.errors import Operation, err_config, err_invalid_request, err_not_found
from egypay.gateway.gateway import CardToken, WebhookEvent, new_card_token, supports
from egypay.gateway.scope import Owner
from egypay.payouts import PayoutGateway, built_in_payouts
from egypay.settings.crypt import Crypt
from egypay.store import store

if TYPE_CHECKING:
    from egypay.manager import Driver
    from egypay.payments import Applied, Payments, StartedPayment, Update
    from egypay.store.store import PaymentTransaction

T = TypeVar("T")

PROVIDER_CUSTOMERS = "payment_provider_customers"
"""The table of the providers' customer ids kept for your customers."""


@dataclass
class ExtrasState:
    """The manager's application encrypter and payout drivers."""

    crypt: Crypt | None = None
    payouts: dict[str, PayoutGateway] = field(default_factory=dict)


def new_extras() -> ExtrasState:
    """A fresh extras state with the built-in payout drivers (internal)."""
    payouts: dict[str, PayoutGateway] = {}
    for g in built_in_payouts():
        payouts[g.name()] = g
    return ExtrasState(crypt=None, payouts=payouts)


@dataclass(frozen=True, repr=False)
class SavedCard:
    """A card saved for a customer (a payment_saved_cards row). The token is never serialized."""

    id: int
    tenant_id: str
    """The owner ('' for central)."""
    provider: str
    """The gateway that saved it (only it can charge it)."""
    customer: str
    """The customer id given at checkout."""
    reference: str
    """The payment that saved it."""
    status: str
    """active or deleted."""
    token: str | None
    """The token, encrypted (not serialized)."""
    token_hash: str | None
    last_four: str | None
    brand: str | None
    expiry_month: int | None
    expiry_year: int | None
    is_default: bool
    created_at: datetime | None
    updated_at: datetime | None
    provider_customer: str | None
    """The provider's customer the instrument belongs to (needed to charge it at Stripe)."""
    kind: str
    """card, or another saved instrument kind (paypal)."""

    def to_json(self) -> dict[str, Any]:
        """The card as JSON (no token)."""
        return {
            "id": self.id,
            "tenant_id": self.tenant_id,
            "provider": self.provider,
            "customer": self.customer,
            "reference": self.reference,
            "status": self.status,
            "last_four": self.last_four,
            "brand": self.brand,
            "expiry_month": self.expiry_month,
            "expiry_year": self.expiry_year,
            "is_default": self.is_default,
            "created_at": None if self.created_at is None else store.rfc3339_nano(self.created_at),
            "updated_at": None if self.updated_at is None else store.rfc3339_nano(self.updated_at),
            "provider_customer": self.provider_customer,
            "kind": self.kind,
        }

    def __repr__(self) -> str:
        return (
            f"SavedCard{{id: {self.id}, provider: {self.provider}, customer: {self.customer}, "
            f"last_four: {self.last_four}, token: [redacted]}}"
        )

    def __str__(self) -> str:
        return self.__repr__()


def _saved_card_of(row: dict[str, Any]) -> SavedCard:
    def n(v: Any) -> int | None:
        return None if v is None else to_number(v)

    return SavedCard(
        id=to_big_int(row.get("id")),
        tenant_id=to_text(row.get("tenant_id")) or "",
        provider=to_text(row.get("provider")) or "",
        customer=to_text(row.get("customer")) or "",
        reference=to_text(row.get("reference")) or "",
        status=to_text(row.get("status")) or "",
        token=to_text(row.get("token")),
        token_hash=to_text(row.get("token_hash")),
        last_four=to_text(row.get("last_four")),
        brand=to_text(row.get("brand")),
        expiry_month=n(row.get("expiry_month")),
        expiry_year=n(row.get("expiry_year")),
        is_default=to_bool(row.get("is_default")),
        created_at=to_date(row.get("created_at")),
        updated_at=to_date(row.get("updated_at")),
        provider_customer=to_text(row.get("provider_customer")),
        kind=to_text(row.get("kind")) or "card",
    )


def customer_id_of(payment: PaymentTransaction) -> str:
    """The customer id a payment was made for ('' when none)."""
    customer = payment.customer
    if isinstance(customer, dict):
        id = customer.get("id")
        if isinstance(id, str):
            return id
    return ""


def _token_hash(token: str) -> str:
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


def _wrapped(fn: Callable[[], T]) -> T:
    try:
        return fn()
    except Exception as error:
        raise store.wrap_error(error) from error


def _first_where(ctx: Ctx, table: str, columns: str, where: dict[str, Any]) -> dict[str, Any] | None:
    """The first row of table matching every column = value of where."""
    db = store.db_of(ctx)
    conditions = " AND ".join(f"{db.quote(c)} = ?" for c in where)
    sql = f"SELECT {columns} FROM {db.quote(table)} WHERE {conditions} LIMIT 1"
    return _wrapped(lambda: db.first(sql, list(where.values())))


def _remember_card(p: Payments, ctx: Ctx, payment: PaymentTransaction, card: CardToken) -> None:
    """Store the card a paid payment saved (inside the settlement transaction, under the
    payment's row lock). Only payments that asked to save the card and name a customer keep it;
    the same token is stored once."""
    metadata = payment.metadata
    asked = isinstance(metadata, dict) and metadata.get("egypay_save_card") is True
    customer = customer_id_of(payment)
    if not asked or customer == "" or card.token == "":
        return
    hash = _token_hash(card.token)
    db = store.db_of(ctx)
    known = _first_where(
        ctx,
        store.SAVED_CARDS,
        db.quote("id"),
        {"tenant_id": payment.tenant_id, "provider": payment.provider, "token_hash": hash},
    )
    if known is not None:
        return
    crypt = p.egypay().encrypter()
    try:
        token = crypt.encrypt_string(card.token)
    except Exception as error:
        raise err_config(f"cannot encrypt a card token: {error}") from error
    at = store.now(ctx)
    _wrapped(
        lambda: db.insert_or_ignore(
            store.SAVED_CARDS,
            {
                "tenant_id": payment.tenant_id,
                "provider": payment.provider,
                "customer": customer,
                "reference": payment.reference,
                "status": "active",
                "token": token,
                "token_hash": hash,
                "last_four": card.last_four,
                "brand": card.brand,
                "expiry_month": card.expiry_month,
                "expiry_year": card.expiry_year,
                "is_default": False,
                "provider_customer": card.provider_customer,
                "kind": "card" if card.kind == "" else card.kind,
                "created_at": at,
                "updated_at": at,
            },
        )
    )
    if card.provider_customer is not None:
        _remember_provider_customer(ctx, payment, card.provider_customer)


def _remember_provider_customer(ctx: Ctx, payment: PaymentTransaction, provider_customer: str) -> None:
    """Keep the provider's customer id for one of your customers (the first one wins)."""
    customer = customer_id_of(payment)
    if customer == "":
        return
    at = store.now(ctx)
    db = store.db_of(ctx)
    _wrapped(
        lambda: db.insert_or_ignore(
            PROVIDER_CUSTOMERS,
            {
                "tenant_id": payment.tenant_id,
                "provider": payment.provider,
                "customer": customer,
                "provider_customer_id": provider_customer,
                "created_at": at,
                "updated_at": at,
            },
        )
    )


def known_provider_customer(ctx: Ctx, tenant_id: str, provider: str, customer: str) -> str:
    """The provider's customer id kept for customer ('' when none)."""
    db = store.db_of(ctx)
    row = _first_where(
        ctx,
        PROVIDER_CUSTOMERS,
        db.quote("provider_customer_id"),
        {"tenant_id": tenant_id, "provider": provider, "customer": customer},
    )
    return (to_text(row.get("provider_customer_id")) or "") if row is not None else ""


def with_provider_customer(ctx: Ctx, tenant_id: str, provider: str, request: CheckoutRequest) -> None:
    """Give a provider that keeps customers (Stripe) the one it made for the request's
    customer, unless the request names one."""
    id = request.customer.id
    if id is None or id == "":
        return
    if "provider_customer" in request.options:
        return
    known = known_provider_customer(ctx, tenant_id, provider, id)
    if known == "":
        return
    request.options = {**request.options, "provider_customer": known}


def _saved_by(ctx: Ctx, payment: PaymentTransaction) -> bool:
    """Whether payment already saved a card."""
    db = store.db_of(ctx)
    row = _first_where(
        ctx,
        store.SAVED_CARDS,
        db.quote("id"),
        {"tenant_id": payment.tenant_id, "provider": payment.provider, "reference": payment.reference},
    )
    return row is not None


def keep_card(p: Payments, ctx: Ctx, u: Update, result: Applied) -> None:
    """Store the card an update reports for a paid payment (on the transition, or by a later
    inquiry that looked it up): kept once per token. It runs in the settlement transaction."""
    if (
        u.card is None
        or result.mismatch
        or result.payment is None
        or u.status != "paid"
        or result.payment.status != "paid"
    ):
        return
    _remember_card(p, ctx, result.payment, u.card)


def look_up_card(
    p: Payments, ctx: Ctx, owner: Owner, event: WebhookEvent, driver: Driver, result: Applied
) -> None:
    """The best-effort card lookup after a signed paid webhook that carried no card, for a
    payment that asked to save one: the driver's inquiry is where it finds the card. A failed
    lookup is logged (the next webhook or a sync tries again)."""
    payment = result.payment
    if (
        event.kind != "payment"
        or event.card is not None
        or event.status != "paid"
        or result.mismatch
        or payment is None
        or payment.status != "paid"
        or store.payment_ref(payment).save_card_for is None
        or not supports(driver.capabilities(), Operation.INQUIRE)
    ):
        return
    try:
        if _saved_by(p.in_(ctx, owner), payment):
            return
    except Exception:
        return
    try:
        p.sync_payment(ctx, payment)
    except Exception as error:
        p.egypay().log().warn(
            "egypay saved card lookup failed",
            {"reference": payment.reference, "error": str(error)},
        )


def saved_cards(p: Payments, customer: str, ctx: Ctx = background) -> list[SavedCard]:
    """The active cards saved for customer in p's scope, newest first."""
    owner = p.owner(ctx)
    sctx = p.in_(ctx, owner)
    db = store.db_of(sctx)
    sql = (
        f"SELECT * FROM {db.quote(store.SAVED_CARDS)} WHERE {db.quote('tenant_id')} = ? "
        f"AND {db.quote('customer')} = ? AND {db.quote('status')} = ? ORDER BY {db.quote('id')} DESC"
    )
    rows = _wrapped(lambda: db.query(sql, [owner, customer, "active"]))
    return [_saved_card_of(row) for row in rows]


def _saved_card(p: Payments, ctx: Ctx, owner: Owner, id: int) -> SavedCard:
    sctx = p.in_(ctx, owner)
    row = _first_where(sctx, store.SAVED_CARDS, "*", {"tenant_id": owner, "id": id, "status": "active"})
    if row is None:
        raise err_not_found(f"saved card #{id}")
    return _saved_card_of(row)


def delete_saved_card(p: Payments, id: int, ctx: Ctx = background) -> None:
    """Forget a saved card (the token is erased)."""
    owner = p.owner(ctx)
    card = _saved_card(p, ctx, owner, id)
    sctx = p.in_(ctx, owner)
    db = store.db_of(sctx)
    _wrapped(
        lambda: db.update(
            store.SAVED_CARDS,
            {"status": "deleted", "token": None, "updated_at": store.now(sctx)},
            f"{db.quote('id')} = ?",
            [card.id],
        )
    )


def charge_saved_card(
    p: Payments, card_id: int, request: CheckoutRequest, ctx: Ctx = background
) -> StartedPayment:
    """Charge saved card card_id; the request's customer id must be the card's customer. It runs
    on the gateway that saved the card and is stored like any checkout."""
    owner = p.owner(ctx)
    card = _saved_card(p, ctx, owner, card_id)
    if request.customer.id is None or request.customer.id != card.customer:
        raise err_invalid_request("the card belongs to another customer")
    crypt = p.egypay().encrypter()
    try:
        token = crypt.decrypt_string(card.token or "")
    except Exception as error:
        raise err_config(f"cannot decrypt a card token: {error}") from error
    instrument = new_card_token(
        token,
        kind=card.kind,
        provider_customer=card.provider_customer,
        last_four=card.last_four,
        brand=card.brand,
    )
    return p.start(ctx, owner, card.provider, request, instrument)


__all__ = [
    "PROVIDER_CUSTOMERS",
    "ExtrasState",
    "SavedCard",
    "charge_saved_card",
    "customer_id_of",
    "delete_saved_card",
    "keep_card",
    "known_provider_customer",
    "look_up_card",
    "new_extras",
    "saved_cards",
    "with_provider_customer",
]
