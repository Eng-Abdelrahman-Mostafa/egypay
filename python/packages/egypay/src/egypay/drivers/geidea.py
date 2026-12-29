"""Geidea: Checkout v2 sessions (hosted page / JS SDK), order inquiry, refund, void, cancel and
signed callbacks.

Credentials: `api_password`. Options: `public_key` (the merchant public key), `base_url`
(`https://api.merchant.geidea.net`; KSA and UAE have their own hosts), `checkout_url`,
`script_url`, `refund_path`.

Geidea has no separate sandbox host: test or live is decided by the credentials. The session
id is the checkout's provider reference; the order id arrives with the callback and becomes
the transaction id (inquiries, refunds and voids need it).
"""

from __future__ import annotations

import base64
from collections.abc import Callable
from datetime import UTC
from typing import Any

from egypay.gateway import (
    BaseGateway,
    Capabilities,
    Checkout,
    CheckoutRequest,
    ConfigKeys,
    Ctx,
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
    PaymentRef,
    ProviderResponse,
    RefundRequest,
    Status,
    WebhookEvent,
    bnpl,
    card,
    currency_facts,
    encode_json,
    err_decode,
    err_invalid_signature,
    err_missing_signature,
    first_text,
    hosted_session,
    money_decimal,
    money_from_json_major,
    new_inquiry,
    new_webhook_event,
    now,
    number_text,
    other_method,
    parse_currency,
    pointer,
    redacted_value,
    require_transaction_id,
    simple_method,
    text,
    to_value,
    value_text,
    wallet,
)
from egypay.signature import exact_eq, hmac_sha256_base64

_API = "https://api.merchant.geidea.net"


def _base(config: DriverConfig) -> str:
    return config.base_url(_API, _API)


def timestamp(ctx: Ctx) -> str:
    """The timestamp format Geidea's samples send (`2/21/2024 5:16:48 AM`, UTC)."""
    t = now(ctx).astimezone(UTC)
    hour = t.hour
    h12 = 12 if hour % 12 == 0 else hour % 12
    return f"{t.month}/{t.day}/{t.year} {h12}:{t.minute:02d}:{t.second:02d} {'AM' if hour < 12 else 'PM'}"


def _two_dp(value: Any) -> str:
    """A major-unit amount with exactly two decimals, as Geidea signs it."""
    try:
        return money_decimal(money_from_json_major(value, "EGP"))
    except (EgypayError, ValueError):
        return value_text(value)


def session_signature(
    api_password: str,
    public_key: str,
    amount: str,
    currency: str,
    reference: str,
    timestamp: str,
) -> str:
    """The session request's signature:
    `base64(HMAC_SHA256(api_password, public_key + amount + currency + reference + timestamp))`."""
    return hmac_sha256_base64(api_password, public_key + amount + currency + reference + timestamp)


def callback_string(public_key: str, order: Any, timestamp: str) -> str:
    """The string a callback is signed over (without the key)."""

    def field(key: str) -> str:
        f = pointer(order, "/" + key)
        return value_text(f.value) if f.found else ""

    a = pointer(order, "/amount")
    amount = _two_dp(a.value) if a.found else ""
    return (
        public_key
        + amount
        + field("currency")
        + field("orderId")
        + field("status")
        + field("merchantReferenceId")
        + timestamp
    )


def status_of(order: Any) -> tuple[Status, str]:
    """An order's `status` / `detailedStatus`, normalised."""
    status = text(order, "/status") or ""
    detailed = text(order, "/detailedStatus") or ""
    raw = status + "/" + detailed if detailed != "" else status
    match detailed.lower():
        case "paid" | "captured":
            normalised = Status.PAID if status.lower() == "success" else Status.PENDING
        case "authorized":
            normalised = Status.AUTHORIZED
        case "refunded":
            normalised = Status.REFUNDED
        case "partiallyrefunded" | "partially_refunded":
            normalised = Status.PARTIALLY_REFUNDED
        case "voided" | "reversed":
            normalised = Status.VOIDED
        case "cancelled" | "canceled":
            normalised = Status.CANCELLED
        case "expired":
            normalised = Status.EXPIRED
        case "failed" | "declined" | "authenticationfailed":
            normalised = Status.FAILED
        case _:
            normalised = Status.FAILED if status.lower() == "failed" else Status.PENDING
    return normalised, raw


def _method_of(order: Any) -> Method | None:
    kind = first_text(
        order, "/paymentMethod/type", "/transactions/0/paymentMethod/type", "/paymentMethod/brand"
    )
    if kind is None:
        return None
    kind = kind.lower()
    match kind:
        case "card" | "visa" | "mastercard":
            return card
        case "meeza" | "meezadigital":
            return simple_method("meeza")
        case "valu":
            return bnpl("valu")
        case "applepay" | "apple_pay":
            return simple_method("apple_pay")
        case "wallet":
            return wallet("any")
    return other_method(kind)


