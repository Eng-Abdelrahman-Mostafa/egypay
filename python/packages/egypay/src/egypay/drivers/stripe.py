"""Stripe: hosted Checkout Sessions, PaymentIntent inquiry, refunds, manual capture and
cancellation, saved cards charged off-session, and `Stripe-Signature` webhooks (disputes
included).

Credentials: `secret_key` (`sk_test_…`/`rk_test_…` in sandbox mode, `sk_live_…`/`rk_live_…` in
live mode: a key that contradicts the mode is refused) and `webhook_secret` (the endpoint's
`whsec_…`; several, comma-separated, while rolling it). Options: `base_url`, `api_version`,
`ui_mode` (`hosted_page` or `embedded_page`), `capture` (`manual`), `adaptive_pricing`
(`false` turns it off), `account_country` (`AE` allows the three-decimal currencies),
`webhook_tolerance` (seconds, checked in both directions).

Webhook endpoints must send snapshot events with an API version of the same release train as
:data:`API_VERSION`; thin events are refused as a configuration error.
"""

from __future__ import annotations

import re
from collections.abc import Callable
from dataclasses import dataclass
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
    Currency,
    Dispute,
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
    QueryPair,
    RefundRequest,
    ReturnOutcome,
    Status,
    WebhookEvent,
    WebhookKind,
    await_approval,
    byte_length,
    currency_exponent,
    currency_facts,
    description_or,
    err_config,
    err_decode,
    err_invalid_request,
    err_invalid_signature,
    err_invalid_state,
    err_missing_signature,
    err_not_configured,
    err_stale_callback,
    hosted_session,
    is_object,
    items_or_total,
    method_string,
    new_card_token,
    new_inquiry,
    new_webhook_event,
    option_bool,
    other_method,
    parse_currency,
    pointer,
    redacted_value,
    redirect,
    require_provider_reference,
    simple_method,
    sorted_keys,
    unix_now,
)
from egypay.gateway import first_text as json_first_text
from egypay.gateway import text as json_text
from egypay.gateway._strings import js_trim
from egypay.signature import hex_eq, hmac_sha256_hex

SIGNATURE_HEADER = "stripe-signature"
"""The webhook signature header."""

API_VERSION = "2026-12-16.endive"
"""The API version egypay is written against (sent as `Stripe-Version`)."""

DEFAULT_TOLERANCE = 300
"""The replay window, in seconds."""

RETURN_SESSION_PARAM = "session_id"
"""The query parameter added to the success URL; Stripe fills in `{CHECKOUT_SESSION_ID}`."""

_HOST = "https://api.stripe.com"

_I64_MAX = 2**63 - 1
_I64_MIN = -(2**63)
_U64_MAX = 2**64 - 1

_DIGITS = re.compile(r"[0-9]+")

# Currencies Stripe charges without decimals (its wire amount is whole units).
_ZERO_DECIMAL = (
    "BIF",
    "CLP",
    "DJF",
    "GNF",
    "JPY",
    "KMF",
    "KRW",
    "MGA",
    "PYG",
    "RWF",
    "VND",
    "VUV",
    "XAF",
    "XOF",
    "XPF",
)

# Sent as two-decimal amounts whose decimals must be `00`.
_TWO_DECIMAL_WHOLE = ("ISK", "UGX")

# Three-decimal currencies (UAE accounts only).
_THREE_DECIMAL = ("BHD", "JOD", "KWD", "OMR", "TND")


def _base(config: DriverConfig) -> str:
    return config.base_url(_HOST, _HOST)


def _secret_key(config: DriverConfig) -> str:
    """The secret key, refused when its prefix contradicts the configured mode."""
    key = config.secret("secret_key")
    live = key.startswith("sk_live_") or key.startswith("rk_live_")
    test = key.startswith("sk_test_") or key.startswith("rk_test_")
    expected_live = config.mode == "live"
    if (expected_live and test) or (not expected_live and live):
        kind = "live" if expected_live else "test"
        raise err_not_configured(config.name, f"a {kind} secret_key (the key's prefix contradicts the mode)")
    return key


def _headers(config: DriverConfig) -> list[Header]:
    key = _secret_key(config)
    return [
        Header("Authorization", "Bearer " + key),
        Header("Stripe-Version", config.get_or("api_version", API_VERSION)),
    ]


def _with_key(config: DriverConfig, key: str) -> list[Header]:
    return [*_headers(config), Header("Idempotency-Key", key)]


def wire_exponent(currency: str) -> int:
    """The exponent Stripe's wire amounts use for a currency."""
    code = currency.upper()
    if code in _ZERO_DECIMAL:
        return 0
    if code in _THREE_DECIMAL:
        return 3
    return 2


