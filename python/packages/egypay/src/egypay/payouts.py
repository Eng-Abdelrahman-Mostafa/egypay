"""Payouts: sending money out (a seller's earnings, a refund to a wallet).

PayoutGateway is the driver interface; FakePayouts is the only built-in driver. No Egyptian
gateway publishes a payout API whose request and callback signatures can be verified against
official code, so egypay ships no real payout driver yet: implement the interface for your
provider and register it with Egypay.extend_payouts.

Payouts stores every payout (payment_payouts) under an idempotency key before calling the
provider, so a retried request never pays twice, and keeps the destination encrypted with the
application key.
"""

from __future__ import annotations

from collections.abc import Callable
from dataclasses import dataclass
from datetime import datetime
from typing import TYPE_CHECKING, Any, Literal, Protocol, TypeAlias, TypeVar

from egypay.db.database import to_big_int, to_date, to_text
from egypay.gateway.checkout import new_reference
from egypay.gateway.config import DriverConfig
from egypay.gateway.ctx import Ctx, background
from egypay.gateway.errors import (
    EgypayError,
    err_config,
    err_idempotency_conflict,
    err_invalid_request,
    err_not_found,
)
from egypay.gateway.money import Money, money, money_string, parse_currency
from egypay.gateway.scope import Owner
from egypay.store import store

if TYPE_CHECKING:
    from egypay.payments import Payments

T = TypeVar("T")


def destination_hint(destination: str) -> str:
    """The destination's last four characters after an ellipsis."""
    return "…" + destination[max(len(destination) - 4, 0) :]


class PayoutRequest:
    """Where a payout goes. Its repr masks the destination."""

    def __init__(
        self,
        amount: Money,
        method: str,
        destination: str,
        idempotency_key: str,
        recipient_name: str | None = None,
        options: dict[str, Any] | None = None,
    ) -> None:
        self.amount = amount
        self.method = method
        """wallet, bank, card, instapay, ... (the driver decides what it accepts)."""
        self.destination = destination
        """The recipient's account: wallet number, IBAN, card token. Stored encrypted."""
        self.idempotency_key = idempotency_key
        """The same key returns the first payout."""
        self.recipient_name = recipient_name
        self.options: dict[str, Any] = {} if options is None else options
        """Driver-specific fields (bank code, ...)."""

    def with_recipient_name(self, name: str) -> PayoutRequest:
        """Set the recipient's name."""
        self.recipient_name = name
        return self

    def __str__(self) -> str:
        return (
            f"PayoutRequest{{amount: {money_string(self.amount)}, method: {self.method}, "
            f"destination: {destination_hint(self.destination)}, idempotency_key: {self.idempotency_key}}}"
        )

    def __repr__(self) -> str:
        return self.__str__()


def new_payout_request(amount: Money, method: str, destination: str, key: str) -> PayoutRequest:
    """A payout of amount by method to destination, idempotent on key."""
    return PayoutRequest(amount, method, destination, key)


PayoutStatus: TypeAlias = Literal["pending", "succeeded", "failed"]
"""A payout's state at the provider."""

PAYOUT_PENDING: PayoutStatus = "pending"
"""Accepted, not finished."""
PAYOUT_SUCCEEDED: PayoutStatus = "succeeded"
"""The money arrived."""
PAYOUT_FAILED: PayoutStatus = "failed"
"""Refused or reversed."""


def parse_payout_status(value: str) -> PayoutStatus:
    """A stored status (anything unknown is pending)."""
    if value == "succeeded":
        return "succeeded"
    if value == "failed":
        return "failed"
    return "pending"


@dataclass
class PayoutResult:
    """What a payout driver reports."""

    status: PayoutStatus
    provider_reference: str | None
    """The provider's id for the transfer."""
    raw: Any
    """The provider's answer, redacted."""


