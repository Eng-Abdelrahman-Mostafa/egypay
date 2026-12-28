"""MyFatoorah: the hosted payment page (`POST /v3/payments`), invoice inquiry
(`GET /v3/invoices/…`), refunds (`POST /v3/refunds`), the methods and service charges
`InitiatePayment` lists for an amount (fed into the payment picker), and version 2 webhooks
signed with `MyFatoorah-Signature`.

Credentials: `api_key` (the `Authorization: Bearer` token) and `webhook_secret` (the secret the
webhook v2 signature is keyed with). Options: `country` (the live host: `EGY` (default)
`api-eg.myfatoorah.com`; `KWT`, `BHR`, `OMN`, `JOR` `api.myfatoorah.com`; `SAU` `api-sa…`;
`ARE` `api-ae…`; `QAT` `api-qa…`; every country tests on `apitest.myfatoorah.com`) and
`base_url`.

The webhook signature covers the invoice id, the invoice and transaction statuses and the
payment id, but not the amount, so `signature_covers_outcome` is false: a verified webhook only
says which invoice to ask about, and the payment settles from the invoice inquiry. The browser
return carries an unsigned `paymentId`; the return URL also carries the reference, which only
triggers that inquiry.

A refund is a request MyFatoorah's finance team reviews: it starts pending.
"""

from __future__ import annotations

import math
import re
from collections.abc import Callable
from typing import Any

from egypay.gateway import (
    CARD,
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
    ProviderMethod,
    ProviderResponse,
    RefundRequest,
    Status,
    WebhookEvent,
    currency_facts,
    encode_json,
    err_config,
    err_decode,
    err_invalid_signature,
    err_missing_signature,
    is_object,
    money_decimal,
    money_from_json_major,
    new_inquiry,
    new_webhook_event,
    number_text,
    other_method,
    parse_currency,
    pointer,
    primary_method,
    redacted_value,
    redirect,
    require_transaction_id,
    simple_method,
)
from egypay.gateway import first_text as json_first_text
from egypay.gateway import text as json_text
from egypay.gateway._strings import js_trim
from egypay.signature import exact_eq, hmac_sha256_base64, rfc3986

SIGNATURE_HEADER = "myfatoorah-signature"
"""The webhook signature header."""

VERSION_HEADER = "myfatoorah-webhook-version"
"""The webhook version header (only `v2` is accepted)."""

TEST_HOST = "https://apitest.myfatoorah.com"
"""The test host every country shares."""

_I64_MAX = 2**63 - 1
_I64_MIN = -(2**63)
_U64_MAX = 2**64 - 1

_INT = re.compile(r"[+-]?[0-9]+")


def live_host(country: str) -> str:
    """The live API host for a country (ISO 3166 alpha-3), as MyFatoorah's library configures it
    (config error for a country MyFatoorah doesn't serve)."""
    upper = country.upper()
    match upper:
        case "EGY":
            return "https://api-eg.myfatoorah.com"
        case "KWT" | "BHR" | "OMN" | "JOR":
            return "https://api.myfatoorah.com"
        case "SAU":
            return "https://api-sa.myfatoorah.com"
        case "ARE":
            return "https://api-ae.myfatoorah.com"
        case "QAT":
            return "https://api-qa.myfatoorah.com"
    raise err_config(
        f"MyFatoorah has no API host for country `{upper}` (EGY, KWT, BHR, OMN, JOR, SAU, ARE, QAT)"
    )


def _base(config: DriverConfig) -> str:
    url = config.get("base_url")
    if url is not None:
        return url.rstrip("/")
    if config.mode != "live":
        return TEST_HOST
    return live_host(config.get_or("country", "EGY"))


def _is_int(t: str) -> bool:
    return _INT.fullmatch(t) is not None


