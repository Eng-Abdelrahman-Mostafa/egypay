"""XPay (xpay.app): hosted Checkout Sessions (cards, ValU, Fawry reference, Apple Pay), session
inquiry, refunds, cancelling an uncaptured payment, and `XPay-Signature` webhooks.

Credentials: `secret_key` (sent as `Authorization: Bearer`) and `webhook_secret` (the
endpoint's signing secret). Options: `base_url`, `api_version` (the `X-API-Version` header),
`webhook_tolerance` (seconds a webhook's signed timestamp may be off, `0` turns the check off).

The signature covers the whole raw body and a timestamp, so a verified `checkout.session.*`
event settles the payment directly. Amounts are in minor units.
"""

from __future__ import annotations

import re
from collections.abc import Callable
from dataclasses import dataclass, field
from typing import Any

from egypay.gateway import (
    BaseGateway,
    Capabilities,
    Checkout,
    CheckoutRequest,
    ConfigKeys,
    Ctx,
    Currency,
    DriverConfig,
    EgypayError,
    Gateway,
    Header,
    Http,
    IncomingRequest,
    Inquiry,
    JsonNumber,
    Method,
    Money,
    Operation,
    OperationResult,
    OperationStatus,
    PaymentRef,
    RefundRequest,
    ReturnOutcome,
    Status,
    WebhookEvent,
    WebhookKind,
    bnpl,
    card,
    currency_facts,
    customer_full_name,
    err_decode,
    err_invalid_request,
    err_invalid_signature,
    err_missing_signature,
    err_stale_callback,
    first_text,
    items_or_total,
    method_string,
    new_inquiry,
    new_webhook_event,
    other_method,
    parse_currency,
    pointer,
    redacted_value,
    redirect,
    require_provider_reference,
    require_transaction_id,
    simple_method,
    text,
    unix_now,
)
from egypay.gateway._strings import js_trim
from egypay.signature import hex_eq, hmac_sha256_hex

SIGNATURE_HEADER = "xpay-signature"
"""The webhook signature header: `t=<unix seconds>,v1=<hex>`."""

API_VERSION = "2026-12-10"
"""The API version the driver is written against (sent as `X-API-Version`)."""

DEFAULT_TOLERANCE = 300
"""The replay window XPay's webhook docs ask receivers to enforce, in seconds."""

RETURN_SESSION_PARAM = "session_id"
"""The query parameter added to the return URL (XPay fills in `{CHECKOUT_SESSION_ID}`)."""

_HOST = "https://api.xpay.app"
_I64_MAX = 2**63 - 1
_I64_MIN = -(2**63)
_U64_MAX = 2**64 - 1
_ALL_DIGITS = re.compile(r"[0-9]*")
_UNSIGNED = re.compile(r"\+?[0-9]+")


def _base(config: DriverConfig) -> str:
    return config.base_url(_HOST, _HOST)


def _headers(config: DriverConfig) -> list[Header]:
    key = config.secret("secret_key")
    return [
        Header("Authorization", "Bearer " + key),
        Header("X-API-Version", config.get_or("api_version", API_VERSION)),
    ]


def signed_payload(timestamp: str, body: bytes) -> bytes:
    """The bytes a webhook is signed over: `"{t}.{raw body}"`."""
    return (timestamp + ".").encode("utf-8") + bytes(body)


def signature_header_for(secret: str, timestamp: int, body: bytes) -> str:
    """The `XPay-Signature` header for a body signed at a timestamp with a secret."""
    t = str(timestamp)
    return "t=" + t + ",v1=" + hmac_sha256_hex(secret, signed_payload(t, body))


@dataclass
class SignatureHeader:
    """A parsed `XPay-Signature` header."""

    timestamp: str
    signatures: list[str] = field(default_factory=list)


def parse_signature_header(header: str) -> SignatureHeader | None:
    """An `XPay-Signature` header's timestamp and `v1` signatures (several during a secret
    rotation); None when either part is missing or the timestamp isn't digits."""
    timestamp = ""
    found = False
    signatures: list[str] = []
    for part in header.split(","):
        trimmed = js_trim(part)
        eq = trimmed.find("=")
        if eq == -1:
            continue
        key = trimmed[:eq]
        value = trimmed[eq + 1 :]
        if key == "t" and value != "" and _ALL_DIGITS.fullmatch(value):
            timestamp = value
            found = True
        elif key == "v1" and value != "":
            signatures.append(value.lower())
    if not found or len(signatures) == 0:
        return None
    return SignatureHeader(timestamp, signatures)


