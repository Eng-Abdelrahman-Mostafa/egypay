"""The transactional outbox: events are written in the transaction that changed the payment and
delivered once it committed; a failed delivery is retried by deliver_outbox."""

from __future__ import annotations

import dataclasses
import math
from dataclasses import dataclass, field
from datetime import timedelta
from typing import TYPE_CHECKING, Any

from egypay.gateway.ctx import Ctx
from egypay.gateway.errors import err_not_found
from egypay.gateway.json import JsonNumber
from egypay.gateway.money import Money, parse_currency
from egypay.gateway.scope import Owner
from egypay.gateway.status import Status, parse_status
from egypay.store import store

if TYPE_CHECKING:
    from egypay.events import EgypayEvent
    from egypay.payments import Payments, Update
    from egypay.store.store import OutboxEntry, PaymentRefund, PaymentTransaction, Source

_OUTBOX_STALE_SECONDS = 300
"""An outbox row claimed this long ago by a worker that never finished is claimed again."""

_OUTBOX_MAX_ATTEMPTS = 25
"""An outbox row that failed this many deliveries stops being retried."""


def _message_of(error: object) -> str:
    return str(error)


@dataclass
class OutboxRows:
    """The outbox rows a transaction wrote, to deliver once it committed."""

    ids: list[int] = field(default_factory=list)

    def write(
        self, ctx: Ctx, payment: PaymentTransaction, kind: str, dedupe_key: str, payload: dict[str, Any]
    ) -> None:
        id_ = store.insert_outbox(ctx, payment.tenant_id, payment.id, kind, dedupe_key, payload)
        if id_ is not None:
            self.ids.append(id_)

    def status_changed(
        self,
        ctx: Ctx,
        payment: PaymentTransaction,
        from_: Status,
        source: Source,
        refunded: Money | None,
        refund_reference: str | None,
        history: int,
    ) -> None:
        self.write(
            ctx,
            payment,
            "status_changed",
            f"change:{history}",
            {
                "from": from_,
                "to": payment.status,
                "source": source,
                "refunded_minor": None if refunded is None else refunded.minor,
                "refund_reference": refund_reference,
            },
        )
        self.mirror(ctx, payment, history)

    def mirror(self, ctx: Ctx, payment: PaymentTransaction, history: int) -> None:
        if payment.beneficiary_id == "" or store.is_mirror(payment):
            return
        self.write(ctx, payment, "mirror", f"mirror:{history}", {"beneficiary_id": payment.beneficiary_id})

    def mismatch(self, ctx: Ctx, payment: PaymentTransaction, u: Update, history: int) -> None:
        self.write(
            ctx,
            payment,
            "amount_mismatch",
            f"mismatch:{history}",
            {
                "received_minor": None if u.amount is None else u.amount.minor,
                "received_currency": None if u.amount is None else u.amount.currency,
                "reported_status": u.status,
                "source": u.source,
            },
        )

    def review(self, ctx: Ctx, payment: PaymentTransaction, reason: str, history: int) -> None:
        self.write(ctx, payment, "needs_review", f"review:{history}", {"reason": reason})


@dataclass
class DeliveryReport:
    """What deliver_outbox did: how many rows it tried and delivered."""

    tried: int = 0
    delivered: int = 0

    def __getitem__(self, key: str) -> int:
        value: int = getattr(self, key)
        return value


def deliver(p: Payments, ctx: Ctx, owner: Owner, o: OutboxRows) -> None:
    """Deliver the rows a committed transaction wrote; a failed delivery stays pending for
    deliver_outbox. Inside a caller's transaction the rows are delivered once it commits (and
    never when it rolls back, which removes them)."""
    if len(o.ids) == 0:
        return
    sctx = p.in_(ctx, owner)
    if store.in_transaction(sctx):
        try:
            store.db_of(sctx).after_commit(lambda: _deliver_now(p, ctx, owner, o))
        except Exception as error:
            p.egypay().log().error(
                "egypay could not defer an outbox delivery", {"owner": owner, "error": _message_of(error)}
            )
        return
    _deliver_now(p, ctx, owner, o)


def _deliver_now(p: Payments, ctx: Ctx, owner: Owner, o: OutboxRows) -> None:
    for id_ in o.ids:
        try:
            _deliver_one(p, ctx, owner, id_)
        except Exception as error:
            p.egypay().log().error(
                "egypay could not deliver an outbox row",
                {"owner": owner, "outbox": str(id_), "error": _message_of(error)},
            )


def _deliver_one(p: Payments, ctx: Ctx, owner: Owner, id_: int) -> bool:
    sctx = p.in_(ctx, owner)
    entry = store.claim_outbox(sctx, id_, _OUTBOX_STALE_SECONDS)
    if entry is None:
        return False
    delivery_error: Exception | None = None
    try:
        _dispatch_entry(p, ctx, entry)
    except Exception as error:
        delivery_error = error
    store.finish_outbox(
        sctx, id_, None if delivery_error is None else _message_of(delivery_error), _OUTBOX_MAX_ATTEMPTS
    )
    if delivery_error is not None:
        p.egypay().log().warn(
            "egypay outbox delivery failed; it will be retried",
            {"outbox": str(id_), "kind": entry.kind, "error": _message_of(delivery_error)},
        )
    return delivery_error is None


