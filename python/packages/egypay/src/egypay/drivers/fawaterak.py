"""Fawaterak: `invoiceInitPay` (cards, wallets, Fawry, Meeza, Aman, Masary), invoice lookup and
`hashKey` webhooks.

Credentials: `api_key` (also the "vendor key" webhooks are signed with). Options: `base_url`,
`method_ids` (which Fawaterak `payment_method_id` serves each method).

The webhook `hashKey` covers the invoice id, key and payment method but not the status or the
amount, so the webhook pipeline settles only from `getInvoiceData`. Fawaterak has no public
refund or void API.
"""

from __future__ import annotations

import re
from collections.abc import Callable
from typing import Any

from egypay.gateway import (
    Action,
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
    Operation,
    PaymentRef,
    ProviderResponse,
    Status,
    WebhookEvent,
    bnpl,
    card,
    currency_facts,
    encode_json,
    err_decode,
    err_invalid_request,
    err_invalid_signature,
    err_missing_signature,
    first_name_or_na,
    first_text,
    is_object,
    items_or_total,
    kiosk,
    last_name_or_na,
    method_string,
    money_decimal,
    money_from_json_major,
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
    reference_code,
    require_provider_reference,
    simple_method,
    text,
    to_value,
    wallet,
)
from egypay.gateway._strings import js_trim
from egypay.signature import hex_eq, hmac_sha256_hex

_DEFAULT_METHOD_IDS = "card=2,fawry=3,meeza=4,wallet=4"

_I64_MAX = 2**63 - 1
_I64_MIN = -(2**63)
_INTEGER = re.compile(r"[+-]?[0-9]+")


def _base(config: DriverConfig) -> str:
    return config.base_url("https://staging.fawaterk.com", "https://app.fawaterk.com")


def paid_hash_string(invoice_id: str, invoice_key: str, payment_method: str) -> str:
    """The string a paid webhook's `hashKey` is computed over."""
    return "InvoiceId=" + invoice_id + "&InvoiceKey=" + invoice_key + "&PaymentMethod=" + payment_method


def expiry_hash_string(reference_id: str, payment_method: str) -> str:
    """The string a cancellation/expiry webhook's `hashKey` is computed over."""
    return "referenceId=" + reference_id + "&PaymentMethod=" + payment_method


def _id_value(id_: str) -> JsonNumber | str:
    """An id as a JSON integer when it is one, else as a string."""
    if _INTEGER.fullmatch(id_):
        n = int(id_)
        if _I64_MIN <= n <= _I64_MAX:
            return JsonNumber(id_)
    return id_


def method_id(config: DriverConfig, method: Method) -> JsonNumber | str:
    """The Fawaterak `payment_method_id` for a method; invalid_request when `method_ids` has none."""
    if method.type == "other":
        return _id_value(method.value or "")
    match method.type:
        case "card":
            key = "card"
        case "fawry_reference":
            key = "fawry"
        case "meeza":
            key = "meeza"
        case "wallet":
            key = "wallet"
        case "kiosk":
            key = "aman" if method.network == "aman" else "masary" if method.network == "masary" else "kiosk"
        case "bnpl":
            key = "valu"
        case "bank_installments":
            key = "installments"
        case _:
            # apple_pay, instapay, paypal, google_pay and link share their kind's name.
            key = method.type
    for entry in config.get_or("method_ids", _DEFAULT_METHOD_IDS).split(","):
        eq = entry.find("=")
        if eq == -1:
            continue
        if js_trim(entry[:eq]).lower() == key.lower():
            return _id_value(js_trim(entry[eq + 1 :]))
    raise err_invalid_request(
        f"no Fawaterak payment_method_id is configured for {method_string(method)} "
        f"(set `{key}=<id>` in method_ids)"
    )


def _error_fields(body: Any) -> tuple[str, str]:
    message = first_text(body, "/message", "/data/message")
    if message is None:
        message = ""
        found = pointer(body, "/message")
        if found.found:
            message = encode_json(found.value)
    code = first_text(body, "/status") or ""
    return code, message


def _ensure_ok(http: Http, response: ProviderResponse) -> ProviderResponse:
    response = http.ensure(response, _error_fields)
    status = text(response.body, "/status")
    if status is not None and status != "success":
        raise http.provider_error(response, _error_fields)
    return response


