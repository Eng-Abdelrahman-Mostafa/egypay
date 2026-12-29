"""egypay's events and the dispatcher that receives them."""

from __future__ import annotations

from collections.abc import Callable
from dataclasses import dataclass, field
from typing import TYPE_CHECKING, Any, ClassVar, Protocol, TypeAlias

from egypay.gateway.ctx import Ctx
from egypay.gateway.errors import EgypayError, err_framework
from egypay.gateway.gateway import Dispute, WebhookEvent
from egypay.gateway.money import Money
from egypay.gateway.status import Status

if TYPE_CHECKING:
    from egypay.store.store import PaymentRefund, PaymentTransaction, Source


class EventDispatcher(Protocol):
    """Receives egypay's events. dispatch runs every listener for the event; a raised error makes
    the outbox deliver the event again later."""

    def dispatch(self, event: EgypayEvent, ctx: Ctx) -> None: ...


class _FuncDispatcher:
    def __init__(self, fn: Callable[[EgypayEvent, Ctx], Any]) -> None:
        self._fn = fn

    def dispatch(self, event: EgypayEvent, ctx: Ctx) -> None:
        self._fn(event, ctx)


def dispatcher_func(fn: Callable[[EgypayEvent, Ctx], Any]) -> EventDispatcher:
    """A function as an EventDispatcher."""
    return _FuncDispatcher(fn)


@dataclass(frozen=True)
class PaymentSucceeded:
    """A payment became paid."""

    name: ClassVar[str] = "PaymentSucceeded"
    payment: PaymentTransaction


@dataclass(frozen=True)
class PaymentAuthorized:
    """A payment was authorized (to capture later)."""

    name: ClassVar[str] = "PaymentAuthorized"
    payment: PaymentTransaction


@dataclass(frozen=True)
class PaymentFailed:
    """A payment failed."""

    name: ClassVar[str] = "PaymentFailed"
    payment: PaymentTransaction


@dataclass(frozen=True)
class PaymentExpired:
    """A payment expired unpaid."""

    name: ClassVar[str] = "PaymentExpired"
    payment: PaymentTransaction


@dataclass(frozen=True)
class PaymentCancelled:
    """A payment was cancelled."""

    name: ClassVar[str] = "PaymentCancelled"
    payment: PaymentTransaction


@dataclass(frozen=True)
class PaymentVoided:
    """A payment was voided."""

    name: ClassVar[str] = "PaymentVoided"
    payment: PaymentTransaction


@dataclass(frozen=True)
class PaymentRefunded:
    """(Part of) a payment was refunded. amount is what this change refunded (None when unknown);
    refund is egypay's refund row when the refund was made through egypay."""

    name: ClassVar[str] = "PaymentRefunded"
    payment: PaymentTransaction
    amount: Money | None
    refund: PaymentRefund | None


@dataclass(frozen=True)
class PaymentStatusChanged:
    """A payment moved from one status to another."""

    name: ClassVar[str] = "PaymentStatusChanged"
    payment: PaymentTransaction
    from_: Status
    to: Status
    source: Source


@dataclass(frozen=True)
class AmountMismatch:
    """The provider reported a settlement whose amount or currency differs from the payment's (or
    no amount); the payment was not settled."""

    name: ClassVar[str] = "AmountMismatch"
    payment: PaymentTransaction
    expected: Money
    received: Money | None
    reported_status: Status
    source: Source


@dataclass(frozen=True)
class PaymentNeedsReview:
    """A payment needs a person to look at it (paid twice, paid after failing…)."""

    name: ClassVar[str] = "PaymentNeedsReview"
    payment: PaymentTransaction
    reason: str


@dataclass(frozen=True)
class PaymentDisputed:
    """The provider reported a dispute (chargeback) on a payment."""

    name: ClassVar[str] = "PaymentDisputed"
    payment: PaymentTransaction
    dispute: Dispute
    amount: Money | None


@dataclass(frozen=True)
class WebhookReceived:
    """A verified webhook was stored (duplicate when its event was received before)."""

    name: ClassVar[str] = "WebhookReceived"
    provider: str
    tenant_id: str
    event: WebhookEvent
    duplicate: bool


@dataclass(frozen=True)
class WebhookRejected:
    """A webhook was refused (bad or missing signature, stale, unknown driver…)."""

    name: ClassVar[str] = "WebhookRejected"
    provider: str
    tenant_id: str
    reason: str
    status: int


EgypayEvent: TypeAlias = (
    PaymentSucceeded
    | PaymentAuthorized
    | PaymentFailed
    | PaymentExpired
    | PaymentCancelled
    | PaymentVoided
    | PaymentRefunded
    | PaymentStatusChanged
    | AmountMismatch
    | PaymentNeedsReview
    | PaymentDisputed
    | WebhookReceived
    | WebhookRejected
)
"""Every event egypay dispatches."""


@dataclass
class Pending:
    """Events collected during a transaction, to dispatch after it committed."""

    events: list[EgypayEvent] = field(default_factory=list)

    def push(self, event: EgypayEvent) -> None:
        self.events.append(event)

    def status_changed(
        self,
        payment: PaymentTransaction,
        from_: Status,
        source: Source,
        refunded: Money | None,
        refund: PaymentRefund | None,
    ) -> None:
        """The events of a status change (and the change itself when the status moved)."""
        match payment.status:
            case Status.PAID:
                self.events.append(PaymentSucceeded(payment))
            case Status.AUTHORIZED:
                self.events.append(PaymentAuthorized(payment))
            case Status.FAILED:
                self.events.append(PaymentFailed(payment))
            case Status.EXPIRED:
                self.events.append(PaymentExpired(payment))
            case Status.CANCELLED:
                self.events.append(PaymentCancelled(payment))
            case Status.VOIDED:
                self.events.append(PaymentVoided(payment))
            case Status.REFUNDED | Status.PARTIALLY_REFUNDED:
                self.events.append(PaymentRefunded(payment, refunded, refund))
        if from_ == payment.status:
            return
        self.events.append(PaymentStatusChanged(payment, from_, payment.status, source))

    def dispatch(
        self,
        ctx: Ctx,
        dispatch: Callable[[Ctx, EgypayEvent], Any],
        log: Callable[[BaseException], None],
    ) -> Exception | None:
        """Send every event; the first listener error (every event is tried)."""
        first: Exception | None = None
        for event in self.events:
            try:
                dispatch(ctx, event)
            except Exception as error:
                log(error)
                if first is None:
                    first = error
        return first


def listener_error(error: object) -> EgypayError | None:
    """A listener's error as an egypay error (egypay errors pass through)."""
    if error is None:
        return None
    if isinstance(error, EgypayError):
        return error
    return err_framework(f"an event listener failed: {error}", error)


__all__ = [
    "AmountMismatch",
    "EgypayEvent",
    "EventDispatcher",
    "PaymentAuthorized",
    "PaymentCancelled",
    "PaymentDisputed",
    "PaymentExpired",
    "PaymentFailed",
    "PaymentNeedsReview",
    "PaymentRefunded",
    "PaymentStatusChanged",
    "PaymentSucceeded",
    "PaymentVoided",
    "Pending",
    "WebhookReceived",
    "WebhookRejected",
    "dispatcher_func",
    "listener_error",
]