def _payload_text(payload: dict[str, Any], key: str) -> str | None:
    v = payload.get(key)
    return v if isinstance(v, str) else None


def _payload_int(payload: dict[str, Any], key: str) -> int | None:
    v = payload.get(key)
    if isinstance(v, JsonNumber):
        return v.to_big_int()
    if isinstance(v, bool):
        return None
    if isinstance(v, int):
        return v
    if isinstance(v, float) and math.isfinite(v):
        return math.trunc(v)
    return None


def _status_or(text: str | None, fallback: Status) -> Status:
    if text is None:
        return fallback
    try:
        return parse_status(text)
    except Exception:
        return fallback


def _dispatch_entry(p: Payments, ctx: Ctx, entry: OutboxEntry) -> None:
    from egypay import events as _events
    from egypay import scope as _scope

    owner: Owner = entry.tenant_id
    sctx = p.in_(ctx, owner)
    payload = store.outbox_payload(entry)
    found = store.find_id(sctx, entry.payment_transaction_id)
    if found is None:
        raise err_not_found(f"payment #{entry.payment_transaction_id}")
    payment: PaymentTransaction = dataclasses.replace(found)
    events = _events.Pending()
    match entry.kind:
        case "status_changed":
            from_ = _status_or(_payload_text(payload, "from"), payment.status)
            # The event describes this change, even if the payment moved on since.
            payment.status = _status_or(_payload_text(payload, "to"), payment.status)
            source = store.parse_source(_payload_text(payload, "source") or "") or "manual"
            minor = _payload_int(payload, "refunded_minor")
            refunded = None if minor is None else Money(minor=minor, currency=payment.amount.currency)
            refund: PaymentRefund | None = None
            reference = _payload_text(payload, "refund_reference")
            if reference is not None:
                refund = store.find_refund(sctx, entry.tenant_id, reference)
            events.status_changed(payment, from_, source, refunded, refund)
        case "amount_mismatch":
            received: Money | None = None
            minor = _payload_int(payload, "received_minor")
            code = _payload_text(payload, "received_currency")
            if minor is not None and code is not None:
                received = Money(minor=minor, currency=parse_currency(code))
            reported = _status_or(_payload_text(payload, "reported_status"), Status.PENDING)
            source = store.parse_source(_payload_text(payload, "source") or "") or "webhook"
            events.push(_events.AmountMismatch(payment, payment.amount, received, reported, source))
        case "needs_review":
            events.push(_events.PaymentNeedsReview(payment, _payload_text(payload, "reason") or ""))
        case "mirror":
            _sync_mirror(p, ctx, payment)
            return
        case _:
            p.egypay().log().warn("egypay skipped an unknown outbox row", {"kind": entry.kind})
            return
    e = p.egypay()

    def send(c: Ctx, event: EgypayEvent) -> None:
        e.dispatch(event, c)

    def log(err: object) -> None:
        e.log().error("an egypay event listener failed", {"error": _message_of(err)})

    error = _events.listener_error(events.dispatch(_scope.with_tenant(ctx, owner), send, log))
    if error is not None:
        raise error


def _sync_mirror(p: Payments, ctx: Ctx, central: PaymentTransaction) -> None:
    """Copy a payment the central application collected on a tenant's behalf into the tenant's
    records (the tenant sees it, and its events, as its own)."""
    from egypay import payments as _payments

    if central.beneficiary_id == "":
        return
    tenant: Owner = central.beneficiary_id
    tctx = p.in_(ctx, tenant)
    mirror = store.find_mirror(tctx, tenant, central.reference)
    if mirror is None:
        store.insert_mirror(tctx, tenant, central)
        mirror = store.find_mirror(tctx, tenant, central.reference)
        if mirror is None:
            raise err_not_found("mirror of `" + central.reference + "`")
    u = _payments.status_update(central.status, "mirror")
    u.refunded = central.refunded
    u.transaction_id = central.transaction_id
    u.provider_reference = central.provider_reference
    u.method = central.method
    u.note = "collected by the central application as " + central.reference
    p.apply(ctx, tenant, mirror.id, u)


def deliver_outbox(p: Payments, ctx: Ctx, older_than_ms: int, limit: int) -> DeliveryReport:
    """Deliver the service owner's events whose delivery failed (rows last touched more than
    older_than_ms ago, at most limit); how many rows it tried and delivered."""
    owner = p.owner(ctx)
    before = store.now(ctx) - timedelta(milliseconds=older_than_ms)
    rows = store.pending_outbox(p.in_(ctx, owner), owner, before, limit)
    delivered = 0
    for row in rows:
        try:
            if _deliver_one(p, ctx, owner, row.id):
                delivered += 1
        except Exception:
            pass  # counted as not delivered
    return DeliveryReport(tried=len(rows), delivered=delivered)


__all__ = ["DeliveryReport", "OutboxRows", "deliver", "deliver_outbox"]
