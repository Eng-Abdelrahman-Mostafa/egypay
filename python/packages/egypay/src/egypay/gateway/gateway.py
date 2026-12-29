"""The Gateway interface every driver implements, and the records its operations exchange."""

from __future__ import annotations

from abc import ABC, abstractmethod
from dataclasses import dataclass, field
from typing import Any, Literal, Protocol, TypeAlias

from egypay.gateway.checkout import Action, Checkout, CheckoutRequest, random_token
from egypay.gateway.config import ConfigKeys, DriverConfig
from egypay.gateway.ctx import Ctx
from egypay.gateway.errors import Operation, err_decode, err_invalid_request, err_unsupported
from egypay.gateway.form import QueryPair, parse_form
from egypay.gateway.json import Json, decode_json, value_text
from egypay.gateway.keys import KeyStore
from egypay.gateway.method import Method
from egypay.gateway.money import Money
from egypay.gateway.status import Status


@dataclass
class CurrencyFacts:
    """What a provider documents about currencies."""

    currencies: list[str] | None = None
    """Currencies it takes (None: not stated)."""
    minimums: dict[str, int] = field(default_factory=dict)
    """Documented minimum charge per currency, in minor units."""
    granularity: dict[str, int] = field(default_factory=dict)
    """Amounts must be a multiple of the step (minor units)."""
    method_currencies: dict[str, list[str]] = field(default_factory=dict)
    """Methods restricted to some currencies."""


def currency_facts(*currencies: str) -> CurrencyFacts:
    """Currency facts listing these currencies (none: not stated, `currencies` None)."""
    return CurrencyFacts(currencies=list(currencies) if currencies else None)


@dataclass
class Capabilities:
    """What a driver can do."""

    operations: list[Operation]
    """Operations with a provider API."""
    methods: list[str]
    """Methods the provider offers (kinds)."""
    signature_covers_outcome: bool
    """The webhook signature covers status and amount; when false an inquiry decides."""
    signed_timestamp: bool
    """Webhooks carry a signed timestamp checked against the tolerance."""
    partial_refunds: bool
    currencies: CurrencyFacts


def supports(c: Capabilities, op: Operation | str) -> bool:
    return op in c.operations


@dataclass
class PaymentRef:
    """An existing payment, for inquiries, refunds and voids."""

    reference: str
    provider_reference: str | None
    transaction_id: str | None
    amount: Money
    save_card_for: str | None = None
    """The customer the card should be saved for, when the payment asked."""


def require_provider_reference(p: PaymentRef, driver: str) -> str:
    """The provider's payment id, or invalid_request."""
    if p.provider_reference is None:
        raise err_invalid_request(f"`{driver}` needs the provider's payment id for `{p.reference}`")
    return p.provider_reference


def require_transaction_id(p: PaymentRef, driver: str) -> str:
    """The provider's transaction id, or invalid_request."""
    if p.transaction_id is None:
        raise err_invalid_request(
            f"`{driver}` needs the provider's transaction id for `{p.reference}`; inquire the payment first"
        )
    return p.transaction_id


Completion: TypeAlias = Literal["capture"]
"""A step the merchant takes before a payer-approved payment is paid."""


@dataclass
class CardToken:
    """A card (or other instrument) a provider saved for later charges."""

    token: str
    """The provider's token; a secret, stored encrypted."""
    last_four: str | None = None
    brand: str | None = None
    expiry_month: int | None = None
    expiry_year: int | None = None
    provider_customer: str | None = None
    """The provider customer the instrument belongs to."""
    kind: str = "card"
    """card, or another instrument kind (paypal)."""


def new_card_token(token: str, **fields: Any) -> CardToken:
    return CardToken(token=token, **fields)


@dataclass
class Inquiry:
    """The provider's view of a payment."""

    status: Status
    raw_status: str
    reference: str | None = None
    provider_reference: str | None = None
    transaction_id: str | None = None
    amount: Money | None = None
    refunded: Money | None = None
    method: Method | None = None
    card: CardToken | None = None
    completion: Completion | None = None
    payer_country: str | None = None
    settled: Money | None = None
    """What the merchant receives in the settlement currency, when reported."""
    customer_paid: Money | None = None
    """What the customer paid in their own currency (informational)."""
    raw: Any = None
    """The provider's response, redacted."""


def new_inquiry(status: Status, raw_status: str, **fields: Any) -> Inquiry:
    return Inquiry(status=status, raw_status=raw_status, **fields)


@dataclass
class RefundRequest:
    """A refund (or void, or capture) request."""

    amount: Money
    reason: str | None = None
    refund_reference: str = ""
    """The refund's idempotency key, unique per payment."""


def new_refund_request(amount: Money, **fields: Any) -> RefundRequest:
    fields.setdefault("refund_reference", "ref_" + random_token(24))
    return RefundRequest(amount=amount, **fields)


OperationStatus: TypeAlias = Literal["succeeded", "pending", "failed"]


@dataclass
class OperationResult:
    """What the provider said about a refund, void or capture."""

    status: OperationStatus
    provider_id: str | None
    amount: Money
    raw: Any = None


