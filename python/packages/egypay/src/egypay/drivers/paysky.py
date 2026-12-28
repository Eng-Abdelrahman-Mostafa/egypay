"""PaySky OMNI: the PayForm Plus lightbox (there is no server-side create call), signed server
notifications and the FilterTransactions data service.

Credentials: `secret_key` (hex). Options: `merchant_id`, `terminal_id`, `script_url`,
`inquiry_url`.

The notification signature covers the amount, currency, merchant and terminal but not the
outcome (`ActionCode`) or your reference, so the capabilities say the signature does not cover
the outcome and the webhook pipeline confirms with an inquiry before settling. PaySky has no
public refund or void API.
"""

from __future__ import annotations

import re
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
    Currency,
    DriverConfig,
    EgypayError,
    Gateway,
    Http,
    IncomingRequest,
    Inquiry,
    JsonObject,
    Method,
    Money,
    Operation,
    PaymentRef,
    Status,
    WebhookAck,
    WebhookEvent,
    WebhookKind,
    card,
    currency_facts,
    currency_from_numeric,
    err_config,
    err_invalid_signature,
    err_missing_signature,
    first_text,
    lightbox,
    new_inquiry,
    new_webhook_event,
    now,
    other_method,
    parse_currency,
    pointer,
    redacted_value,
    simple_method,
    sorted_keys,
    text,
    value_text,
    wallet,
)
from egypay.gateway._strings import js_trim
from egypay.signature import hex_eq, hmac_sha256

NOTIFICATION_FIELDS: list[str] = ["Amount", "Currency", "DateTimeLocalTrxn", "MerchantId", "TerminalId"]
"""The fields a server notification's `SecureHash` covers."""

_HEX = re.compile(r"[0-9a-fA-F]*")
_DIGITS = re.compile(r"[0-9]+")
_I64 = re.compile(r"[+-]?[0-9]+")


def secure_hash(secret_hex: str, fields: dict[str, str]) -> str:
    """`UPPER(hex(HMAC_SHA256(hex_decode(secret), "k1=v1&k2=v2…")))` with the fields sorted by name.
    A secret that isn't hex is a config error."""
    trimmed = js_trim(secret_hex)
    if len(trimmed) % 2 != 0 or not _HEX.fullmatch(trimmed):
        raise err_config("the PaySky secret_key must be hex")
    key = bytes.fromhex(trimmed)
    message = "&".join(name + "=" + fields[name] for name in sorted_keys(fields))
    return hmac_sha256(key, message).hex().upper()


def _script_url(config: DriverConfig) -> str:
    v = config.get("script_url")
    if v is not None:
        return v
    if config.mode == "live":
        return "https://cube.paysky.io:6006/js/LightBox.js"
    return "https://grey.paysky.io:9006/invchost/JS/LightBox.js"


def _inquiry_url(config: DriverConfig) -> str:
    v = config.get("inquiry_url")
    if v is not None:
        return v
    if config.mode == "live":
        return "https://cube.paysky.io/cube/paylink.svc/api/FilterTransactions"
    return "https://grey.paysky.io/cube/paylink.svc/api/FilterTransactions"


def _currency_of(code: str | None) -> Currency:
    if code is None:
        return "EGP"
    if _DIGITS.fullmatch(code) and int(code) <= 65535:
        c = currency_from_numeric(int(code))
        if c is not None:
            return c
    try:
        return parse_currency(code)
    except (EgypayError, ValueError):
        return "EGP"


def _method_of(paid_through: str) -> Method:
    lower = paid_through.lower()
    match lower:
        case "card":
            return card
        case "tahweel" | "wallet":
            return wallet("any")
        case "mvisa" | "qr":
            return simple_method("meeza")
    return other_method(lower)


def _message_field(body: Any) -> tuple[str, str]:
    return "", first_text(body, "/Message") or ""


def _first_non_empty(fields: dict[str, str], *keys: str) -> str | None:
    for key in keys:
        v = fields.get(key)
        if v is not None and v != "" and v != "null":
            return v
    return None


