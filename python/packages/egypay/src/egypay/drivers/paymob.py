"""Paymob: the Intention API (`paymob`) and the legacy Accept API (`paymob_legacy`). Webhooks are
signed with HMAC-SHA512 over the transaction's documented fields; returns are signed the same way
over the query.
"""

from __future__ import annotations

import re
from collections.abc import Callable, Mapping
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
    DriverConfig,
    EgypayError,
    Gateway,
    Header,
    Http,
    IncomingRequest,
    Inquiry,
    Item,
    JsonNumber,
    Method,
    Money,
    Operation,
    OperationResult,
    OperationStatus,
    PaymentRef,
    ProviderResponse,
    RefundRequest,
    ReturnOutcome,
    Status,
    WebhookEvent,
    bnpl,
    currency_facts,
    encode_json,
    err_decode,
    err_invalid_request,
    err_invalid_signature,
    err_missing_signature,
    err_not_configured,
    first_name_or_na,
    first_text,
    hosted_session,
    iframe,
    is_object,
    items_or_total,
    kiosk,
    last_name_or_na,
    method_string,
    new_inquiry,
    new_webhook_event,
    option_string,
    other_method,
    parse_currency,
    pointer,
    primary_method,
    redacted_value,
    redirect,
    reference_code,
    require_transaction_id,
    simple_method,
    text,
    value_text,
    wallet,
)
from egypay.gateway._strings import js_trim
from egypay.signature import hex_eq, hmac_sha512_hex, rfc3986

_DEFAULT_BASE = "https://accept.paymob.com"

HMAC_FIELDS: list[str] = [
    "amount_cents",
    "created_at",
    "currency",
    "error_occured",
    "has_parent_transaction",
    "id",
    "integration_id",
    "is_3d_secure",
    "is_auth",
    "is_capture",
    "is_refunded",
    "is_standalone_payment",
    "is_voided",
    "order.id",
    "owner",
    "pending",
    "source_data.pan",
    "source_data.sub_type",
    "source_data.type",
    "success",
]
"""The fields Paymob signs, in order."""

_BOOLEAN_FIELDS = frozenset(
    {
        "error_occured",
        "has_parent_transaction",
        "is_3d_secure",
        "is_auth",
        "is_capture",
        "is_refunded",
        "is_standalone_payment",
        "is_voided",
        "pending",
        "success",
    }
)

_INTEGER = re.compile(r"[+-]?[0-9]+")
_DIGITS = re.compile(r"[0-9]+")


def _base(config: DriverConfig) -> str:
    return config.base_url(_DEFAULT_BASE, _DEFAULT_BASE)


def _ptr(name: str) -> str:
    return "/" + name.replace(".", "/")


def transaction_hmac_string(obj: Any) -> str:
    """The string a transaction callback's HMAC is computed over."""
    out = ""
    for name in HMAC_FIELDS:
        found = pointer(obj, _ptr(name))
        if name in _BOOLEAN_FIELDS:
            out += "true" if found.found and found.value is True else "false"
            continue
        if found.found:
            out += value_text(found.value)
    return out


def return_hmac_string(query: Mapping[str, str]) -> str:
    """The string a browser return's HMAC is computed over."""
    out = ""
    for name in HMAC_FIELDS:
        if name == "order.id":
            v = query.get("order")
            if v is None:
                v = query.get("order_id")
            out += v if v is not None else ""
            continue
        out += query.get(name, "")
    return out


def _hmac_of(config: DriverConfig, message: str) -> str:
    return hmac_sha512_hex(config.secret("hmac_secret"), message)


def _flag(value: Any, path: str) -> bool:
    """A boolean flag, read with the signer's rule (`transaction_hmac_string`): only JSON `true`.

    A string "true" signs as `false`, so it must read as `false` too, or a signature over a
    declined transaction would verify a body that claims success.
    """
    return pointer(value, path).value is True


def _integer(value: Any, path: str) -> int | None:
    v = pointer(value, path).value
    if isinstance(v, JsonNumber):
        return v.to_big_int()
    if isinstance(v, str) and _INTEGER.fullmatch(v):
        return int(v)
    return None