def to_wire(money: Money) -> int:
    """An amount as Stripe's wire integer; invalid_request when it can't be expressed."""
    code = money.currency
    iso = currency_exponent(code)
    wire = wire_exponent(code)
    if wire >= iso:
        minor = money.minor * _pow10(wire - iso)
        if minor > _I64_MAX or minor < _I64_MIN:
            raise err_invalid_request("amount too large")
    else:
        factor = _pow10(iso - wire)
        if _trunc_rem(money.minor, factor) != 0:
            raise err_invalid_request(f"Stripe takes {code} in whole units")
        minor = _trunc_div(money.minor, factor)
    if code in _TWO_DECIMAL_WHOLE and _trunc_rem(minor, 100) != 0:
        raise err_invalid_request(f"Stripe takes {code} in whole units")
    return minor


def from_wire(amount: int, currency: Currency) -> Money:
    """A Stripe wire integer as an amount."""
    iso = currency_exponent(currency)
    wire = wire_exponent(currency)
    if wire >= iso:
        minor = _trunc_div(amount, _pow10(wire - iso))
    else:
        minor = amount * _pow10(iso - wire)
        if minor > _I64_MAX:
            minor = _I64_MAX
        elif minor < _I64_MIN:
            minor = _I64_MIN
    return Money(minor, currency)


def _pow10(n: int) -> int:
    return int(10**n)


def _trunc_div(a: int, b: int) -> int:
    """Integer division truncating toward zero (bigint `/`)."""
    q = abs(a) // abs(b)
    return q if (a >= 0) == (b >= 0) else -q


def _trunc_rem(a: int, b: int) -> int:
    """The remainder of truncating division (bigint `%`)."""
    return a - b * _trunc_div(a, b)


def _text(value: Any, path: str) -> str | None:
    return json_text(value, path)


def _text_or(value: Any, path: str) -> str:
    t = json_text(value, path)
    return "" if t is None else t


def _first_text(value: Any, *paths: str) -> str | None:
    return json_first_text(value, *paths)


def _integer(value: Any, path: str) -> int | None:
    """The value at a pointer when it is a JSON integer (i64)."""
    v = pointer(value, path).value
    if not isinstance(v, JsonNumber):
        return None
    n = v.to_big_int()
    if n is None or n > _I64_MAX or n < _I64_MIN:
        return None
    return n


def _unsigned(value: Any, path: str) -> int | None:
    """The value at a pointer when it is a non-negative JSON integer (u64)."""
    v = pointer(value, path).value
    if not isinstance(v, JsonNumber):
        return None
    if not _DIGITS.fullmatch(v.text):
        return None
    n = int(v.text)
    return None if n > _U64_MAX else n


def _field(value: Any, key: str) -> tuple[bool, Any]:
    if not is_object(value) or key not in value:
        return False, None
    return True, value[key]


def _try_currency(code: str) -> Currency | None:
    try:
        return parse_currency(code.upper())
    except EgypayError:
        return None


def _currency_of(value: Any, fallback: Currency) -> Currency:
    code = json_text(value, "/currency")
    if code is not None:
        c = _try_currency(code)
        if c is not None:
            return c
    return fallback


def _money_at(value: Any, path: str, fallback: Currency) -> Money | None:
    amount = _integer(value, path)
    if amount is None:
        return None
    return from_wire(amount, _currency_of(value, fallback))


def signed_payload(timestamp: str, body: bytes) -> bytes:
    """The bytes a webhook is signed over: `"{t}.{raw body}"`."""
    return (timestamp + ".").encode("utf-8") + bytes(body)


def signature_header_value(secret: str, timestamp: int, body: bytes) -> str:
    """A `Stripe-Signature` header for a body signed at a timestamp with a secret."""
    t = str(timestamp)
    return f"t={t},v1={hmac_sha256_hex(secret, signed_payload(t, body))}"


@dataclass
class ParsedSignatureHeader:
    """What :func:`parse_signature_header` read."""

    timestamp: str
    signatures: list[str]
    ok: bool


def parse_signature_header(header: str) -> ParsedSignatureHeader:
    """The timestamp and the `v1` signatures of a `Stripe-Signature` header (other entries are
    ignored). `ok` is false without a numeric `t`; the list is empty without any `v1`."""
    timestamp = ""
    ok = False
    signatures: list[str] = []
    for part in header.split(","):
        trimmed = js_trim(part)
        eq = trimmed.find("=")
        if eq == -1:
            continue
        key = trimmed[:eq]
        value = trimmed[eq + 1 :]
        if key == "t" and value != "" and _DIGITS.fullmatch(value):
            timestamp = value
            ok = True
        elif key == "v1" and value != "":
            signatures.append(value.lower())
    return ParsedSignatureHeader(timestamp, signatures, ok)


