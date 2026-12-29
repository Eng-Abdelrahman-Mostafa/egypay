"""Kashier: payment sessions (hosted checkout), session inquiry, refund and void through the orders
API, `x-kashier-signature` webhooks and signed redirects.

Credentials: `secret_key` (the `Authorization` header), `api_key` (the "Payment API key": the
`api-key` header and the key of every Kashier signature). Options: `merchant_id`, `base_url`,
`fep_url`, `save_card_mode`, `token_interaction_source`.

A refund or void targets Kashier's order id and, optionally, one of its transactions, so the
transaction id this driver reports is `"{kashierOrderId}:{transactionId}"`, or just the order id
when Kashier gives no transaction id; without one Kashier refunds the order's pay transaction.

Saved cards: a checkout with `save_card` asks the session to save the card under the customer's
id. Once an inquiry finds the payment paid, the card is read from Kashier's transaction record and
kept only if the customer's saved-card list holds it. A saved card is charged with the
pay-with-token API; such a charge has no session, its provider reference is Kashier's order id.
"""

from __future__ import annotations

import functools
import logging
import math
import re
from collections.abc import Callable
from datetime import UTC, datetime, timedelta
from typing import Any

from egypay.gateway import (
    CARD,
    Action,
    BaseGateway,
    Capabilities,
    CardToken,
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
    OperationStatus,
    PaymentRef,
    ProviderResponse,
    QueryPair,
    RefundRequest,
    ReturnOutcome,
    Status,
    WebhookEvent,
    WebhookKind,
    await_approval,
    bnpl,
    compare_keys,
    currency_facts,
    encode_json,
    err_config,
    err_decode,
    err_invalid_request,
    err_invalid_signature,
    err_missing_signature,
    first_text,
    hosted_session,
    is_object,
    money_decimal,
    money_from_json_major,
    new_card_token,
    new_inquiry,
    new_webhook_event,
    now,
    number_text,
    other_method,
    parse_currency,
    pointer,
    redacted_value,
    redirect,
    require_transaction_id,
    simple_method,
    text,
    value_text,
    wallet,
)
from egypay.signature import hex_eq, hmac_sha256_hex, rfc3986

_log = logging.getLogger("egypay")

SIGNATURE_HEADER = "x-kashier-signature"
"""The webhook signature header."""

REDIRECT_FIELDS: list[str] = [
    "paymentStatus",
    "cardDataToken",
    "maskedCard",
    "merchantOrderId",
    "orderId",
    "cardBrand",
    "orderReference",
    "transactionId",
    "amount",
    "currency",
]
"""The redirect parameters Kashier signs, in order."""

SIGNED_WEBHOOK_KEYS: list[str] = ["amount", "currency", "kashierOrderId", "merchantOrderId", "status"]
"""The webhook fields that must be in `signatureKeys`: everything used to locate and settle the
payment. A webhook that doesn't sign them is rejected."""


def _api(config: DriverConfig) -> str:
    return config.base_url("https://test-api.kashier.io", "https://api.kashier.io")


def _fep(config: DriverConfig) -> str:
    u = config.get("fep_url")
    if u is None:
        u = "https://fep.kashier.io" if config.mode == "live" else "https://test-fep.kashier.io"
    return u.rstrip("/")


_UPPER = str.maketrans("abcdefghijklmnopqrstuvwxyz", "ABCDEFGHIJKLMNOPQRSTUVWXYZ")
_LOWER = str.maketrans("ABCDEFGHIJKLMNOPQRSTUVWXYZ", "abcdefghijklmnopqrstuvwxyz")


def _ascii_upper(s: str) -> str:
    return s.translate(_UPPER)


def _ascii_lower(s: str) -> str:
    return s.translate(_LOWER)


def _ascii_equal_fold(a: str, b: str) -> bool:
    return _ascii_lower(a) == _ascii_lower(b)


def order_hash(
    api_key: str,
    merchant_id: str,
    order: str,
    amount: str,
    currency: str,
    customer_reference: str | None,
) -> str:
    """The order hash Kashier's hosted page and Direct API check:
    `hex(HMAC_SHA256(api_key, "/?payment={mid}.{order}.{amount}.{currency}"))`, with
    `.{customer_reference}` appended when the payment saves or uses a card token."""
    path = f"/?payment={merchant_id}.{order}.{amount}.{currency}"
    if customer_reference is not None:
        path += "." + customer_reference
    return hmac_sha256_hex(api_key, path)


