"""FawryPay: reference codes paid at Fawry outlets (`PayAtFawry`), wallet request-to-pay (`MWALLET`),
valU, the hosted checkout for cards and everything else, status v2, refunds, cancelling unpaid
references and the V2 server notification.

Credentials: `secure_key`. Options: `merchant_code`, `base_url` (the server APIs),
`checkout_base_url` (the hosted checkout; defaults to `base_url` when that is set), `charge_path`,
`checkout_init_path`.

Fawry signs with plain SHA-256 over the concatenated fields followed by the secure key.
"""

from __future__ import annotations

from collections.abc import Callable
from datetime import UTC, datetime, timedelta
from typing import Any

from egypay.gateway import (
    CARD,
    Action,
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
    Http,
    IncomingRequest,
    Inquiry,
    Item,
    JsonNumber,
    Language,
    Method,
    Money,
    Operation,
    OperationResult,
    OperationStatus,
    PaymentRef,
    Pointer,
    QueryPair,
    RefundRequest,
    ReturnOutcome,
    Status,
    WebhookEvent,
    await_approval,
    bnpl,
    currency_facts,
    customer_full_name,
    description_or,
    err_decode,
    err_invalid_request,
    err_invalid_signature,
    err_missing_signature,
    first_text,
    items_or_total,
    money_decimal,
    money_from_json_major,
    new_inquiry,
    new_webhook_event,
    now,
    number_text,
    option_string,
    other_method,
    parse_form,
    primary_method,
    redacted_value,
    redirect,
    reference_code,
    simple_method,
    text,
    wallet,
)
from egypay.gateway._strings import js_trim
from egypay.signature import hex_eq, sha256_hex


def _base(config: DriverConfig) -> str:
    return config.base_url("https://atfawry.fawrystaging.com", "https://www.atfawry.com")


def _checkout_base(config: DriverConfig) -> str:
    """The hosted checkout's host (production is `https://atfawry.com`, no `www`)."""
    u = config.get("checkout_base_url")
    if u is not None:
        return u.rstrip("/")
    return config.base_url("https://atfawry.fawrystaging.com", "https://atfawry.com")


_UPPER = str.maketrans("abcdefghijklmnopqrstuvwxyz", "ABCDEFGHIJKLMNOPQRSTUVWXYZ")
_LOWER = str.maketrans("ABCDEFGHIJKLMNOPQRSTUVWXYZ", "abcdefghijklmnopqrstuvwxyz")


def _ascii_upper(s: str) -> str:
    return s.translate(_UPPER)


def _ascii_lower(s: str) -> str:
    return s.translate(_LOWER)


def _sign(parts: list[str], secure_key: str) -> str:
    return sha256_hex("".join(parts) + secure_key)


def status_of(raw: str) -> Status:
    """A Fawry order status (any letter case) as a payment status."""
    match _ascii_upper(raw):
        case "PAID" | "DELIVERED":
            return Status.PAID
        case "CANCELED" | "CANCELLED":
            return Status.CANCELLED
        case "REFUNDED":
            return Status.REFUNDED
        case "PARTIAL_REFUNDED" | "PARTIALLY_REFUNDED":
            return Status.PARTIALLY_REFUNDED
        case "EXPIRED":
            return Status.EXPIRED
        case "FAILED":
            return Status.FAILED
    return Status.PENDING


def _two_dp(value: Any, ok: bool) -> str:
    """A decimal amount as Fawry signs it: exactly two digits after the point."""
    if not ok:
        return ""
    try:
        return money_decimal(money_from_json_major(value, "EGP"))
    except (EgypayError, ValueError):
        return ""


def _field(payload: Any, key: str) -> Pointer:
    if not isinstance(payload, dict) or key not in payload:
        return Pointer(False, None)
    return Pointer(True, payload[key])


def _text_or(value: Any, path: str) -> str:
    t = text(value, path)
    return t if t is not None else ""


def notification_string(payload: Any) -> str:
    """The string a V2 server notification is signed over (without the secure key)."""
    payment = _field(payload, "paymentAmount")
    order = _field(payload, "orderAmount")
    return (
        _text_or(payload, "/fawryRefNumber")
        + _text_or(payload, "/merchantRefNumber")
        + _two_dp(payment.value, payment.found)
        + _two_dp(order.value, order.found)
        + _text_or(payload, "/orderStatus")
        + _text_or(payload, "/paymentMethod")
        + _text_or(payload, "/paymentRefrenceNumber")
    )


def _method_of(raw: str) -> Method:
    match _ascii_upper(raw):
        case "PAYATFAWRY":
            return simple_method("fawry_reference")
        case "CARD":
            return CARD
        case "MWALLET":
            return wallet("any")
        case "VALU":
            return bnpl("valu")
    return other_method(_ascii_lower(_ascii_upper(raw)))


