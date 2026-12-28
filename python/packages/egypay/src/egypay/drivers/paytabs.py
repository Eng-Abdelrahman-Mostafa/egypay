"""PayTabs (Egypt region): the hosted payment page, transaction query, refund, void and capture
through follow-up transactions, signed IPNs and signed returns.

Credentials: `server_key`. Options: `profile_id`, `base_url` (other regions have their own
hosts). PayTabs has no separate sandbox host: test profiles are created in the dashboard.
"""

from __future__ import annotations

import re
from collections.abc import Callable, Mapping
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
    OperationStatus,
    PaymentRef,
    Pointer,
    RefundRequest,
    ReturnOutcome,
    Status,
    WebhookEvent,
    WebhookKind,
    bnpl,
    card,
    currency_facts,
    customer_full_name,
    description_or,
    err_decode,
    err_invalid_request,
    err_invalid_signature,
    err_missing_signature,
    first_text,
    is_object,
    kiosk,
    money_decimal,
    money_from_json_major,
    new_inquiry,
    new_webhook_event,
    number_text,
    option_string,
    other_method,
    parse_currency,
    redacted_value,
    redirect,
    simple_method,
    sorted_keys,
    text,
    wallet,
)
from egypay.gateway._strings import js_trim
from egypay.signature import hex_eq, hmac_sha256_hex, php_url_encode

SIGNATURE_HEADER = "signature"
"""The IPN signature header."""

_HOST = "https://secure-egypt.paytabs.com"
_INTEGER = re.compile(r"[+-]?[0-9]+")


def _base(config: DriverConfig) -> str:
    return config.base_url(_HOST, _HOST)


def return_string(fields: Mapping[str, str]) -> str:
    """The string a return POST is signed over: every non-empty field but `signature`, sorted by
    key, encoded like PHP's `http_build_query`."""
    parts: list[str] = []
    for key in sorted_keys(dict(fields)):
        value = fields.get(key) or ""
        if key == "signature" or value == "":
            continue
        parts.append(php_url_encode(key) + "=" + php_url_encode(value))
    return "&".join(parts)


def status_of(response_status: str, tran_type: str) -> Status:
    """A `payment_result.response_status` for a transaction type, normalised."""
    kind = tran_type.lower()
    match response_status.upper():
        case "A":
            match kind:
                case "refund":
                    return Status.REFUNDED
                case "void" | "release":
                    return Status.VOIDED
                case "auth":
                    return Status.AUTHORIZED
                case "register":
                    # A `register` only saves the card: never a payment.
                    return Status.PENDING
            return Status.PAID
        case "H" | "P":
            return Status.PENDING
        case "V":
            return Status.VOIDED
        case "X":
            return Status.EXPIRED
        case "C":
            return Status.CANCELLED
    return Status.FAILED


def _text_or(value: Any, path: str, fallback: str) -> str:
    t = text(value, path)
    return fallback if t is None else t


def _method_of(info: Any) -> Method | None:
    raw = first_text(info, "/payment_method", "/card_scheme")
    if raw is None:
        return None
    method = raw.lower()
    if "meeza" in method:
        return simple_method("meeza")
    if "valu" in method:
        return bnpl("valu")
    if "aman" in method:
        return kiosk("aman")
    if "apple" in method:
        return simple_method("apple_pay")
    if "wallet" in method:
        return wallet("any")
    if any(p in method for p in ("visa", "mastercard", "card", "mada", "amex")):
        return card
    return other_method(method)


def _payment_methods(methods: list[Method]) -> list[str]:
    out: list[str] = []
    for method in methods:
        match method.type:
            case "card":
                out.append("creditcard")
            case "meeza":
                out.append("meezaqr")
            case "bnpl":
                out.append("valu")
            case "kiosk":
                out.append("aman")
            case "apple_pay":
                out.append("applepay")
            case "other":
                out.append(method.value or "")
    return out


def _field(body: Any, key: str) -> Pointer:
    if not is_object(body) or key not in body:
        return Pointer(False, None)
    return Pointer(True, body[key])


def _money_of(body: Any) -> Money | None:
    currency = "EGP"
    code = first_text(body, "/cart_currency", "/tran_currency")
    if code is not None:
        try:
            currency = parse_currency(code)
        except (EgypayError, ValueError):
            pass  # keep EGP
    value = _field(body, "cart_amount")
    if not value.found:
        value = _field(body, "tran_total")
        if not value.found:
            return None
    try:
        return money_from_json_major(value.value, currency)
    except (EgypayError, ValueError):
        return None


