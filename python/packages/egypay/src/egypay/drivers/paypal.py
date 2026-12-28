"""PayPal: Orders v2 (the PayPal wallet button flow), the capture that completes an approved
order, refunds, saved PayPal wallets (vault v3, opt-in) and webhooks verified locally against
PayPal's signing certificate.

Credentials: `client_id`, `client_secret`. Options: `webhook_id` (required, part of every signed
message), `base_url`, `verify` (`local`, the default, or `postback`), `cert_hosts`
(comma-separated hosts the signing certificate may come from), `webhook_tolerance` (seconds,
default 4 days), `accept_simulator` (sandbox only), `brand_name`, `expires_in` (seconds before
an unapproved order counts as expired, default 3 hours), `vault`.

An approved order isn't paid until the merchant captures it: egypay captures it once.
"""

from __future__ import annotations

import base64
import binascii
import json as _json
import re
import threading
import zlib
from collections.abc import Callable
from dataclasses import dataclass
from typing import Any

from cryptography import x509
from cryptography.exceptions import InvalidSignature
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import padding, rsa

from egypay.gateway import (
    BaseGateway,
    Capabilities,
    CardToken,
    Checkout,
    CheckoutRequest,
    ConfigKeys,
    Ctx,
    Dispute,
    DriverConfig,
    EgypayError,
    Gateway,
    Header,
    Http,
    IncomingRequest,
    Inquiry,
    JsonNumber,
    KeyStore,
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
    currency_exponent,
    currency_facts,
    encode_json,
    err_config,
    err_decode,
    err_invalid_request,
    err_invalid_signature,
    err_invalid_state,
    err_missing_signature,
    err_not_configured,
    err_provider,
    err_stale_callback,
    is_object,
    money_decimal,
    money_from_decimal,
    new_card_token,
    new_inquiry,
    new_webhook_event,
    option_bool,
    parse_currency,
    pointer,
    redacted_value,
    redirect,
    require_provider_reference,
    simple_method,
    successful,
    unix_now,
)
from egypay.gateway import first_text as json_first_text
from egypay.gateway import text as json_text
from egypay.gateway._strings import js_trim
from egypay.signature import sha256_hex

_LIVE = "https://api-m.paypal.com"
_SANDBOX = "https://api-m.sandbox.paypal.com"

AUTH_ALGO = "SHA256withRSA"
"""The signing algorithm PayPal names in `paypal-auth-algo`."""

SIMULATOR_WEBHOOK_ID = "WEBHOOK_ID"
"""The webhook id the Webhooks Simulator signs with."""

DEFAULT_TOLERANCE = 4 * 24 * 3600
"""The default transmission-time window, in seconds (4 days: deliveries are retried for 3)."""

HEADERS: tuple[str, ...] = (
    "paypal-transmission-id",
    "paypal-transmission-time",
    "paypal-transmission-sig",
    "paypal-cert-url",
    "paypal-auth-algo",
)
"""The headers a PayPal webhook carries."""

CURRENCIES: tuple[str, ...] = (
    "AUD",
    "BRL",
    "CAD",
    "CNY",
    "CZK",
    "DKK",
    "EUR",
    "HKD",
    "HUF",
    "ILS",
    "JPY",
    "MYR",
    "MXN",
    "TWD",
    "NZD",
    "NOK",
    "PHP",
    "PLN",
    "GBP",
    "SGD",
    "SEK",
    "CHF",
    "THB",
    "USD",
)
"""The currencies PayPal takes (BRL, CNY and MYR only for in-country accounts)."""

# Currencies PayPal takes without decimals.
_ZERO_DIGIT = ("HUF", "JPY", "TWD")

_I64_MAX = 2**63 - 1
_I64_MIN = -(2**63)

_DIGITS = re.compile(r"[0-9]+")
_DIGITS_OR_EMPTY = re.compile(r"[0-9]*")
_SIGNED_INT = re.compile(r"[+-]?[0-9]+")
_HOST_CHARS = re.compile(r"[A-Za-z0-9\-._~!$&'()*+,;=:]*")
_CERT_NAME = re.compile(r"[A-Za-z0-9_-]+")
_BASE64 = re.compile(r"[A-Za-z0-9+/]*(?:[A-Za-z0-9+/]{2}==|[A-Za-z0-9+/]{3}=)?")
_TIME = re.compile(
    r"([0-9]{4})-([0-9]{2})-([0-9]{2})T([0-9]{1,2}):([0-9]{2}):([0-9]{2})(?:[.,][0-9]+)?(Z|[+-][0-9]{2}:[0-9]{2})"
)


def _base(config: DriverConfig) -> str:
    return config.base_url(_SANDBOX, _LIVE)