def _parse_i64(s: str) -> int | None:
    """A base-10 signed 64-bit integer (Go's strconv.ParseInt)."""
    if not _I64.fullmatch(s):
        return None
    n = int(s)
    if n > 2**63 - 1 or n < -(2**63):
        return None
    return n


class PayskyGateway(BaseGateway):
    """The PaySky driver."""

    def __init__(self) -> None:
        super().__init__("paysky")

    def config_keys(self) -> ConfigKeys:
        return ConfigKeys(
            secrets=["secret_key"],
            options=["merchant_id", "terminal_id", "script_url", "inquiry_url"],
            required=["secret_key", "merchant_id", "terminal_id"],
        )

    def capabilities(self) -> Capabilities:
        return Capabilities(
            operations=[Operation.CHECKOUT, Operation.INQUIRE, Operation.WEBHOOK],
            methods=["card", "wallet", "meeza"],
            signature_covers_outcome=False,
            signed_timestamp=False,
            partial_refunds=False,
            currencies=currency_facts(),
        )

    def checkout(self, ctx: Ctx, config: DriverConfig, request: CheckoutRequest) -> Checkout:
        secret = config.secret("secret_key")
        merchant = config.require("merchant_id")
        terminal = config.require("terminal_id")
        t = now(ctx).astimezone(UTC)
        when = f"{t.year}{t.month:02d}{t.day:02d}{t.hour:02d}{t.minute:02d}"
        amount = str(request.amount.minor)
        hash_ = secure_hash(
            secret,
            {
                "Amount": amount,
                "DateTimeLocalTrxn": when,
                "MerchantId": merchant,
                "MerchantReference": request.reference,
                "TerminalId": terminal,
            },
        )
        params: JsonObject = {
            "MID": merchant,
            "TID": terminal,
            "AmountTrxn": amount,
            "MerchantReference": request.reference,
            "TrxDateTime": when,
            "SecureHash": hash_,
        }
        return Checkout(
            provider=config.name,
            reference=request.reference,
            provider_reference=None,
            status=Status.PENDING,
            action=lightbox(_script_url(config), params),
            amount=request.amount,
            raw_request=redacted_value(dict(params), config.secret_values()),
            raw_response=None,
        )

    def inquire(self, ctx: Ctx, config: DriverConfig, payment: PaymentRef) -> Inquiry:
        secret = config.secret("secret_key")
        merchant = config.require("merchant_id")
        terminal = config.require("terminal_id")
        t = now(ctx).astimezone(UTC)
        when = f"{t.year % 100:02d}{t.month:02d}{t.day:02d}{t.hour:02d}{t.minute:02d}{t.second:02d}"
        hash_ = secure_hash(
            secret, {"DateTimeLocalTrxn": when, "MerchantId": merchant, "TerminalId": terminal}
        )
        body = {
            "MerchantReference": payment.reference,
            "TerminalId": terminal,
            "MerchantId": merchant,
            "DisplayLength": "10",
            "DisplayStart": "0",
            "DateTimeLocalTrxn": when,
            "SecureHash": hash_,
        }
        http = Http(config)
        response = http.ensure(http.post_json_read_only(ctx, _inquiry_url(config), [], body), _message_field)
        success = pointer(response.body, "/Success")
        if success.found and success.value is False:
            raise http.provider_error(response, _message_field)
        transactions: list[Any] = []
        days = pointer(response.body, "/Transactions")
        if days.found and isinstance(days.value, list):
            for day in days.value:
                entries: list[Any] = [day]
                inner = pointer(day, "/DateTransactions")
                if inner.found and isinstance(inner.value, list):
                    entries = inner.value
                for entry in entries:
                    if text(entry, "/MerchantReference") == payment.reference:
                        transactions.append(entry)
        chosen: Any = None
        found = False
        for entry in transactions:
            s = text(entry, "/Status")
            if s is not None and s.lower() == "approved":
                chosen = entry
                found = True
                break
        if not found and len(transactions) > 0:
            chosen = transactions[0]
            found = True
        if found:
            status_text = text(chosen, "/Status") or ""
            kind = (text(chosen, "/TransType") or "").lower()
            if status_text.lower() != "approved":
                status = Status.FAILED
            elif "refund" in kind:
                status = Status.REFUNDED
            elif "void" in kind or "reverse" in kind:
                status = Status.VOIDED
            else:
                status = Status.PAID
            inquiry = new_inquiry(status, status_text + ":" + kind)
            amount = text(chosen, "/Amnt")
            if amount is not None:
                minor = _parse_i64(amount)
                if minor is not None:
                    inquiry.amount = Money(minor, _currency_of(text(chosen, "/Currency")))
            inquiry.transaction_id = first_text(chosen, "/RRN", "/ReceiptNo", "/STAN")
        else:
            inquiry = new_inquiry(Status.PENDING, "not_found")
        inquiry.reference = payment.reference
        inquiry.raw = http.redact(response.body)
        return inquiry

    def parse_webhook(self, ctx: Ctx, config: DriverConfig, request: IncomingRequest) -> WebhookEvent:
        secret = config.secret("secret_key")
        fields = request.fields()
        received = fields.get("SecureHash")
        if received is None or received == "":
            raise err_missing_signature(config.name)
        signed_fields = {key: fields.get(key, "") for key in NOTIFICATION_FIELDS}
        expected = secure_hash(secret, signed_fields)
        if not hex_eq(expected, received):
            raise err_invalid_signature(config.name)
        # A valid notification for another merchant or terminal is not ours.
        mid = config.get("merchant_id")
        if mid is not None:
            got = fields.get("MerchantId")
            if got is not None and got != mid:
                raise err_invalid_signature(config.name)
        tid = config.get("terminal_id")
        if tid is not None:
            got = fields.get("TerminalId")
            if got is not None and got != tid:
                raise err_invalid_signature(config.name)
        action = fields.get("ActionCode", "")
        txn_type = fields.get("TxnType", "1")
        kind: WebhookKind = "payment"
        status = Status.FAILED
        if action == "00":
            match txn_type:
                case "2":
                    kind = "refund"
                    status = Status.REFUNDED
                case "3":
                    kind = "void"
                    status = Status.VOIDED
                case "4":
                    kind = "void"
                    status = Status.PAID
                case _:
                    kind = "payment"
                    status = Status.PAID
        system = _first_non_empty(fields, "SystemReference", "NetworkReference") or ""
        event = new_webhook_event(
            config.name,
            status,
            action + ":" + txn_type,
            f"{system}:{fields.get('DateTimeLocalTrxn', '')}:{txn_type}:{action}",
        )
        event.kind = kind
        event.reference = _first_non_empty(fields, "MerchantReference")
        event.transaction_id = None if system == "" else system
        amount = fields.get("Amount")
        if amount is not None:
            minor = _parse_i64(amount)
            if minor is not None:
                event.amount = Money(minor, _currency_of(fields.get("Currency")))
        paid = fields.get("PaidThrough")
        if paid is not None:
            event.method = _method_of(paid)
        event.raw = redacted_value(dict(fields), config.secret_values())
        return event

    def webhook_ack(self) -> WebhookAck:
        return WebhookAck(200, "application/json", '{"Message":"Success","Success":true}')


def signed_notification(secret_hex: str, fields: list[tuple[str, str]]) -> dict[str, Any]:
    """The notification fields a test or a replay tool signs, as a JSON object with its
    `SecureHash`."""
    out: dict[str, Any] = {}
    for k, v in fields:
        out[k] = v
    signed_fields = {key: value_text(out[key]) if key in out else "" for key in NOTIFICATION_FIELDS}
    out["SecureHash"] = secure_hash(secret_hex, signed_fields)
    return out


CONSTRUCTORS: dict[str, Callable[[], Gateway]] = {
    "paysky": PayskyGateway,
}