def transaction_status(obj: Any) -> tuple[Status, str]:
    """A transaction's status and raw status."""
    amount = _integer(obj, "/amount_cents") or 0
    refunded = _integer(obj, "/refunded_amount_cents") or 0
    if _flag(obj, "/is_voided"):
        return Status.VOIDED, "voided"
    if _flag(obj, "/is_refunded"):
        if 0 < refunded < amount:
            return Status.PARTIALLY_REFUNDED, "partially_refunded"
        return Status.REFUNDED, "refunded"
    if _flag(obj, "/success"):
        if _flag(obj, "/is_auth") and not _flag(obj, "/is_capture"):
            return Status.AUTHORIZED, "authorized"
        return Status.PAID, "success"
    if _flag(obj, "/pending"):
        return Status.PENDING, "pending"
    return Status.FAILED, "failed"


def _method_of(obj: Any) -> Method | None:
    kind = text(obj, "/source_data/type")
    if kind is None:
        return None
    kind = kind.lower()
    sub = (text(obj, "/source_data/sub_type") or "").lower()
    match kind:
        case "card":
            return CARD
        case "wallet":
            return wallet("vodafone_cash") if "vodafone" in sub else wallet("any")
        case "aggregator" | "cash_collection" | "kiosk":
            return kiosk("any")
        case "valu":
            return bnpl("valu")
        case "apple_pay" | "applepay":
            return simple_method("apple_pay")
    return other_method(kind)


def _money_of(obj: Any) -> Money | None:
    minor = _integer(obj, "/amount_cents")
    if minor is None:
        return None
    currency = "EGP"
    code = text(obj, "/currency")
    if code is not None:
        try:
            currency = parse_currency(code)
        except EgypayError:
            pass  # keep EGP
    return Money(minor, currency)


def _error_fields(body: Any) -> tuple[str, str]:
    message = first_text(body, "/message", "/detail", "/data/message") or ""
    if message == "" and is_object(body):
        t = encode_json(body)
        if len(t) > 2:
            message = t
    code = first_text(body, "/code", "/error_code") or ""
    return code, message


def integration_ids(config: DriverConfig, methods: list[Method]) -> list[JsonNumber | str]:
    """The integration ids for the requested methods (`card=123,wallet=456` or bare ids)."""
    raw = config.require("integration_ids")
    bare: list[str] = []
    by_kind: list[tuple[str, str]] = []
    for part in raw.split(","):
        entry = js_trim(part)
        if entry == "":
            continue
        eq = entry.find("=")
        if eq != -1:
            by_kind.append((js_trim(entry[:eq]).lower(), js_trim(entry[eq + 1 :])))
        else:
            bare.append(entry)
    ids: list[str] = []
    if not methods:
        ids = bare if bare else [p[1] for p in by_kind]
    else:
        for method in methods:
            if method.type == "other":
                ids.append(method.value or "")
                continue
            keys: list[str] = []
            match method.type:
                case "card":
                    keys = ["card"]
                case "meeza":
                    keys = ["meeza", "card"]
                case "wallet":
                    keys = ["wallet"]
                case "kiosk" | "fawry_reference":
                    keys = ["kiosk"]
                case "bank_installments":
                    keys = ["installments"]
                case "apple_pay":
                    keys = ["apple_pay"]
                case "instapay":
                    keys = ["instapay"]
                case "bnpl":
                    keys = [method.provider or ""]
            found = next((id_ for kind, id_ in by_kind if kind in keys), "")
            if found == "":
                first = keys[0] if keys else ""
                raise err_invalid_request(
                    f"no Paymob integration id is configured for {method_string(method)} "
                    f"(set `{first}=<id>` in integration_ids)"
                )
            ids.append(found)
    if not ids:
        raise err_not_configured(config.name, "integration_ids")
    return [JsonNumber(i) if _INTEGER.fullmatch(i) and int(i) < 2**63 else i for i in ids]


def _or_na(value: str | None) -> str:
    return "NA" if value is None or value == "" else value