class IncomingRequest:
    """An HTTP request a provider sent: method, lower-cased headers, query pairs in order and the
    raw body bytes (signatures are computed over those exact bytes)."""

    method: str
    headers: dict[str, str]
    query: list[QueryPair]
    body: bytes

    def __init__(self, method: str = "POST", body: bytes | bytearray | str = b"") -> None:
        self.method = method
        self.headers = {}
        self.query = []
        self.body = body.encode("utf-8") if isinstance(body, str) else bytes(body)

    @staticmethod
    def post(body: bytes | bytearray | str) -> IncomingRequest:
        """A POST with a body."""
        return IncomingRequest("POST", body)

    @staticmethod
    def get(query: str) -> IncomingRequest:
        """A GET with a query string (`a=1&b=2`)."""
        r = IncomingRequest("GET")
        r.query = parse_form(query[1:] if query.startswith("?") else query)
        return r

    def with_header(self, name: str, value: str) -> IncomingRequest:
        self.headers[name.lower()] = value
        return self

    def with_query(self, name: str, value: str) -> IncomingRequest:
        self.query.append(QueryPair(name, value))
        return self

    def header(self, name: str) -> str | None:
        return self.headers.get(name.lower())

    def query_value(self, name: str) -> str | None:
        """The first query parameter with this name."""
        for p in self.query:
            if p.name == name:
                return p.value
        return None

    def json(self, driver: str) -> Json:
        """The body as JSON (decode error when it isn't)."""
        try:
            return decode_json(self.body)
        except (ValueError, RecursionError) as error:
            raise err_decode(driver, "the callback body is not JSON: " + str(error)) from error

    def form(self) -> list[QueryPair]:
        """The body as a URL-encoded form, in order."""
        return parse_form(self.body.decode("utf-8", errors="replace"))

    def fields(self) -> dict[str, str]:
        """A callback's fields from a JSON object body (strings kept, other values as JSON text),
        else the form body (POST), else the query."""
        try:
            v = decode_json(self.body)
            if isinstance(v, dict):
                return {k: value_text(val) for k, val in v.items()}
        except (ValueError, RecursionError):
            pass  # not JSON
        out: dict[str, str] = {}
        form = self.form()
        if form and self.method.upper() == "POST":
            for p in form:
                out[p.name] = p.value
            return out
        for p in self.query:
            out[p.name] = p.value
        return out


WebhookKind: TypeAlias = Literal["payment", "refund", "void", "dispute"]


@dataclass
class Dispute:
    """A dispute, chargeback or reversal."""

    id: str
    state: str
    reason: str | None = None


@dataclass
class WebhookEvent:
    """A verified webhook, normalised."""

    provider: str
    status: Status
    raw_status: str
    event_key: str
    """Unique to this event at this provider; replays share it."""
    kind: WebhookKind = "payment"
    reference: str | None = None
    provider_reference: str | None = None
    transaction_id: str | None = None
    amount: Money | None = None
    """Amount reported (for a refund: the refunded amount)."""
    method: Method | None = None
    signed_at: int | None = None
    """The signed timestamp (Unix seconds), when the provider signs one."""
    card: CardToken | None = None
    completion: Completion | None = None
    payer_country: str | None = None
    dispute: Dispute | None = None
    raw: Any = None


def new_webhook_event(
    provider: str, status: Status, raw_status: str, event_key: str, **fields: Any
) -> WebhookEvent:
    return WebhookEvent(
        provider=provider, status=status, raw_status=raw_status, event_key=event_key, **fields
    )


@dataclass
class ProviderMethod:
    """A method the provider lists for an amount, with its customer charge."""

    method: Method
    code: str
    label: str
    service_charge: Money
    total: Money
    image_url: str | None = None


@dataclass
class ReturnOutcome:
    """A browser return after verification where the provider signs it."""

    reference: str | None = None
    provider_reference: str | None = None
    verified: bool = False
    """The provider signed the return and the signature was valid."""


@dataclass
class WebhookAck:
    """The HTTP response a provider expects after a webhook."""

    status: int
    content_type: str
    body: str


def default_webhook_ack() -> WebhookAck:
    return WebhookAck(200, "application/json", '{"received":true}')