class PayoutGateway(Protocol):
    """A payout provider."""

    def name(self) -> str:
        """The driver name."""
        ...

    def send(self, ctx: Ctx, config: DriverConfig, reference: str, request: PayoutRequest) -> PayoutResult:
        """Send money; reference is egypay's unique reference for this payout (send it as the
        provider's merchant transfer id so a retry is recognised)."""
        ...

    def status(
        self, ctx: Ctx, config: DriverConfig, reference: str, provider_reference: str | None
    ) -> PayoutResult:
        """Ask the provider for a payout's state."""
        ...


@dataclass
class SentPayout:
    """A payout FakePayouts sent."""

    reference: str
    request: PayoutRequest


class FakePayouts:
    """An in-memory payout driver for tests."""

    def __init__(self) -> None:
        self._sent: list[SentPayout] = []
        self._statuses: dict[str, PayoutStatus] = {}
        self._fail_next: BaseException | None = None

    def fail_next(self, error: BaseException) -> None:
        """Make the next call fail with error."""
        self._fail_next = error

    def set_status(self, reference: str, status: PayoutStatus) -> None:
        """Make status checks (and sends) of reference report status."""
        self._statuses[reference] = status

    def sent(self) -> list[SentPayout]:
        """The payouts sent."""
        return list(self._sent)

    def name(self) -> str:
        return "fake"

    def _take(self) -> None:
        error = self._fail_next
        self._fail_next = None
        if error is not None:
            raise error

    def _status(self, reference: str) -> PayoutStatus:
        return self._statuses.get(reference, "pending")

    def send(self, ctx: Ctx, config: DriverConfig, reference: str, request: PayoutRequest) -> PayoutResult:
        self._take()
        copied = PayoutRequest(
            request.amount,
            request.method,
            request.destination,
            request.idempotency_key,
            request.recipient_name,
            dict(request.options),
        )
        self._sent.append(SentPayout(reference=reference, request=copied))
        status = self._status(reference)
        return PayoutResult(
            status=status, provider_reference="fake_payout_" + reference, raw={"status": status}
        )

    def status(
        self, ctx: Ctx, config: DriverConfig, reference: str, provider_reference: str | None
    ) -> PayoutResult:
        self._take()
        return PayoutResult(status=self._status(reference), provider_reference=None, raw=None)


def new_fake_payouts() -> FakePayouts:
    """A fresh fake."""
    return FakePayouts()


def built_in_payouts() -> list[PayoutGateway]:
    """The built-in payout drivers (internal)."""
    return [FakePayouts()]


@dataclass(frozen=True, repr=False)
class Payout:
    """A stored payout (a payment_payouts row). The destination is never serialized."""

    id: int
    tenant_id: str
    """The owner ('' for central)."""
    provider: str
    """The gateway config name."""
    reference: str
    """egypay's reference (po_...)."""
    idempotency_key: str
    amount_minor: int
    currency: str
    method: str
    destination: str
    """The destination, encrypted (not serialized)."""
    destination_hint: str | None
    """A masked destination for display (...1234)."""
    status: str
    """pending, succeeded or failed."""
    provider_reference: str | None
    raw: str | None
    """The provider's answer."""
    last_error: str | None
    completed_at: datetime | None
    created_at: datetime | None
    updated_at: datetime | None

    def amount(self) -> Money:
        """The payout's amount."""
        return money(self.amount_minor, parse_currency(self.currency))

    def payout_status(self) -> PayoutStatus:
        """The payout's status."""
        return parse_payout_status(self.status)

    def to_json(self) -> dict[str, Any]:
        """The payout as JSON (no destination)."""

        def at(d: datetime | None) -> str | None:
            return None if d is None else store.rfc3339_nano(d)

        return {
            "id": self.id,
            "tenant_id": self.tenant_id,
            "provider": self.provider,
            "reference": self.reference,
            "idempotency_key": self.idempotency_key,
            "amount_minor": self.amount_minor,
            "currency": self.currency,
            "method": self.method,
            "destination_hint": self.destination_hint,
            "status": self.status,
            "provider_reference": self.provider_reference,
            "raw": self.raw,
            "last_error": self.last_error,
            "completed_at": at(self.completed_at),
            "created_at": at(self.created_at),
            "updated_at": at(self.updated_at),
        }

    def __repr__(self) -> str:
        return f"Payout{{reference: {self.reference}, status: {self.status}, destination: [redacted]}}"

    def __str__(self) -> str:
        return self.__repr__()