def verify_signature(
    driver: str,
    header: str | None,
    body: bytes,
    secrets: list[str],
    now: int,
    tolerance: int,
) -> int:
    """Verify a `Stripe-Signature` header (None: absent) over a body with any of the secrets at
    `now` (Unix seconds), rejecting timestamps more than `tolerance` seconds away in either
    direction (0: no check). Returns the signed timestamp; missing_signature (no header, or no
    `v1`), invalid_signature, stale_callback."""
    if header is None or js_trim(header) == "":
        raise err_missing_signature(driver)
    parsed = parse_signature_header(header)
    if not parsed.ok:
        raise err_invalid_signature(driver)
    if not parsed.signatures:
        raise err_missing_signature(driver)
    payload = signed_payload(parsed.timestamp, body)
    matched = False
    for secret in secrets:
        if secret == "":
            continue
        expected = hmac_sha256_hex(secret, payload)
        for candidate in parsed.signatures:
            if hex_eq(expected, candidate):
                matched = True
    if not matched:
        raise err_invalid_signature(driver)
    signed_at = int(parsed.timestamp)
    if signed_at > _I64_MAX:
        raise err_invalid_signature(driver)
    diff = now - signed_at if now >= signed_at else signed_at - now
    if tolerance > 0 and diff > tolerance:
        raise err_stale_callback(driver)
    return signed_at


def _tolerance(config: DriverConfig) -> int:
    v = config.get("webhook_tolerance")
    if v is not None:
        t = js_trim(v)
        if _DIGITS.fullmatch(t) and int(t) <= _U64_MAX:
            return int(t)
    return DEFAULT_TOLERANCE


def method_type(method: Method) -> str:
    """The Stripe `payment_method_types` value of a method; invalid_request for one Checkout
    doesn't name."""
    match method.type:
        case "card" | "apple_pay" | "google_pay":
            return "card"
        case "link":
            return "link"
        case "paypal":
            return "paypal"
        case "other":
            return method.value or ""
    raise err_invalid_request(f"Stripe Checkout doesn't offer {method_string(method)}")


def _method_of(kind: str, wallet: str | None) -> Method:
    match kind:
        case "card":
            if wallet == "apple_pay":
                return simple_method("apple_pay")
            if wallet == "google_pay":
                return simple_method("google_pay")
            return CARD
        case "link":
            return simple_method("link")
        case "paypal":
            return simple_method("paypal")
    return other_method(kind)


def _charge_method(charge: Any) -> Method | None:
    kind = json_text(charge, "/payment_method_details/type")
    if kind is None:
        return None
    return _method_of(kind, _text(charge, "/payment_method_details/card/wallet/type"))


def intent_status(status: str, session: bool) -> Status:
    """The status of a PaymentIntent. `session` says whether it belongs to a Checkout Session (the
    customer may retry a failed attempt on the page, so it stays pending)."""
    match status:
        case "succeeded":
            return Status.PAID
        case "requires_capture":
            return Status.AUTHORIZED
        case "canceled":
            return Status.CANCELLED
        case "requires_action":
            return Status.REQUIRES_ACTION
        case "requires_payment_method":
            if not session:
                return Status.FAILED
    return Status.PENDING


def session_status(session: Any) -> Status:
    """The status of a Checkout Session (with its expanded PaymentIntent, when there is one)."""
    status = _text_or(session, "/status")
    paid = _text_or(session, "/payment_status")
    result = Status.PAID if paid == "paid" else Status.EXPIRED if status == "expired" else Status.PENDING
    found, intent = _field(session, "payment_intent")
    if found and is_object(intent):
        match _text_or(intent, "/status"):
            case "requires_capture":
                if result != "paid":
                    result = Status.AUTHORIZED
            case "canceled":
                if result != "paid":
                    result = Status.CANCELLED
            case "succeeded":
                result = Status.PAID
    return result


def _refunded_status(charge: Any, status: Status) -> Status:
    """A paid charge's refund progress."""
    if status != "paid":
        return status
    amount = _integer(charge, "/amount")
    refunded = _integer(charge, "/amount_refunded")
    amount = 0 if amount is None else amount
    refunded = 0 if refunded is None else refunded
    if refunded == 0:
        return status
    if amount > 0 and refunded >= amount:
        return Status.REFUNDED
    return Status.PARTIALLY_REFUNDED


