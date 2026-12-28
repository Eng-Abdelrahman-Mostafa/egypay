"""OPay Egypt: the cashier (hosted checkout), payment status, refunds and signed callbacks.

Credentials: `secret_key` (signs status/refund calls and callbacks). Options: `public_key`,
`merchant_id`, `base_url` (`https://sandboxapi.opaycheckout.com` /
`https://api.opaycheckout.com`), `refund_path`, `country` (`EG`).
"""

from __future__ import annotations

import re
from collections.abc import Callable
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
    Json,
    JsonNumber,
    Method,
    Money,
    Operation,
    OperationResult,
    OperationStatus,
    PaymentRef,
    ProviderResponse,
    RefundRequest,
    Status,
    WebhookEvent,
    bnpl,
    card,
    currency_facts,
    customer_full_name,
    description_or,
    encode_json,
    err_decode,
    err_invalid_request,
    err_invalid_signature,
    err_missing_signature,
    first_text,
    is_object,
    items_or_total,
    kiosk,
    new_inquiry,
    new_webhook_event,
    number_text,
    option_string,
    other_method,
    parse_currency,
    pointer,
    primary_method,
    redacted_value,
    redirect,
    simple_method,
    text,
    to_value,
    value_text,
    wallet,
)
from egypay.signature import hex_eq, hmac_sha512_hex, hmac_sha3512_hex

_I64 = re.compile(r"[+-]?[0-9]+")


def _base(config: DriverConfig) -> str:
    return config.base_url("https://sandboxapi.opaycheckout.com", "https://api.opaycheckout.com")


def _country(config: DriverConfig) -> str:
    return config.get_or("country", "EG")


def _refunded_flag(payload: Any) -> bool:
    v = pointer(payload, "/refunded").value
    if isinstance(v, bool):
        return v
    if isinstance(v, str):
        return v in ("true", "t")
    return False


def callback_string(payload: Any) -> str:
    """The string a callback is signed over."""

    def field(key: str) -> str:
        f = pointer(payload, "/" + key)
        return value_text(f.value) if f.found else ""

    refunded = "t" if _refunded_flag(payload) else "f"
    return (
        f'{{Amount:"{field("amount")}",Currency:"{field("currency")}",Reference:"{field("reference")}",'
        f'Refunded:{refunded},Status:"{field("status")}",Timestamp:"{field("timestamp")}",'
        f'Token:"{field("token")}",TransactionID:"{field("transactionId")}"}}'
    )


def status_of(raw: str) -> Status:
    """An OPay status, normalised."""
    match raw.upper():
        case "SUCCESS":
            return Status.PAID
        case "FAIL" | "FAILED":
            return Status.FAILED
        case "CLOSE" | "CLOSED":
            return Status.EXPIRED
        case "CANCEL" | "CANCELLED":
            return Status.CANCELLED
    return Status.PENDING


def _pay_method(method: Method) -> str | None:
    match method.type:
        case "card" | "meeza":
            return "BankCard"
        case "fawry_reference" | "kiosk":
            return "ReferenceCode"
        case "bnpl":
            if method.provider == "valu":
                return "VALU"
            if method.provider == "shahry":
                return "Shahry"
            return None
        case "wallet":
            return "VodafoneCash" if method.provider == "vodafone_cash" else "MWALLET"
        case "bank_installments":
            return "BankInstallment"
    return None


def _method_of(instrument: str) -> Method:
    match instrument.upper():
        case "BANKCARD" | "CARD":
            return card
        case "REFERENCECODE":
            return kiosk("any")
        case "VALU":
            return bnpl("valu")
        case "SHAHRY":
            return bnpl("shahry")
        case "VODAFONECASH":
            return wallet("vodafone_cash")
        case "MWALLET" | "BALANCEPAYMENT":
            return wallet("any")
        case "BANKINSTALLMENT":
            return simple_method("bank_installments")
    return other_method(instrument.upper().lower())


def _error_fields(body: Any) -> tuple[str, str]:
    return first_text(body, "/code") or "", first_text(body, "/message") or ""


def _ensure_ok(http: Http, response: ProviderResponse) -> ProviderResponse:
    http.ensure(response, _error_fields)
    code = text(response.body, "/code")
    if code is not None and code != "00000":
        raise http.provider_error(response, _error_fields)
    return response


def _parse_i64(s: str) -> int | None:
    """A base-10 signed 64-bit integer (Go's strconv.ParseInt)."""
    if not _I64.fullmatch(s):
        return None
    n = int(s)
    if n > 2**63 - 1 or n < -(2**63):
        return None
    return n