def _payout_of(row: dict[str, Any]) -> Payout:
    return Payout(
        id=to_big_int(row.get("id")),
        tenant_id=to_text(row.get("tenant_id")) or "",
        provider=to_text(row.get("provider")) or "",
        reference=to_text(row.get("reference")) or "",
        idempotency_key=to_text(row.get("idempotency_key")) or "",
        amount_minor=to_big_int(row.get("amount_minor")),
        currency=to_text(row.get("currency")) or "",
        method=to_text(row.get("method")) or "",
        destination=to_text(row.get("destination")) or "",
        destination_hint=to_text(row.get("destination_hint")),
        status=to_text(row.get("status")) or "",
        provider_reference=to_text(row.get("provider_reference")),
        raw=to_text(row.get("raw")),
        last_error=to_text(row.get("last_error")),
        completed_at=to_date(row.get("completed_at")),
        created_at=to_date(row.get("created_at")),
        updated_at=to_date(row.get("updated_at")),
    )


def _wrapped(fn: Callable[[], T]) -> T:
    try:
        return fn()
    except Exception as error:
        raise store.wrap_error(error) from error


def _is_ambiguous(error: object) -> bool:
    return isinstance(error, EgypayError) and error.is_ambiguous()


def _message_of(error: object) -> str:
    return str(error)