def amount_value(money: Money) -> str:
    """A PayPal amount (`"20.73"`, `"500"` for zero-digit currencies) from egypay minor units;
    invalid_request for a currency PayPal doesn't take, or a fraction of a zero-digit one."""
    code = money.currency
    if code not in CURRENCIES:
        raise err_invalid_request(
            f"PayPal doesn't take {code}; route it with a currency PayPal takes (USD, EUR, …)"
        )
    if code in _ZERO_DIGIT:
        factor = 10 ** currency_exponent(money.currency)
        if money.minor % factor != 0:
            raise err_invalid_request(f"PayPal takes {code} in whole units")
        q = abs(money.minor) // factor
        return str(-q if money.minor < 0 else q)
    return money_decimal(money)


def money_of(value: Any) -> Money | None:
    """An egypay amount from PayPal's `{currency_code, value}`."""
    code = json_text(value, "/currency_code")
    if code is None:
        return None
    try:
        currency = parse_currency(code)
    except EgypayError:
        return None
    amount = json_text(value, "/value")
    if amount is None:
        return None
    try:
        return money_from_decimal(amount, currency)
    except EgypayError:
        return None


def _money_at(value: Any, path: str) -> Money | None:
    found = pointer(value, path)
    if not found.found:
        return None
    return money_of(found.value)


def crc32_of(body: bytes) -> int:
    """The CRC-32 (IEEE) of the raw body, as PayPal's signed message writes it."""
    return zlib.crc32(bytes(body)) & 0xFFFFFFFF


def signed_message(transmission_id: str, transmission_time: str, webhook_id: str, body: bytes) -> str:
    """The message PayPal signs: `{transmission_id}|{transmission_time}|{webhook_id}|{crc32}`."""
    return f"{transmission_id}|{transmission_time}|{webhook_id}|{crc32_of(body)}"


def _is_alpha(c: str) -> bool:
    return "a" <= c <= "z" or "A" <= c <= "Z"


def _is_digit(c: str) -> bool:
    return "0" <= c <= "9"


def trusted_cert_url(raw: str, hosts: list[str]) -> str | None:
    """The certificate URL, rebuilt from its host and path, when it is on an allowed host and on
    PayPal's certificate path (`https:` only, no port, no query); None otherwise: nothing is
    fetched."""
    # A query or a fragment, even empty, is refused.
    if "?" in raw or "#" in raw:
        return None
    s = js_trim(raw)
    # Control characters make the URL invalid.
    for ch in s:
        code = ord(ch)
        if code < 0x20 or code == 0x7F:
            return None
    # The scheme: a letter, then letters, digits, `+`, `-`, `.`, up to `:`.
    colon = s.find(":")
    if colon <= 0 or not _is_alpha(s[0]):
        return None
    for c in s[1:colon]:
        if not (_is_alpha(c) or _is_digit(c) or c in "+-."):
            return None
    if s[:colon].lower() != "https":
        return None
    rest = s[colon + 1 :]
    # Without `//` there is no host (or the URL is opaque).
    if not rest.startswith("//"):
        return None
    after_slashes = rest[2:]
    slash = after_slashes.find("/")
    authority = after_slashes if slash == -1 else after_slashes[:slash]
    path = "" if slash == -1 else after_slashes[slash:]
    if "@" in authority:
        return None
    port = ""
    if authority.startswith("["):
        close = authority.find("]")
        if close == -1:
            return None
        hostname = authority[1:close]
        after = authority[close + 1 :]
        if after != "":
            if not after.startswith(":"):
                return None
            port = after[1:]
    else:
        last = authority.rfind(":")
        if last == -1:
            hostname = authority
        else:
            hostname = authority[:last]
            port = authority[last + 1 :]
        # Escapes and characters a host can't hold make the URL invalid.
        if not _HOST_CHARS.fullmatch(hostname):
            return None
    if not _DIGITS_OR_EMPTY.fullmatch(port):
        return None
    # The default port is no port.
    if port not in ("", "443"):
        return None
    host = hostname.lower()
    if host == "":
        return None
    if not any(h.lower() == host for h in hosts):
        return None
    prefix = "/v1/notifications/certs/CERT-"
    if not path.startswith(prefix):
        return None
    name = path[len(prefix) :]
    if name == "" or not _CERT_NAME.fullmatch(name):
        return None
    return "https://" + host + path


def _cert_hosts(config: DriverConfig) -> list[str]:
    hosts = config.get("cert_hosts")
    if hosts is not None:
        out: list[str] = []
        for h in hosts.split(","):
            h = js_trim(h).lower()
            if h != "":
                out.append(h)
        return out
    return ["api.paypal.com"] if config.mode == "live" else ["api.sandbox.paypal.com"]


