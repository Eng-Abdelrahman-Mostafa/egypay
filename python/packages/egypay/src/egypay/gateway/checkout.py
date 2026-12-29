"""Checkout requests, the actions a frontend takes next, and started checkouts."""

from __future__ import annotations

import dataclasses
import re
import secrets
from dataclasses import dataclass, field
from enum import StrEnum
from typing import Any, Literal, TypeAlias

from egypay.gateway._strings import js_trim
from egypay.gateway.errors import err_invalid_request
from egypay.gateway.json import JsonNumber, JsonObject, to_value
from egypay.gateway.method import Method, method_json, parse_method
from egypay.gateway.money import Money, money_decimal, money_from_json, money_string
from egypay.gateway.status import Status

Language: TypeAlias = Literal["ar", "en"]


@dataclass
class Customer:
    """The payer."""

    id: str | None = None
    first_name: str = ""
    last_name: str = ""
    email: str = ""
    phone: str = ""
    city: str | None = None
    street: str | None = None
    country: str | None = None


def empty_customer() -> Customer:
    return Customer()


def customer_full_name(c: Customer) -> str:
    return js_trim(f"{c.first_name} {c.last_name}")


def _or_na(v: str) -> str:
    return "NA" if js_trim(v) == "" else v


def first_name_or_na(c: Customer) -> str:
    return _or_na(c.first_name)


def last_name_or_na(c: Customer) -> str:
    return _or_na(c.last_name)


@dataclass
class Item:
    """A line item."""

    id: str
    name: str
    description: str | None
    unit_price: Money
    quantity: int


def item_total_minor(i: Item) -> int:
    return i.unit_price.minor * i.quantity


@dataclass
class CheckoutRequest:
    """A checkout request."""

    reference: str
    amount: Money
    description: str | None = None
    customer: Customer = field(default_factory=Customer)
    items: list[Item] = field(default_factory=list)
    methods: list[Method] = field(default_factory=list)
    return_url: str | None = None
    webhook_url: str | None = None
    language: Language = "ar"
    expires_in: int | None = None
    """Seconds until the payment expires."""
    metadata: JsonObject = field(default_factory=dict)
    options: JsonObject = field(default_factory=dict)
    idempotency_key: str | None = None
    on_behalf_of: str | None = None


def new_checkout_request(amount: Money, **fields: Any) -> CheckoutRequest:
    """A checkout request for an amount, with a fresh `pay_` reference."""
    fields.setdefault("reference", new_reference())
    return CheckoutRequest(amount=amount, **fields)


def _str(v: Any) -> str | None:
    return v if isinstance(v, str) else None


_NUMBER = re.compile(r"[+-]?(?:[0-9]+\.?[0-9]*|\.[0-9]+)(?:[eE][+-]?[0-9]+)?")


def _number(v: Any) -> int:
    """Number(String(v)) for the integer fields (quantity, expires_in)."""
    if isinstance(v, bool):
        return 1 if v else 0
    if isinstance(v, int):
        return v
    text = js_trim(v.text if isinstance(v, JsonNumber) else str(v))
    if text == "":
        return 0
    if not _NUMBER.fullmatch(text):
        raise ValueError(f"`{text}` is not a number")
    f = float(text)
    if f.is_integer():
        return int(text) if re.fullmatch(r"[+-]?[0-9]+", text) else int(f)
    raise ValueError(f"`{text}` is not an integer")