class Payouts:
    """Stored, idempotent payouts for one scope."""

    def __init__(self, payments: Payments) -> None:
        self.payments = payments

    def _find_by(self, ctx: Ctx, owner: Owner, column: str, value: str) -> Payout | None:
        sctx = self.payments.in_(ctx, owner)
        db = store.db_of(sctx)
        sql = (
            f"SELECT * FROM {db.quote(store.PAYOUTS)} WHERE {db.quote('tenant_id')} = ? "
            f"AND {db.quote(column)} = ? LIMIT 1"
        )
        row = _wrapped(lambda: db.first(sql, [owner, value]))
        return _payout_of(row) if row is not None else None

    def find(self, reference: str, ctx: Ctx = background) -> Payout | None:
        """The payout with an egypay reference (None when there is none)."""
        return self._find_by(ctx, self.payments.owner(ctx), "reference", reference)

    def _find_or_fail(self, ctx: Ctx, reference: str) -> Payout:
        payout = self.find(reference, ctx)
        if payout is None:
            raise err_not_found("payout `" + reference + "`")
        return payout

    def send(self, provider: str, request: PayoutRequest, ctx: Ctx = background) -> Payout:
        """Send a payout through provider. The same idempotency key returns the first payout
        without calling the provider again (a different amount, currency or destination is
        idempotency_conflict). A provider error that leaves the outcome unknown keeps the payout
        pending for sync (and is raised); a clear refusal marks it failed."""
        if request.amount.minor <= 0:
            raise err_invalid_request("a payout must be positive")
        if request.idempotency_key == "" or request.destination == "":
            raise err_invalid_request("a payout needs a destination and an idempotency key")
        p = self.payments
        owner = p.owner(ctx)
        driver = p.driver_for(owner, provider, ctx)
        config = driver.config()
        g = p.egypay().payout_gateway(config.driver)
        crypt = p.egypay().encrypter()

        def conflict(existing: Payout) -> Payout:
            same: str | None
            try:
                same = crypt.decrypt_string(existing.destination)
            except Exception:
                same = None
            if (
                existing.amount_minor != request.amount.minor
                or existing.currency != request.amount.currency
                or same is None
                or same != request.destination
            ):
                raise err_idempotency_conflict(request.idempotency_key)
            return existing

        existing = self._find_by(ctx, owner, "idempotency_key", request.idempotency_key)
        if existing is not None:
            return conflict(existing)

        # As every provider call: refused inside a database transaction, before anything is
        # stored, so a refused send leaves no payout behind.
        driver.outside()
        reference = "po_" + new_reference()[4:]
        try:
            destination = crypt.encrypt_string(request.destination)
        except Exception as error:
            raise err_config(f"cannot encrypt a payout destination: {_message_of(error)}") from error
        sctx = p.in_(ctx, owner)
        at = store.now(sctx)
        db = store.db_of(sctx)
        inserted = _wrapped(
            lambda: db.insert_or_ignore(
                store.PAYOUTS,
                {
                    "tenant_id": owner,
                    "provider": provider,
                    "reference": reference,
                    "idempotency_key": request.idempotency_key,
                    "amount_minor": request.amount.minor,
                    "currency": request.amount.currency,
                    "method": request.method,
                    "destination": destination,
                    "destination_hint": destination_hint(request.destination),
                    "status": PAYOUT_PENDING,
                    "created_at": at,
                    "updated_at": at,
                },
            )
        )
        if inserted == 0:
            # Lost a race on the idempotency key.
            raced = self._find_by(ctx, owner, "idempotency_key", request.idempotency_key)
            if raced is None:
                raise err_idempotency_conflict(request.idempotency_key)
            return conflict(raced)

        result: PayoutResult | None = None
        send_error: Exception | None = None
        try:
            result = g.send(ctx, config, reference, request)
        except Exception as error:
            send_error = error
        values: dict[str, Any] = {}
        finished = False
        if result is not None:
            values["status"] = result.status
            values["provider_reference"] = result.provider_reference
            values["raw"] = store.json_text(result.raw)
            finished = result.status != PAYOUT_PENDING
        elif _is_ambiguous(send_error):
            values["last_error"] = _message_of(send_error)
        else:
            values["status"] = PAYOUT_FAILED
            values["last_error"] = _message_of(send_error)
        self._update(ctx, owner, reference, values, finished)
        if result is None:
            assert send_error is not None
            raise send_error
        return self._find_or_fail(ctx, reference)

    def _update(self, ctx: Ctx, owner: Owner, reference: str, values: dict[str, Any], finished: bool) -> None:
        """Change a payout that is still pending (a finished payout never changes again)."""
        sctx = self.payments.in_(ctx, owner)
        at = store.now(sctx)
        if finished:
            values["completed_at"] = at
        values["updated_at"] = at
        db = store.db_of(sctx)
        where = f"{db.quote('tenant_id')} = ? AND {db.quote('reference')} = ? AND {db.quote('status')} = ?"
        _wrapped(lambda: db.update(store.PAYOUTS, values, where, [owner, reference, PAYOUT_PENDING]))

    def sync(self, reference: str, ctx: Ctx = background) -> Payout:
        """Ask the provider for a pending payout's state and record it (a finished payout never
        changes again)."""
        payout = self._find_or_fail(ctx, reference)
        if payout.payout_status() != PAYOUT_PENDING:
            return payout
        p = self.payments
        owner = p.owner(ctx)
        driver = p.driver_for(owner, payout.provider, ctx)
        g = p.egypay().payout_gateway(driver.config().driver)
        driver.outside()
        result = g.status(ctx, driver.config(), payout.reference, payout.provider_reference)
        self._update(
            ctx,
            owner,
            reference,
            {"status": result.status, "raw": store.json_text(result.raw)},
            result.status != PAYOUT_PENDING,
        )
        return self._find_or_fail(ctx, reference)


__all__ = [
    "PAYOUT_FAILED",
    "PAYOUT_PENDING",
    "PAYOUT_SUCCEEDED",
    "FakePayouts",
    "Payout",
    "PayoutGateway",
    "PayoutRequest",
    "PayoutResult",
    "PayoutStatus",
    "Payouts",
    "SentPayout",
    "built_in_payouts",
    "destination_hint",
    "new_fake_payouts",
    "new_payout_request",
    "parse_payout_status",
]
