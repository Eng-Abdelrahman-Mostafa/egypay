"""An in-memory driver for tests: checkouts redirect to
https://fake.egypay.test/checkout/<reference>, webhooks are signed with HMAC-SHA256 of the body in
the x-egypay-fake-signature header, and every call is recorded so tests can assert on it. Failures
can be scripted with :meth:`FakeGateway.fail_next` and :meth:`FakeGateway.fail_checkouts`.

Every method reads and updates the state under a lock, so concurrent callers see each change whole.
"""

from __future__ import annotations

import dataclasses
import threading
from collections.abc import Callable
from dataclasses import dataclass, field
from typing import Any

from egypay.gateway import (
    REDACTED,
    Action,
    BaseGateway,
    Capabilities,
    CardToken,
    Checkout,
    CheckoutRequest,
    ConfigKeys,
    Ctx,
    DriverConfig,
    Gateway,
    IncomingRequest,
    Inquiry,
    JsonNumber,
    Money,
    Operation,
    OperationResult,
    PaymentRef,
    RefundRequest,
    ReturnOutcome,
    Status,
    WebhookEvent,
    await_approval,
    byte_length,
    checkout_request_json,
    currency_facts,
    encode_json_bytes,
    err_decode,
    err_invalid_signature,
    err_missing_signature,
    err_provider,
    is_paid,
    is_reference_code,
    new_card_token,
    new_inquiry,
    new_webhook_event,
    parse_currency,
    parse_status,
    pointer,
    primary_method,
    redacted_value,
    redirect,
    reference_code,
    to_value,
    validate_checkout_request,
)
from egypay.signature import hex_eq, hmac_sha256_hex, sha256_hex

SIGNATURE_HEADER = "x-egypay-fake-signature"
"""The header carrying a fake webhook's signature."""

TEST_SECRET = "egypay-fake-webhook-secret"
"""The webhook secret of :func:`fake_config`."""


@dataclass
class Refund:
    """A refund the fake made."""

    reference: str
    amount: Money


@dataclass
class SavedCardCharge:
    """A charge of a saved card."""

    reference: str
    token: str


@dataclass
class _State:
    statuses: dict[str, Status] = field(default_factory=dict)
    amounts: dict[str, Money] = field(default_factory=dict)
    checkouts: list[CheckoutRequest] = field(default_factory=list)
    refunds: list[Refund] = field(default_factory=list)
    voids: list[str] = field(default_factory=list)
    inquiries: list[str] = field(default_factory=list)
    fail_next: BaseException | None = None
    fail_checkouts: BaseException | None = None
    cards: dict[str, CardToken] = field(default_factory=dict)
    charges: list[SavedCardCharge] = field(default_factory=list)


_I64_MAX = 2**63 - 1
_I64_MIN = -(2**63)


def fake_config() -> DriverConfig:
    """The fake driver's configuration with the test secret."""
    return DriverConfig("fake").credential("secret", TEST_SECRET)


def token_for(reference: str) -> str:
    """The card token a saving checkout of reference stores."""
    return "tok_" + reference


def webhook(secret: str, payload: Any) -> IncomingRequest:
    """A request carrying payload signed with secret."""
    body = encode_json_bytes(payload)
    sig = hmac_sha256_hex(secret, body)
    return (
        IncomingRequest.post(body)
        .with_header("content-type", "application/json")
        .with_header(SIGNATURE_HEADER, sig)
    )


def paid_webhook(reference: str, amount: Money) -> IncomingRequest:
    """A signed `paid` webhook for reference."""
    return webhook(
        TEST_SECRET,
        {
            "event_id": "evt_" + reference + "_paid",
            "reference": reference,
            "transaction_id": "txn_" + reference,
            "status": "paid",
            "amount_minor": amount.minor,
            "currency": amount.currency,
        },
    )