def parse_checkout_request(value: Any) -> CheckoutRequest:
    """Parse a checkout request's JSON form (the vectors' and the HTTP API's)."""
    if not isinstance(value, dict):
        raise ValueError("a checkout request must be an object")
    raw_language = value.get("language")
    if raw_language is None:
        raw_language = "ar"
    if raw_language not in ("ar", "en"):
        raise ValueError(f'unknown language "{raw_language}"')
    language: Language = "ar" if raw_language == "ar" else "en"
    c = value.get("customer")
    if not isinstance(c, dict):
        c = {}
    customer = Customer(
        id=_str(c.get("id")),
        first_name=_str(c.get("first_name")) or "",
        last_name=_str(c.get("last_name")) or "",
        email=_str(c.get("email")) or "",
        phone=_str(c.get("phone")) or "",
        city=_str(c.get("city")),
        street=_str(c.get("street")),
        country=_str(c.get("country")),
    )
    items: list[Item] = []
    raw_items = value.get("items")
    if isinstance(raw_items, list):
        for raw in raw_items:
            i = raw if isinstance(raw, dict) else {}
            quantity = i.get("quantity")
            items.append(
                Item(
                    id=_str(i.get("id")) or "",
                    name=_str(i.get("name")) or "",
                    description=_str(i.get("description")),
                    unit_price=money_from_json(i.get("unit_price")),
                    quantity=_number(0 if quantity is None else quantity),
                )
            )
    raw_methods = value.get("methods")
    methods = [parse_method(m) for m in raw_methods] if isinstance(raw_methods, list) else []
    expires = value.get("expires_in")
    reference = _str(value.get("reference"))
    metadata = value.get("metadata")
    options = value.get("options")
    return CheckoutRequest(
        reference=reference if reference is not None else new_reference(),
        amount=money_from_json(value.get("amount")),
        description=_str(value.get("description")),
        customer=customer,
        items=items,
        methods=methods,
        return_url=_str(value.get("return_url")),
        webhook_url=_str(value.get("webhook_url")),
        language=language,
        expires_in=None if expires is None else _number(expires),
        metadata=metadata if isinstance(metadata, dict) else {},
        options=options if isinstance(options, dict) else {},
        idempotency_key=_str(value.get("idempotency_key")),
        on_behalf_of=_str(value.get("on_behalf_of")),
    )


def checkout_request_json(r: CheckoutRequest) -> dict[str, Any]:
    """The JSON form of a checkout request."""
    out = {f.name: getattr(r, f.name) for f in dataclasses.fields(r)}
    out["methods"] = [method_json(m) for m in r.methods]
    return out


def option_string(r: CheckoutRequest, key: str) -> str | None:
    """A string option, when set and not blank."""
    v = r.options.get(key)
    return v if isinstance(v, str) and js_trim(v) != "" else None


def option_bool(r: CheckoutRequest, key: str) -> bool:
    """A boolean option."""
    return r.options.get(key) is True


def primary_method(r: CheckoutRequest) -> Method | None:
    return r.methods[0] if r.methods else None


def description_or(r: CheckoutRequest, fallback: str) -> str:
    return fallback if r.description is None else r.description


def items_or_total(r: CheckoutRequest) -> list[Item]:
    """The items, or one item for the whole amount."""
    if r.items:
        return r.items
    return [
        Item(
            id=r.reference,
            name=description_or(r, "Payment " + r.reference),
            description=None,
            unit_price=r.amount,
            quantity=1,
        )
    ]


def byte_length(s: str) -> int:
    """Byte length of a string in UTF-8."""
    return len(s.encode("utf-8", errors="surrogatepass"))


def validate_checkout_request(r: CheckoutRequest) -> None:
    """Validate a checkout request: positive amount, 1-64 byte reference, items adding up."""
    if r.amount.minor <= 0:
        raise err_invalid_request(f"the amount must be positive, got {money_string(r.amount)}")
    if js_trim(r.reference) == "" or byte_length(r.reference) > 64:
        raise err_invalid_request("the reference must be 1 to 64 characters")
    if r.items:
        total = 0
        for item in r.items:
            if item.unit_price.currency != r.amount.currency:
                raise err_invalid_request("every item must be in the payment's currency")
            total += item_total_minor(item)
        if total != r.amount.minor:
            raise err_invalid_request(
                f"the items add up to {total} minor units, the amount is {r.amount.minor}"
            )


_REFERENCE_ALPHABET = "abcdefghijklmnopqrstuvwxyz234567"


def random_token(n: int) -> str:
    """n random characters of the lower-case base32 alphabet."""
    return "".join(_REFERENCE_ALPHABET[b % len(_REFERENCE_ALPHABET)] for b in secrets.token_bytes(n))


def new_reference() -> str:
    """A fresh payment reference: `pay_` + 24 random characters."""
    return "pay_" + random_token(24)


class ActionType(StrEnum):
    REDIRECT = "redirect"
    IFRAME = "iframe"
    HOSTED_SESSION = "hosted_session"
    LIGHTBOX = "lightbox"
    REFERENCE_CODE = "reference_code"
    AWAIT_APPROVAL = "await_approval"