def _error_fields(body: Any) -> tuple[str, str]:
    code = first_text(body, "/code", "/payment_result/response_code") or ""
    message = first_text(body, "/message", "/payment_result/response_message") or ""
    return code, message


def _auth(config: DriverConfig) -> list[Header]:
    return [Header("Authorization", config.secret("server_key"))]


def _profile(config: DriverConfig) -> JsonNumber | str:
    id_ = config.require("profile_id")
    if _INTEGER.fullmatch(id_):
        n = int(id_)
        if -(2**63) <= n <= 2**63 - 1:
            return JsonNumber(str(n))
    return id_


def _decimal_number(amount: Money) -> JsonNumber:
    return JsonNumber(number_text(JsonNumber(money_decimal(amount))))


def _follow_up(
    ctx: Ctx,
    config: DriverConfig,
    payment: PaymentRef,
    tran_type: str,
    amount: Money,
    reason: str | None,
    cart_id: str,
) -> OperationResult:
    tran_ref = payment.transaction_id if payment.transaction_id is not None else payment.provider_reference
    if tran_ref is None:
        raise err_invalid_request(f"a PayTabs {tran_type} needs the original tran_ref")
    profile_id = _profile(config)
    body: dict[str, Any] = {
        "profile_id": profile_id,
        "tran_type": tran_type,
        "tran_class": "ecom",
        "cart_id": cart_id,
        "cart_currency": amount.currency,
        "cart_amount": _decimal_number(amount),
        "cart_description": reason if reason is not None else tran_type,
        "tran_ref": tran_ref,
    }
    headers = _auth(config)
    http = Http(config)
    response = http.ensure(
        http.post_json(ctx, _base(config) + "/payment/request", headers, body), _error_fields
    )
    status: OperationStatus = "failed"
    match _text_or(response.body, "/payment_result/response_status", ""):
        case "A":
            status = "succeeded"
        case "H" | "P":
            status = "pending"
    return OperationResult(
        status=status,
        provider_id=text(response.body, "/tran_ref"),
        amount=amount,
        raw=http.redact(response.body),
    )