def method_type(method: Method) -> str:
    """The XPay `paymentMethodTypes` value of a method (invalid_request when XPay doesn't offer it)."""
    match method.type:
        case "card":
            return "card"
        case "fawry_reference":
            return "fawry"
        case "bnpl":
            if method.provider in ("valu", "any"):
                return "valu"
        case "apple_pay":
            return "apple_pay"
        case "other":
            return method.value or ""
    raise err_invalid_request(
        f"XPay checkout sessions don't offer {method_string(method)} (card, fawry, valu, apple_pay)"
    )


def _method_of(value: str) -> Method:
    lower = value.lower()
    match lower:
        case "card":
            return card
        case "fawry":
            return simple_method("fawry_reference")
        case "valu":
            return bnpl("valu")
        case "apple_pay":
            return simple_method("apple_pay")
    return other_method(lower)


def session_status(status: str, payment_status: str) -> Status:
    """A Checkout Session's status: `paymentStatus` says whether the money arrived, `status`
    whether the customer is done (`complete` + `unpaid` is a Fawry reference still to be paid)."""
    if payment_status.lower() == "paid":
        return Status.PAID
    if status.lower() == "expired":
        return Status.EXPIRED
    return Status.PENDING


def _text_or(value: Any, path: str) -> str:
    return text(value, path) or ""


def _integer(value: Any, path: str) -> int | None:
    """An integer JSON number at a pointer."""
    v = pointer(value, path).value
    if not isinstance(v, JsonNumber):
        return None
    n = v.to_big_int()
    if n is None or n > _I64_MAX or n < _I64_MIN:
        return None
    return n


def _pointer_or_null(value: Any, path: str) -> Any:
    return pointer(value, path).value


def _settled_status(session: Any) -> Status:
    """The status a session reports once its payment intent and latest charge are read: a
    `requires_capture` intent is authorised, a `canceled` one cancelled, and refunds come from the
    charge's `amountRefunded`."""
    status = session_status(_text_or(session, "/status"), _text_or(session, "/paymentStatus"))
    intent = _pointer_or_null(session, "/paymentIntent")
    match _text_or(intent, "/status").lower():
        # `2026-06-01` writes `UNCAPTURED`.
        case "requires_capture" | "uncaptured":
            if status != Status.PAID:
                status = Status.AUTHORIZED
        case "canceled" | "cancelled":
            if status != Status.PAID:
                status = Status.CANCELLED
    if status == Status.PAID:
        charge = _pointer_or_null(intent, "/latestCharge")
        amount = _integer(charge, "/amount") or 0
        refunded = _integer(charge, "/amountRefunded") or 0
        if refunded > 0:
            status = Status.REFUNDED if amount > 0 and refunded >= amount else Status.PARTIALLY_REFUNDED
    return status


def _currency_of(value: Any, fallback: Currency) -> Currency:
    code = text(value, "/currency")
    if code is not None:
        try:
            return parse_currency(code)
        except (EgypayError, ValueError):
            pass  # fall back
    return fallback


def _as_int64(n: int) -> int:
    """Two's-complement wrap to a signed 64-bit integer (BigInt.asIntN(64, n))."""
    n &= 2**64 - 1
    return n - 2**64 if n > _I64_MAX else n


def _session_amount(session: Any, fallback: Currency) -> Money | None:
    """What the customer paid for the goods: `amountTotal` less a passed-through platform fee."""
    total = _integer(session, "/amountTotal")
    if total is None:
        return None
    fee = _integer(session, "/totalDetails/amountPlatformFee") or 0
    return Money(_as_int64(total - fee), _currency_of(session, fallback))


def _session_method(session: Any) -> Method | None:
    kind = first_text(
        session,
        "/paymentIntent/paymentMethod/type",
        "/paymentIntent/latestCharge/paymentMethodDetails/type",
    )
    return None if kind is None else _method_of(kind)


def _error_fields(body: Any) -> tuple[str, str]:
    code = first_text(body, "/error/code", "/error/type") or ""
    message = first_text(body, "/error/message", "/message") or ""
    return code, message


def _return_url_with_session(url: str) -> str:
    separator = "&" if "?" in url else "?"
    return url + separator + RETURN_SESSION_PARAM + "={CHECKOUT_SESSION_ID}"


def _tolerance(config: DriverConfig) -> int:
    v = config.get("webhook_tolerance")
    if v is not None:
        t = js_trim(v)
        if _UNSIGNED.fullmatch(t):
            n = int(t)
            if n <= _U64_MAX:
                return n
    return DEFAULT_TOLERANCE


def _truncate(s: str, n: int) -> str:
    return s[:n]