def tokenization_hash(api_key: str, merchant_id: str, customer_reference: str) -> str:
    """The `Kashier-Hash` of the saved-card (tokenization) API:
    `hex(HMAC_SHA256(api_key, "/?tokenization={mid}.{customer_reference}"))`."""
    return hmac_sha256_hex(api_key, "/?tokenization=" + merchant_id + "." + customer_reference)


_HEX = re.compile(r"[0-9a-fA-F]*")


def is_order_id(value: str) -> bool:
    """Whether value is a Kashier order id (a UUID) rather than a payment session id: a saved-card
    charge has no session, and its provider reference is the order id."""
    parts = value.split("-")
    if len(parts) != 5:
        return False
    lengths = [8, 4, 4, 4, 12]
    return all(len(part) == lengths[i] and _HEX.fullmatch(part) for i, part in enumerate(parts))


def _string_keys(data: Any) -> list[str]:
    v = pointer(data, "/signatureKeys").value
    if not isinstance(v, list):
        return []
    return [k for k in v if isinstance(k, str)]


def webhook_signature_string(data: Any) -> str:
    """The string a webhook is signed over: `data.signatureKeys` sorted, `key=rfc3986(value)`
    joined with `&`."""
    keys = sorted(_string_keys(data), key=functools.cmp_to_key(compare_keys))
    obj: dict[str, Any] = data if isinstance(data, dict) else {}
    parts: list[str] = []
    for key in keys:
        value = _signed_text(obj[key]) if key in obj else ""
        parts.append(key + "=" + rfc3986(value))
    return "&".join(parts)


_I64_MIN = -(2**63)
_U64_MAX = 2**64 - 1
_I64_MAX = 2**63 - 1
_INTEGER_TEXT = re.compile(r"-?[0-9]+")


def _signed_text(value: Any) -> str:
    """A value as Kashier's Node servers write it into the signed string: whole numbers without a
    fraction (`100.0` is `100`), everything else as value_text."""
    if isinstance(value, JsonNumber):
        t = value.text
        is_int = bool(_INTEGER_TEXT.fullmatch(t)) and _I64_MIN <= int(t) <= _U64_MAX
        if not is_int:
            try:
                f = float(t)
            except ValueError:
                f = math.nan
            if math.isfinite(f) and f == math.trunc(f) and abs(f) < 1e15:
                return str(math.trunc(f))
    return value_text(value)


def _headers(config: DriverConfig) -> list[Header]:
    secret = config.secret("secret_key")
    api_key = config.secret("api_key")
    return [Header("Authorization", secret), Header("api-key", api_key)]


def _allowed_methods(methods: list[Method]) -> str | None:
    out: list[str] = []
    for method in methods:
        match method.type:
            case "card" | "meeza":
                value = "card"
            case "wallet":
                value = "wallet"
            case "bank_installments":
                value = "bank_installments"
            case "bnpl":
                value = "bnpl[valu]" if method.provider == "valu" else "bnpl"
            case "apple_pay":
                value = "apple_pay"
            case "instapay":
                value = "instapay"
            case "other":
                value = method.value or ""
            case _:
                continue
        if value not in out:
            out.append(value)
    return None if not out else ",".join(out)


def status_of(raw: str) -> Status:
    """A Kashier session or transaction status as a payment status."""
    match _ascii_upper(raw):
        case "PAID" | "SUCCESS" | "SUCCESSFUL" | "CAPTURED":
            return Status.PAID
        case "AUTHORIZED":
            return Status.AUTHORIZED
        case "REFUNDED":
            return Status.REFUNDED
        case "PARTIALLY_REFUNDED":
            return Status.PARTIALLY_REFUNDED
        case "VOIDED" | "REVERSED":
            return Status.VOIDED
        case "FAILED" | "FAILURE" | "REJECTED":
            return Status.FAILED
        case "EXPIRED" | "ABANDONED":
            return Status.EXPIRED
        case "CANCELLED" | "CANCELED":
            return Status.CANCELLED
    return Status.PENDING