class FakeGateway(BaseGateway):
    """The fake driver. Its state lives in the instance; a fresh one is empty."""

    def __init__(self) -> None:
        super().__init__("fake")
        self._s = _State()
        self._lock = threading.RLock()

    def set_status(self, reference: str, status: Status | str) -> None:
        """Set what inquire reports for reference."""
        with self._lock:
            self._s.statuses[reference] = Status(status)

    def set_amount(self, reference: str, amount: Money) -> None:
        """Set the amount inquire reports for reference."""
        with self._lock:
            self._s.amounts[reference] = amount

    def fail_next(self, error: BaseException | None) -> None:
        """Make the next provider call fail with error."""
        with self._lock:
            self._s.fail_next = error

    def fail_checkouts(self, error: BaseException | None) -> None:
        """Make every checkout fail with error until :meth:`clear_checkout_failures`."""
        with self._lock:
            self._s.fail_checkouts = error

    def clear_checkout_failures(self) -> None:
        """Stop :meth:`fail_checkouts`."""
        with self._lock:
            self._s.fail_checkouts = None

    def saved_card_charges(self) -> list[SavedCardCharge]:
        """The saved-card charges made."""
        with self._lock:
            return [dataclasses.replace(c) for c in self._s.charges]

    def record_refund(self, reference: str, amount: Money) -> None:
        """Record a refund as if the fake had made it."""
        with self._lock:
            self._s.refunds.append(Refund(reference, amount))

    def checkouts(self) -> list[CheckoutRequest]:
        """The checkout requests made."""
        with self._lock:
            return list(self._s.checkouts)

    def refunds(self) -> list[Refund]:
        """The refunds made."""
        with self._lock:
            return [dataclasses.replace(r) for r in self._s.refunds]

    def voids(self) -> list[str]:
        """The references voided."""
        with self._lock:
            return list(self._s.voids)

    def inquiries(self) -> list[str]:
        """The references inquired."""
        with self._lock:
            return list(self._s.inquiries)

    def _take_failure(self) -> None:
        error = self._s.fail_next
        self._s.fail_next = None
        if error is not None:
            raise error

    def config_keys(self) -> ConfigKeys:
        return ConfigKeys(secrets=["secret"], options=[], required=["secret"])

    def capabilities(self) -> Capabilities:
        return Capabilities(
            operations=[
                Operation.CHECKOUT,
                Operation.INQUIRE,
                Operation.REFUND,
                Operation.VOID,
                Operation.CAPTURE,
                Operation.CANCEL,
                Operation.WEBHOOK,
                Operation.RETURN,
                Operation.CHARGE_SAVED_CARD,
            ],
            methods=["card", "wallet", "fawry_reference", "kiosk", "bnpl", "meeza"],
            signature_covers_outcome=True,
            signed_timestamp=False,
            partial_refunds=True,
            currencies=currency_facts(),
        )

    def checkout(self, ctx: Ctx, config: DriverConfig, request: CheckoutRequest) -> Checkout:
        """Record the request and redirect to the fake checkout page (or a reference code for
        reference-code methods)."""
        validate_checkout_request(request)
        with self._lock:
            if self._s.fail_checkouts is not None:
                raise self._s.fail_checkouts
            self._take_failure()
            self._s.checkouts.append(dataclasses.replace(request))
            v = request.options.get("save_card")
            if v is True or v == "true":
                self._s.cards[request.reference] = new_card_token(
                    token_for(request.reference), last_four="4242", brand="visa"
                )
            if request.reference not in self._s.amounts:
                self._s.amounts[request.reference] = request.amount
        action: Action = redirect("https://fake.egypay.test/checkout/" + request.reference)
        method = primary_method(request)
        if method is not None and is_reference_code(method):
            network = "kiosk" if method.type == "kiosk" else "fawry"
            n = byte_length(request.reference) * 1000 + 7
            action = reference_code("9" + str(n).rjust(8, "0"), network, None, None)
        return Checkout(
            provider=config.name,
            reference=request.reference,
            provider_reference="fake_" + request.reference,
            status=Status.PENDING,
            action=action,
            amount=request.amount,
            raw_request=to_value(checkout_request_json(request)),
            raw_response={"id": "fake_" + request.reference},
        )

    def inquire(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> Inquiry:
        """Report the scripted status (pending by default), with the fake's refunds applied."""
        with self._lock:
            self._take_failure()
            self._s.inquiries.append(payment.reference)
            status = self._s.statuses.get(payment.reference, Status.PENDING)
            amount = self._s.amounts.get(payment.reference, payment.amount)
            refunded = 0
            for r in self._s.refunds:
                if r.reference == payment.reference:
                    refunded += r.amount.minor
            card = self._s.cards.get(payment.reference)
        if refunded > 0 and is_paid(status):
            status = Status.REFUNDED if refunded >= amount.minor else Status.PARTIALLY_REFUNDED
        inquiry = new_inquiry(status, str(status))
        if is_paid(status) and card is not None:
            inquiry.card = dataclasses.replace(card)
        if refunded > 0:
            inquiry.refunded = Money(refunded, amount.currency)
        inquiry.reference = payment.reference
        inquiry.provider_reference = "fake_" + payment.reference
        inquiry.transaction_id = "txn_" + payment.reference
        inquiry.amount = amount
        inquiry.raw = {"status": str(status)}
        return inquiry

    def charge_saved(
        self, ctx: Ctx, config: DriverConfig, request: CheckoutRequest, card: CardToken
    ) -> Checkout:
        """Charge a token made by a saving checkout (tok_...): the payment is paid at once."""
        with self._lock:
            self._take_failure()
            if not card.token.startswith("tok_"):
                raise err_provider(config.name, 422, "invalid_token", "unknown card token")
            self._s.charges.append(SavedCardCharge(request.reference, card.token))
            self._s.checkouts.append(dataclasses.replace(request))
            self._s.amounts[request.reference] = request.amount
            self._s.statuses[request.reference] = Status.PAID
        return Checkout(
            provider=config.name,
            reference=request.reference,
            provider_reference="fake_" + request.reference,
            status=Status.PAID,
            action=await_approval("saved_card", None),
            amount=request.amount,
            raw_request={"reference": request.reference, "token": REDACTED},
            raw_response={"status": "paid"},
        )

    def refund(
        self, ctx: Ctx, config: DriverConfig, payment: PaymentRef, request: RefundRequest
    ) -> OperationResult:
        """Record the refund."""
        with self._lock:
            self._take_failure()
            self.record_refund(payment.reference, request.amount)
        return OperationResult(
            status="succeeded",
            provider_id="fake_refund_" + request.refund_reference,
            amount=request.amount,
            raw={"refunded": request.amount.minor},
        )

    def void(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> OperationResult:
        """Record the void."""
        with self._lock:
            self._take_failure()
            self._s.voids.append(payment.reference)
        return OperationResult(
            status="succeeded",
            provider_id="fake_void_" + payment.reference,
            amount=payment.amount,
            raw={"voided": True},
        )

    def capture(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef, amount: Money) -> OperationResult:
        """Capture amount."""
        with self._lock:
            self._take_failure()
        return OperationResult(
            status="succeeded",
            provider_id="fake_capture_" + payment.reference,
            amount=amount,
            raw={"captured": amount.minor},
        )

    def cancel(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> OperationResult:
        """Mark the payment cancelled at the fake."""
        with self._lock:
            self._take_failure()
            self.set_status(payment.reference, Status.CANCELLED)
        return OperationResult(
            status="succeeded", provider_id=None, amount=payment.amount, raw={"cancelled": True}
        )

    def parse_webhook(self, ctx: Ctx, config: DriverConfig, request: IncomingRequest) -> WebhookEvent:
        """Verify the HMAC-SHA256 signature and read the event."""
        secret = config.secret("secret")
        received = request.header(SIGNATURE_HEADER)
        if received is None:
            raise err_missing_signature(config.name)
        if not hex_eq(hmac_sha256_hex(secret, request.body), received):
            raise err_invalid_signature(config.name)
        payload = request.json(config.name)

        def get(key: str) -> str | None:
            found = pointer(payload, "/" + key)
            return found.value if found.found and isinstance(found.value, str) else None

        raw = get("status")
        if raw is None:
            raise err_decode(config.name, "`status` is missing")
        status = parse_status(raw)
        currency = "EGP"
        code = get("currency")
        if code is not None:
            currency = parse_currency(code)
        event_id = get("event_id")
        event = new_webhook_event(
            config.name, status, str(status), event_id if event_id is not None else sha256_hex(request.body)
        )
        kind = get("kind")
        if kind == "refund":
            event.kind = "refund"
        elif kind == "void":
            event.kind = "void"
        event.reference = get("reference")
        event.transaction_id = get("transaction_id")
        if event.reference is not None:
            event.provider_reference = "fake_" + event.reference
        minor = pointer(payload, "/amount_minor").value
        if isinstance(minor, JsonNumber):
            n = minor.to_big_int()
            if n is not None and _I64_MIN <= n <= _I64_MAX:
                event.amount = Money(n, currency)
        token = get("card_token")
        if token is not None:
            event.card = new_card_token(token, last_four=get("card_last_four"), brand=get("card_brand"))
        event.raw = redacted_value(payload, config.secret_values())
        return event

    def verify_return(self, ctx: Ctx, config: DriverConfig, request: IncomingRequest) -> ReturnOutcome:
        """Read the reference; the fake doesn't sign returns."""
        return ReturnOutcome(
            reference=request.fields().get("reference"), provider_reference=None, verified=False
        )


def new_fake() -> FakeGateway:
    """A fake driver with empty state."""
    return FakeGateway()


CONSTRUCTORS: dict[str, Callable[[], Gateway]] = {
    "fake": FakeGateway,
}