def _decode_base64(value: str) -> bytes | None:
    """Standard base64 (padded); `\\r` and `\\n` are ignored. None when malformed."""
    s = value.replace("\r", "").replace("\n", "")
    if len(s) % 4 != 0:
        return None
    if not _BASE64.fullmatch(s):
        return None
    try:
        return base64.b64decode(s, validate=True)
    except (binascii.Error, ValueError):
        return None


def _rsa_public_key(certificate: bytes) -> rsa.RSAPublicKey | None:
    """The RSA key of a certificate's PEM or DER bytes, when it holds one."""
    der = bytes(certificate)
    text_form = der.decode("latin-1")
    if text_form.startswith("-----BEGIN"):
        body = ""
        started = False
        for line in text_form.split("\n"):
            if line.endswith("\r"):
                line = line[:-1]
            if not started:
                started = line.startswith("-----BEGIN CERTIFICATE")
                continue
            if line.startswith("-----END"):
                break
            body += line
        decoded = _decode_base64(js_trim(body))
        if decoded is None:
            return None
        der = decoded
    try:
        cert = x509.load_der_x509_certificate(der)
        key = cert.public_key()
    except (ValueError, TypeError):
        return None
    if not isinstance(key, rsa.RSAPublicKey):
        return None
    return key


def verify_rsa(certificate: bytes, message: bytes, signature: str) -> bool:
    """Verifies signature (base64) over message with the certificate's RSA key (PKCS#1 v1.5,
    SHA-256, a 2048 to 8192-bit key)."""
    key = _rsa_public_key(certificate)
    if key is None:
        return False
    bits = key.key_size
    if bits < 2048 or bits > 8192:
        return False
    decoded = _decode_base64(js_trim(signature))
    if decoded is None or len(decoded) != (bits + 7) // 8:
        return False
    try:
        key.verify(decoded, bytes(message), padding.PKCS1v15(), hashes.SHA256())
    except (InvalidSignature, ValueError):
        return False
    return True


@dataclass
class Transmission:
    """The parts of a PayPal webhook signature, from its headers."""

    id: str
    time: str
    signature: str
    cert_url: str
    algorithm: str


def transmission_from_request(driver: str, request: IncomingRequest) -> Transmission:
    """Reads the headers of request; missing_signature when one is missing or empty."""
    values: list[str] = []
    for name in HEADERS:
        v = request.header(name)
        v = js_trim(v) if v is not None else None
        if v is None or v == "":
            raise err_missing_signature(driver)
        values.append(v)
    return Transmission(
        id=values[0], time=values[1], signature=values[2], cert_url=values[3], algorithm=values[4]
    )


def _days_from_civil(y: int, m: int, d: int) -> int:
    y -= 1 if m <= 2 else 0
    era = y // 400
    yoe = y - era * 400
    doy = (153 * (m + (-3 if m > 2 else 9)) + 2) // 5 + d - 1
    doe = yoe * 365 + yoe // 4 - yoe // 100 + doy
    return era * 146097 + doe - 719468


def _days_in(month: int, year: int) -> int:
    if month == 2:
        return 29 if (year % 4 == 0 and year % 100 != 0) or year % 400 == 0 else 28
    return 30 if month in (4, 6, 9, 11) else 31


def _parse_time(value: str) -> int | None:
    """An RFC 3339 time in Unix seconds; None when it isn't one."""
    m = _TIME.fullmatch(value)
    if not m:
        return None
    year, month, day, hour, minute, second = (int(m.group(i)) for i in range(1, 7))
    if month < 1 or month > 12 or day < 1 or day > _days_in(month, year):
        return None
    if hour >= 24 or minute >= 60 or second >= 60:
        return None
    offset = 0
    zone = m.group(7)
    if zone != "Z":
        zh = int(zone[1:3])
        zm = int(zone[4:6])
        if zh > 24 or zm > 60:
            return None
        offset = (zh * 3600 + zm * 60) * (-1 if zone[0] == "-" else 1)
    return _days_from_civil(year, month, day) * 86400 + hour * 3600 + minute * 60 + second - offset