def _method_of(data: Any) -> Method | None:
    raw = text(data, "/method")
    if raw is None:
        return None
    method = _ascii_lower(raw)
    match method:
        case "card":
            return CARD
        case "wallet":
            return wallet("any")
        case "bank_installments" | "installments":
            return simple_method("bank_installments")
        case "valu":
            return bnpl("valu")
        case "bnpl":
            return bnpl("any")
    return other_method(method)


def _error_fields(body: Any) -> tuple[str, str]:
    code = first_text(body, "/status", "/error/code", "/response/code") or ""
    message = first_text(body, "/message", "/error/message", "/response/message", "/messages/en") or ""
    return code, message


def _amount_of(value: Any, path: str, currency: str | None) -> Money | None:
    cur = "EGP"
    if currency is not None:
        try:
            cur = parse_currency(currency)
        except EgypayError:
            pass  # keep EGP
    found = pointer(value, path)
    if not found.found:
        return None
    try:
        return money_from_json_major(found.value, cur)
    except (EgypayError, ValueError):
        return None


def _operation_of(value: str) -> OperationStatus | None:
    match _ascii_upper(value):
        case "SUCCESS":
            return "succeeded"
        case "PENDING" | "REFUND_PENDING" | "INITIATED":
            return "pending"
        case "FAILURE" | "FAILED" | "DECLINED" | "ERROR" | "REJECTED":
            return "failed"
    return None


def operation_status(body: Any) -> OperationStatus:
    """The outcome of a refund, void or capture answer: `response.result` when present, else
    `response.status`, else the top-level `status`."""
    result = text(body, "/response/result")
    if result is not None:
        outcome = _operation_of(result)
        return outcome if outcome is not None else "failed"
    status = text(body, "/response/status")
    if status is not None:
        outcome = _operation_of(status)
        if outcome is not None:
            return outcome
    top = text(body, "/status")
    if top is not None:
        outcome = _operation_of(top)
        if outcome is not None:
            return outcome
    return "failed"


def _wants_saved_card(request: CheckoutRequest) -> bool:
    return request.options.get("save_card") is True


def _customer_reference(request: CheckoutRequest) -> str:
    """The customer reference a saved card lives under: the customer's own id."""
    id_ = request.customer.id
    if id_ is None or id_ == "":
        raise err_invalid_request("a Kashier saved card needs the customer's id")
    return id_


def _order_status_of(raw: str) -> Status:
    """A Kashier order status (the reconciliation vocabulary) as a payment status."""
    upper = _ascii_upper(raw)
    match upper:
        case "CAPTURED":
            return Status.PAID
        case "INITIATED" | "PENDING" | "AUTHENTICATION_INITIATED":
            return Status.PENDING
    return status_of(upper)


def _composite(order: str | None, transaction: str | None) -> str | None:
    if order is not None and transaction is not None:
        return order + ":" + transaction
    return order


def _transaction_inquiry(record: Any, payment: PaymentRef) -> Inquiry:
    """The inquiry a transaction record (the transactions API) answers."""
    raw_status = first_text(record, "/lastStatus", "/status") or "UNKNOWN"
    if _ascii_equal_fold(raw_status, "Approved"):
        status = Status.PAID
    elif _ascii_equal_fold(raw_status, "Rejected"):
        status = Status.FAILED
    else:
        status = _order_status_of(raw_status)
    inquiry = new_inquiry(status, raw_status)
    inquiry.reference = payment.reference
    order = first_text(record, "/id", "/order/orderId")
    inquiry.provider_reference = order
    inquiry.transaction_id = _composite(order, text(record, "/transactionId"))
    currency = text(record, "/currency")
    for path in ("/totalCapturedAmount", "/totalAuthorizedAmount", "/amount"):
        m = _amount_of(record, path, currency)
        if m is not None and m.minor > 0:
            inquiry.amount = m
            break
    refunded = _amount_of(record, "/totalRefundedAmount", currency)
    if refunded is not None and refunded.minor > 0:
        inquiry.refunded = refunded
    inquiry.method = _method_of(record)
    inquiry.raw = redacted_value(record, [])
    return inquiry