def _billing_data(request: CheckoutRequest) -> dict[str, str]:
    c = request.customer
    return {
        "first_name": first_name_or_na(c),
        "last_name": last_name_or_na(c),
        "email": _or_na(c.email),
        "phone_number": _or_na(c.phone),
        "street": _or_na(c.street),
        "building": "NA",
        "floor": "NA",
        "apartment": "NA",
        "city": _or_na(c.city),
        "country": c.country if c.country is not None else "EG",
        "state": "NA",
    }


def _items(items: list[Item], legacy: bool) -> list[dict[str, Any]]:
    out: list[dict[str, Any]] = []
    for item in items:
        value: dict[str, Any] = {
            "name": item.name[:50],
            "description": item.description if item.description is not None else item.name[:255],
            "quantity": item.quantity,
        }
        if legacy:
            value["amount_cents"] = item.unit_price.minor
        else:
            value["amount"] = item.unit_price.minor
        out.append(value)
    return out


def _token_header(config: DriverConfig) -> list[Header]:
    return [Header("Authorization", "Token " + config.secret("secret_key"))]


def _auth_token(ctx: Ctx, http: Http, config: DriverConfig) -> str:
    api_key = config.secret("api_key")
    response = http.ensure(
        http.post_json_read_only(ctx, _base(config) + "/api/auth/tokens", [], {"api_key": api_key}),
        _error_fields,
    )
    token = text(response.body, "/token")
    if token is None:
        raise err_decode(config.name, "the auth response has no token")
    return token