def _saved_card(intent: Any) -> CardToken | None:
    """The saved card a PaymentIntent set up for later off-session charges."""
    if _text_or(intent, "/setup_future_usage") != "off_session":
        return None
    customer = _first_text(intent, "/customer/id", "/customer")
    if customer is None:
        return None
    found, method = _field(intent, "payment_method")
    if not found:
        return None
    if is_object(method):
        t = json_text(method, "/id")
        if t is None:
            return None
        id_ = t
    else:
        if not isinstance(method, str):
            return None
        id_ = method
    card = new_card_token(id_, provider_customer=customer)
    has_details, details = _field(method, "card")
    if has_details:
        card.last_four = _text(details, "/last4")
        card.brand = _text(details, "/brand")
        m = _unsigned(details, "/exp_month")
        if m is not None and m <= 255:
            card.expiry_month = m
        y = _unsigned(details, "/exp_year")
        if y is not None and y <= 65535:
            card.expiry_year = y
    return card


def _error_fields(body: Any) -> tuple[str, str]:
    code = json_first_text(body, "/error/decline_code", "/error/code", "/error/type") or ""
    message = json_text(body, "/error/message") or ""
    return code, message


def _return_url_with_session(url: str) -> str:
    separator = "&" if "?" in url else "?"
    return url + separator + RETURN_SESSION_PARAM + "={CHECKOUT_SESSION_ID}"


def _cancel_url(url: str) -> str:
    separator = "&" if "?" in url else "?"
    return url + separator + "cancelled=1"


def _read_intent(inquiry: Inquiry, intent: Any, fallback: Currency) -> None:
    """Fill inquiry fields from a PaymentIntent (expanded `latest_charge` and `payment_method`)."""
    inquiry.transaction_id = _text(intent, "/id")
    charge_found, charge = _field(intent, "latest_charge")
    has_charge = charge_found and is_object(charge)
    if inquiry.status == "paid":
        inquiry.amount = _money_at(intent, "/amount_received", fallback)
        if has_charge:
            inquiry.status = _refunded_status(charge, inquiry.status)
            refunded = _money_at(charge, "/amount_refunded", fallback)
            inquiry.refunded = refunded if refunded is not None and refunded.minor > 0 else None
    if has_charge:
        inquiry.method = _charge_method(charge)
        inquiry.payer_country = _text(charge, "/payment_method_details/card/country")
        balance_found, balance = _field(charge, "balance_transaction")
        if balance_found and is_object(balance):
            net = _integer(balance, "/net")
            code = json_text(balance, "/currency")
            if net is not None and code is not None:
                currency = _try_currency(code)
                if currency is not None:
                    inquiry.settled = from_wire(net, currency)
    details_found, details = _field(intent, "presentment_details")
    if details_found:
        amount = _integer(details, "/presentment_amount")
        code = json_text(details, "/presentment_currency")
        if amount is not None and code is not None:
            currency = _try_currency(code)
            if currency is not None:
                inquiry.customer_paid = from_wire(amount, currency)
    inquiry.card = _saved_card(intent)


def _operation_status(status: str) -> OperationStatus:
    match status:
        case "succeeded" | "canceled":
            return "succeeded"
        case "failed":
            return "failed"
    return "pending"


def _form_json(form: list[QueryPair]) -> dict[str, str]:
    """The form as a JSON object (the request recorded on the checkout)."""
    out: dict[str, str] = {}
    for p in form:
        out[p.name] = p.value
    return out


def _truncate(s: str, n: int) -> str:
    return s[:n]


def _intent_id_of(body: Any) -> str | None:
    return _first_text(body, "/payment_intent/id", "/payment_intent")


@dataclass
class _Line:
    name: str
    price: Money
    quantity: int