_DIGITS = re.compile(r"[0-9]+")
_NON_DIGITS = re.compile(r"[^0-9]")


def _parse_uint_bits(s: str, max_: int) -> int | None:
    if not _DIGITS.fullmatch(s):
        return None
    n = int(s)
    return n if n <= max_ else None


def saved_card_of(body: Any, token: str, customer: str, record: Any) -> CardToken | None:
    """The saved card token names in a Retrieve-tokens answer for customer, with the brand from the
    payment's transaction record; None when the customer's list doesn't hold it."""
    methods = pointer(body, "/response/paymentMethods").value
    if not isinstance(methods, list):
        return None
    saved: Any = None
    found = False
    for method in methods:
        card_token = text(method, "/card/cardToken")
        if card_token is None or card_token != token:
            continue
        owner = text(method, "/customer/reference")
        if owner is not None and owner != customer:
            continue
        saved = method
        found = True
        break
    if not found:
        return None
    out = new_card_token(token)
    number = first_text(saved, "/card/number")
    if number is None:
        number = text(record, "/sourceOfFunds/cardInfo/maskedCard") or ""
    digits = _NON_DIGITS.sub("", number)
    if len(digits) >= 4:
        out.last_four = digits[-4:]
    out.brand = text(record, "/sourceOfFunds/cardInfo/cardBrand")
    month = text(saved, "/card/expiry/month")
    if month is not None:
        n = _parse_uint_bits(month, 255)
        if n is not None:
            out.expiry_month = n
    year = text(saved, "/card/expiry/year")
    if year is not None:
        n = _parse_uint_bits(year, 65535)
        if n is not None:
            out.expiry_year = n + 2000 if n < 100 else n
    return out


def _token_charge_checkout(
    config: DriverConfig, request: CheckoutRequest, http: Http, sent: Any, body: Any
) -> Checkout:
    """The checkout a pay-with-token answer describes: settled on creation (`CAPTURED`), held
    (`AUTHORIZED`), waiting for 3-D Secure (`AUTHENTICATION_INITIATED` with a redirect URL), or
    declined."""
    found = pointer(body, "/response")
    response = found.value if found.found else None
    raw = text(response, "/status")
    if raw is None:
        raw = text(body, "/status") or ""
    raw_status = _ascii_upper(raw)
    order = text(response, "/orderId")
    redirect_url = first_text(response, "/authentication/redirectUrl", "/authentication/redirectURL")
    awaiting = await_approval("saved_card", None)
    status: Status
    action: Action
    match raw_status:
        case "CAPTURED" | "SUCCESS":
            status = Status.PAID
            action = awaiting
        case "AUTHORIZED":
            status = Status.AUTHORIZED
            action = awaiting
        case "AUTHENTICATION_INITIATED" | "PENDING" | "INITIATED":
            if redirect_url is not None:
                status = Status.REQUIRES_ACTION
                action = redirect(redirect_url)
            else:
                status = Status.PENDING
                action = awaiting
        case "FAILURE" | "FAILED" | "DECLINED" | "REJECTED" | "ERROR":
            # Kashier answered and turned the charge down: nothing was taken.
            raise http.provider_error(ProviderResponse(402, body, encode_json(body)), _error_fields)
        case _:
            # An answer this driver doesn't know: not settled, not refused; reconciliation asks.
            status = Status.PENDING
            action = awaiting
    # What settles is what Kashier says it charged, not what was asked.
    amount = request.amount
    if status in (Status.PAID, Status.AUTHORIZED):
        m = _amount_of(response, "/amount", text(response, "/currency"))
        if m is None:
            raise err_decode(config.name, "the token charge answer has no amount")
        amount = m
    return Checkout(
        provider=config.name,
        reference=request.reference,
        provider_reference=order,
        status=status,
        action=action,
        amount=amount,
        raw_request=http.redact(sent),
        raw_response=http.redact(body),
    )


def _with_reference(request: CheckoutRequest) -> dict[str, Any]:
    return {**request.metadata, "reference": request.reference}


_MAX_UNIX = 253402300799
"""The latest representable instant, 9999-12-31T23:59:59Z, in Unix seconds."""