def _php_text(value: Any) -> str:
    """A JSON value as PHP's sprintf('%s', …) writes it into the signed string (the way
    MyFatoorah's library builds it): null and false are empty, true is 1, whole floats have no
    fraction."""
    if value is None:
        return ""
    if isinstance(value, bool):
        return "1" if value else ""
    if isinstance(value, str):
        return value
    if isinstance(value, int):
        return str(value)
    if isinstance(value, JsonNumber):
        t = value.text
        if _is_int(t):
            n = int(t)
            if (_I64_MIN <= n <= _I64_MAX) or (0 <= n <= _U64_MAX and not t.startswith("-")):
                return t
        try:
            f = float(t)
        except ValueError:
            f = math.nan
        if math.isfinite(f) and f == math.trunc(f) and abs(f) < 1e15:
            return str(int(f))
        return number_text(value)
    return encode_json(value)


def _signed_fields(code: int) -> list[str] | None:
    """The signed fields of a version 2 webhook, in MyFatoorah's order, per event code."""
    match code:
        case 1:
            return [
                "Invoice.Id",
                "Invoice.Status",
                "Transaction.Status",
                "Transaction.PaymentId",
                "Invoice.ExternalIdentifier",
            ]
        case 2:
            return ["Refund.Id", "Refund.Status", "Amount.ValueInBaseCurrency", "ReferencedInvoice.Id"]
        case 3:
            return ["Deposit.Reference", "Deposit.ValueInBaseCurrency", "Deposit.NumberOfTransactions"]
        case 4:
            return ["Supplier.Code", "KycDecision.Status"]
        case 5:
            return ["Recurring.Id", "Recurring.Status", "Recurring.InitialInvoiceId"]
    return None


def _get(value: Any, key: str) -> tuple[bool, Any]:
    """An object's member (not found for a non-object)."""
    if not is_object(value) or key not in value:
        return False, None
    return True, value[key]


def _field(data: Any, path: str) -> tuple[bool, Any]:
    current = data
    for key in path.split("."):
        found, nxt = _get(current, key)
        if not found:
            return False, None
        current = nxt
    return True, current


def webhook_signature_string(code: int, data: Any) -> str | None:
    """The string a version 2 webhook is signed over: the event's fields in MyFatoorah's order,
    `Name=value` joined with `,` (a missing or null value is empty). None for an event code
    MyFatoorah doesn't document."""
    fields = _signed_fields(code)
    if fields is None:
        return None
    parts: list[str] = []
    for name in fields:
        found, value = _field(data, name)
        parts.append(name + "=" + (_php_text(value) if found else ""))
    return ",".join(parts)


def webhook_signature(secret: str, code: int, data: Any) -> str | None:
    """The `MyFatoorah-Signature` of a version 2 webhook: base64(HMAC_SHA256(secret, string))."""
    message = webhook_signature_string(code, data)
    if message is None:
        return None
    return hmac_sha256_base64(secret, message)


def _text(value: Any, path: str) -> str | None:
    return json_text(value, path)


def _text_or(value: Any, path: str) -> str:
    t = json_text(value, path)
    return "" if t is None else t


def _equal_fold(a: str, b: str) -> bool:
    return a.lower() == b.lower()


def _error_fields(body: Any) -> tuple[str, str]:
    found, errs = _get(body, "ValidationErrors")
    if not found:
        found, errs = _get(body, "FieldsErrors")
    message = ""
    if isinstance(errs, list):
        message = "; ".join(_text_or(e, "/Name") + ": " + _text_or(e, "/Error") for e in errs)
    if message == "":
        message = json_first_text(body, "/Data/ErrorMessage", "/Message") or ""
    code = json_first_text(body, "/Data/ErrorCode", "/ErrorCode") or ""
    return code, message


def _ensure_ok(http: Http, response: ProviderResponse) -> ProviderResponse:
    """The response if it is 2xx and `IsSuccess` isn't false (MyFatoorah's own success test)."""
    response = http.ensure(response, _error_fields)
    refused = False
    found, v = _get(response.body, "IsSuccess")
    if found:
        if isinstance(v, bool):
            refused = not v
        elif isinstance(v, str):
            refused = not _equal_fold(v, "true")
    if refused:
        raise http.provider_error(response, _error_fields)
    return response


def _bearer(config: DriverConfig) -> list[Header]:
    return [Header("Authorization", "Bearer " + config.secret("api_key"))]


def _amount_number(m: Money) -> JsonNumber:
    return JsonNumber(number_text(JsonNumber(money_decimal(m))))