def verify_transmission(
    ctx: Ctx, config: DriverConfig, request: IncomingRequest, keys: KeyStore, now: int
) -> None:
    """Checks a delivery's headers, fetches the certificate through keys (only from an allowed
    URL) and verifies the signature over the raw body at now (Unix seconds): missing_signature,
    invalid_signature, stale_callback, and the key store's error when the certificate can't be
    fetched."""
    driver = config.name
    transmission = transmission_from_request(driver, request)
    if transmission.algorithm != AUTH_ALGO:
        raise err_invalid_signature(driver)
    webhook_id = config.get("webhook_id")
    if webhook_id is None:
        raise err_not_configured(driver, "webhook_id")
    window = DEFAULT_TOLERANCE
    tolerance = config.get("webhook_tolerance")
    if tolerance is not None and _DIGITS.fullmatch(tolerance) and int(tolerance) < 2**64:
        window = int(tolerance)
    sent = _parse_time(transmission.time)
    if sent is None:
        raise err_invalid_signature(driver)
    if window > 0 and abs(now - sent) > window:
        raise err_stale_callback(config.driver)
    if config.get("verify") == "postback":
        _postback(ctx, config, request, transmission, webhook_id)
        return
    cert_url = trusted_cert_url(transmission.cert_url, _cert_hosts(config))
    if cert_url is None:
        raise err_invalid_signature(driver)
    certificate = keys.fetch(ctx, driver, cert_url)
    ids = [webhook_id]
    if config.mode == "sandbox":
        v = config.get("accept_simulator")
        if v in ("true", "1"):
            ids.append(SIMULATOR_WEBHOOK_ID)
    for id_ in ids:
        message = signed_message(transmission.id, transmission.time, id_, request.body)
        if verify_rsa(certificate, message.encode("utf-8"), transmission.signature):
            return
    raise err_invalid_signature(driver)


def _reject_constant(name: str) -> Any:
    raise ValueError(f"{name} is not valid JSON")


def _postback(
    ctx: Ctx, config: DriverConfig, request: IncomingRequest, t: Transmission, webhook_id: str
) -> None:
    """Asks PayPal's verify API, with the raw body spliced in as it was received."""
    try:
        source = request.body.decode("utf-8")
        # Like TextDecoder, a leading byte order mark is dropped.
        if source.startswith("\ufeff"):
            source = source[1:]
        _json.loads(source, parse_constant=_reject_constant)
    except (UnicodeDecodeError, ValueError, RecursionError) as error:
        raise err_invalid_signature(config.name) from error

    def f(value: str) -> str:
        return encode_json(value)

    body = (
        f'{{"auth_algo":{f(t.algorithm)},"cert_url":{f(t.cert_url)},"transmission_id":{f(t.id)},'
        f'"transmission_sig":{f(t.signature)},"transmission_time":{f(t.time)},"webhook_id":{f(webhook_id)},'
        f'"webhook_event":{source}}}'
    )
    response = _call(
        ctx,
        config,
        lambda http, token: http.post_raw_json(
            ctx,
            _base(config) + "/v1/notifications/verify-webhook-signature",
            [Header("Authorization", "Bearer " + token)],
            body,
            True,
        ),
    )
    if json_text(response.body, "/verification_status") == "SUCCESS":
        return
    raise err_invalid_signature(config.name)


# Cached OAuth tokens, by base URL, client id and a hash of the secret.
_tokens: dict[str, tuple[str, int]] = {}
_tokens_lock = threading.Lock()


def _error_fields(body: Any) -> tuple[str, str]:
    code = json_first_text(body, "/details/0/issue", "/name", "/error") or ""
    message = json_first_text(body, "/details/0/description", "/message", "/error_description") or ""
    return code, message


def _issue(response: ProviderResponse) -> str:
    """The issue code of a PayPal error response."""
    return json_first_text(response.body, "/details/0/issue", "/name") or ""


def _text(value: Any, path: str) -> str | None:
    return json_text(value, path)


def _text_or(value: Any, path: str) -> str:
    t = json_text(value, path)
    return "" if t is None else t


def _first_text(value: Any, *paths: str) -> str | None:
    return json_first_text(value, *paths)


def _links(value: Any) -> list[Any]:
    if not is_object(value):
        return []
    items = value.get("links")
    return items if isinstance(items, list) else []


def _payer_action(order: Any) -> str | None:
    for link in _links(order):
        rel = _text_or(link, "/rel")
        if rel in ("payer-action", "approve"):
            return json_text(link, "/href")
    return None


def order_status(order: Any) -> Status:
    """The status of an order (with its first capture, when there is one)."""
    capture = pointer(order, "/purchase_units/0/payments/captures/0")
    if capture.found:
        return capture_status(_text_or(capture.value, "/status"))
    if _text_or(order, "/status") == "VOIDED":
        return Status.CANCELLED
    return Status.PENDING


def capture_status(status: str) -> Status:
    """The status of a capture."""
    match status:
        case "COMPLETED":
            return Status.PAID
        case "DECLINED" | "FAILED":
            return Status.FAILED
        case "PARTIALLY_REFUNDED":
            return Status.PARTIALLY_REFUNDED
        case "REFUNDED":
            return Status.REFUNDED
    return Status.PENDING


def _int_option(config: DriverConfig, key: str) -> int | None:
    """An int64 option, when it is one."""
    v = config.get(key)
    if v is None or not _SIGNED_INT.fullmatch(v):
        return None
    n = int(v)
    if n > _I64_MAX or n < _I64_MIN:
        return None
    return n