_EPOCH = datetime(1970, 1, 1, tzinfo=UTC)


def _unix_ms(at: datetime) -> int:
    if at.tzinfo is None:
        at = at.replace(tzinfo=UTC)
    return (at - _EPOCH) // timedelta(milliseconds=1)


def _rfc3339(ms: int) -> str:
    """An RFC 3339 UTC time with the fraction's trailing zeros dropped."""
    at = _EPOCH + timedelta(milliseconds=ms)
    out = at.strftime("%Y-%m-%dT%H:%M:%S")
    fraction = f"{at.microsecond // 1000:03d}".rstrip("0")
    return out + ("." + fraction if fraction else "") + "Z"


def _inquire_session(ctx: Ctx, config: DriverConfig, payment: PaymentRef, session: str) -> Inquiry:
    hdrs = _headers(config)
    http = Http(config)
    response = http.ensure(
        http.get(ctx, _api(config) + "/v3/payment/sessions/" + session + "/payment", hdrs),
        _error_fields,
    )
    body = response.body
    if isinstance(body, dict) and "data" in body:
        body = body["data"]
    raw_status = text(body, "/status") or "UNKNOWN"
    inquiry = new_inquiry(status_of(raw_status), raw_status)
    reference = first_text(body, "/merchantOrderId", "/order")
    inquiry.reference = reference if reference is not None else payment.reference
    inquiry.provider_reference = session
    # The documented session payment carries Kashier's `orderId` ("NA" until there is one) and no
    # transaction id: a refund then targets the order's pay transaction.
    order = text(body, "/kashierOrderId")
    if order is None:
        order = text(body, "/orderId")
    if order is not None and _ascii_equal_fold(order, "NA"):
        order = None
    inquiry.transaction_id = _composite(order, text(body, "/transactionId"))
    inquiry.amount = _amount_of(body, "/amount", text(body, "/currency"))
    inquiry.method = _method_of(body)
    inquiry.raw = http.redact(response.body)
    return inquiry


def _find_transaction(ctx: Ctx, config: DriverConfig, reference: str) -> Any:
    """The newest payment transaction Kashier recorded for reference (the transactions API matches
    the merchant order id partially: only an exact match counts). None when there is none."""
    secret = config.secret("secret_key")
    http = Http(config)
    response = http.ensure(
        http.get(
            ctx,
            _api(config) + "/v2/aggregator/transactions",
            [Header("Authorization", secret)],
            [QueryPair("search", reference), QueryPair("sortType", "-1"), QueryPair("limit", "50")],
        ),
        _error_fields,
    )
    records: Any = None
    if isinstance(response.body, dict):
        records = response.body["body"] if "body" in response.body else response.body.get("data")
    if not isinstance(records, list):
        return None
    for record in records:
        id_ = text(record, "/merchantOrderId")
        if id_ is None or id_ != reference:
            continue
        kind = text(record, "/type")
        if kind is not None and not _ascii_equal_fold(kind, "PAYMENT"):
            continue
        return record
    return None