def _amount_of(value: Any) -> Money | None:
    v = pointer(value, "/total")
    if not v.found:
        return None
    total: int | None = None
    if isinstance(v.value, JsonNumber):
        total = _parse_i64(v.value.text)
    elif isinstance(v.value, str):
        total = _parse_i64(v.value)
    if total is None:
        return None
    currency = "EGP"
    code = text(value, "/currency")
    if code is not None:
        try:
            currency = parse_currency(code)
        except (EgypayError, ValueError):
            pass  # keep EGP
    return Money(total, currency)


def sorted_value(value: Any) -> Json:
    """Value with every object's keys in alphabetical order, at every depth, and numbers written
    the way the reference implementation prints them. OPay signs the request JSON "sorted
    according to the alphabetical order of the request keys"."""
    return _normalised(to_value(value))


def _normalised(value: Json) -> Json:
    if isinstance(value, JsonNumber):
        return JsonNumber(number_text(value))
    if isinstance(value, list):
        return [_normalised(v) for v in value]
    if is_object(value):
        return {k: _normalised(v) for k, v in value.items()}
    return value


def sorted_json(value: Any) -> str:
    """The compact JSON text of :func:`sorted_value`: the exact text OPay signs."""
    return encode_json(sorted_value(value))


def _signed_post(
    ctx: Ctx,
    config: DriverConfig,
    path: str,
    body: dict[str, Any],
    read_only: bool,
) -> tuple[Http, ProviderResponse]:
    secret = config.secret("secret_key")
    merchant = config.require("merchant_id")
    raw = sorted_json(body)
    sig = hmac_sha512_hex(secret, raw)
    http = Http(config)
    response = http.post_raw_json(
        ctx,
        _base(config) + path,
        [Header("Authorization", "Bearer " + sig), Header("MerchantId", merchant)],
        raw,
        read_only,
    )
    return http, response