class XpayGateway(BaseGateway):
    """XPay."""

    def __init__(self) -> None:
        super().__init__("xpay")

    def config_keys(self) -> ConfigKeys:
        return ConfigKeys(
            secrets=["secret_key", "webhook_secret"],
            options=["base_url", "api_version", "webhook_tolerance"],
            required=["secret_key", "webhook_secret"],
        )

    def capabilities(self) -> Capabilities:
        return Capabilities(
            operations=[
                Operation.CHECKOUT,
                Operation.INQUIRE,
                Operation.REFUND,
                Operation.VOID,
                Operation.WEBHOOK,
            ],
            methods=["card", "fawry_reference", "bnpl", "apple_pay"],
            signature_covers_outcome=True,
            signed_timestamp=True,
            partial_refunds=True,
            currencies=currency_facts(),
        )

    def checkout(self, ctx: Ctx, config: DriverConfig, request: CheckoutRequest) -> Checkout:
        hdrs = _headers(config)
        currency = request.amount.currency
        types: list[str] = []
        for method in request.methods:
            kind = method_type(method)
            if kind not in types:
                types.append(kind)
        metadata: dict[str, Any] = {**request.metadata, "reference": request.reference}
        after_completion: dict[str, Any] = {"type": "hosted_confirmation"}
        if request.return_url is not None:
            after_completion = {
                "type": "redirect",
                "redirect": {"url": _return_url_with_session(request.return_url)},
            }
        customer = request.customer
        details: dict[str, Any] = {}
        name = customer_full_name(customer)
        if js_trim(name) != "":
            details["name"] = name
        if customer.email != "":
            details["email"] = customer.email
        if customer.phone != "":
            details["phone"] = customer.phone
        line_items = [
            {
                "quantity": item.quantity,
                "priceData": {
                    "currency": currency,
                    "unitAmount": item.unit_price.minor,
                    "productData": {"name": _truncate(item.name, 255)},
                },
            }
            for item in items_or_total(request)
        ]
        body: dict[str, Any] = {
            "mode": "payment",
            "uiMode": "hosted",
            "currency": currency,
            "lineItems": line_items,
            "afterCompletion": after_completion,
            "locale": "ar" if request.language == "ar" else "en",
            "metadata": metadata,
        }
        if len(details) > 0:
            body["customerDetails"] = details
        if customer.id is not None:
            body["externalCustomerId"] = customer.id
        if len(types) > 0:
            body["paymentMethodTypes"] = types
        if request.expires_in is not None:
            # XPay's minimum is 30 minutes.
            minutes = -(-request.expires_in // 60)
            body["expiresAfterMinutes"] = max(minutes, 30)
        if request.idempotency_key is not None:
            hdrs.append(Header("Idempotency-Key", request.idempotency_key))
        http = Http(config)
        response = http.ensure(
            http.post_json(ctx, _base(config) + "/checkout/sessions", hdrs, body), _error_fields
        )
        session = text(response.body, "/id")
        if session is None:
            raise err_decode(config.name, "the session has no id")
        url = text(response.body, "/url")
        if url is None:
            raise err_decode(config.name, "the session has no url")
        return Checkout(
            provider=config.name,
            reference=request.reference,
            provider_reference=session,
            status=Status.PENDING,
            action=redirect(url),
            amount=request.amount,
            raw_request=http.redact(body),
            raw_response=http.redact(response.body),
        )

    def inquire(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> Inquiry:
        session_id = require_provider_reference(payment, config.name)
        hdrs = _headers(config)
        http = Http(config)
        response = http.ensure(
            http.get(ctx, _base(config) + "/checkout/sessions/" + session_id, hdrs), _error_fields
        )
        session = response.body
        raw_status = _text_or(session, "/status") + ":" + _text_or(session, "/paymentStatus")
        inquiry = new_inquiry(_settled_status(session), raw_status)
        inquiry.reference = text(session, "/metadata/reference") or payment.reference
        inquiry.provider_reference = session_id
        inquiry.transaction_id = first_text(session, "/paymentIntentId", "/paymentIntent/id")
        inquiry.amount = _session_amount(session, payment.amount.currency)
        inquiry.method = _session_method(session)
        inquiry.raw = http.redact(response.body)
        return inquiry

    def refund(
        self, ctx: Ctx, config: DriverConfig, payment: PaymentRef, request: RefundRequest
    ) -> OperationResult:
        intent = require_transaction_id(payment, config.name)
        body: dict[str, Any] = {
            "paymentIntentId": intent,
            "amount": request.amount.minor,
            "reason": "requested_by_customer",
            "metadata": {"reference": payment.reference, "refund": request.refund_reference},
        }
        if request.reason is not None:
            body["description"] = _truncate(request.reason, 500)
        hdrs = _headers(config)
        hdrs.append(Header("Idempotency-Key", request.refund_reference))
        http = Http(config)
        response = http.ensure(http.post_json(ctx, _base(config) + "/refunds", hdrs, body), _error_fields)
        status: OperationStatus = "pending"
        match _text_or(response.body, "/status").lower():
            case "succeeded":
                status = "succeeded"
            case "failed" | "canceled" | "cancelled":
                status = "failed"
        return OperationResult(
            status=status,
            provider_id=text(response.body, "/id"),
            amount=request.amount,
            raw=http.redact(response.body),
        )

    def void(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> OperationResult:
        intent = require_transaction_id(payment, config.name)
        hdrs = _headers(config)
        http = Http(config)
        body = {"cancellationReason": "requested_by_customer"}
        response = http.ensure(
            http.post_json(ctx, _base(config) + "/payment-intents/" + intent + "/cancel", hdrs, body),
            _error_fields,
        )
        status: OperationStatus = "failed"
        match _text_or(response.body, "/status").lower():
            case "canceled" | "cancelled":
                status = "succeeded"
            case "processing":
                status = "pending"
        return OperationResult(
            status=status,
            provider_id=text(response.body, "/id"),
            amount=payment.amount,
            raw=http.redact(response.body),
        )

    def parse_webhook(self, ctx: Ctx, config: DriverConfig, request: IncomingRequest) -> WebhookEvent:
        secret = config.secret("webhook_secret")
        header = request.header(SIGNATURE_HEADER)
        if header is None or js_trim(header) == "":
            raise err_missing_signature(config.name)
        parsed_header = parse_signature_header(header)
        if parsed_header is None:
            raise err_invalid_signature(config.name)
        timestamp = parsed_header.timestamp
        expected = hmac_sha256_hex(secret, signed_payload(timestamp, request.body))
        matched = any(hex_eq(expected, candidate) for candidate in parsed_header.signatures)
        if not matched:
            raise err_invalid_signature(config.name)
        signed_at = int(timestamp)
        if signed_at > _I64_MAX:
            raise err_invalid_signature(config.name)
        window = _tolerance(config)
        if window > 0:
            current = unix_now(ctx)
            diff = current - signed_at if current >= signed_at else signed_at - current
            if diff > window:
                raise err_stale_callback(config.driver)

        event = request.json(config.name)
        id_ = _text_or(event, "/id")
        kind_name = _text_or(event, "/type")
        obj = _pointer_or_null(event, "/data/object")
        fallback = "EGP"
        kind: WebhookKind = "payment"
        status = Status.PENDING
        if kind_name in ("checkout.session.completed", "checkout.session.async_payment_succeeded"):
            status = _settled_status(obj)
        elif kind_name == "checkout.session.async_payment_failed":
            status = Status.FAILED
        elif kind_name == "checkout.session.expired":
            status = Status.EXPIRED
        elif kind_name == "payment_intent.canceled":
            status = Status.CANCELLED
        elif kind_name == "charge.refunded":
            amount = _integer(obj, "/amount") or 0
            refunded = _integer(obj, "/amountRefunded") or 0
            kind = "refund"
            status = Status.REFUNDED if amount > 0 and refunded >= amount else Status.PARTIALLY_REFUNDED
        elif kind_name.startswith("refund."):
            # A refund that failed or is still in flight leaves the payment as it was.
            kind = "refund"
            status = Status.PAID
        # Everything else (a failed attempt the customer may retry, customer and catalog events)
        # changes nothing.
        parsed = new_webhook_event(config.name, status, kind_name, id_)
        if id_ == "":
            parsed.event_key = kind_name + ":" + str(signed_at)
        parsed.kind = kind
        parsed.signed_at = signed_at
        match _text_or(obj, "/object"):
            case "checkout.session":
                parsed.reference = text(obj, "/metadata/reference")
                parsed.provider_reference = text(obj, "/id")
                parsed.transaction_id = first_text(obj, "/paymentIntentId", "/paymentIntent/id")
                parsed.amount = _session_amount(obj, fallback)
                parsed.method = _session_method(obj)
            case "payment_intent":
                parsed.reference = text(obj, "/metadata/reference")
                parsed.provider_reference = text(obj, "/checkoutSessionId")
                parsed.transaction_id = text(obj, "/id")
            case "charge":
                parsed.transaction_id = text(obj, "/paymentIntentId")
                if kind == "refund":
                    minor = _integer(obj, "/amountRefunded")
                    if minor is not None:
                        parsed.amount = Money(minor, _currency_of(obj, fallback))
            case "refund":
                parsed.transaction_id = text(obj, "/paymentIntentId")
        parsed.raw = redacted_value(event, config.secret_values())
        return parsed

    def verify_return(self, ctx: Ctx, config: DriverConfig, request: IncomingRequest) -> ReturnOutcome:
        """XPay signs nothing on the return; it only says which session to ask about."""
        fields = request.fields()
        out = ReturnOutcome(reference=None, provider_reference=None, verified=False)
        id_ = fields.get(RETURN_SESSION_PARAM)
        if id_ is not None and id_ != "" and "{" not in id_:
            out.provider_reference = id_
        return out


CONSTRUCTORS: dict[str, Callable[[], Gateway]] = {
    "xpay": XpayGateway,
}