def _v3_method(method: Method) -> str | None:
    """The `PaymentMethod` value `POST /v3/payments` takes; None shows every enabled method."""
    match method.type:
        case "card":
            return "CARD"
        case "apple_pay":
            return "APPLE_PAY"
        case "other":
            return (method.value or "").upper()
    return None


def _method_of_code(code: str) -> Method | None:
    """The method an `InitiatePayment` code selects, when `POST /v3/payments` can target it."""
    match code.lower():
        case "vm":
            return CARD
        case "ap":
            return simple_method("apple_pay")
        case "gp":
            return other_method("GOOGLE_PAY")
        case "kn":
            return other_method("KNET")
    return None


def _method_of_name(name: str) -> Method:
    upper = name.upper().replace(" ", "").replace("_", "")
    if "VISA" in upper or "MASTER" in upper or upper == "CARD":
        return CARD
    if "APPLEPAY" in upper:
        return simple_method("apple_pay")
    return other_method(name.lower())


def _with_reference(url: str, reference: str) -> str:
    return url + ("&" if "?" in url else "?") + "reference=" + reference


def _money_or_none(value: Any, currency: str) -> Money | None:
    try:
        return money_from_json_major(value, currency)
    except (EgypayError, ValueError, TypeError, KeyError):
        return None


def _currency_or_none(code: str) -> str | None:
    try:
        return parse_currency(code)
    except EgypayError:
        return None


def invoice_inquiry(driver: str, body: Any, payment: PaymentRef) -> Inquiry:
    """The inquiry an invoice (`GET /v3/invoices/…`) answers, after checking it is this payment's
    (decode error when the invoice is another payment's or has no status)."""
    _, data = _get(body, "Data")
    _, invoice = _get(data, "Invoice")
    id_ = json_text(invoice, "/Id")
    if id_ is None:
        raise err_decode(driver, "the invoice has no Id")
    # The answer must be about this payment: the stored invoice id, and the reference sent as the
    # external identifier.
    if payment.provider_reference is not None and payment.provider_reference != id_:
        raise err_decode(
            driver,
            f"asked for invoice Some({encode_json(payment.provider_reference)}), MyFatoorah answered {id_}",
        )
    external = json_text(invoice, "/ExternalIdentifier")
    if external is not None and external != payment.reference:
        raise err_decode(driver, f"the invoice belongs to `{external}`, not `{payment.reference}`")
    raw_status = json_text(invoice, "/Status")
    if raw_status is None:
        raise err_decode(driver, "the invoice has no Status")
    raw_status = raw_status.upper()
    _, items = _get(data, "Transactions")
    transactions: list[Any] = items if isinstance(items, list) else []

    def with_status(wanted: str) -> Any:
        for t in transactions:
            s = json_text(t, "/Status")
            if s is not None and _equal_fold(s, wanted):
                return t
        return None

    success = with_status("SUCCESS")
    authorized = with_status("AUTHORIZE")
    last = transactions[-1] if transactions else None
    last_status = json_text(last, "/Status")
    last_failed = last_status is not None and _equal_fold(last_status, "FAILED")
    # Paid only with a successful transaction, as MyFatoorah's own library decides.
    status: Status
    transaction: Any
    if raw_status == "PAID" and success is not None:
        status, transaction = Status.PAID, success
    elif authorized is not None and raw_status != "CANCELED":
        status, transaction = Status.AUTHORIZED, authorized
    elif raw_status in ("CANCELED", "CANCELLED", "EXPIRED"):
        status, transaction = Status.EXPIRED, last
    elif last_failed:
        status, transaction = Status.FAILED, last
    else:
        status, transaction = Status.PENDING, last
    inquiry = new_inquiry(status, raw_status)
    inquiry.reference = payment.reference
    inquiry.provider_reference = id_
    inquiry.transaction_id = _text(transaction, "/PaymentId")
    name = json_text(transaction, "/PaymentMethod")
    if name is not None:
        inquiry.method = _method_of_name(name)
    _, amount = _get(data, "Amount")

    def money(value: str, currency_ptr: str) -> Money | None:
        code = json_text(amount, currency_ptr)
        if code is None:
            return None
        currency = _currency_or_none(code)
        if currency is None:
            return None
        found, v = _get(amount, value)
        if not found:
            return None
        return _money_or_none(v, currency)

    # The order was created in the payment's currency (`DisplayCurrency`); the base currency only
    # answers when it is the same one.
    display = money("ValueInDisplayCurrency", "/DisplayCurrency")
    if display is not None and display.currency == payment.amount.currency:
        inquiry.amount = display
    else:
        inquiry.amount = money("ValueInBaseCurrency", "/BaseCurrency")
    inquiry.raw = redacted_value(body, [])
    return inquiry