def _money_of(order: Any) -> Money | None:
    currency = "EGP"
    code = text(order, "/currency")
    if code is not None:
        try:
            currency = parse_currency(code)
        except (EgypayError, ValueError):
            pass  # keep EGP
    v = pointer(order, "/amount")
    if not v.found:
        return None
    try:
        return money_from_json_major(v.value, currency)
    except (EgypayError, ValueError):
        return None


def _error_fields(body: Any) -> tuple[str, str]:
    code = first_text(body, "/detailedResponseCode", "/responseCode") or ""
    message = first_text(body, "/detailedResponseMessage", "/responseMessage", "/title") or ""
    return code, message


def _basic(config: DriverConfig) -> list[Header]:
    public_key = config.require("public_key")
    password = config.secret("api_password")
    token = base64.b64encode((public_key + ":" + password).encode("utf-8")).decode("ascii")
    return [Header("Authorization", "Basic " + token)]


def _ensure_ok(http: Http, response: ProviderResponse) -> ProviderResponse:
    http.ensure(response, _error_fields)
    code = text(response.body, "/responseCode")
    if code is not None and code != "000":
        raise http.provider_error(response, _error_fields)
    return response


def _amount_number(amount: str) -> JsonNumber:
    """A decimal amount as the JSON number Geidea is sent (parsed as a float: "100.00" is 100.0)."""
    return JsonNumber(number_text(JsonNumber(amount)))


def _operate(
    ctx: Ctx,
    config: DriverConfig,
    path: str,
    body: dict[str, Any],
    amount: Money,
) -> OperationResult:
    headers = _basic(config)
    http = Http(config)
    response = _ensure_ok(http, http.post_json(ctx, _base(config) + path, headers, body))
    return OperationResult(
        status="succeeded",
        provider_id=first_text(response.body, "/order/orderId", "/orderId"),
        amount=amount,
        raw=http.redact(response.body),
    )