class Gateway(Protocol):
    """A payment provider. Every operation exists on every driver; one the provider has no API for
    raises unsupported (extend :class:`BaseGateway` for those defaults). Drivers are stateless: the
    resolved config is passed to every call, so one driver serves every tenant.

    Drivers that verify webhooks with I/O (PayPal fetches its certificate) also define
    ``verify_webhook(ctx, config, request, keys) -> WebhookEvent``.
    """

    def name(self) -> str: ...
    def config_keys(self) -> ConfigKeys: ...
    def capabilities(self) -> Capabilities: ...
    def checkout(self, ctx: Ctx, config: DriverConfig, request: CheckoutRequest) -> Checkout: ...
    def inquire(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> Inquiry: ...
    def refund(
        self, ctx: Ctx, config: DriverConfig, payment: PaymentRef, request: RefundRequest
    ) -> OperationResult: ...
    def void(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> OperationResult: ...
    def capture(
        self, ctx: Ctx, config: DriverConfig, payment: PaymentRef, amount: Money
    ) -> OperationResult: ...
    def cancel(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> OperationResult: ...
    def charge_saved(
        self, ctx: Ctx, config: DriverConfig, request: CheckoutRequest, card: CardToken
    ) -> Checkout: ...
    def complete(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> Inquiry:
        """Complete a payer-approved payment (PayPal: capture the approved order)."""
        ...

    def provider_methods(self, ctx: Ctx, config: DriverConfig, amount: Money) -> list[ProviderMethod]: ...
    def parse_webhook(self, ctx: Ctx, config: DriverConfig, request: IncomingRequest) -> WebhookEvent:
        """Verify a webhook over the raw request and normalise it; fails closed."""
        ...

    def claims_webhook(self, request: IncomingRequest) -> bool:
        """A cheap pre-filter for the single callback URL; never a reason to accept."""
        ...

    def webhook_tolerance(self) -> int:
        """The default maximum age in seconds of a signed timestamp (0: not checked)."""
        ...

    def verify_return(self, ctx: Ctx, config: DriverConfig, request: IncomingRequest) -> ReturnOutcome: ...
    def webhook_ack(self) -> WebhookAck: ...


def verify_webhook(
    ctx: Ctx, g: Gateway, config: DriverConfig, request: IncomingRequest, keys: KeyStore
) -> WebhookEvent:
    """Verify a webhook with the driver's I/O verifier when it has one, else parse it."""
    verifier = getattr(g, "verify_webhook", None)
    if callable(verifier):
        event: WebhookEvent = verifier(ctx, config, request, keys)
        return event
    return g.parse_webhook(ctx, config, request)


class BaseGateway(ABC):
    """The defaults of the optional operations."""

    def __init__(self, driver_name: str) -> None:
        self.driver_name = driver_name

    def name(self) -> str:
        return self.driver_name

    @abstractmethod
    def config_keys(self) -> ConfigKeys: ...

    @abstractmethod
    def capabilities(self) -> Capabilities: ...

    @abstractmethod
    def checkout(self, ctx: Ctx, config: DriverConfig, request: CheckoutRequest) -> Checkout: ...

    @abstractmethod
    def inquire(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> Inquiry: ...

    @abstractmethod
    def parse_webhook(self, ctx: Ctx, config: DriverConfig, request: IncomingRequest) -> WebhookEvent: ...

    def refund(
        self, ctx: Ctx, config: DriverConfig, payment: PaymentRef, request: RefundRequest
    ) -> OperationResult:
        raise err_unsupported(self.driver_name, Operation.REFUND)

    def void(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> OperationResult:
        raise err_unsupported(self.driver_name, Operation.VOID)

    def capture(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef, amount: Money) -> OperationResult:
        raise err_unsupported(self.driver_name, Operation.CAPTURE)

    def cancel(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> OperationResult:
        raise err_unsupported(self.driver_name, Operation.CANCEL)

    def charge_saved(
        self, ctx: Ctx, config: DriverConfig, request: CheckoutRequest, card: CardToken
    ) -> Checkout:
        raise err_unsupported(self.driver_name, Operation.CHARGE_SAVED_CARD)

    def complete(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> Inquiry:
        raise err_unsupported(self.driver_name, Operation.COMPLETE)

    def provider_methods(self, ctx: Ctx, config: DriverConfig, amount: Money) -> list[ProviderMethod]:
        return []

    def claims_webhook(self, request: IncomingRequest) -> bool:
        return True

    def webhook_tolerance(self) -> int:
        return 0

    def verify_return(self, ctx: Ctx, config: DriverConfig, request: IncomingRequest) -> ReturnOutcome:
        return default_return(request)

    def webhook_ack(self) -> WebhookAck:
        return default_webhook_ack()


def default_return(request: IncomingRequest) -> ReturnOutcome:
    """Read reference, merchantOrderId, merchantRefNumber or merchant_order_id, unverified."""
    fields = request.fields()
    out = ReturnOutcome()
    for key in ("reference", "merchantOrderId", "merchantRefNumber", "merchant_order_id"):
        v = fields.get(key)
        if v is not None:
            if v != "":
                out.reference = v
            break
    return out


def sorted_keys(m: dict[str, Any]) -> list[str]:
    """Sorted keys of a record (code unit order)."""
    return sorted(m.keys(), key=lambda k: k.encode("utf-16-be", errors="surrogatepass"))


__all__ = [
    "Action",
    "BaseGateway",
    "Capabilities",
    "CardToken",
    "Completion",
    "CurrencyFacts",
    "Dispute",
    "Gateway",
    "IncomingRequest",
    "Inquiry",
    "OperationResult",
    "OperationStatus",
    "PaymentRef",
    "ProviderMethod",
    "RefundRequest",
    "ReturnOutcome",
    "WebhookAck",
    "WebhookEvent",
    "WebhookKind",
    "currency_facts",
    "default_return",
    "default_webhook_ack",
    "new_card_token",
    "new_inquiry",
    "new_refund_request",
    "new_webhook_event",
    "require_provider_reference",
    "require_transaction_id",
    "sorted_keys",
    "supports",
    "verify_webhook",
]