def _read_order(ctx: Ctx, config: DriverConfig, order: Any, payment: PaymentRef) -> Inquiry:
    """An inquiry from an order."""
    status_name = _text_or(order, "/status")
    capture_found = pointer(order, "/purchase_units/0/payments/captures/0")
    has_capture = capture_found.found
    capture = capture_found.value
    status = order_status(order)
    raw = status_name
    if has_capture:
        raw = status_name + ":" + _text_or(capture, "/status")
        reason = json_text(capture, "/status_details/reason")
        if reason is not None:
            raw += ":" + reason
    # An order nobody approved in time is expired.
    if not has_capture and status_name in ("CREATED", "PAYER_ACTION_REQUIRED", "SAVED"):
        created = json_text(order, "/create_time")
        if created is not None:
            t = _parse_time(created)
            if t is not None:
                limit = _int_option(config, "expires_in")
                if limit is None:
                    limit = 3 * 3600
                if unix_now(ctx) - t > limit:
                    status = Status.EXPIRED
    inquiry = new_inquiry(status, raw)
    reference = _text(order, "/purchase_units/0/custom_id")
    inquiry.reference = reference if reference is not None else payment.reference
    inquiry.provider_reference = _text(order, "/id")
    inquiry.method = simple_method("paypal")
    if status_name == "APPROVED" and not has_capture:
        inquiry.completion = "capture"
    if has_capture:
        inquiry.transaction_id = _text(capture, "/id")
        if status in ("paid", "partially_refunded", "refunded"):
            inquiry.amount = _money_at(capture, "/amount")
            inquiry.settled = _money_at(capture, "/seller_receivable_breakdown/net_amount")
        if status in ("partially_refunded", "refunded"):
            refunded = 0
            refunds = pointer(order, "/purchase_units/0/payments/refunds")
            if refunds.found and isinstance(refunds.value, list):
                for r in refunds.value:
                    if _text_or(r, "/status") != "COMPLETED":
                        continue
                    m = _money_at(r, "/amount")
                    if m is not None:
                        refunded += m.minor
            if inquiry.amount is not None and refunded > 0:
                inquiry.refunded = Money(refunded, inquiry.amount.currency)
    inquiry.payer_country = _first_text(
        order, "/payer/address/country_code", "/payment_source/paypal/address/country_code"
    )
    vault = pointer(order, "/payment_source/paypal/attributes/vault")
    if vault.found and _text_or(vault.value, "/status") == "VAULTED":
        id_ = json_text(vault.value, "/id")
        if id_ is not None:
            inquiry.card = new_card_token(
                id_, kind="paypal", provider_customer=_text(vault.value, "/customer/id")
            )
    inquiry.raw = Http(config).redact(order)
    return inquiry


def _token(ctx: Ctx, config: DriverConfig, fresh: bool) -> str:
    """A bearer token, from the cache unless fresh."""
    client_id = config.secret("client_id")
    secret = config.secret("client_secret")
    # Client ids aren't secret: the cache is keyed by the secret too.
    key = _base(config) + "|" + client_id + "|" + sha256_hex(secret)
    now = unix_now(ctx)
    if not fresh:
        with _tokens_lock:
            cached = _tokens.get(key)
        if cached is not None and cached[1] > now:
            return cached[0]
    basic = base64.b64encode((client_id + ":" + secret).encode("utf-8")).decode("ascii")
    http = Http(config)
    response = http.post_form(
        ctx,
        _base(config) + "/v1/oauth2/token",
        [Header("Authorization", "Basic " + basic)],
        [QueryPair("grant_type", "client_credentials")],
    )
    if response.status == 401:
        raise err_not_configured(config.name, "valid client_id/client_secret (PayPal refused them)")
    response = http.ensure(response, _error_fields)
    access = json_text(response.body, "/access_token")
    if access is None:
        raise err_decode(config.name, "no access token")
    lifetime = 3600
    expires = pointer(response.body, "/expires_in")
    if expires.found and isinstance(expires.value, JsonNumber) and _SIGNED_INT.fullmatch(expires.value.text):
        n = int(expires.value.text)
        if _I64_MIN <= n <= _I64_MAX:
            lifetime = n
    with _tokens_lock:
        _tokens[key] = (access, now + max(lifetime - 300, 60))
    return access


def _call(ctx: Ctx, config: DriverConfig, send: Callable[[Http, str], ProviderResponse]) -> ProviderResponse:
    """Sends a request with a bearer token; a 401 refreshes the token and retries once."""
    t = _token(ctx, config, False)
    response = send(Http(config), t)
    if response.status != 401:
        return response
    t = _token(ctx, config, True)
    return send(Http(config), t)