def _error_fields(body: Any) -> tuple[str, str]:
    code = first_text(body, "/statusCode", "/code") or ""
    message = first_text(body, "/statusDescription", "/description", "/message") or ""
    return code, message


def _language(language: Language) -> str:
    return "ar-eg" if language == "ar" else "en-gb"


def _charge_items(items: list[Item]) -> list[dict[str, Any]]:
    return [
        {
            "itemId": item.id,
            "description": item.description if item.description is not None else item.name,
            "price": money_decimal(item.unit_price),
            "quantity": item.quantity,
        }
        for item in items
    ]


def checkout_string(
    merchant_code: str, reference: str, profile: str, return_url: str, items: list[Item]
) -> str:
    """The hosted-checkout signature string (without the secure key): merchant code, reference,
    customer profile id, return URL, then `itemId + quantity + price` for each item sorted by id."""
    ordered = sorted(items, key=lambda item: item.id.encode("utf-8", errors="surrogatepass"))
    out = merchant_code + reference + profile + return_url
    for item in ordered:
        out += item.id + str(item.quantity) + money_decimal(item.unit_price)
    return out


def _credentials(config: DriverConfig) -> tuple[str, str]:
    key = config.secret("secure_key")
    merchant = config.require("merchant_code")
    return key, merchant


def _major_of(body: Any, key: str, currency: Currency) -> Money | None:
    f = _field(body, key)
    if not f.found:
        return None
    try:
        return money_from_json_major(f.value, currency)
    except (EgypayError, ValueError):
        return None


def _fawry_reference(payment: PaymentRef, message: str) -> str:
    if payment.transaction_id is not None:
        return payment.transaction_id
    if payment.provider_reference is not None:
        return payment.provider_reference
    raise err_invalid_request(message)


def _succeeded(body: Any) -> OperationStatus:
    code = text(body, "/statusCode")
    return "failed" if code is not None and code != "200" else "succeeded"


_I64_MAX = 2**63 - 1
_EPOCH = datetime(1970, 1, 1, tzinfo=UTC)


def _as_int64(n: int) -> int:
    """BigInt.asIntN(64, n): wrap to a signed 64-bit integer."""
    return ((n + 2**63) % 2**64) - 2**63


def _unix_ms(at: datetime) -> int:
    if at.tzinfo is None:
        at = at.replace(tzinfo=UTC)
    return (at - _EPOCH) // timedelta(milliseconds=1)


def _payment_id_of(link: str) -> str | None:
    """The payment-id query parameter of a checkout link."""
    hash_ = link.find("#")
    without_fragment = link if hash_ == -1 else link[:hash_]
    q = without_fragment.find("?")
    if q == -1:
        return None
    for p in parse_form(without_fragment[q + 1 :]):
        if p.name == "payment-id":
            return p.value
    return None