class StripeGateway(BaseGateway):
    """The Stripe driver."""

    def __init__(self) -> None:
        super().__init__("stripe")

    def _session_intent(self, ctx: Ctx, config: DriverConfig, session: str) -> str | None:
        http = Http(config)
        h = _headers(config)
        response = http.ensure(
            http.get(ctx, _base(config) + "/v1/checkout/sessions/" + session, h), _error_fields
        )
        return _intent_id_of(response.body)

    def _intent_id(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> str:
        if payment.transaction_id is not None and payment.transaction_id != "":
            return payment.transaction_id
        reference = require_provider_reference(payment, config.name)
        if reference.startswith("pi_"):
            return reference
        id_ = self._session_intent(ctx, config, reference)
        if id_ is None:
            raise err_invalid_state(payment.reference, "without a PaymentIntent yet", "refunded or captured")
        return id_

    def _post(self, ctx: Ctx, config: DriverConfig, path: str, form: list[QueryPair], key: str) -> Any:
        http = Http(config)
        h = _with_key(config, key)
        response = http.ensure(http.post_form(ctx, _base(config) + path, h, form), _error_fields)
        return response.body

    def config_keys(self) -> ConfigKeys:
        return ConfigKeys(
            secrets=["secret_key", "webhook_secret"],
            options=[
                "base_url",
                "api_version",
                "ui_mode",
                "capture",
                "adaptive_pricing",
                "account_country",
                "publishable_key",
                "webhook_tolerance",
            ],
            required=["secret_key", "webhook_secret"],
        )

    def capabilities(self) -> Capabilities:
        """Stripe presents most ISO currencies; the minimums are the documented ones.
        Three-decimal amounts are kept to multiples of 10."""
        currencies = currency_facts()
        currencies.minimums["USD"] = 50
        currencies.minimums["EUR"] = 50
        currencies.minimums["GBP"] = 30
        currencies.minimums["AED"] = 200
        for code in ("BHD", "JOD", "KWD", "OMR", "TND"):
            currencies.granularity[code] = 10
        return Capabilities(
            operations=[
                Operation.CHECKOUT,
                Operation.INQUIRE,
                Operation.REFUND,
                Operation.VOID,
                Operation.CAPTURE,
                Operation.CANCEL,
                Operation.WEBHOOK,
                Operation.RETURN,
                Operation.CHARGE_SAVED_CARD,
            ],
            methods=["card", "apple_pay", "google_pay", "link"],
            signature_covers_outcome=True,
            signed_timestamp=True,
            partial_refunds=True,
            currencies=currencies,
        )

    def checkout(self, ctx: Ctx, config: DriverConfig, request: CheckoutRequest) -> Checkout:
        """Create a Checkout Session."""
        code = request.amount.currency
        if code in _THREE_DECIMAL:
            country = config.get("account_country")
            if country is None or country.upper() != "AE":
                raise err_invalid_request(f"Stripe takes {code} only on UAE accounts (account_country=AE)")
        currency = code.lower()
        locale = "ar" if request.language == "ar" else "en"
        form: list[QueryPair] = [
            QueryPair("mode", "payment"),
            QueryPair("client_reference_id", request.reference),
            QueryPair("metadata[egypay_reference]", request.reference),
            QueryPair("payment_intent_data[metadata][egypay_reference]", request.reference),
            QueryPair("locale", locale),
        ]
        # The lines must add up to the attempt's amount: one line for the whole amount otherwise.
        items = items_or_total(request)
        total = 0
        same_currency = True
        for item in items:
            total += item.unit_price.minor * item.quantity
            same_currency = same_currency and item.unit_price.currency == request.amount.currency
        lines: list[_Line]
        if total == request.amount.minor and same_currency:
            lines = [_Line(item.name, item.unit_price, item.quantity) for item in items]
        else:
            lines = [_Line(description_or(request, "Order " + request.reference), request.amount, 1)]
        for i, line in enumerate(lines):
            prefix = f"line_items[{i}]"
            wire = to_wire(line.price)
            name = _truncate(line.name, 250)
            if js_trim(name) == "":
                name = request.reference
            form.extend(
                [
                    QueryPair(prefix + "[quantity]", str(line.quantity)),
                    QueryPair(prefix + "[price_data][currency]", currency),
                    QueryPair(prefix + "[price_data][unit_amount]", str(wire)),
                    QueryPair(prefix + "[price_data][product_data][name]", name),
                ]
            )
        for key in sorted_keys(request.metadata):
            value = request.metadata[key]
            if isinstance(value, str) and byte_length(key) <= 40 and not key.startswith("egypay_"):
                form.append(QueryPair("metadata[" + key + "]", _truncate(value, 500)))
        mode = config.get("ui_mode")
        embedded = mode in ("embedded_page", "embedded")
        if embedded:
            form.append(QueryPair("ui_mode", "embedded_page"))
            if request.return_url is None:
                raise err_invalid_request("an embedded Stripe Checkout needs a return URL")
            form.append(QueryPair("return_url", _return_url_with_session(request.return_url)))
        elif request.return_url is not None:
            form.append(QueryPair("success_url", _return_url_with_session(request.return_url)))
            form.append(QueryPair("cancel_url", _cancel_url(request.return_url)))
        seconds = request.expires_in if request.expires_in is not None else 24 * 3600
        seconds = min(max(seconds, 1800), 24 * 3600)
        expires = unix_now(ctx) + seconds
        form.append(QueryPair("expires_at", str(expires)))
        provider_customer = request.options.get("provider_customer")
        save = option_bool(request, "save_card")
        if isinstance(provider_customer, str):
            form.append(QueryPair("customer", provider_customer))
        else:
            if request.customer.email != "":
                form.append(QueryPair("customer_email", request.customer.email))
            if save:
                form.append(QueryPair("customer_creation", "always"))
        if save:
            form.append(QueryPair("payment_intent_data[setup_future_usage]", "off_session"))
        if config.get("capture") == "manual":
            form.append(QueryPair("payment_intent_data[capture_method]", "manual"))
        adaptive = config.get("adaptive_pricing")
        if adaptive in ("false", "0", "off"):
            form.append(QueryPair("adaptive_pricing[enabled]", "false"))
        types: list[str] = []
        for method in request.methods:
            kind = method_type(method)
            if kind not in types:
                types.append(kind)
        for i, kind in enumerate(types):
            form.append(QueryPair(f"payment_method_types[{i}]", kind))
        http = Http(config)
        h = _with_key(config, "egypay:" + request.reference + ":checkout")
        response = http.ensure(
            http.post_form(ctx, _base(config) + "/v1/checkout/sessions", h, form), _error_fields
        )
        session = json_text(response.body, "/id")
        if session is None:
            raise err_decode(config.name, "the session has no id")
        action: Action
        if embedded:
            action = hosted_session(
                _text_or(response.body, "/client_secret"),
                "",
                "https://js.stripe.com/v3/",
                config.get("publishable_key"),
            )
        else:
            url = json_text(response.body, "/url")
            if url is None:
                raise err_decode(config.name, "the session has no url")
            action = redirect(url)
        return Checkout(
            provider=config.name,
            reference=request.reference,
            provider_reference=session,
            status=Status.PENDING,
            action=action,
            amount=request.amount,
            raw_request=http.redact(_form_json(form)),
            raw_response=http.redact(response.body),
        )

    def inquire(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> Inquiry:
        """Read a PaymentIntent (`pi_…`) or a Checkout Session with its PaymentIntent expanded."""
        id_ = require_provider_reference(payment, config.name)
        http = Http(config)
        fallback = payment.amount.currency
        h = _headers(config)
        if id_.startswith("pi_"):
            response = http.ensure(
                http.get(
                    ctx,
                    _base(config) + "/v1/payment_intents/" + id_,
                    h,
                    [
                        QueryPair("expand[]", "latest_charge.balance_transaction"),
                        QueryPair("expand[]", "payment_method"),
                    ],
                ),
                _error_fields,
            )
            intent = response.body
            raw = _text_or(intent, "/status")
            inquiry = new_inquiry(intent_status(raw, False), raw)
            inquiry.reference = _text(intent, "/metadata/egypay_reference")
            inquiry.provider_reference = id_
            _read_intent(inquiry, intent, fallback)
            inquiry.raw = http.redact(intent)
            return inquiry
        response = http.ensure(
            http.get(
                ctx,
                _base(config) + "/v1/checkout/sessions/" + id_,
                h,
                [
                    QueryPair("expand[]", "payment_intent"),
                    QueryPair("expand[]", "payment_intent.latest_charge.balance_transaction"),
                    QueryPair("expand[]", "payment_intent.payment_method"),
                ],
            ),
            _error_fields,
        )
        session = response.body
        raw = _text_or(session, "/status") + ":" + _text_or(session, "/payment_status")
        inquiry = new_inquiry(session_status(session), raw)
        inquiry.reference = _first_text(session, "/metadata/egypay_reference", "/client_reference_id")
        inquiry.provider_reference = id_
        found, intent = _field(session, "payment_intent")
        if found and is_object(intent):
            _read_intent(inquiry, intent, fallback)
        elif inquiry.status == "paid":
            inquiry.amount = _money_at(session, "/amount_total", fallback)
        inquiry.raw = http.redact(session)
        return inquiry

    def refund(
        self, ctx: Ctx, config: DriverConfig, payment: PaymentRef, request: RefundRequest
    ) -> OperationResult:
        """Refund part or all of the payment's PaymentIntent."""
        intent = self._intent_id(ctx, config, payment)
        wire = to_wire(request.amount)
        form: list[QueryPair] = [
            QueryPair("payment_intent", intent),
            QueryPair("amount", str(wire)),
            QueryPair("metadata[egypay_reference]", payment.reference),
            QueryPair("metadata[egypay_refund]", request.refund_reference),
        ]
        if request.reason in ("duplicate", "fraudulent", "requested_by_customer"):
            form.append(QueryPair("reason", request.reason))
        body = self._post(ctx, config, "/v1/refunds", form, "egypay:" + request.refund_reference + ":refund")
        status: OperationStatus = "pending"
        match _text_or(body, "/status"):
            case "succeeded":
                status = "succeeded"
            case "failed" | "canceled":
                status = "failed"
        return OperationResult(
            status=status,
            provider_id=_text(body, "/id"),
            amount=request.amount,
            raw=Http(config).redact(body),
        )

    def void(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> OperationResult:
        """Cancel the payment's PaymentIntent."""
        intent = self._intent_id(ctx, config, payment)
        body = self._post(
            ctx,
            config,
            "/v1/payment_intents/" + intent + "/cancel",
            [],
            "egypay:" + payment.reference + ":cancel",
        )
        return OperationResult(
            status=_operation_status(_text_or(body, "/status")),
            provider_id=_text(body, "/id"),
            amount=payment.amount,
            raw=Http(config).redact(body),
        )

    def capture(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef, amount: Money) -> OperationResult:
        """Capture an authorised PaymentIntent."""
        intent = self._intent_id(ctx, config, payment)
        w = str(to_wire(amount))
        body = self._post(
            ctx,
            config,
            "/v1/payment_intents/" + intent + "/capture",
            [QueryPair("amount_to_capture", w)],
            "egypay:" + payment.reference + ":capture:" + w,
        )
        return OperationResult(
            status=_operation_status(_text_or(body, "/status")),
            provider_id=_text(body, "/id"),
            amount=amount,
            raw=Http(config).redact(body),
        )

    def cancel(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> OperationResult:
        """Expire an open Checkout Session (a PaymentIntent is voided)."""
        id_ = require_provider_reference(payment, config.name)
        if id_.startswith("pi_"):
            return self.void(ctx, config, payment)
        body = self._post(
            ctx,
            config,
            "/v1/checkout/sessions/" + id_ + "/expire",
            [],
            "egypay:" + payment.reference + ":cancel",
        )
        return OperationResult(
            status="succeeded" if _text_or(body, "/status") == "expired" else "failed",
            provider_id=_text(body, "/id"),
            amount=payment.amount,
            raw=Http(config).redact(body),
        )

    def charge_saved(
        self, ctx: Ctx, config: DriverConfig, request: CheckoutRequest, card: CardToken
    ) -> Checkout:
        """Charge a saved card off-session with a confirmed PaymentIntent."""
        if card.provider_customer is None:
            raise err_invalid_request("a saved Stripe card needs its customer")
        wire = to_wire(request.amount)
        form: list[QueryPair] = [
            QueryPair("amount", str(wire)),
            QueryPair("currency", request.amount.currency.lower()),
            QueryPair("customer", card.provider_customer),
            QueryPair("payment_method", card.token),
            QueryPair("off_session", "true"),
            QueryPair("confirm", "true"),
            QueryPair("metadata[egypay_reference]", request.reference),
            QueryPair("metadata[egypay_flow]", "off_session"),
        ]
        http = Http(config)
        h = _with_key(config, "egypay:" + request.reference + ":charge")
        response = http.ensure(
            http.post_form(ctx, _base(config) + "/v1/payment_intents", h, form), _error_fields
        )
        intent = response.body
        id_ = json_text(intent, "/id")
        if id_ is None:
            raise err_decode(config.name, "the payment intent has no id")
        return Checkout(
            provider=config.name,
            reference=request.reference,
            provider_reference=id_,
            status=intent_status(_text_or(intent, "/status"), False),
            action=await_approval("card", None),
            amount=request.amount,
            raw_request=http.redact(_form_json(form)),
            raw_response=http.redact(response.body),
        )

    def parse_webhook(self, ctx: Ctx, config: DriverConfig, request: IncomingRequest) -> WebhookEvent:
        """Verify the `Stripe-Signature` header and normalise the event."""
        secret = config.secret("webhook_secret")
        secrets = [js_trim(s) for s in secret.split(",")]
        header = request.header(SIGNATURE_HEADER)
        signed_at = verify_signature(
            config.name, header, request.body, secrets, unix_now(ctx), _tolerance(config)
        )
        event = request.json(config.name)
        return _parse_event(config, event, signed_at)

    def claims_webhook(self, request: IncomingRequest) -> bool:
        """A `Stripe-Signature` header is present."""
        return request.header(SIGNATURE_HEADER) is not None

    def webhook_tolerance(self) -> int:
        return DEFAULT_TOLERANCE

    def verify_return(self, ctx: Ctx, config: DriverConfig, request: IncomingRequest) -> ReturnOutcome:
        """The session id from the return; unsigned: it only names the session to ask about."""
        id_ = request.fields().get(RETURN_SESSION_PARAM)
        out = ReturnOutcome(reference=None, provider_reference=None, verified=False)
        if id_ is not None and id_ != "" and "{" not in id_:
            out.provider_reference = id_
        return out


def _train(version: str) -> str:
    """The release train of an API version (`2026-12-16.endive` is `endive`)."""
    i = version.rfind(".")
    return version[i + 1 :] if i >= 0 else version


_INTENT_EVENTS = (
    "payment_intent.succeeded",
    "payment_intent.payment_failed",
    "payment_intent.canceled",
    "payment_intent.requires_action",
    "payment_intent.amount_capturable_updated",
)


def _parse_event(config: DriverConfig, event: Any, signed_at: int) -> WebhookEvent:
    """Normalise a verified event."""
    object_found = pointer(event, "/data/object")
    obj = object_found.value
    if _text_or(event, "/object") == "v2.core.event" or not object_found.found:
        raise err_config(
            f"{config.name}: a thin Stripe event; the webhook endpoint must send snapshot events"
        )
    pinned = config.get_or("api_version", API_VERSION)
    version = json_text(event, "/api_version")
    if version is not None and _train(version) != _train(pinned):
        raise err_invalid_request(
            f"{config.name}: the webhook endpoint renders events with API version {version}, "
            f"not the {_train(pinned)} release train egypay pins"
        )
    id_ = _text_or(event, "/id")
    kind_name = _text_or(event, "/type")
    fallback = "USD"
    kind: WebhookKind = "payment"
    status: Status
    if kind_name in ("checkout.session.completed", "checkout.session.async_payment_succeeded"):
        status = session_status(obj)
    elif kind_name == "checkout.session.async_payment_failed":
        status = Status.FAILED
    elif kind_name == "checkout.session.expired":
        status = Status.EXPIRED
    elif kind_name in _INTENT_EVENTS:
        # A failed attempt inside a Checkout Session can be retried on the page; only an
        # off-session charge fails for good.
        off_session = _text_or(obj, "/metadata/egypay_flow") == "off_session"
        if kind_name == "payment_intent.payment_failed" and off_session:
            status = Status.FAILED
        else:
            status = intent_status(_text_or(obj, "/status"), not off_session)
    elif kind_name == "charge.refunded":
        kind = "refund"
        status = _refunded_status(obj, Status.PAID)
    elif kind_name.startswith("refund."):
        kind = "refund"
        status = Status.PAID
    elif kind_name.startswith("charge.dispute."):
        kind = "dispute"
        status = Status.PAID
    else:
        status = Status.PENDING
    parsed = new_webhook_event(config.name, status, kind_name, "stripe:" + id_)
    if id_ == "":
        parsed.event_key = f"stripe:{kind_name}:{signed_at}"
    parsed.kind = kind
    parsed.signed_at = signed_at
    match _text_or(obj, "/object"):
        case "checkout.session":
            parsed.reference = _first_text(obj, "/metadata/egypay_reference", "/client_reference_id")
            parsed.provider_reference = _text(obj, "/id")
            parsed.transaction_id = _intent_id_of(obj)
            if status == "paid":
                parsed.amount = _money_at(obj, "/amount_total", fallback)
        case "payment_intent":
            parsed.reference = _text(obj, "/metadata/egypay_reference")
            parsed.transaction_id = _text(obj, "/id")
            if status == "paid":
                parsed.amount = _money_at(obj, "/amount_received", fallback)
            elif status == "authorized":
                parsed.amount = _money_at(obj, "/amount_capturable", fallback)
        case "charge":
            parsed.transaction_id = _text(obj, "/payment_intent")
            parsed.reference = _text(obj, "/metadata/egypay_reference")
            if kind == "refund":
                parsed.amount = _money_at(obj, "/amount_refunded", fallback)
        case "refund":
            parsed.transaction_id = _text(obj, "/payment_intent")
            parsed.reference = _text(obj, "/metadata/egypay_reference")
        case "dispute":
            parsed.transaction_id = _text(obj, "/payment_intent")
            parsed.dispute = Dispute(
                id=_text_or(obj, "/id"), state=_text_or(obj, "/status"), reason=_text(obj, "/reason")
            )
            parsed.amount = _money_at(obj, "/amount", fallback)
    parsed.raw = redacted_value(event, config.secret_values())
    return parsed


CONSTRUCTORS: dict[str, Callable[[], Gateway]] = {
    "stripe": StripeGateway,
}