@dataclass
class RedirectAction:
    url: str
    type: Literal["redirect"] = "redirect"


@dataclass
class IframeAction:
    url: str
    type: Literal["iframe"] = "iframe"


@dataclass
class HostedSessionAction:
    session_id: str
    url: str
    script_url: str | None
    public_key: str | None
    type: Literal["hosted_session"] = "hosted_session"


@dataclass
class LightboxAction:
    script_url: str
    params: JsonObject
    type: Literal["lightbox"] = "lightbox"


@dataclass
class ReferenceCodeAction:
    code: str
    network: str
    expires_at: str | None
    qr_code: str | None
    type: Literal["reference_code"] = "reference_code"


@dataclass
class AwaitApprovalAction:
    channel: str
    qr_code: str | None
    type: Literal["await_approval"] = "await_approval"


Action: TypeAlias = (
    RedirectAction
    | IframeAction
    | HostedSessionAction
    | LightboxAction
    | ReferenceCodeAction
    | AwaitApprovalAction
)
"""What the frontend does next (each variant encodes with its `type`)."""


def redirect(url: str) -> Action:
    return RedirectAction(url)


def iframe(url: str) -> Action:
    return IframeAction(url)


def hosted_session(session_id: str, url: str, script_url: str | None, public_key: str | None) -> Action:
    return HostedSessionAction(session_id, url, script_url, public_key)


def lightbox(script_url: str, params: JsonObject) -> Action:
    return LightboxAction(script_url, params)


def reference_code(code: str, network: str, expires_at: str | None, qr_code: str | None) -> Action:
    return ReferenceCodeAction(code, network, expires_at, qr_code)


def await_approval(channel: str, qr_code: str | None) -> Action:
    return AwaitApprovalAction(channel, qr_code)


def action_link(a: Action) -> str | None:
    """The URL the payer goes to, for redirect, iframe and hosted session actions."""
    if isinstance(a, RedirectAction | IframeAction | HostedSessionAction):
        return a.url
    return None


def parse_action(value: Any) -> Action:
    """Parse an action's JSON form."""
    if not isinstance(value, dict):
        raise ValueError("an action must be an object")

    def s(k: str) -> str:
        v = value.get(k)
        return v if isinstance(v, str) else ""

    def n(k: str) -> str | None:
        v = value.get(k)
        return v if isinstance(v, str) else None

    match value.get("type"):
        case "redirect":
            return RedirectAction(s("url"))
        case "iframe":
            return IframeAction(s("url"))
        case "hosted_session":
            return HostedSessionAction(s("session_id"), s("url"), n("script_url"), n("public_key"))
        case "lightbox":
            params = value.get("params")
            return LightboxAction(s("script_url"), params if isinstance(params, dict) else {})
        case "reference_code":
            return ReferenceCodeAction(s("code"), s("network"), n("expires_at"), n("qr_code"))
        case "await_approval":
            return AwaitApprovalAction(s("channel"), n("qr_code"))
    raise ValueError(f'unknown checkout action "{value.get("type")}"')


@dataclass
class Checkout:
    """A started checkout."""

    provider: str
    reference: str
    provider_reference: str | None
    status: Status
    action: Action
    amount: Money
    raw_request: Any = None
    raw_response: Any = None


_MAX_SAFE_INTEGER = 2**53 - 1


def json_safe_integer(value: int) -> int | str:
    """An integer as a JSON-safe value: a number, or decimal text beyond 2^53."""
    return value if -_MAX_SAFE_INTEGER <= value <= _MAX_SAFE_INTEGER else str(value)


def checkout_frontend(c: Checkout) -> dict[str, Any]:
    """What a frontend needs to continue the checkout: plain JSON."""
    link = action_link(c.action)
    return {
        "reference": c.reference,
        "provider": c.provider,
        "status": str(c.status),
        "amount": money_decimal(c.amount),
        # A number, so the result goes straight through JSON encoders (text beyond 2^53).
        "amount_minor": json_safe_integer(c.amount.minor),
        "currency": c.amount.currency,
        "link": link,
        "redirect_url": link,
        "payment_link": link,
        "action": to_value(c.action),
    }