def _get_order(ctx: Ctx, config: DriverConfig, id_: str) -> Any:
    url = _base(config) + "/v2/checkout/orders/" + id_
    response = _call(
        ctx, config, lambda http, t: http.get(ctx, url, [Header("Authorization", "Bearer " + t)])
    )
    return Http(config).ensure(response, _error_fields).body


def _post(ctx: Ctx, config: DriverConfig, path: str, body: Any, request_id: str) -> ProviderResponse:
    url = _base(config) + path
    return _call(
        ctx,
        config,
        lambda http, t: http.post_json(
            ctx,
            url,
            [
                Header("Authorization", "Bearer " + t),
                Header("PayPal-Request-Id", request_id),
                Header("Prefer", "return=representation"),
            ],
            body,
        ),
    )


def _truncate(s: str, n: int) -> str:
    return s[:n]


def _order_body(config: DriverConfig, request: CheckoutRequest) -> dict[str, Any]:
    value = amount_value(request.amount)
    unit: dict[str, Any] = {
        "reference_id": "default",
        "custom_id": request.reference,
        "invoice_id": request.reference,
        "amount": {"currency_code": request.amount.currency, "value": value},
    }
    if request.description is not None:
        unit["description"] = _truncate(request.description, 127)
    experience: dict[str, Any] = {
        "user_action": "PAY_NOW",
        "shipping_preference": "NO_SHIPPING",
        "locale": "ar-EG" if request.language == "ar" else "en-US",
    }
    if request.return_url is not None:
        u = request.return_url
        separator = "&" if "?" in u else "?"
        experience["return_url"] = u
        experience["cancel_url"] = u + separator + "cancelled=1"
    brand = config.get("brand_name")
    if brand is not None:
        experience["brand_name"] = _truncate(brand, 127)
    paypal: dict[str, Any] = {"experience_context": experience}
    vault = config.get("vault")
    if option_bool(request, "save_card") and vault in ("true", "1"):
        attributes: dict[str, Any] = {
            "vault": {
                "store_in_vault": "ON_SUCCESS",
                "usage_type": "MERCHANT",
                "customer_type": "CONSUMER",
                "permit_multiple_payment_tokens": False,
            },
        }
        customer = request.options.get("provider_customer")
        if isinstance(customer, str):
            attributes["customer"] = {"id": customer}
        paypal["attributes"] = attributes
    return {
        "intent": "CAPTURE",
        "purchase_units": [unit],
        "payment_source": {"paypal": paypal},
    }


def _capture_of_refund(resource: Any) -> str | None:
    """The capture id in a refund's `up` link."""
    for link in _links(resource):
        if _text_or(link, "/rel") != "up":
            continue
        href = json_text(link, "/href")
        if href is None:
            continue
        parts = href.split("/captures/")
        if len(parts) > 1:
            return parts[1].rstrip("/")
    return None


def _parse_event(config: DriverConfig, event: Any) -> WebhookEvent:
    """Normalises a verified event."""
    id_ = _text_or(event, "/id")
    kind_name = _text_or(event, "/event_type")
    resource = pointer(event, "/resource").value
    kind: WebhookKind = "payment"
    status: Status = Status.PENDING
    if kind_name == "PAYMENT.CAPTURE.COMPLETED":
        status = Status.PAID
    elif kind_name in ("PAYMENT.CAPTURE.DECLINED", "PAYMENT.CAPTURE.DENIED"):
        status = Status.FAILED
    elif kind_name == "PAYMENT.CAPTURE.REFUNDED":
        kind = "refund"
        status = Status.PARTIALLY_REFUNDED
    elif kind_name in ("PAYMENT.REFUND.PENDING", "PAYMENT.REFUND.FAILED"):
        kind = "refund"
        status = Status.PAID
    elif kind_name == "PAYMENT.CAPTURE.REVERSED" or kind_name.startswith("CUSTOMER.DISPUTE."):
        kind = "dispute"
        status = Status.PAID
    # CHECKOUT.ORDER.APPROVED (a completion), PAYMENT.CAPTURE.PENDING and the rest are pending.
    parsed = new_webhook_event(config.name, status, kind_name, "paypal:" + id_)
    parsed.kind = kind
    if kind_name == "CHECKOUT.ORDER.APPROVED":
        parsed.provider_reference = _text(resource, "/id")
        parsed.reference = _text(resource, "/purchase_units/0/custom_id")
        parsed.completion = "capture"
        parsed.payer_country = _text(resource, "/payer/address/country_code")
    elif kind_name == "PAYMENT.CAPTURE.REVERSED":
        # A reversal's resource is a refund (PayPal took the money back), like a refund's.
        parsed.transaction_id = _capture_of_refund(resource)
        parsed.reference = _text(resource, "/custom_id")
        parsed.dispute = Dispute(
            id=_text_or(resource, "/id"),
            state="reversed",
            reason=_first_text(resource, "/status_details/reason", "/note_to_payer"),
        )
        parsed.amount = _money_at(resource, "/amount")
    elif kind_name.startswith("CUSTOMER.DISPUTE."):
        parsed.transaction_id = _text(resource, "/disputed_transactions/0/seller_transaction_id")
        parsed.dispute = Dispute(
            id=_text_or(resource, "/dispute_id"),
            state=_text_or(resource, "/status"),
            reason=_text(resource, "/reason"),
        )
    elif kind == "refund":
        parsed.transaction_id = _capture_of_refund(resource)
        parsed.reference = _text(resource, "/custom_id")
        parsed.amount = _money_at(resource, "/amount")
    elif kind_name.startswith("PAYMENT.CAPTURE."):
        parsed.transaction_id = _text(resource, "/id")
        parsed.provider_reference = _text(resource, "/supplementary_data/related_ids/order_id")
        parsed.reference = _text(resource, "/custom_id")
        if status == "paid":
            parsed.amount = _money_at(resource, "/amount")
    parsed.method = simple_method("paypal")
    parsed.raw = redacted_value(event, config.secret_values())
    return parsed