def _inquire_transaction(ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> Inquiry:
    """Reads a payment with no session (a saved-card charge) from Kashier's transaction record."""
    record = _find_transaction(ctx, config, payment.reference)
    if record is None:
        # Nothing recorded (yet): neither paid nor failed.
        return new_inquiry(Status.PENDING, "NOT_FOUND", reference=payment.reference)
    return _transaction_inquiry(record, payment)


def _saved_card(ctx: Ctx, config: DriverConfig, payment: PaymentRef, customer: str) -> CardToken | None:
    """The card a paid payment saved: the token on Kashier's transaction record, kept only if the
    customer's saved-card list holds it (so a one-time token never becomes a saved card)."""
    record = _find_transaction(ctx, config, payment.reference)
    if record is None:
        return None
    token = text(record, "/sourceOfFunds/cardInfo/cardDataToken")
    if token is None:
        return None
    api_key = config.secret("api_key")
    merchant_id = config.require("merchant_id")
    http = Http(config)
    response = http.ensure(
        http.get(
            ctx,
            _fep(config) + "/v3/cards/customer",
            [Header("Kashier-Hash", tokenization_hash(api_key, merchant_id, customer))],
            [QueryPair("customerReference", customer), QueryPair("merchantId", merchant_id)],
        ),
        _error_fields,
    )
    return saved_card_of(response.body, token, customer, record)


def _operate(
    ctx: Ctx, config: DriverConfig, payment: PaymentRef, body: dict[str, Any], amount: Money
) -> OperationResult:
    # A saved-card charge settles on creation with only Kashier's order id.
    if payment.transaction_id is not None and payment.transaction_id != "":
        target = payment.transaction_id
    elif payment.provider_reference is not None and is_order_id(payment.provider_reference):
        target = payment.provider_reference
    else:
        target = require_transaction_id(payment, config.name)
    order = target
    colon = target.find(":")
    if colon != -1:
        body["transaction"]["targetTransactionId"] = target[colon + 1 :]
        order = target[:colon]
    # No transaction id: Kashier refunds (or voids) the order's pay transaction.
    secret = config.secret("secret_key")
    http = Http(config)
    response = http.ensure(
        http.put_json(ctx, _fep(config) + "/v3/orders/" + order, [Header("Authorization", secret)], body),
        _error_fields,
    )
    return OperationResult(
        status=operation_status(response.body),
        provider_id=first_text(response.body, "/response/transactionId", "/transactionId"),
        amount=amount,
        raw=http.redact(response.body),
    )


class KashierGateway(BaseGateway):
    """The Kashier driver."""

    def __init__(self) -> None:
        super().__init__("kashier")

    def config_keys(self) -> ConfigKeys:
        return ConfigKeys(
            secrets=["secret_key", "api_key"],
            options=["merchant_id", "base_url", "fep_url", "save_card_mode", "token_interaction_source"],
            required=["secret_key", "api_key", "merchant_id"],
        )

    def capabilities(self) -> Capabilities:
        return Capabilities(
            operations=[
                Operation.CHECKOUT,
                Operation.INQUIRE,
                Operation.REFUND,
                Operation.VOID,
                Operation.WEBHOOK,
                Operation.RETURN,
                Operation.CHARGE_SAVED_CARD,
            ],
            methods=["card", "wallet", "bank_installments", "bnpl", "apple_pay", "meeza", "instapay"],
            signature_covers_outcome=True,
            signed_timestamp=False,
            partial_refunds=True,
            currencies=currency_facts(),
        )

    def checkout(self, ctx: Ctx, config: DriverConfig, request: CheckoutRequest) -> Checkout:
        """Creates a payment session and returns its hosted page."""
        hdrs = _headers(config)
        merchant_id = config.require("merchant_id")
        if request.return_url is None:
            raise err_invalid_request("Kashier needs a return URL (merchantRedirect)")
        seconds = 3600
        if request.expires_in is not None and request.expires_in <= _I64_MAX:
            seconds = request.expires_in
        now_ms = _unix_ms(now(ctx))
        now_unix = now_ms // 1000
        if seconds > _MAX_UNIX - now_unix:
            raise err_invalid_request(f"the expiry of {seconds} seconds is out of range")
        try:
            expire_at = _rfc3339(now_ms + seconds * 1000)
        except OverflowError:
            # Before year 1 (a negative expiry): not a time Kashier can take.
            raise err_invalid_request(f"the expiry of {seconds} seconds is out of range")
        customer: dict[str, Any] = {
            "email": request.customer.email,
            "reference": request.customer.id if request.customer.id is not None else request.reference,
        }
        body: dict[str, Any] = {
            "expireAt": expire_at,
            "maxFailureAttempts": 3,
            "paymentType": "credit",
            "amount": money_decimal(request.amount),
            "currency": request.amount.currency,
            "order": request.reference,
            "merchantId": merchant_id,
            "merchantRedirect": request.return_url,
            "type": "one-time",
            "display": request.language,
            "interactionSource": "ECOMMERCE",
            "customer": customer,
            "metaData": _with_reference(request),
        }
        if request.webhook_url is not None:
            body["serverWebhook"] = request.webhook_url
        methods = _allowed_methods(request.methods)
        if methods is not None:
            body["allowedMethods"] = methods
        if request.description is not None:
            body["description"] = request.description[:119]
        if _wants_saved_card(request):
            # Kashier saves the card under the customer reference: it must be the customer's own
            # id, the same one a later charge sends.
            customer["reference"] = _customer_reference(request)
            mode = config.get_or("save_card_mode", "forced")
            if mode not in ("forced", "optional"):
                raise err_config(
                    f"Kashier option save_card_mode must be `forced` or `optional`, not `{mode}`"
                )
            body["saveCard"] = mode
        http = Http(config)
        response = http.ensure(
            http.post_json(ctx, _api(config) + "/v3/payment/sessions", hdrs, body), _error_fields
        )
        session = first_text(response.body, "/_id", "/data/_id", "/id")
        if session is None:
            raise err_decode(config.name, "the session has no _id")
        link = first_text(response.body, "/sessionUrl", "/data/sessionUrl")
        if link is None:
            raise err_decode(config.name, "the session has no sessionUrl")
        return Checkout(
            provider=config.name,
            reference=request.reference,
            provider_reference=session,
            status=Status.PENDING,
            action=hosted_session(session, link, None, None),
            amount=request.amount,
            raw_request=http.redact(body),
            raw_response=http.redact(response.body),
        )

    def inquire(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> Inquiry:
        """Reads the payment session, or the transaction record of a payment with no session (a
        saved-card charge); a paid payment that saves a card reads the saved card too."""
        if payment.provider_reference is not None and not is_order_id(payment.provider_reference):
            inquiry = _inquire_session(ctx, config, payment, payment.provider_reference)
        else:
            # A saved-card charge (or a charge whose answer was lost): no session to ask.
            inquiry = _inquire_transaction(ctx, config, payment)
        if inquiry.status in (Status.PAID, Status.AUTHORIZED) and payment.save_card_for is not None:
            try:
                inquiry.card = _saved_card(ctx, config, payment, payment.save_card_for)
            except Exception as error:
                _log.warning(
                    "egypay kashier saved card lookup failed",
                    extra={"reference": payment.reference, "error": str(error)},
                )
        return inquiry

    def charge_saved(
        self, ctx: Ctx, config: DriverConfig, request: CheckoutRequest, card: CardToken
    ) -> Checkout:
        """Charges a saved card with the pay-with-token API."""
        api_key = config.secret("api_key")
        merchant_id = config.require("merchant_id")
        customer = _customer_reference(request)
        token = card.token
        if token == "":
            raise err_invalid_request("an empty Kashier card token")
        amount = money_decimal(request.amount)
        currency = request.amount.currency
        hash_ = order_hash(api_key, merchant_id, request.reference, amount, currency, customer)
        source = config.get_or("token_interaction_source", "MOTO")
        reconciliation: dict[str, Any] = {}
        if request.webhook_url is not None:
            reconciliation["webhookUrl"] = request.webhook_url
        if request.return_url is not None:
            reconciliation["merchantRedirect"] = request.return_url
            reconciliation["redirect"] = True
        order: dict[str, Any] = {"reference": request.reference, "amount": amount, "currency": currency}
        if request.description is not None:
            order["description"] = request.description[:119]
        enable_3ds = request.options.get("enable_3ds") is True
        body: dict[str, Any] = {
            "apiOperation": "PAY",
            "paymentMethod": {"type": "CARD", "card": {"cardToken": token, "enable3DS": enable_3ds}},
            "order": order,
            "customer": {"reference": customer},
            "interactionSource": source,
            "reconciliation": reconciliation,
            "metaData": _with_reference(request),
            "merchantId": merchant_id,
            "timestamp": str(_unix_ms(now(ctx))),
        }
        http = Http(config)
        response = http.ensure(
            http.post_json(ctx, _fep(config) + "/v3/orders", [Header("Kashier-Hash", hash_)], body),
            _error_fields,
        )
        return _token_charge_checkout(config, request, http, body, response.body)

    def refund(
        self, ctx: Ctx, config: DriverConfig, payment: PaymentRef, request: RefundRequest
    ) -> OperationResult:
        """Refunds part or all of the order's pay transaction."""
        return _operate(
            ctx,
            config,
            payment,
            {
                "apiOperation": "REFUND",
                "reason": request.reason if request.reason is not None else "Refund",
                "transaction": {
                    "amount": JsonNumber(number_text(JsonNumber(money_decimal(request.amount)))),
                },
            },
            request.amount,
        )

    def void(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> OperationResult:
        """Voids the order's pay transaction."""
        return _operate(ctx, config, payment, {"apiOperation": "VOID", "transaction": {}}, payment.amount)

    def parse_webhook(self, ctx: Ctx, config: DriverConfig, request: IncomingRequest) -> WebhookEvent:
        """Verifies and reads an `x-kashier-signature` webhook."""
        api_key = config.secret("api_key")
        received = request.header(SIGNATURE_HEADER)
        if received is None:
            raise err_missing_signature(config.name)
        payload = request.json(config.name)
        if not is_object(payload) or "data" not in payload:
            raise err_decode(config.name, "the webhook has no `data`")
        data = payload["data"]
        raw_keys = pointer(data, "/signatureKeys").value
        if not isinstance(raw_keys, list) or len(raw_keys) == 0:
            # Without the signed key list nothing can be verified: fail closed.
            raise err_missing_signature(config.name)
        expected = hmac_sha256_hex(api_key, webhook_signature_string(data))
        if not hex_eq(expected, received):
            raise err_invalid_signature(config.name)
        # Everything used to locate or settle the payment must be signed.
        signed = _string_keys(data)
        for key in SIGNED_WEBHOOK_KEYS:
            if key not in signed:
                raise err_missing_signature(config.name)
        event_name = _ascii_lower(text(payload, "/event") or "pay")
        outcome = _ascii_upper(text(data, "/status") or "")
        kind: WebhookKind = "payment"
        success = outcome == "SUCCESS"
        if event_name == "refund" and success:
            kind = "refund"
            status = Status.REFUNDED
        elif event_name == "partial_refund" and success:
            kind = "refund"
            status = Status.PARTIALLY_REFUNDED
        elif event_name in ("void", "reversal") and success:
            kind = "void"
            status = Status.VOIDED
        elif event_name in ("refund", "partial_refund"):
            # A failed or pending refund/void leaves the payment as it was.
            kind = "refund"
            status = Status.PAID
        elif event_name in ("void", "reversal"):
            kind = "void"
            status = Status.PAID
        elif event_name == "reject" and success:
            # A successful `reject` turns the payment down (an instalment or BNPL application).
            status = Status.FAILED
        elif event_name == "authorize" and success:
            status = Status.AUTHORIZED
        elif success:
            status = Status.PAID
        elif outcome == "FAILURE":
            status = Status.FAILED
        else:
            status = status_of(outcome)
        transaction = text(data, "/transactionId") or ""
        event = new_webhook_event(
            config.name,
            status,
            event_name + ":" + outcome,
            transaction + ":" + event_name + ":" + outcome,
        )
        event.kind = kind
        event.reference = text(data, "/merchantOrderId")
        event.provider_reference = text(data, "/kashierOrderId")
        if event.provider_reference is not None:
            event.transaction_id = event.provider_reference + ":" + transaction
        event.amount = _amount_of(data, "/amount", text(data, "/currency"))
        event.method = _method_of(data)
        event.raw = redacted_value(payload, config.secret_values())
        return event

    def verify_return(self, ctx: Ctx, config: DriverConfig, request: IncomingRequest) -> ReturnOutcome:
        """Verifies a signed redirect."""
        api_key = config.secret("api_key")
        fields = request.fields()
        received = fields.get("signature")
        if received is None:
            raise err_missing_signature(config.name)
        # Absent is `null`; present but empty stays empty (the docs' sample).
        message = "&".join(key + "=" + fields.get(key, "null") for key in REDIRECT_FIELDS)
        if not hex_eq(hmac_sha256_hex(api_key, message), received):
            raise err_invalid_signature(config.name)
        return ReturnOutcome(
            reference=fields.get("merchantOrderId"),
            provider_reference=fields.get("orderId"),
            verified=True,
        )


CONSTRUCTORS: dict[str, Callable[[], Gateway]] = {
    "kashier": KashierGateway,
}