class OpayGateway(BaseGateway):
    """The OPay driver."""

    def __init__(self) -> None:
        super().__init__("opay")

    def config_keys(self) -> ConfigKeys:
        return ConfigKeys(
            secrets=["secret_key"],
            options=["public_key", "merchant_id", "base_url", "refund_path", "country"],
            required=["secret_key", "public_key", "merchant_id"],
        )

    def capabilities(self) -> Capabilities:
        return Capabilities(
            operations=[Operation.CHECKOUT, Operation.INQUIRE, Operation.REFUND, Operation.WEBHOOK],
            methods=["card", "wallet", "kiosk", "bnpl", "bank_installments"],
            signature_covers_outcome=True,
            signed_timestamp=False,
            partial_refunds=True,
            currencies=currency_facts(),
        )

    def checkout(self, ctx: Ctx, config: DriverConfig, request: CheckoutRequest) -> Checkout:
        public_key = config.require("public_key")
        merchant = config.require("merchant_id")
        if request.return_url is None:
            raise err_invalid_request("OPay needs a return URL")
        return_url = request.return_url
        if request.webhook_url is None:
            raise err_invalid_request("OPay needs a callback (webhook) URL")
        webhook_url = request.webhook_url
        items = items_or_total(request)
        name = request.reference
        if request.description is not None:
            name = request.description
        elif len(items) > 0:
            name = items[0].name
        cancel_url = option_string(request, "cancel_url") or return_url
        expire_at = 30
        if request.expires_in is not None:
            expire_at = max((request.expires_in + 59) // 60, 1)
        products = [
            {
                "productId": item.id,
                "name": item.name,
                "description": item.description if item.description is not None else item.name,
                "price": item.unit_price.minor,
                "quantity": item.quantity,
            }
            for item in items
        ]
        body: dict[str, Any] = {
            "country": _country(config),
            "reference": request.reference,
            "amount": {"total": request.amount.minor, "currency": request.amount.currency},
            "returnUrl": return_url,
            "callbackUrl": webhook_url,
            "cancelUrl": cancel_url,
            "expireAt": expire_at,
            "product": {"name": name, "description": description_or(request, name)},
            "productList": products,
            "userInfo": {
                "userEmail": request.customer.email,
                "userId": request.customer.id if request.customer.id is not None else "",
                "userMobile": request.customer.phone,
                "userName": customer_full_name(request.customer),
            },
        }
        method = primary_method(request)
        if method is not None:
            pm = _pay_method(method)
            if pm is not None:
                body["payMethod"] = pm
        http = Http(config)
        response = _ensure_ok(
            http,
            http.post_json(
                ctx,
                _base(config) + "/api/v1/international/cashier/create",
                [Header("Authorization", "Bearer " + public_key), Header("MerchantId", merchant)],
                body,
            ),
        )
        url = text(response.body, "/data/cashierUrl")
        if url is None:
            raise err_decode(config.name, "the cashier response has no cashierUrl")
        return Checkout(
            provider=config.name,
            reference=request.reference,
            provider_reference=text(response.body, "/data/orderNo"),
            status=Status.PENDING,
            action=redirect(url),
            amount=request.amount,
            raw_request=http.redact(to_value(body)),
            raw_response=http.redact(response.body),
        )

    def inquire(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> Inquiry:
        body = {"country": _country(config), "reference": payment.reference}
        http, raw = _signed_post(ctx, config, "/api/v1/international/cashier/status", body, True)
        response = _ensure_ok(http, raw)
        data = pointer(response.body, "/data").value
        raw_status = text(data, "/status") or "UNKNOWN"
        inquiry = new_inquiry(status_of(raw_status), raw_status)
        inquiry.reference = text(data, "/reference") or payment.reference
        inquiry.provider_reference = text(data, "/orderNo")
        inquiry.transaction_id = text(data, "/orderNo")
        amount = pointer(data, "/amount")
        if amount.found:
            inquiry.amount = _amount_of(amount.value)
        inquiry.raw = http.redact(response.body)
        return inquiry

    def refund(
        self, ctx: Ctx, config: DriverConfig, payment: PaymentRef, request: RefundRequest
    ) -> OperationResult:
        body: dict[str, Any] = {
            "country": _country(config),
            "reference": request.refund_reference,
            "originalReference": payment.reference,
            # The documented request has one amount, the refund's: OPay answers with it as
            # `refundAmount`.
            "amount": {"total": request.amount.minor, "currency": request.amount.currency},
        }
        if request.reason is not None:
            body["refundReason"] = request.reason
        path = config.get_or("refund_path", "/api/v1/international/payment/refund/create")
        http, raw = _signed_post(ctx, config, path, body, False)
        response = _ensure_ok(http, raw)
        order_status = text(response.body, "/data/orderStatus") or ""
        status: OperationStatus = "pending"
        match order_status.upper():
            case "SUCCESS":
                status = "succeeded"
            case "FAIL" | "FAILED" | "CLOSE":
                status = "failed"
        return OperationResult(
            status=status,
            provider_id=text(response.body, "/data/orderNo"),
            amount=request.amount,
            raw=http.redact(response.body),
        )

    def parse_webhook(self, ctx: Ctx, config: DriverConfig, request: IncomingRequest) -> WebhookEvent:
        secret = config.secret("secret_key")
        body = request.json(config.name)
        received = text(body, "/sha512")
        if received is None:
            raise err_missing_signature(config.name)
        found = pointer(body, "/payload")
        if not found.found:
            raise err_decode(config.name, "the callback has no `payload`")
        payload = found.value
        expected = hmac_sha3512_hex(secret, callback_string(payload))
        if not hex_eq(expected, received):
            raise err_invalid_signature(config.name)
        raw_status = text(payload, "/status") or ""
        # `refunded` is documented as a string ("true"/"false"); accept the boolean too, exactly
        # as callback_string signs it.
        refunded = _refunded_flag(payload)
        status = status_of(raw_status)
        if refunded and raw_status.lower() == "success":
            status = Status.REFUNDED
        transaction = text(payload, "/transactionId") or ""
        event = new_webhook_event(
            config.name, status, raw_status, f"{transaction}:{raw_status}:{'refund' if refunded else 'pay'}"
        )
        if refunded:
            event.kind = "refund"
        event.reference = text(payload, "/reference")
        event.transaction_id = None if transaction == "" else transaction
        currency = "EGP"
        code = text(payload, "/currency")
        if code is not None:
            try:
                currency = parse_currency(code)
            except (EgypayError, ValueError):
                pass  # keep EGP
        amount = text(payload, "/amount")
        if amount is not None:
            minor = _parse_i64(amount)
            if minor is not None:
                event.amount = Money(minor, currency)
        instrument = text(payload, "/instrumentType")
        if instrument is not None:
            event.method = _method_of(instrument)
        event.raw = redacted_value(body, config.secret_values())
        return event


CONSTRUCTORS: dict[str, Callable[[], Gateway]] = {
    "opay": OpayGateway,
}
