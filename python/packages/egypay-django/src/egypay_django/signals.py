"""egypay's events as Django signals.

Every event is sent twice: on the signal of its own type (``payment_succeeded``…) and on the
generic :data:`egypay_event`. The sender is the event's class (``egypay.PaymentSucceeded``…); the
receivers get ``event`` (the egypay event) and ``ctx`` (the egypay context) as keyword arguments::

    from django.dispatch import receiver
    from egypay_django.signals import payment_succeeded

    @receiver(payment_succeeded)
    def paid(sender, event, ctx, **kwargs):
        Order.objects.filter(reference=event.payment.reference).update(paid=True)

Signals are sent after the database transaction that produced the event committed. A receiver
that raises makes the delivery fail: egypay keeps the event in its outbox and the
``egypay_outbox`` command delivers it again later (every receiver of that event runs again, so
make receivers idempotent).
"""

from __future__ import annotations

from typing import Any

from django.dispatch import Signal
from egypay.events import EgypayEvent, EventDispatcher, dispatcher_func
from egypay.gateway.ctx import Ctx

__all__ = [
    "SIGNALS",
    "DjangoEventDispatcher",
    "amount_mismatch",
    "egypay_event",
    "payment_authorized",
    "payment_cancelled",
    "payment_disputed",
    "payment_expired",
    "payment_failed",
    "payment_needs_review",
    "payment_refunded",
    "payment_status_changed",
    "payment_succeeded",
    "payment_voided",
    "webhook_received",
    "webhook_rejected",
]

egypay_event = Signal()
"""Every egypay event (``event``, ``ctx``)."""

payment_succeeded = Signal()
"""A payment became paid (``event.payment``)."""
payment_authorized = Signal()
"""A payment was authorized, to capture later."""
payment_failed = Signal()
"""A payment failed."""
payment_expired = Signal()
"""A payment expired unpaid."""
payment_cancelled = Signal()
"""A payment was cancelled."""
payment_voided = Signal()
"""A payment was voided."""
payment_refunded = Signal()
"""(Part of) a payment was refunded (``event.amount``, ``event.refund``)."""
payment_status_changed = Signal()
"""A payment moved from one status to another (``event.from_``, ``event.to``, ``event.source``)."""
amount_mismatch = Signal()
"""The provider reported a settlement of another amount; the payment was not settled."""
payment_needs_review = Signal()
"""A payment needs a person to look at it (``event.reason``)."""
payment_disputed = Signal()
"""The provider reported a dispute (chargeback)."""
webhook_received = Signal()
"""A verified webhook was stored (``event.duplicate`` when seen before)."""
webhook_rejected = Signal()
"""A webhook was refused (``event.reason``, ``event.status``)."""

SIGNALS: dict[str, Signal] = {
    "PaymentSucceeded": payment_succeeded,
    "PaymentAuthorized": payment_authorized,
    "PaymentFailed": payment_failed,
    "PaymentExpired": payment_expired,
    "PaymentCancelled": payment_cancelled,
    "PaymentVoided": payment_voided,
    "PaymentRefunded": payment_refunded,
    "PaymentStatusChanged": payment_status_changed,
    "AmountMismatch": amount_mismatch,
    "PaymentNeedsReview": payment_needs_review,
    "PaymentDisputed": payment_disputed,
    "WebhookReceived": webhook_received,
    "WebhookRejected": webhook_rejected,
}
"""The signal of each event, by the event's name."""


class DjangoEventDispatcher:
    """Sends each event to an optional dispatcher of the application, then as signals. Receivers
    run with ``Signal.send``: an error propagates, so the outbox delivers the event again."""

    def __init__(self, signals: bool = True, events: EventDispatcher | Any = None) -> None:
        self._signals = signals
        if events is None or hasattr(events, "dispatch"):
            self._events: EventDispatcher | None = events
        elif callable(events):
            self._events = dispatcher_func(events)
        else:
            raise TypeError("events must be an EventDispatcher or an (event, ctx) callable")

    def dispatch(self, event: EgypayEvent, ctx: Ctx) -> None:
        if self._events is not None:
            self._events.dispatch(event, ctx)
        if not self._signals:
            return
        sender = type(event)
        signal = SIGNALS.get(event.name)
        if signal is not None:
            signal.send(sender=sender, event=event, ctx=ctx)
        egypay_event.send(sender=sender, event=event, ctx=ctx)