def _bearer(config: DriverConfig) -> list[Header]:
    return [Header("Authorization", "Bearer " + config.secret("api_key"))]


def _method_of(name: str) -> Method:
    lower = name.lower()
    if "fawry" in lower:
        return simple_method("fawry_reference")
    if "meeza" in lower:
        return simple_method("meeza")
    if "aman" in lower:
        return kiosk("aman")
    if "masary" in lower:
        return kiosk("masary")
    if "wallet" in lower or "vodafone" in lower:
        return wallet("any")
    if "card" in lower or "visa" in lower or "master" in lower:
        return card
    if "valu" in lower:
        return bnpl("valu")
    return other_method(lower)


class FawaterakGateway(BaseGateway):
    """Fawaterak."""

    def __init__(self) -> None:
        super().__init__("fawaterak")

    def config_keys(self) -> ConfigKeys:
        return ConfigKeys(secrets=["api_key"], options=["base_url", "method_ids"], required=["api_key"])

    def capabilities(self) -> Capabilities:
        return Capabilities(
            operations=[Operation.CHECKOUT, Operation.INQUIRE, Operation.WEBHOOK],
            methods=["card", "wallet", "fawry_reference", "meeza", "kiosk", "bnpl"],
            signature_covers_outcome=False,
            signed_timestamp=False,
            partial_refunds=False,
            currencies=currency_facts(),
        )

    def checkout(self, ctx: Ctx, config: DriverConfig, request: CheckoutRequest) -> Checkout:
        headers = _bearer(config)
        method = primary_method(request) or card
        payment_method_id = method_id(config, method)
        customer = request.customer
        # The total is sent as the JSON number the decimal parses to ("100.00" is written 100.0).
        cart_total = JsonNumber(number_text(JsonNumber(money_decimal(request.amount))))
        redirection: dict[str, Any] = {}
        if request.return_url is not None:
            for key in ("successUrl", "failUrl", "pendingUrl"):
                redirection[key] = request.return_url
        if request.webhook_url is not None:
            redirection["webhookUrl"] = request.webhook_url
        cart_items = [
            {"name": item.name, "price": money_decimal(item.unit_price), "quantity": str(item.quantity)}
            for item in items_or_total(request)
        ]
        body: dict[str, Any] = {
            "payment_method_id": payment_method_id,
            "cartTotal": cart_total,
            "currency": request.amount.currency,
            "customer": {
                "first_name": first_name_or_na(customer),
                "last_name": last_name_or_na(customer),
                "email": customer.email,
                "phone": customer.phone,
                "address": customer.street if customer.street is not None else "NA",
            },
            "redirectionUrls": redirection,
            "cartItems": cart_items,
            "payLoad": {"reference": request.reference},
        }
        if method.type == "wallet":
            body["mobileWalletNumber"] = option_string(request, "wallet_phone") or customer.phone
        http = Http(config)
        response = _ensure_ok(
            http, http.post_json(ctx, _base(config) + "/api/v2/invoiceInitPay", headers, body)
        )
        data = pointer(response.body, "/data").value
        invoice = text(data, "/invoice_id")
        if invoice is None:
            raise err_decode(config.name, "the response has no invoice_id")
        payment = pointer(data, "/payment_data").value

        def code(path: str, network: str, qr: str) -> Action | None:
            c = text(payment, path)
            if c is None:
                return None
            qr_code = text(payment, qr) if qr != "" else None
            return reference_code(c, network, text(payment, "/expireDate"), qr_code)

        action: Action | None
        url = text(payment, "/redirectTo")
        if url is not None:
            action = redirect(url)
        else:
            action = (
                code("/fawryCode", "fawry", "")
                or code("/meezaReference", "meeza", "/meezaQrCode")
                or code("/amanCode", "aman", "")
                or code("/masaryCode", "masary", "")
            )
        if action is None:
            raise err_decode(config.name, "payment_data has no redirect URL or payment code")
        return Checkout(
            provider=config.name,
            reference=request.reference,
            provider_reference=invoice,
            status=Status.PENDING,
            action=action,
            amount=request.amount,
            raw_request=http.redact(to_value(body)),
            raw_response=http.redact(response.body),
        )

    def inquire(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> Inquiry:
        invoice = require_provider_reference(payment, config.name)
        headers = _bearer(config)
        http = Http(config)
        response = _ensure_ok(
            http, http.get(ctx, _base(config) + "/api/v2/getInvoiceData/" + invoice, headers)
        )
        data = pointer(response.body, "/data").value
        paid = False
        found = pointer(data, "/paid")
        if found.found:
            v = found.value
            if isinstance(v, JsonNumber):
                n = v.to_big_int()
                paid = n is not None and _I64_MIN <= n <= _I64_MAX and n == 1
            elif isinstance(v, bool):
                paid = v
            elif isinstance(v, str):
                paid = v == "1" or v.lower() == "true"
        raw_status = text(data, "/status_text") or ("paid" if paid else "unpaid")
        status = Status.PENDING
        if paid:
            status = Status.PAID
        else:
            match raw_status.lower():
                case "expired":
                    status = Status.EXPIRED
                case "canceled" | "cancelled":
                    status = Status.CANCELLED
                case "failed":
                    status = Status.FAILED
                case "refunded":
                    status = Status.REFUNDED
        inquiry = new_inquiry(status, raw_status)
        inquiry.reference = payment.reference
        inquiry.provider_reference = invoice
        inquiry.transaction_id = first_text(data, "/referenceNumber", "/invoice_transaction_id")
        currency = payment.amount.currency
        code = text(data, "/currency")
        if code is not None:
            try:
                currency = parse_currency(code)
            except (EgypayError, ValueError):
                pass  # keep the payment's currency
        total = pointer(data, "/total")
        if total.found:
            try:
                inquiry.amount = money_from_json_major(total.value, currency)
            except (EgypayError, ValueError):
                pass  # no amount
        name = text(data, "/payment_method")
        if name is not None:
            inquiry.method = _method_of(name)
        inquiry.raw = http.redact(response.body)
        return inquiry

    def parse_webhook(self, ctx: Ctx, config: DriverConfig, request: IncomingRequest) -> WebhookEvent:
        key = config.secret("api_key")
        # Fawaterak posts JSON only to URLs containing `_json`; otherwise the same fields arrive as
        # a form.
        payload: Json = None
        try:
            v = request.json(config.name)
            if is_object(v):
                payload = v
        except EgypayError:
            pass  # not JSON
        if payload is None:
            form = request.form()
            if len(form) == 0:
                raise err_missing_signature(config.name)
            payload = {p.name: p.value for p in form}
        received = text(payload, "/hashKey")
        if received is None:
            raise err_missing_signature(config.name)
        invoice = text(payload, "/invoice_id")
        if invoice is not None:
            invoice_key = text(payload, "/invoice_key") or ""
            method = text(payload, "/payment_method") or ""
            expected = hmac_sha256_hex(key, paid_hash_string(invoice, invoice_key, method))
            if not hex_eq(expected, received):
                raise err_invalid_signature(config.name)
            raw_status = text(payload, "/invoice_status") or ""
            status = Status.PENDING
            match raw_status.lower():
                case "paid":
                    status = Status.PAID
                case "expired":
                    status = Status.EXPIRED
                case "canceled" | "cancelled" | "unpaid":
                    status = Status.CANCELLED
                case "failed":
                    status = Status.FAILED
            # Only signed fields locate the payment: the invoice id. The status is a hint the
            # pipeline confirms with getInvoiceData.
            event = new_webhook_event(config.name, status, raw_status, invoice + ":" + raw_status)
            event.provider_reference = invoice
            event.transaction_id = text(payload, "/referenceNumber")
            event.method = _method_of(method)
            event.raw = redacted_value(payload, config.secret_values())
            return event
        reference_id = text(payload, "/referenceId")
        if reference_id is not None:
            method = first_text(payload, "/paymentMethod", "/payment_method") or ""
            expected = hmac_sha256_hex(key, expiry_hash_string(reference_id, method))
            if not hex_eq(expected, received):
                raise err_invalid_signature(config.name)
            raw_status = text(payload, "/status") or "EXPIRED"
            status = Status.EXPIRED if raw_status.lower() == "expired" else Status.CANCELLED
            event = new_webhook_event(config.name, status, raw_status, reference_id + ":" + raw_status)
            event.transaction_id = reference_id
            event.method = _method_of(method)
            event.raw = redacted_value(payload, config.secret_values())
            return event
        # Refund notifications carry no signature at all: reject them.
        raise err_missing_signature(config.name)


CONSTRUCTORS: dict[str, Callable[[], Gateway]] = {
    "fawaterak": FawaterakGateway,
}
