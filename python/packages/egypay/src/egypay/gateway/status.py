"""A payment's status and the forward-only transitions between statuses."""

from __future__ import annotations

from enum import StrEnum

from egypay.gateway.errors import err_invalid_request


class Status(StrEnum):
    """A payment's status."""

    PENDING = "pending"
    REQUIRES_ACTION = "requires_action"
    AUTHORIZED = "authorized"
    PAID = "paid"
    PARTIALLY_REFUNDED = "partially_refunded"
    REFUNDED = "refunded"
    VOIDED = "voided"
    FAILED = "failed"
    EXPIRED = "expired"
    CANCELLED = "cancelled"


ALL_STATUSES: tuple[Status, ...] = (
    Status.PENDING,
    Status.REQUIRES_ACTION,
    Status.AUTHORIZED,
    Status.PAID,
    Status.PARTIALLY_REFUNDED,
    Status.REFUNDED,
    Status.VOIDED,
    Status.FAILED,
    Status.EXPIRED,
    Status.CANCELLED,
)


def parse_status(value: str) -> Status:
    """Parse a status name."""
    if value in ALL_STATUSES:
        return Status(value)
    raise err_invalid_request(f"`{value}` is not a payment status")


def is_paid(s: str) -> bool:
    """Paid, partially refunded or refunded: money arrived."""
    return s in ("paid", "partially_refunded", "refunded")


def is_open(s: str) -> bool:
    """Pending, requires action or authorized."""
    return s in ("pending", "requires_action", "authorized")


def is_unsuccessful(s: str) -> bool:
    """Failed, expired, cancelled or voided."""
    return s in ("failed", "expired", "cancelled", "voided")


def _rank(s: str) -> int:
    match s:
        case "pending":
            return 0
        case "requires_action":
            return 1
        case "authorized":
            return 2
        case "failed" | "expired" | "cancelled":
            return 3
        case "paid":
            return 4
        case "partially_refunded":
            return 5
    return 6


def can_transition(from_: str, to: str) -> bool:
    """Whether a payment may move from one status to another (forward only, R5)."""
    if from_ == to:
        return False
    match from_:
        case "refunded" | "voided":
            return False
        case "failed" | "expired" | "cancelled":
            return to in ("authorized", "paid")
        case "paid" | "partially_refunded":
            return to in ("partially_refunded", "refunded", "voided")
        case "authorized":
            return to not in ("pending", "requires_action")
    return _rank(to) > _rank(from_)