class PaytabsGateway(BaseGateway):
    """PayTabs."""

    def __init__(self) -> None:
        super().__init__("paytabs")

    def config_keys(self) -> ConfigKeys:
        return ConfigKeys(
            secrets=["server_key"],
            options=["profile_id", "base_url"],
            required=["server_key", "profile_id"],
        )

    def capabilities(self) -> Capabilities:
        return Capabilities(
            operations=[
                Operation.CHECKOUT,
                Operation.INQUIRE,
                Operation.REFUND,
                Operation.VOID,
                Operation.CAPTURE,
                Operation.WEBHOOK,
                Operation.RETURN,
            ],
            methods=["card", "meeza", "bnpl", "kiosk", "apple_pay"],
            signature_covers_outcome=True,
            signed_timestamp=False,
            partial_refunds=True,
            currencies=currency_facts(),
        )

    def checkout(self, ctx: Ctx, config: DriverConfig, request: CheckoutRequest) -> Checkout:
        headers = _auth(config)
        profile_id = _profile(config)
        tran_type = "auth" if option_string(request, "capture") == "manual" else "sale"
        customer = request.customer
        body: dict[str, Any] = {
            "profile_id": profile_id,
            "tran_type": tran_type,
            "tran_class": "ecom",
            "cart_id": request.reference,
            "cart_description": description_or(request, request.reference),
            "cart_currency": request.amount.currency,
            "cart_amount": _decimal_number(request.amount),
            "paypage_lang": request.language,
            "hide_shipping": True,
            "customer_details": {
                "name": customer_full_name(customer),
                "email": customer.email,
                "phone": customer.phone,
                "street1": customer.street if customer.street is not None else "NA",
                "city": customer.city if customer.city is not None else "Cairo",
                "state": "C",
                "country": customer.country if customer.country is not None else "EG",
            },
        }
        if request.webhook_url is not None:
            body["callback"] = request.webhook_url
        if request.return_url is not None:
            body["return"] = request.return_url
        methods = _payment_methods(request.methods)
        if len(methods) > 0:
            body["payment_methods"] = methods
        http = Http(config)
        response = http.ensure(
            http.post_json(ctx, _base(config) + "/payment/request", headers, body), _error_fields
        )
        url = text(response.body, "/redirect_url")
        if url is None:
            raise err_decode(config.name, "the response has no redirect_url")
        return Checkout(
            provider=config.name,
            reference=request.reference,
            provider_reference=text(response.body, "/tran_ref"),
            status=Status.PENDING,
            action=redirect(url),
            amount=request.amount,
            raw_request=http.redact(body),
            raw_response=http.redact(response.body),
        )

    def inquire(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> Inquiry:
        profile_id = _profile(config)
        body: dict[str, Any] = {"profile_id": profile_id}
        if payment.provider_reference is not None:
            body["tran_ref"] = payment.provider_reference
        else:
            body["cart_id"] = payment.reference
        headers = _auth(config)
        http = Http(config)
        response = http.ensure(
            http.post_json_read_only(ctx, _base(config) + "/payment/query", headers, body),
            _error_fields,
        )
        # A cart_id query answers with a list; take the latest transaction.
        transaction: Any = response.body
        if isinstance(transaction, list):
            transaction = transaction[-1] if len(transaction) > 0 else None
        response_status = _text_or(transaction, "/payment_result/response_status", "")
        tran_type = _text_or(transaction, "/tran_type", "sale")
        status = status_of(response_status, tran_type) if response_status != "" else Status.PENDING
        inquiry = new_inquiry(status, tran_type + ":" + response_status)
        inquiry.reference = text(transaction, "/cart_id") or payment.reference
        inquiry.provider_reference = text(transaction, "/tran_ref")
        inquiry.transaction_id = text(transaction, "/tran_ref")
        inquiry.amount = _money_of(transaction)
        info = _field(transaction, "payment_info")
        if info.found:
            inquiry.method = _method_of(info.value)
        inquiry.raw = http.redact(response.body)
        return inquiry

    def refund(
        self, ctx: Ctx, config: DriverConfig, payment: PaymentRef, request: RefundRequest
    ) -> OperationResult:
        return _follow_up(
            ctx, config, payment, "refund", request.amount, request.reason, request.refund_reference
        )

    def void(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> OperationResult:
        return _follow_up(ctx, config, payment, "void", payment.amount, None, payment.reference)

    def capture(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef, amount: Money) -> OperationResult:
        return _follow_up(ctx, config, payment, "capture", amount, None, payment.reference)

    def parse_webhook(self, ctx: Ctx, config: DriverConfig, request: IncomingRequest) -> WebhookEvent:
        key = config.secret("server_key")
        received = request.header(SIGNATURE_HEADER)
        if received is None:
            raise err_missing_signature(config.name)
        if not hex_eq(hmac_sha256_hex(key, request.body), received):
            raise err_invalid_signature(config.name)
        body = request.json(config.name)
        # PayTabs' SDK checks that the IPN belongs to the configured profile before trusting it.
        expected = config.get("profile_id")
        if expected is not None:
            got = text(body, "/profile_id")
            if got is not None and js_trim(expected) != js_trim(got):
                raise err_invalid_signature(config.name)
        response_status = _text_or(body, "/payment_result/response_status", "")
        tran_type = _text_or(body, "/tran_type", "sale")
        status = status_of(response_status, tran_type)
        tran_ref = _text_or(body, "/tran_ref", "")
        succeeded = response_status.upper() == "A"
        kind: WebhookKind = "payment"
        # A declined refund or void says nothing new about the payment.
        match tran_type.lower():
            case "refund":
                kind = "refund"
                if not succeeded:
                    status = Status.PAID
            case "void" | "release":
                kind = "void"
                if not succeeded:
                    status = Status.PAID
        event = new_webhook_event(
            config.name, status, tran_type + ":" + response_status, tran_ref + ":" + response_status
        )
        event.kind = kind
        event.reference = text(body, "/cart_id")
        previous = text(body, "/previous_tran_ref")
        event.provider_reference = previous if previous is not None and kind != "payment" else tran_ref
        event.transaction_id = tran_ref
        event.amount = _money_of(body)
        info = _field(body, "payment_info")
        if info.found:
            event.method = _method_of(info.value)
        event.raw = redacted_value(body, config.secret_values())
        return event

    def verify_return(self, ctx: Ctx, config: DriverConfig, request: IncomingRequest) -> ReturnOutcome:
        key = config.secret("server_key")
        fields = request.fields()
        received = fields.get("signature")
        if received is None:
            raise err_missing_signature(config.name)
        if not hex_eq(hmac_sha256_hex(key, return_string(fields)), received):
            raise err_invalid_signature(config.name)
        return ReturnOutcome(
            verified=True,
            reference=fields.get("cartId"),
            provider_reference=fields.get("tranRef"),
        )


CONSTRUCTORS: dict[str, Callable[[], Gateway]] = {
    "paytabs": PaytabsGateway,
}