def _saturating_add(a: int, b: int) -> int:
    total = a + b
    if total > _I64_MAX:
        return _I64_MAX
    if total < _I64_MIN:
        return _I64_MIN
    return total


def refunded_total(body: Any) -> Money | None:
    """The refunded total a `GetRefundStatus` answer reports: refunds in the `Refunded` state, in
    the account's base currency (None when there is none or it can't be read)."""
    results = pointer(body, "/Data/RefundStatusResult").value
    if not isinstance(results, list):
        return None
    total: Money | None = None
    for refund in results:
        s = json_text(refund, "/RefundStatus")
        if s is None or not _equal_fold(s, "Refunded"):
            continue
        code = json_text(refund, "/BaseCurrency")
        if code is None:
            return None
        currency = _currency_or_none(code)
        if currency is None:
            return None
        found, v = _get(refund, "RefundAmount")
        if not found:
            found, v = _get(refund, "Amount")
            if not found:
                return None
        m = _money_or_none(v, currency)
        if m is None:
            return None
        if total is None:
            total = m
        elif total.currency == m.currency:
            total = Money(_saturating_add(total.minor, m.minor), total.currency)
        else:
            return None
    return total


def listed_methods(body: Any, amount: Money) -> list[ProviderMethod]:
    """The methods an `InitiatePayment` answer lists, with their service charges."""
    value = pointer(body, "/Data/PaymentMethods").value
    methods: list[Any] = value if isinstance(value, list) else []
    listed: list[ProviderMethod] = []
    for entry in methods:
        code = json_text(entry, "/PaymentMethodCode")
        if code is None:
            continue
        method = _method_of_code(code)
        if method is None:
            continue
        if any(m.method.type == method.type and m.method.value == method.value for m in listed):
            continue
        currency = amount.currency
        iso = json_text(entry, "/CurrencyIso")
        if iso is not None:
            parsed = _currency_or_none(iso)
            if parsed is not None:
                currency = parsed
        charge = Money(0, currency)
        found, sc = _get(entry, "ServiceCharge")
        if found:
            charge = _money_or_none(sc, currency) or charge
        total = Money(_saturating_add(amount.minor, charge.minor), currency)
        found, ta = _get(entry, "TotalAmount")
        if found:
            total = _money_or_none(ta, currency) or total
        listed.append(
            ProviderMethod(
                method=method,
                code=code,
                label=json_first_text(entry, "/PaymentMethodEn", "/PaymentMethodAr") or "",
                service_charge=charge,
                total=total,
                image_url=_text(entry, "/ImageUrl"),
            )
        )
    return listed


def _refund_status(ctx: Ctx, config: DriverConfig, invoice: str) -> Money | None:
    root = _base(config)
    headers = _bearer(config)
    http = Http(config)
    response = http.post_json_read_only(
        ctx, root + "/v2/GetRefundStatus", headers, {"Key": invoice, "KeyType": "InvoiceId"}
    )
    # An invoice with no refunds may answer with a refusal: that is no refund.
    try:
        ok = _ensure_ok(http, response)
    except EgypayError:
        return None
    return refunded_total(ok.body)