class FawryGateway(BaseGateway):
    """The Fawry driver."""

    def __init__(self) -> None:
        super().__init__("fawry")

    def config_keys(self) -> ConfigKeys:
        return ConfigKeys(
            secrets=["secure_key"],
            options=["merchant_code", "base_url", "checkout_base_url", "charge_path", "checkout_init_path"],
            required=["secure_key", "merchant_code"],
        )

    def capabilities(self) -> Capabilities:
        return Capabilities(
            operations=[
                Operation.CHECKOUT,
                Operation.INQUIRE,
                Operation.REFUND,
                Operation.CANCEL,
                Operation.WEBHOOK,
            ],
            methods=["fawry_reference", "card", "wallet", "bnpl"],
            signature_covers_outcome=True,
            signed_timestamp=False,
            partial_refunds=True,
            currencies=currency_facts(),
        )

    def checkout(self, ctx: Ctx, config: DriverConfig, request: CheckoutRequest) -> Checkout:
        """Charges a reference code, wallet or valU payment through the server API, or opens the
        hosted checkout for everything else."""
        key, merchant = _credentials(config)
        profile = request.customer.id if request.customer.id is not None else ""
        items = items_or_total(request)
        http = Http(config)
        expiry: int | None = None
        if request.expires_in is not None:
            # Number(I64_MAX) rounds up to 2^63.
            seconds = request.expires_in if request.expires_in <= 2**63 else 0
            expiry = _as_int64(_unix_ms(now(ctx)) + seconds * 1000)

        method = ""
        primary = primary_method(request)
        if primary is not None:
            if primary.type == "fawry_reference":
                method = "PAYATFAWRY"
            elif primary.type == "wallet":
                method = "MWALLET"
            elif primary.type == "bnpl" and primary.provider == "valu":
                method = "VALU"

        if method != "":
            amount = money_decimal(request.amount)
            extra = ""
            if method == "MWALLET":
                phone = option_string(request, "wallet_phone")
                if phone is not None:
                    extra = phone
                elif request.customer.phone != "":
                    extra = request.customer.phone
                else:
                    raise err_invalid_request("a Fawry wallet payment needs the customer's phone")
            elif method == "VALU":
                code = option_string(request, "valu_customer_code")
                if code is None:
                    raise err_invalid_request("a Fawry valU payment needs the `valu_customer_code` option")
                extra = code
            sig = _sign([merchant, request.reference, profile, method, amount, extra], key)
            body: dict[str, Any] = {
                "merchantCode": merchant,
                "merchantRefNum": request.reference,
                "customerProfileId": profile,
                "customerName": customer_full_name(request.customer),
                "customerMobile": request.customer.phone,
                "customerEmail": request.customer.email,
                "paymentMethod": method,
                "amount": amount,
                "currencyCode": request.amount.currency,
                "language": _language(request.language),
                "description": description_or(request, request.reference),
                "chargeItems": _charge_items(items),
                "signature": sig,
            }
            if method == "MWALLET":
                body["debitMobileWalletNo"] = extra
            elif method == "VALU":
                body["valuCustomerCode"] = extra
            if expiry is not None:
                body["paymentExpiry"] = expiry
            if request.webhook_url is not None:
                body["orderWebHookUrl"] = request.webhook_url
            path = config.get_or("charge_path", "/ECommerceWeb/Fawry/payments/charge")
            response = http.ensure(http.post_json(ctx, _base(config) + path, [], body), _error_fields)
            status_code = text(response.body, "/statusCode")
            if status_code is not None and status_code != "200":
                raise http.provider_error(response, _error_fields)
            reference_number = text(response.body, "/referenceNumber")
            action: Action
            if method == "PAYATFAWRY":
                if reference_number is None:
                    raise err_decode(config.name, "the charge has no referenceNumber")
                action = reference_code(
                    reference_number,
                    "fawry",
                    first_text(response.body, "/expirationTime", "/paymentExpiry"),
                    None,
                )
            elif method == "MWALLET":
                qr: str | None = None
                t = text(response.body, "/walletQr")
                if t is not None:
                    qr = t if t.startswith("data:") else "data:image/png;base64," + t
                action = await_approval("wallet", qr)
            else:
                action = await_approval("valu", None)
            return Checkout(
                provider=config.name,
                reference=request.reference,
                provider_reference=reference_number,
                status=Status.PENDING if method == "PAYATFAWRY" else Status.REQUIRES_ACTION,
                action=action,
                amount=request.amount,
                raw_request=http.redact(body),
                raw_response=http.redact(response.body),
            )

        # Hosted checkout: cards, and every method the merchant enabled.
        if request.return_url is None:
            raise err_invalid_request("the Fawry hosted checkout needs a return URL")
        return_url = request.return_url
        sig = sha256_hex(checkout_string(merchant, request.reference, profile, return_url, items) + key)
        hosted: dict[str, Any] = {
            "merchantCode": merchant,
            "merchantRefNum": request.reference,
            "customerMobile": request.customer.phone,
            "customerEmail": request.customer.email,
            "customerName": customer_full_name(request.customer),
            "customerProfileId": profile,
            "language": _language(request.language),
            "chargeItems": _charge_items(items),
            "returnUrl": return_url,
            "authCaptureModePayment": False,
            "signature": sig,
        }
        if primary is not None and primary.type in ("card", "meeza"):
            hosted["paymentMethod"] = "CARD"
        if expiry is not None:
            hosted["paymentExpiry"] = expiry
        if request.webhook_url is not None:
            hosted["orderWebHookUrl"] = request.webhook_url
        path = config.get_or("checkout_init_path", "/fawrypay-api/api/payments/init")
        response = http.ensure(http.post_json(ctx, _checkout_base(config) + path, [], hosted), _error_fields)
        v = response.body
        if isinstance(v, str):
            answer = js_trim(v).strip('"')
        elif isinstance(v, JsonNumber):
            answer = number_text(v)
        else:
            answer = first_text(v, "/paymentId", "/payment-id", "/url") or ""
        if answer == "":
            raise err_decode(config.name, "the checkout init response has no payment id")
        payment_id: str | None
        if answer.startswith("http"):
            link = answer
            payment_id = _payment_id_of(answer)
        else:
            link = (
                f"{_checkout_base(config)}/atfawry/plugin/?payment-id={answer}"
                f"&locale={request.language}&mode=SEPARATED"
            )
            payment_id = answer
        return Checkout(
            provider=config.name,
            reference=request.reference,
            provider_reference=payment_id,
            status=Status.PENDING,
            action=redirect(link),
            amount=request.amount,
            raw_request=http.redact(hosted),
            raw_response=http.redact(response.body),
        )

    def inquire(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> Inquiry:
        """Reads the payment with status v2."""
        key, merchant = _credentials(config)
        sig = _sign([merchant, payment.reference], key)
        http = Http(config)
        response = http.ensure(
            http.get(
                ctx,
                _base(config) + "/ECommerceWeb/Fawry/payments/status/v2",
                [],
                [
                    QueryPair("merchantCode", merchant),
                    QueryPair("merchantRefNumber", payment.reference),
                    QueryPair("signature", sig),
                ],
            ),
            _error_fields,
        )
        body = response.body
        raw_status = text(body, "/orderStatus") or "UNKNOWN"
        inquiry = new_inquiry(status_of(raw_status), raw_status)
        reference = text(body, "/merchantRefNumber")
        inquiry.reference = reference if reference is not None else payment.reference
        inquiry.provider_reference = text(body, "/fawryRefNumber")
        inquiry.transaction_id = text(body, "/fawryRefNumber")
        inquiry.amount = _major_of(body, "orderAmount", payment.amount.currency)
        inquiry.refunded = _major_of(body, "refundedAmount", payment.amount.currency)
        m = text(body, "/paymentMethod")
        if m is not None:
            inquiry.method = _method_of(m)
        inquiry.raw = http.redact(body)
        return inquiry

    def refund(
        self, ctx: Ctx, config: DriverConfig, payment: PaymentRef, request: RefundRequest
    ) -> OperationResult:
        """Refunds part or all of a paid reference."""
        key, merchant = _credentials(config)
        reference_number = _fawry_reference(payment, "a Fawry refund needs the Fawry reference number")
        amount = money_decimal(request.amount)
        reason = request.reason if request.reason is not None else ""
        body = {
            "merchantCode": merchant,
            "referenceNumber": reference_number,
            "refundAmount": amount,
            "reason": reason,
            "signature": _sign([merchant, reference_number, amount, reason], key),
        }
        http = Http(config)
        response = http.ensure(
            http.post_json(ctx, _base(config) + "/ECommerceWeb/Fawry/payments/refund", [], body),
            _error_fields,
        )
        return OperationResult(
            status=_succeeded(response.body),
            provider_id=reference_number,
            amount=request.amount,
            raw=http.redact(response.body),
        )

    def cancel(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> OperationResult:
        """Cancels an unpaid reference."""
        key, merchant = _credentials(config)
        order = _fawry_reference(payment, "cancelling needs the Fawry reference number")
        lang = "ar-eg"
        body = {
            "merchantAccount": merchant,
            "orderRefNo": order,
            "lang": lang,
            "signature": _sign([merchant, order, lang], key),
        }
        http = Http(config)
        response = http.ensure(
            http.post_json(ctx, _base(config) + "/ECommerceWeb/api/orders/cancel-unpaid-order", [], body),
            _error_fields,
        )
        return OperationResult(
            status=_succeeded(response.body),
            provider_id=order,
            amount=payment.amount,
            raw=http.redact(response.body),
        )

    def parse_webhook(self, ctx: Ctx, config: DriverConfig, request: IncomingRequest) -> WebhookEvent:
        """Verifies and reads a V2 server notification."""
        key = config.secret("secure_key")
        payload = request.json(config.name)
        received = text(payload, "/messageSignature")
        if received is None:
            raise err_missing_signature(config.name)
        expected = sha256_hex(notification_string(payload) + key)
        if not hex_eq(expected, received):
            raise err_invalid_signature(config.name)
        raw_status = _text_or(payload, "/orderStatus")
        status = status_of(raw_status)
        fawry_ref = _text_or(payload, "/fawryRefNumber")
        event = new_webhook_event(config.name, status, raw_status, fawry_ref + ":" + _ascii_upper(raw_status))
        event.kind = "refund" if status in (Status.REFUNDED, Status.PARTIALLY_REFUNDED) else "payment"
        event.reference = text(payload, "/merchantRefNumber")
        event.provider_reference = None if fawry_ref == "" else fawry_ref
        event.transaction_id = event.provider_reference
        event.amount = _major_of(payload, "orderAmount", "EGP")
        m = text(payload, "/paymentMethod")
        if m is not None:
            event.method = _method_of(m)
        event.raw = redacted_value(payload, config.secret_values())
        return event

    def verify_return(self, ctx: Ctx, config: DriverConfig, request: IncomingRequest) -> ReturnOutcome:
        """Reads a browser return (Fawry doesn't sign returns)."""
        fields = request.fields()
        reference = fields.get("merchantRefNumber")
        if reference is None:
            reference = fields.get("merchantRefNum")
        return ReturnOutcome(
            reference=reference,
            provider_reference=fields.get("referenceNumber"),
            verified=False,
        )


CONSTRUCTORS: dict[str, Callable[[], Gateway]] = {
    "fawry": FawryGateway,
}