def _inquire_order(ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> Inquiry:
    http = Http(config)
    token = _auth_token(ctx, http, config)
    body: dict[str, Any] = {"auth_token": token, "merchant_order_id": payment.reference}
    if payment.provider_reference is not None and _DIGITS.fullmatch(payment.provider_reference):
        body["order_id"] = payment.provider_reference
    response = http.post_json_read_only(
        ctx,
        _base(config) + "/api/ecommerce/orders/transaction_inquiry",
        [Header("Authorization", "Bearer " + token)],
        body,
    )
    if response.status == 404:
        return new_inquiry(
            Status.PENDING, "not_found", reference=payment.reference, raw=http.redact(response.body)
        )
    response = http.ensure(response, _error_fields)
    return _inquiry_from_transaction(http, response.body, payment)


def _inquiry_from_transaction(http: Http, obj: Any, payment: PaymentRef) -> Inquiry:
    status, raw = transaction_status(obj)
    inquiry = new_inquiry(status, raw)
    reference = first_text(obj, "/order/merchant_order_id", "/merchant_order_id")
    inquiry.reference = reference if reference is not None else payment.reference
    inquiry.provider_reference = first_text(obj, "/order/id", "/order")
    inquiry.transaction_id = text(obj, "/id")
    inquiry.amount = _money_of(obj)
    refunded = _integer(obj, "/refunded_amount_cents")
    if refunded is not None:
        inquiry.refunded = Money(refunded, inquiry.amount.currency if inquiry.amount is not None else "EGP")
    inquiry.method = _method_of(obj)
    inquiry.raw = http.redact(obj)
    return inquiry


def _operation_result(http: Http, response: ProviderResponse, amount: Money) -> OperationResult:
    body = response.body
    status: OperationStatus = (
        "succeeded" if _flag(body, "/success") else "pending" if _flag(body, "/pending") else "failed"
    )
    return OperationResult(status=status, provider_id=text(body, "/id"), amount=amount, raw=http.redact(body))


_TOKEN_FIELDS = [
    "card_subtype",
    "created_at",
    "email",
    "id",
    "masked_pan",
    "merchant_id",
    "order_id",
    "token",
]


def _parse_transaction_callback(config: DriverConfig, request: IncomingRequest) -> WebhookEvent:
    received = request.query_value("hmac")
    if received is None:
        received = request.header("hmac")
    if received is None:
        raise err_missing_signature(config.name)
    payload = request.json(config.name)
    kind = text(payload, "/type") or "TRANSACTION"
    obj_found = pointer(payload, "/obj")
    if not obj_found.found:
        raise err_decode(config.name, "the callback has no `obj`")
    obj = obj_found.value
    if kind.upper() == "TOKEN":
        message = ""
        for key in _TOKEN_FIELDS:
            f = pointer(obj, "/" + key)
            if f.found:
                message += value_text(f.value)
    else:
        message = transaction_hmac_string(obj)
    expected = _hmac_of(config, message)
    if not hex_eq(expected, received):
        raise err_invalid_signature(config.name)
    if kind.upper() != "TRANSACTION":
        raise err_invalid_request(f"Paymob `{kind}` callbacks are not payment events")
    status, raw = transaction_status(obj)
    id_ = text(obj, "/id") or ""
    event = new_webhook_event(config.name, status, raw, f"{id_}:{status}")
    if status in (Status.REFUNDED, Status.PARTIALLY_REFUNDED):
        event.kind = "refund"
    elif status == Status.VOIDED:
        event.kind = "void"
    event.provider_reference = text(obj, "/order/id")
    event.transaction_id = id_
    event.amount = _money_of(obj)
    if event.kind == "refund":
        minor = _integer(obj, "/refunded_amount_cents")
        if minor is not None and minor > 0:
            event.amount = Money(minor, event.amount.currency if event.amount is not None else "EGP")
    event.method = _method_of(obj)
    event.raw = redacted_value(payload, config.secret_values())
    return event


def _parse_return(config: DriverConfig, request: IncomingRequest) -> ReturnOutcome:
    fields = request.fields()
    received = fields.get("hmac")
    if received is None:
        raise err_missing_signature(config.name)
    expected = _hmac_of(config, return_hmac_string(fields))
    if not hex_eq(expected, received):
        raise err_invalid_signature(config.name)
    reference = fields.get("merchant_order_id")
    provider_reference = fields.get("order")
    if provider_reference is None:
        provider_reference = fields.get("order_id")
    return ReturnOutcome(
        verified=True,
        reference=None if reference is None or reference == "" else reference,
        provider_reference=provider_reference,
    )


def _operation_auth(
    ctx: Ctx, http: Http, config: DriverConfig, body: dict[str, Any], auth_in_body: bool
) -> list[Header]:
    if not auth_in_body:
        return _token_header(config)
    body["auth_token"] = _auth_token(ctx, http, config)
    return []


def _refund_transaction(
    ctx: Ctx, config: DriverConfig, payment: PaymentRef, request: RefundRequest, auth_in_body: bool
) -> OperationResult:
    http = Http(config)
    transaction = require_transaction_id(payment, config.name)
    body: dict[str, Any] = {"transaction_id": transaction, "amount_cents": request.amount.minor}
    headers = _operation_auth(ctx, http, config, body, auth_in_body)
    response = http.ensure(
        http.post_json(ctx, _base(config) + "/api/acceptance/void_refund/refund", headers, body),
        _error_fields,
    )
    return _operation_result(http, response, request.amount)


def _void_transaction(
    ctx: Ctx, config: DriverConfig, payment: PaymentRef, auth_in_body: bool
) -> OperationResult:
    http = Http(config)
    transaction = require_transaction_id(payment, config.name)
    body: dict[str, Any] = {"transaction_id": transaction}
    headers = _operation_auth(ctx, http, config, body, auth_in_body)
    response = http.ensure(
        http.post_json(ctx, _base(config) + "/api/acceptance/void_refund/void", headers, body),
        _error_fields,
    )
    return _operation_result(http, response, payment.amount)


def _capabilities(legacy: bool) -> Capabilities:
    return Capabilities(
        operations=[
            Operation.CHECKOUT,
            Operation.INQUIRE,
            Operation.REFUND,
            Operation.VOID,
            Operation.WEBHOOK,
            Operation.RETURN,
        ],
        methods=(
            ["card", "wallet", "kiosk"]
            if legacy
            else ["card", "wallet", "kiosk", "bnpl", "bank_installments", "apple_pay", "meeza"]
        ),
        signature_covers_outcome=True,
        signed_timestamp=False,
        partial_refunds=True,
        currencies=currency_facts(),
    )


class PaymobGateway(BaseGateway):
    """Paymob's Intention API."""

    def __init__(self) -> None:
        super().__init__("paymob")

    def config_keys(self) -> ConfigKeys:
        return ConfigKeys(
            secrets=["secret_key", "api_key", "hmac_secret"],
            options=["public_key", "integration_ids", "base_url", "checkout_url"],
            required=["secret_key", "public_key", "hmac_secret", "integration_ids"],
        )

    def capabilities(self) -> Capabilities:
        return _capabilities(False)

    def checkout(self, ctx: Ctx, config: DriverConfig, request: CheckoutRequest) -> Checkout:
        public_key = config.require("public_key")
        headers = _token_header(config)
        methods = integration_ids(config, request.methods)
        extras: dict[str, Any] = {"reference": request.reference, **request.metadata}
        body: dict[str, Any] = {
            "amount": request.amount.minor,
            "currency": request.amount.currency,
            "payment_methods": methods,
            "items": _items(items_or_total(request), False),
            "billing_data": _billing_data(request),
            "special_reference": request.reference,
            "extras": extras,
        }
        if request.webhook_url is not None:
            body["notification_url"] = request.webhook_url
        if request.return_url is not None:
            body["redirection_url"] = request.return_url
        if request.expires_in is not None:
            body["expiration"] = request.expires_in
        http = Http(config)
        response = http.ensure(
            http.post_json(ctx, _base(config) + "/v1/intention/", headers, body), _error_fields
        )
        client_secret = text(response.body, "/client_secret")
        if client_secret is None:
            raise err_decode(config.name, "the intention has no client_secret")
        checkout_base = config.get("checkout_url")
        if checkout_base is None:
            checkout_base = _base(config) + "/unifiedcheckout/"
        url = f"{checkout_base}?publicKey={rfc3986(public_key)}&clientSecret={rfc3986(client_secret)}"
        return Checkout(
            provider=config.name,
            reference=request.reference,
            provider_reference=first_text(response.body, "/intention_order_id", "/id"),
            status=Status.PENDING,
            action=hosted_session(client_secret, url, None, public_key),
            amount=request.amount,
            raw_request=http.redact(body),
            raw_response=http.redact(response.body),
        )

    def inquire(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> Inquiry:
        return _inquire_order(ctx, config, payment)

    def refund(
        self, ctx: Ctx, config: DriverConfig, payment: PaymentRef, request: RefundRequest
    ) -> OperationResult:
        return _refund_transaction(ctx, config, payment, request, False)

    def void(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> OperationResult:
        return _void_transaction(ctx, config, payment, False)

    def parse_webhook(self, ctx: Ctx, config: DriverConfig, request: IncomingRequest) -> WebhookEvent:
        return _parse_transaction_callback(config, request)

    def verify_return(self, ctx: Ctx, config: DriverConfig, request: IncomingRequest) -> ReturnOutcome:
        return _parse_return(config, request)


class PaymobLegacyGateway(BaseGateway):
    """Paymob's legacy Accept API: order, payment key, then an iframe, wallet or kiosk payment."""

    def __init__(self) -> None:
        super().__init__("paymob_legacy")

    def config_keys(self) -> ConfigKeys:
        return ConfigKeys(
            secrets=["api_key", "hmac_secret"],
            options=["integration_ids", "iframe_id", "base_url"],
            required=["api_key", "hmac_secret", "integration_ids"],
        )

    def capabilities(self) -> Capabilities:
        return _capabilities(True)

    def _pay(
        self, ctx: Ctx, http: Http, config: DriverConfig, source: dict[str, Any], token: str
    ) -> ProviderResponse:
        response = http.post_json(
            ctx,
            _base(config) + "/api/acceptance/payments/pay",
            [],
            {"source": source, "payment_token": token},
        )
        return http.ensure(response, _error_fields)

    def checkout(self, ctx: Ctx, config: DriverConfig, request: CheckoutRequest) -> Checkout:
        http = Http(config)
        primary = primary_method(request)
        method = primary if primary is not None else CARD
        ids = integration_ids(config, [method])
        if not ids:
            raise err_not_configured(config.name, "integration_ids")
        integration = ids[0]
        token = _auth_token(ctx, http, config)
        bearer = [Header("Authorization", "Bearer " + token)]
        order_body: dict[str, Any] = {
            "auth_token": token,
            "delivery_needed": False,
            "amount_cents": request.amount.minor,
            "currency": request.amount.currency,
            "merchant_order_id": request.reference,
            "items": _items(items_or_total(request), True),
        }
        order = http.ensure(
            http.post_json(ctx, _base(config) + "/api/ecommerce/orders", bearer, order_body), _error_fields
        )
        order_id = text(order.body, "/id")
        if order_id is None:
            raise err_decode(config.name, "the order has no id")
        key_body: dict[str, Any] = {
            "auth_token": token,
            "amount_cents": request.amount.minor,
            "expiration": request.expires_in if request.expires_in is not None else 3600,
            "order_id": order_id,
            "billing_data": _billing_data(request),
            "currency": request.amount.currency,
            "integration_id": integration,
            "lock_order_when_paid": True,
        }
        key = http.ensure(
            http.post_json(ctx, _base(config) + "/api/acceptance/payment_keys", bearer, key_body),
            _error_fields,
        )
        payment_token = text(key.body, "/token")
        if payment_token is None:
            raise err_decode(config.name, "the payment key response has no token")
        action: Action
        status = Status.PENDING
        last: Any
        match method.type:
            case "wallet":
                phone = option_string(request, "wallet_phone")
                if phone is None:
                    phone = request.customer.phone
                if js_trim(phone) == "":
                    raise err_invalid_request(
                        "a wallet payment needs the customer's phone (or the `wallet_phone` option)"
                    )
                pay = self._pay(ctx, http, config, {"identifier": phone, "subtype": "WALLET"}, payment_token)
                url = first_text(pay.body, "/redirect_url", "/iframe_redirection_url")
                if url is None:
                    raise err_decode(config.name, "the wallet response has no redirect_url")
                action = redirect(url)
                status = Status.REQUIRES_ACTION
                last = pay.body
            case "kiosk" | "fawry_reference":
                pay = self._pay(
                    ctx, http, config, {"identifier": "AGGREGATOR", "subtype": "AGGREGATOR"}, payment_token
                )
                code = first_text(pay.body, "/data/bill_reference", "/bill_reference")
                if code is None:
                    raise err_decode(config.name, "the kiosk response has no bill_reference")
                action = reference_code(code, "kiosk", None, None)
                last = pay.body
            case _:
                frame = config.require("iframe_id")
                action = iframe(
                    f"{_base(config)}/api/acceptance/iframes/{frame}?payment_token={payment_token}"
                )
                last = key.body
        return Checkout(
            provider=config.name,
            reference=request.reference,
            provider_reference=order_id,
            status=status,
            action=action,
            amount=request.amount,
            raw_request=http.redact({"order": order_body, "payment_key": key_body}),
            raw_response=http.redact({"order": order.body, "payment": last}),
        )

    def inquire(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> Inquiry:
        return _inquire_order(ctx, config, payment)

    def refund(
        self, ctx: Ctx, config: DriverConfig, payment: PaymentRef, request: RefundRequest
    ) -> OperationResult:
        return _refund_transaction(ctx, config, payment, request, True)

    def void(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> OperationResult:
        return _void_transaction(ctx, config, payment, True)

    def parse_webhook(self, ctx: Ctx, config: DriverConfig, request: IncomingRequest) -> WebhookEvent:
        return _parse_transaction_callback(config, request)

    def verify_return(self, ctx: Ctx, config: DriverConfig, request: IncomingRequest) -> ReturnOutcome:
        return _parse_return(config, request)


CONSTRUCTORS: dict[str, Callable[[], Gateway]] = {
    "paymob": PaymobGateway,
    "paymob_legacy": PaymobLegacyGateway,
}