class MyFatoorahGateway(BaseGateway):
    """The MyFatoorah driver."""

    def __init__(self) -> None:
        super().__init__("myfatoorah")

    def config_keys(self) -> ConfigKeys:
        return ConfigKeys(
            secrets=["api_key", "webhook_secret"],
            options=["country", "base_url"],
            required=["api_key", "webhook_secret"],
        )

    def capabilities(self) -> Capabilities:
        return Capabilities(
            operations=[Operation.CHECKOUT, Operation.INQUIRE, Operation.REFUND, Operation.WEBHOOK],
            methods=["card", "apple_pay"],
            signature_covers_outcome=False,
            signed_timestamp=False,
            partial_refunds=True,
            currencies=currency_facts(),
        )

    def checkout(self, ctx: Ctx, config: DriverConfig, request: CheckoutRequest) -> Checkout:
        """Create a payment and redirect to its page."""
        headers = _bearer(config)
        customer = request.customer
        customer_json: dict[str, Any] = {"Reference": request.reference}
        name = js_trim(f"{customer.first_name} {customer.last_name}")
        if name != "":
            customer_json["Name"] = name
        if customer.email != "":
            customer_json["Email"] = customer.email
        urls: dict[str, Any] = {}
        if request.return_url is not None:
            urls["Redirection"] = _with_reference(request.return_url, request.reference)
        if request.webhook_url is not None:
            urls["Webhook"] = request.webhook_url
        body: dict[str, Any] = {
            "Order": {
                "Amount": _amount_number(request.amount),
                "Currency": request.amount.currency,
                "ExternalIdentifier": request.reference,
            },
            "Customer": customer_json,
            "IntegrationUrls": urls,
            "Language": request.language.upper(),
        }
        primary = primary_method(request)
        if primary is not None:
            method = _v3_method(primary)
            if method is not None:
                body["PaymentMethod"] = method
        root = _base(config)
        http = Http(config)
        response = _ensure_ok(http, http.post_json(ctx, root + "/v3/payments", headers, body))
        _, data = _get(response.body, "Data")
        invoice = json_text(data, "/InvoiceId")
        if invoice is None:
            raise err_decode(config.name, "the payment has no InvoiceId")
        url = json_text(data, "/PaymentURL")
        if url is None:
            raise err_decode(config.name, "the payment has no PaymentURL")
        return Checkout(
            provider=config.name,
            reference=request.reference,
            provider_reference=invoice,
            # Even a payment MyFatoorah reports complete settles only from the inquiry.
            status=Status.PENDING,
            action=redirect(url),
            amount=request.amount,
            raw_request=http.redact(body),
            raw_response=http.redact(response.body),
        )

    def inquire(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> Inquiry:
        """Read the invoice (by its id, or by the reference sent as its external identifier) and,
        for a paid or authorised one, the refunds made since."""
        root = _base(config)
        # Without the invoice id (the create call's answer was lost), find the invoice by the
        # reference sent as its external identifier.
        if payment.provider_reference is not None:
            url = root + "/v3/invoices/" + rfc3986(payment.provider_reference)
        else:
            url = root + "/v3/invoices/externalIdentifier/" + rfc3986(payment.reference)
        headers = _bearer(config)
        http = Http(config)
        response = _ensure_ok(http, http.get(ctx, url, headers))
        inquiry = invoice_inquiry(config.name, response.body, payment)
        if inquiry.status in ("paid", "authorized") and inquiry.provider_reference is not None:
            # Refunds made since (by egypay or in the portal), as MyFatoorah reports them. A failed
            # lookup leaves the refunded amount unknown.
            try:
                inquiry.refunded = _refund_status(ctx, config, inquiry.provider_reference)
            except EgypayError:
                pass  # unknown
        return inquiry

    def refund(
        self, ctx: Ctx, config: DriverConfig, payment: PaymentRef, request: RefundRequest
    ) -> OperationResult:
        """Request a refund (reviewed by MyFatoorah: it starts pending)."""
        payment_id = require_transaction_id(payment, config.name)
        body: dict[str, Any] = {
            "PaymentId": payment_id,
            "Amount": _amount_number(request.amount),
            "ExternalIdentifier": request.refund_reference,
        }
        if request.reason is not None:
            body["Comment"] = request.reason
        root = _base(config)
        headers = _bearer(config)
        http = Http(config)
        response = _ensure_ok(http, http.post_json(ctx, root + "/v3/refunds", headers, body))
        refund = pointer(response.body, "/Data/Refund").value
        # A refund is a request MyFatoorah reviews: it starts pending.
        status: OperationStatus = "pending"
        match _text_or(refund, "/Status").upper():
            case "REFUNDED":
                status = "succeeded"
            case "CANCELED" | "CANCELLED" | "REJECTED":
                status = "failed"
        return OperationResult(
            status=status,
            provider_id=_text(refund, "/Id"),
            amount=request.amount,
            raw=http.redact(response.body),
        )

    def provider_methods(self, ctx: Ctx, config: DriverConfig, amount: Money) -> list[ProviderMethod]:
        """The methods `InitiatePayment` offers for amount, with their service charges."""
        http = Http(config)
        body = {"InvoiceAmount": _amount_number(amount), "CurrencyIso": amount.currency}
        root = _base(config)
        headers = _bearer(config)
        response = _ensure_ok(
            http, http.post_json_read_only(ctx, root + "/v2/InitiatePayment", headers, body)
        )
        return listed_methods(response.body, amount)

    def parse_webhook(self, ctx: Ctx, config: DriverConfig, request: IncomingRequest) -> WebhookEvent:
        """Verify a version 2 webhook and normalise it. Only the signed fields are read: the
        invoice id locates the payment and the inquiry settles it."""
        received = request.header(SIGNATURE_HEADER)
        if received is None:
            raise err_missing_signature(config.name)
        secret = config.secret("webhook_secret")
        version = request.header(VERSION_HEADER)
        if version is None or not _equal_fold(js_trim(version), "v2"):
            # Version 1 signs a different string; this driver verifies version 2 only.
            raise err_missing_signature(config.name)
        payload = request.json(config.name)
        code_value = pointer(payload, "/Event/Code").value
        if isinstance(code_value, JsonNumber):
            code_text = code_value.text
        elif isinstance(code_value, str):
            code_text = code_value
        else:
            raise err_missing_signature(config.name)
        if not _is_int(code_text):
            raise err_missing_signature(config.name)
        code = int(code_text)
        if code > _I64_MAX or code < _I64_MIN:
            raise err_missing_signature(config.name)
        data_found, data = _get(payload, "Data")
        if not data_found or not is_object(data):
            raise err_missing_signature(config.name)
        expected = webhook_signature(secret, code, data)
        if expected is None:
            raise err_missing_signature(config.name)
        if not exact_eq(expected, received):
            raise err_invalid_signature(config.name)

        def signed(path: str) -> str:
            found, value = _field(data, path)
            return _php_text(value) if found else ""

        def or_none(s: str) -> str | None:
            return None if s == "" else s

        event: WebhookEvent
        if code == 1:
            raw_status = signed("Transaction.Status").upper()
            status: Status = Status.PENDING
            match raw_status:
                case "SUCCESS":
                    status = Status.PAID
                case "AUTHORIZE":
                    status = Status.AUTHORIZED
                case "FAILED":
                    status = Status.FAILED
                case "CANCELED" | "CANCELLED":
                    status = Status.EXPIRED
            invoice = signed("Invoice.Id")
            payment_id = signed("Transaction.PaymentId")
            event = new_webhook_event(config.name, status, raw_status, f"{invoice}:{payment_id}:{raw_status}")
            # Only the signed invoice id locates the payment; the status is a hint the invoice
            # inquiry confirms.
            event.provider_reference = or_none(invoice)
            event.transaction_id = or_none(payment_id)
        elif code == 2:
            raw_status = signed("Refund.Status").upper()
            refund_status: Status = Status.REFUNDED if raw_status == "REFUNDED" else Status.PAID
            event = new_webhook_event(
                config.name,
                refund_status,
                "refund:" + raw_status,
                f"refund:{signed('Refund.Id')}:{raw_status}",
            )
            event.kind = "refund"
            event.provider_reference = or_none(signed("ReferencedInvoice.Id"))
        else:
            # Deposits, supplier KYC and recurring events are verified, then ignored: they locate
            # no payment.
            c = str(code)
            event = new_webhook_event(config.name, Status.PENDING, "event:" + c, f"event:{c}:{expected}")
        event.raw = redacted_value(payload, config.secret_values())
        return event


CONSTRUCTORS: dict[str, Callable[[], Gateway]] = {
    "myfatoorah": MyFatoorahGateway,
}