class PaypalGateway(BaseGateway):
    """The PayPal driver."""

    def __init__(self) -> None:
        super().__init__("paypal")

    def config_keys(self) -> ConfigKeys:
        return ConfigKeys(
            secrets=["client_id", "client_secret"],
            options=[
                "webhook_id",
                "base_url",
                "verify",
                "cert_hosts",
                "webhook_tolerance",
                "accept_simulator",
                "brand_name",
                "expires_in",
                "vault",
                "account_country",
            ],
            required=["client_id", "client_secret", "webhook_id"],
        )

    def capabilities(self) -> Capabilities:
        facts = currency_facts(*CURRENCIES)
        facts.granularity["HUF"] = 100
        facts.granularity["TWD"] = 100
        return Capabilities(
            operations=[
                Operation.CHECKOUT,
                Operation.INQUIRE,
                Operation.REFUND,
                Operation.COMPLETE,
                Operation.WEBHOOK,
                Operation.RETURN,
                Operation.CHARGE_SAVED_CARD,
            ],
            methods=["paypal"],
            signature_covers_outcome=True,
            signed_timestamp=True,
            partial_refunds=True,
            currencies=facts,
        )

    def checkout(self, ctx: Ctx, config: DriverConfig, request: CheckoutRequest) -> Checkout:
        """Creates an order and returns its approval link."""
        body = _order_body(config, request)
        http = Http(config)
        response = _post(ctx, config, "/v2/checkout/orders", body, "egypay:" + request.reference + ":create")
        if _issue(response) == "DUPLICATE_INVOICE_ID":
            # An order for this reference may already exist: in doubt, never fail over.
            raise err_provider(
                config.name, 409, "DUPLICATE_INVOICE_ID", "PayPal already has an order for this reference"
            )
        response = http.ensure(response, _error_fields)
        order = response.body
        id_ = json_text(order, "/id")
        if id_ is None:
            raise err_decode(config.name, "no order id")
        url = _payer_action(order)
        if url is None:
            raise err_decode(config.name, "no payer-action link")
        return Checkout(
            provider=config.name,
            reference=request.reference,
            provider_reference=id_,
            status=Status.PENDING,
            action=redirect(url),
            amount=request.amount,
            raw_request=http.redact(body),
            raw_response=http.redact(order),
        )

    def inquire(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> Inquiry:
        """Reads the order."""
        id_ = require_provider_reference(payment, config.name)
        order = _get_order(ctx, config, id_)
        return _read_order(ctx, config, order, payment)

    def complete(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> Inquiry:
        """Captures the approved order (idempotent through its request id)."""
        id_ = require_provider_reference(payment, config.name)
        response = _post(
            ctx,
            config,
            "/v2/checkout/orders/" + id_ + "/capture",
            {},
            "egypay:" + payment.reference + ":complete",
        )
        if successful(response):
            return _read_order(ctx, config, response.body, payment)
        code = _issue(response)
        match code:
            # Already captured (by an earlier call), or not approved yet: what the order says.
            case (
                "ORDER_ALREADY_CAPTURED"
                | "ORDER_NOT_APPROVED"
                | "PAYER_ACTION_REQUIRED"
                | "INSTRUMENT_DECLINED"
            ):
                return self.inquire(ctx, config, payment)
            case "TRANSACTION_REFUSED" | "MAX_NUMBER_OF_PAYMENT_ATTEMPTS_EXCEEDED":
                inquiry = new_inquiry(Status.FAILED, code)
                inquiry.provider_reference = id_
                inquiry.raw = Http(config).redact(response.body)
                return inquiry
            # Another request is completing it: in doubt, retried with the same request id.
            case "PREVIOUS_REQUEST_IN_PROGRESS" | "ORDER_COMPLETION_IN_PROGRESS" | "RESOURCE_CONFLICT":
                raise err_provider(config.name, 409, code, "PayPal is still completing this order")
        raise Http(config).provider_error(response, _error_fields)

    def refund(
        self, ctx: Ctx, config: DriverConfig, payment: PaymentRef, request: RefundRequest
    ) -> OperationResult:
        """Refunds part or all of the order's capture."""
        if payment.transaction_id is not None and payment.transaction_id != "":
            capture = payment.transaction_id
        else:
            inquiry = self.inquire(ctx, config, payment)
            if inquiry.transaction_id is None:
                raise err_invalid_state(payment.reference, "not captured", "refunded")
            capture = inquiry.transaction_id
        value = amount_value(request.amount)
        body: dict[str, Any] = {
            "amount": {"currency_code": request.amount.currency, "value": value},
            "invoice_id": request.refund_reference,
        }
        if request.reason is not None:
            body["note_to_payer"] = _truncate(request.reason, 255)
        http = Http(config)
        response = _post(
            ctx,
            config,
            "/v2/payments/captures/" + capture + "/refund",
            body,
            "egypay:" + request.refund_reference + ":refund",
        )
        response = http.ensure(response, _error_fields)
        status: OperationStatus = "pending"
        match _text_or(response.body, "/status"):
            case "COMPLETED":
                status = "succeeded"
            case "FAILED" | "CANCELLED":
                status = "failed"
        return OperationResult(
            status=status,
            provider_id=_text(response.body, "/id"),
            amount=request.amount,
            raw=http.redact(response.body),
        )

    def charge_saved(
        self, ctx: Ctx, config: DriverConfig, request: CheckoutRequest, card: CardToken
    ) -> Checkout:
        """Charges a vaulted PayPal wallet with a new order."""
        value = amount_value(request.amount)
        body: dict[str, Any] = {
            "intent": "CAPTURE",
            "purchase_units": [
                {
                    "reference_id": "default",
                    "custom_id": request.reference,
                    "invoice_id": request.reference,
                    "amount": {"currency_code": request.amount.currency, "value": value},
                },
            ],
            "payment_source": {"paypal": {"vault_id": card.token}},
        }
        http = Http(config)
        response = _post(ctx, config, "/v2/checkout/orders", body, "egypay:" + request.reference + ":create")
        response = http.ensure(response, _error_fields)
        order = response.body
        id_ = json_text(order, "/id")
        if id_ is None:
            raise err_decode(config.name, "no order id")
        return Checkout(
            provider=config.name,
            reference=request.reference,
            provider_reference=id_,
            status=order_status(order),
            action=await_approval("paypal", None),
            amount=request.amount,
            raw_request=http.redact(body),
            raw_response=http.redact(order),
        )

    def parse_webhook(self, ctx: Ctx, config: DriverConfig, request: IncomingRequest) -> WebhookEvent:
        """Refuses: verification needs the signing certificate, so only verify_webhook verifies."""
        raise err_config(f"{config.name}: PayPal webhooks are verified asynchronously")

    def verify_webhook(
        self, ctx: Ctx, config: DriverConfig, request: IncomingRequest, keys: KeyStore
    ) -> WebhookEvent:
        """Verifies a delivery against PayPal's signing certificate and normalises it."""
        verify_transmission(ctx, config, request, keys, unix_now(ctx))
        event = request.json(config.name)
        parsed = _parse_event(config, event)
        v = request.header(HEADERS[1])
        if v is not None:
            t = _parse_time(js_trim(v))
            if t is not None:
                parsed.signed_at = t
        return parsed

    def claims_webhook(self, request: IncomingRequest) -> bool:
        """Every PayPal transmission header is present."""
        return all(request.header(name) is not None for name in HEADERS)

    def webhook_tolerance(self) -> int:
        return DEFAULT_TOLERANCE

    def verify_return(self, ctx: Ctx, config: DriverConfig, request: IncomingRequest) -> ReturnOutcome:
        """Reads the order id: PayPal returns `?token=<order id>&PayerID=…`, unsigned."""
        id_ = request.fields().get("token")
        return ReturnOutcome(
            reference=None, provider_reference=id_ if id_ is not None and id_ != "" else None, verified=False
        )


CONSTRUCTORS: dict[str, Callable[[], Gateway]] = {
    "paypal": PaypalGateway,
}