class GeideaGateway(BaseGateway):
    """The Geidea driver."""

    def __init__(self) -> None:
        super().__init__("geidea")

    def config_keys(self) -> ConfigKeys:
        return ConfigKeys(
            secrets=["api_password"],
            options=["public_key", "base_url", "checkout_url", "script_url", "refund_path"],
            required=["api_password", "public_key"],
        )

    def capabilities(self) -> Capabilities:
        return Capabilities(
            operations=[
                Operation.CHECKOUT,
                Operation.INQUIRE,
                Operation.REFUND,
                Operation.VOID,
                Operation.CANCEL,
                Operation.WEBHOOK,
                Operation.RETURN,
            ],
            methods=["card", "meeza", "bnpl", "bank_installments", "apple_pay"],
            # `detailedStatus`, which tells paid from authorised or refunded, is not signed.
            signature_covers_outcome=False,
            signed_timestamp=False,
            partial_refunds=True,
            currencies=currency_facts(),
        )

    def checkout(self, ctx: Ctx, config: DriverConfig, request: CheckoutRequest) -> Checkout:
        headers = _basic(config)
        public_key = config.require("public_key")
        password = config.secret("api_password")
        amount = money_decimal(request.amount)
        currency = request.amount.currency
        ts = timestamp(ctx)
        sig = session_signature(password, public_key, amount, currency, request.reference, ts)
        body: dict[str, Any] = {
            "amount": _amount_number(amount),
            "currency": currency,
            "timestamp": ts,
            "merchantReferenceId": request.reference,
            "signature": sig,
            "paymentOperation": "Pay",
            "language": request.language,
        }
        if request.webhook_url is not None:
            body["callbackUrl"] = request.webhook_url
        if request.return_url is not None:
            body["returnUrl"] = request.return_url
        customer = request.customer
        if customer.email != "" or customer.phone != "":
            body["customer"] = {"email": customer.email, "phoneNumber": customer.phone}
        if len(request.metadata) > 0:
            body["metadata"] = {"custom": encode_json(request.metadata)}
        http = Http(config)
        response = _ensure_ok(
            http,
            http.post_json(ctx, _base(config) + "/payment-intent/api/v2/direct/session", headers, body),
        )
        session = text(response.body, "/session/id")
        if session is None:
            raise err_decode(config.name, "the session response has no session.id")
        checkout_url = config.get("checkout_url")
        url = (
            checkout_url + session
            if checkout_url is not None
            else "https://www.merchant.geidea.net/hpp/checkout/?" + session
        )
        script = config.get_or("script_url", "https://www.merchant.geidea.net/hpp/geideaCheckout.min.js")
        return Checkout(
            provider=config.name,
            reference=request.reference,
            provider_reference=session,
            status=Status.PENDING,
            action=hosted_session(session, url, script, None),
            amount=request.amount,
            raw_request=http.redact(to_value(body)),
            raw_response=http.redact(response.body),
        )

    def inquire(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> Inquiry:
        order_id = require_transaction_id(payment, config.name)
        headers = _basic(config)
        http = Http(config)
        response = _ensure_ok(
            http, http.get(ctx, _base(config) + "/pgw/api/v1/direct/order/" + order_id, headers)
        )
        found = pointer(response.body, "/order")
        order = found.value if found.found else None
        status, raw_status = status_of(order)
        inquiry = new_inquiry(status, raw_status)
        inquiry.reference = text(order, "/merchantReferenceId") or payment.reference
        inquiry.provider_reference = payment.provider_reference
        inquiry.transaction_id = text(order, "/orderId")
        inquiry.amount = _money_of(order)
        refunded = pointer(order, "/totalRefundedAmount")
        if refunded.found:
            try:
                m = money_from_json_major(refunded.value, payment.amount.currency)
                if m.minor > 0:
                    inquiry.refunded = m
            except (EgypayError, ValueError):
                pass  # not an amount
        inquiry.method = _method_of(order)
        inquiry.raw = http.redact(response.body)
        return inquiry

    def refund(
        self, ctx: Ctx, config: DriverConfig, payment: PaymentRef, request: RefundRequest
    ) -> OperationResult:
        order_id = require_transaction_id(payment, config.name)
        public_key = config.require("public_key")
        password = config.secret("api_password")
        amount = money_decimal(request.amount)
        ts = timestamp(ctx)
        sig = hmac_sha256_base64(password, ts + public_key + amount + order_id)
        body: dict[str, Any] = {
            "orderId": order_id,
            "refundAmount": _amount_number(amount),
            "timestamp": ts,
            "signature": sig,
        }
        path = config.get_or("refund_path", "/pgw/api/v2/direct/refund")
        return _operate(ctx, config, path, body, request.amount)

    def void(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> OperationResult:
        order_id = require_transaction_id(payment, config.name)
        # The documented void request has `orderId` (and an optional `callbackUrl`) only.
        return _operate(ctx, config, "/pgw/api/v3/direct/void", {"orderId": order_id}, payment.amount)

    def cancel(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> OperationResult:
        order_id = require_transaction_id(payment, config.name)
        # `reason` is one of the documented `CancelledByUser`, `TimedOut`, `TimedOutOn3DS`.
        return _operate(
            ctx,
            config,
            "/pgw/api/v1/direct/cancel",
            {"orderId": order_id, "reason": "CancelledByUser"},
            payment.amount,
        )

    def parse_webhook(self, ctx: Ctx, config: DriverConfig, request: IncomingRequest) -> WebhookEvent:
        password = config.secret("api_password")
        public_key = config.require("public_key")
        payload = request.json(config.name)
        received = text(payload, "/signature")
        if received is None:
            raise err_missing_signature(config.name)
        found = pointer(payload, "/order")
        if not found.found:
            raise err_decode(config.name, "the callback has no `order`")
        order = found.value
        ts = first_text(payload, "/timeStamp", "/timestamp") or ""
        expected = hmac_sha256_base64(password, callback_string(public_key, order, ts))
        if not exact_eq(expected, received):
            raise err_invalid_signature(config.name)
        status, raw_status = status_of(order)
        order_id = text(order, "/orderId") or ""
        event = new_webhook_event(config.name, status, raw_status, order_id + ":" + raw_status)
        if status in (Status.REFUNDED, Status.PARTIALLY_REFUNDED):
            event.kind = "refund"
        elif status == Status.VOIDED:
            event.kind = "void"
        event.reference = text(order, "/merchantReferenceId")
        event.transaction_id = None if order_id == "" else order_id
        event.amount = _money_of(order)
        if event.kind == "refund":
            v = pointer(order, "/totalRefundedAmount")
            if v.found:
                try:
                    m = money_from_json_major(v.value, event.amount.currency if event.amount else "EGP")
                    if m.minor > 0:
                        event.amount = m
                except (EgypayError, ValueError):
                    pass  # not an amount
        event.method = _method_of(order)
        event.raw = redacted_value(payload, config.secret_values())
        return event


CONSTRUCTORS: dict[str, Callable[[], Gateway]] = {
    "geidea": GeideaGateway,
}
