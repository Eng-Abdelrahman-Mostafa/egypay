"""What rules are evaluated against: the RoutingContext an application builds for a checkout, and
the customer's country resolved from CountrySignals.

egypay never reads request headers on its own: the application passes what it knows. An IP country
header is only worth something behind the edge that sets it, and only when the origin accepts
traffic from that edge alone (country_signals_from_headers).
"""

from __future__ import annotations

import re
from collections.abc import Sequence
from dataclasses import dataclass, field, replace
from typing import Any, Literal, TypeAlias

from egypay.gateway.checkout import CheckoutRequest
from egypay.gateway.errors import EgypayError, err_invalid_request
from egypay.gateway.json import JsonNumber, is_object, js_number_string, to_value
from egypay.gateway.money import Money, parse_currency
from egypay.routing.ascii import (
    ascii_equal_fold,
    ascii_lower,
    ascii_upper,
    byte_length,
    parse_int64,
    sorted_set,
    trim_space,
)

Json: TypeAlias = Any


@dataclass
class CountrySignals:
    """The signals a customer's country is resolved from."""

    explicit: str | None = None
    """What the application knows (a profile setting, verified KYC)."""
    billing: str | None = None
    """The billing address's country."""
    ip: str | None = None
    """A trusted edge's IP country header (XX = unknown and T1 = Tor count as absent)."""
    phone: str | None = None
    """An E.164 phone number (+20... -> EG) or a country code."""


def empty_country_signals() -> CountrySignals:
    """No signals."""
    return CountrySignals()


TrustedEdge: TypeAlias = Literal["cloudflare", "vercel", "cloudfront"]
"""An edge (CDN) that sets a country header."""

EDGE_CLOUDFLARE: TrustedEdge = "cloudflare"
"""Sets CF-IPCountry."""
EDGE_VERCEL: TrustedEdge = "vercel"
"""Sets X-Vercel-IP-Country."""
EDGE_CLOUD_FRONT: TrustedEdge = "cloudfront"
"""Sets CloudFront-Viewer-Country."""


def trusted_edge_header(e: TrustedEdge) -> str:
    """The header the edge sets (lower case)."""
    if e == EDGE_VERCEL:
        return "x-vercel-ip-country"
    if e == EDGE_CLOUD_FRONT:
        return "cloudfront-viewer-country"
    return "cf-ipcountry"


def country_signals_from_headers(headers: Sequence[tuple[str, str]], edge: TrustedEdge) -> CountrySignals:
    """Reads the IP country from the one header edge sets. Call it only when the application runs
    behind that edge and its origin accepts traffic from the edge alone: anyone reaching the origin
    directly can send the header. headers are (name, value) pairs."""
    wanted = trusted_edge_header(edge)
    for name, value in headers:
        if ascii_equal_fold(name, wanted):
            return replace(empty_country_signals(), ip=value)
    return empty_country_signals()


CountrySource: TypeAlias = Literal["explicit", "billing", "phone", "ip"]
"""Which signal decided customer.country."""

SOURCE_EXPLICIT: CountrySource = "explicit"
SOURCE_BILLING: CountrySource = "billing"
SOURCE_PHONE: CountrySource = "phone"
SOURCE_IP: CountrySource = "ip"

_SOURCES: tuple[CountrySource, ...] = (SOURCE_EXPLICIT, SOURCE_BILLING, SOURCE_PHONE, SOURCE_IP)


def parse_country_source(text: str) -> CountrySource | None:
    """Parses a wire name."""
    for source in _SOURCES:
        if text == source:
            return source
    return None


DEFAULT_PRECEDENCE: tuple[CountrySource, ...] = (SOURCE_EXPLICIT, SOURCE_BILLING, SOURCE_PHONE, SOURCE_IP)
"""The default precedence: explicit, billing, phone, IP."""


@dataclass
class CountryResolution:
    """The resolved country and where it came from; signals are kept as country codes only."""

    value: str | None = None
    """customer.country, when any signal was well-formed."""
    source: CountrySource | None = None
    """The signal it came from."""
    signals: dict[str, str | None] = field(default_factory=dict)
    """Each signal, normalised (None when missing or malformed)."""
    ip_anonymous: bool = False
    """The IP signal was T1 (Tor)."""


_COUNTRY = re.compile(r"[A-Z]{2}")


def normalize_country(text: str) -> str | None:
    """An ISO 3166-1 alpha-2 code, upper-cased, or None when malformed or XX."""
    code = ascii_upper(trim_space(text))
    if not _COUNTRY.fullmatch(code) or code == "XX":
        return None
    return code


_NON_DIGITS = re.compile(r"[^0-9]")


def phone_country(phone: str) -> str | None:
    """The country of an E.164 number for calling codes that name one country (+1 is shared, so it is
    never derived). A two-letter code is taken as it is."""
    trimmed = trim_space(phone)
    if byte_length(trimmed) == 2:
        return normalize_country(trimmed)
    if trimmed.startswith("+"):
        rest = trimmed[1:]
    elif trimmed.startswith("00"):
        rest = trimmed[2:]
    else:
        return None
    d = _NON_DIGITS.sub("", rest)
    if len(d) < 7:
        return None
    # Longest prefix first: three-digit codes, then two, then one.
    for length in (3, 2, 1):
        prefix = d[:length]
        for cc, country in _CALLING_CODES:
            if cc == prefix:
                return country
    return None


_CALLING_CODES: tuple[tuple[str, str], ...] = (
    ("20", "EG"), ("212", "MA"), ("213", "DZ"), ("216", "TN"), ("218", "LY"), ("249", "SD"),
    ("27", "ZA"), ("30", "GR"), ("31", "NL"), ("32", "BE"), ("33", "FR"), ("34", "ES"),
    ("36", "HU"), ("39", "IT"), ("40", "RO"), ("41", "CH"), ("43", "AT"), ("44", "GB"),
    ("45", "DK"), ("46", "SE"), ("47", "NO"), ("48", "PL"), ("49", "DE"), ("52", "MX"),
    ("55", "BR"), ("60", "MY"), ("61", "AU"), ("62", "ID"), ("63", "PH"), ("64", "NZ"),
    ("65", "SG"), ("66", "TH"), ("81", "JP"), ("82", "KR"), ("84", "VN"), ("86", "CN"),
    ("90", "TR"), ("91", "IN"), ("92", "PK"), ("234", "NG"), ("254", "KE"), ("351", "PT"),
    ("353", "IE"), ("358", "FI"), ("961", "LB"), ("962", "JO"), ("963", "SY"), ("964", "IQ"),
    ("965", "KW"), ("966", "SA"), ("967", "YE"), ("968", "OM"), ("970", "PS"), ("971", "AE"),
    ("973", "BH"), ("974", "QA"),
)  # fmt: skip
"""Calling codes that belong to one country (ITU-T E.164 assignments)."""


def resolve_country(signals: CountrySignals, precedence: Sequence[CountrySource]) -> CountryResolution:
    """Resolves customer.country: the first well-formed signal in precedence wins."""
    ip_raw = ascii_upper(trim_space(signals.ip)) if signals.ip is not None else None
    resolution = CountryResolution(value=None, source=None, signals={}, ip_anonymous=ip_raw == "T1")
    values: dict[CountrySource, str | None] = {}
    if ip_raw is not None and ip_raw != "T1":
        values[SOURCE_IP] = normalize_country(ip_raw)
    if signals.explicit is not None:
        values[SOURCE_EXPLICIT] = normalize_country(signals.explicit)
    if signals.billing is not None:
        values[SOURCE_BILLING] = normalize_country(signals.billing)
    if signals.phone is not None:
        values[SOURCE_PHONE] = phone_country(signals.phone)
    for source in DEFAULT_PRECEDENCE:
        resolution.signals[source] = values.get(source)
    for source in precedence:
        v = values.get(source)
        if v is not None:
            resolution.value = v
            resolution.source = source
            break
    return resolution


@dataclass
class RoutingContext:
    """Everything a rule can test about a checkout."""

    amount: Money
    """The base amount (the intent's)."""
    methods: list[str] = field(default_factory=list)
    """The requested method kinds (empty: any)."""
    country_signals: CountrySignals = field(default_factory=CountrySignals)
    country_precedence: list[CountrySource] | None = None
    """The signal precedence (None: explicit, billing, phone, IP)."""
    customer_id: str | None = None
    """customer.id."""
    groups: list[str] = field(default_factory=list)
    """customer.groups (a set: sorted, unique)."""
    returning: bool | None = None
    """customer.returning."""
    scope: str | None = None
    """The owner key ("" = central); filled by egypay."""
    tenant: dict[str, str] = field(default_factory=dict)
    """tenant.id, tenant.plan, tenant.type."""
    channel: str | None = None
    """web, mobile, pos, api, admin, ..."""
    purpose: str | None = None
    """course, subscription, top_up, ..."""
    on_behalf_of: bool | None = None
    metadata: dict[str, str] = field(default_factory=dict)
    """metadata.<key> (string values only)."""


def new_context(amount: Money) -> RoutingContext:
    """A context for a base amount."""
    return RoutingContext(amount=amount)


def context_from_request(request: CheckoutRequest) -> RoutingContext:
    """The context a checkout request implies: its amount, methods, customer id and country (as the
    explicit signal), on-behalf-of and string metadata."""
    c = new_context(request.amount)
    for method in request.methods:
        c.methods.append(method.type)
    customer = request.customer
    if customer.id is not None and customer.id != "":
        c.customer_id = customer.id
    if customer.country is not None and customer.country != "":
        c.country_signals.explicit = customer.country
    if request.on_behalf_of is not None:
        c.on_behalf_of = request.on_behalf_of != ""
    c.metadata = string_metadata(request.metadata)
    return c


def string_metadata(metadata: dict[str, Any] | None) -> dict[str, str]:
    """The string values of request metadata (others are absent to rules)."""
    if not metadata:
        return {}
    return {k: v for k, v in metadata.items() if isinstance(v, str)}


def _number_source(v: Any) -> str:
    if isinstance(v, JsonNumber):
        return v.text
    if isinstance(v, float):
        return js_number_string(v)
    return str(v)


def context_from_spec(value: Any) -> RoutingContext:
    """Parses the language-neutral context document (spec/schemas/routing-context.schema.json:
    amounts as {"minor": "100000", "currency": "EGP"}, customer, tenant, metadata); invalid_request
    when it doesn't match the schema."""

    def invalid(what: str) -> EgypayError:
        return err_invalid_request(f"routing context: {what}")

    if not is_object(value):
        raise invalid("not an object")
    obj: dict[str, Any] = value
    if "amount" not in obj:
        raise invalid("`amount` is required")
    amount = obj["amount"]
    amount_object: dict[str, Any] = amount if is_object(amount) else {}
    raw_minor = amount_object.get("minor")
    minor: int | None
    if isinstance(raw_minor, str):
        minor = parse_int64(raw_minor)
        if minor is None:
            raise invalid("bad `amount.minor`")
    elif isinstance(raw_minor, JsonNumber | int | float) and not isinstance(raw_minor, bool):
        minor = parse_int64(_number_source(raw_minor))
        if minor is None:
            raise invalid("bad `amount.minor`")
    else:
        raise invalid("`amount.minor` is required")
    code = amount_object.get("currency")
    if not isinstance(code, str):
        raise invalid("`amount.currency` is required")
    c = new_context(Money(minor, parse_currency(code)))

    def strs(v: Any) -> list[str]:
        return [item for item in v if isinstance(item, str)] if isinstance(v, list) else []

    def text(v: Any) -> str | None:
        return v if isinstance(v, str) else None

    def boolean(v: Any) -> bool | None:
        return v if isinstance(v, bool) else None

    def get_field(m: Any, key: str) -> Any:
        return m[key] if is_object(m) and key in m else None

    c.methods = strs(obj.get("methods"))
    if "country_signals" in obj:
        signals = obj["country_signals"]
        c.country_signals = CountrySignals(
            explicit=text(get_field(signals, "explicit")),
            billing=text(get_field(signals, "billing")),
            ip=text(get_field(signals, "ip")),
            phone=text(get_field(signals, "phone")),
        )
    if "country_precedence" in obj:
        precedence: list[CountrySource] = []
        for name in strs(obj["country_precedence"]):
            source = parse_country_source(name)
            if source is None:
                raise invalid("unknown country signal `" + name + "`")
            precedence.append(source)
        c.country_precedence = precedence
    if "customer" in obj:
        customer = obj["customer"]
        c.customer_id = text(get_field(customer, "id"))
        c.groups = sorted_set(strs(get_field(customer, "groups")))
        c.returning = boolean(get_field(customer, "returning"))
    c.scope = text(obj.get("scope"))
    tenant = obj.get("tenant")
    if is_object(tenant):
        c.tenant = string_metadata(tenant)
    c.channel = text(obj.get("channel"))
    c.purpose = text(obj.get("purpose"))
    c.on_behalf_of = boolean(obj.get("on_behalf_of"))
    metadata = obj.get("metadata")
    if is_object(metadata):
        c.metadata = string_metadata(metadata)
    return c


def with_country_signals(c: RoutingContext, signals: CountrySignals) -> RoutingContext:
    """Sets the country signals."""
    c.country_signals = signals
    return c


def with_country(c: RoutingContext, country: str) -> RoutingContext:
    """Sets the explicit country."""
    c.country_signals = replace(c.country_signals, explicit=country)
    return c


def with_country_precedence(c: RoutingContext, *precedence: CountrySource) -> RoutingContext:
    """Sets the signal precedence."""
    c.country_precedence = list(precedence)
    return c


def with_group(c: RoutingContext, group: str) -> RoutingContext:
    """Adds a customer group."""
    c.groups = sorted_set([*c.groups, group])
    return c


def with_returning(c: RoutingContext, returning: bool) -> RoutingContext:
    """Sets customer.returning."""
    c.returning = returning
    return c


def with_channel(c: RoutingContext, channel: str) -> RoutingContext:
    """Sets channel."""
    c.channel = channel
    return c


def with_purpose(c: RoutingContext, purpose: str) -> RoutingContext:
    """Sets purpose."""
    c.purpose = purpose
    return c


def with_methods(c: RoutingContext, *methods: str) -> RoutingContext:
    """Sets the requested method kinds."""
    c.methods = list(methods)
    return c


def with_attribute(c: RoutingContext, name: str, value: str) -> RoutingContext:
    """Sets a free attribute: tenant.plan, tenant.type, tenant.id, customer.id, channel, purpose or
    metadata.<key>."""
    if name.startswith("tenant."):
        c.tenant[name[len("tenant.") :]] = value
    elif name.startswith("metadata."):
        c.metadata[name[len("metadata.") :]] = value
    elif name == "customer.id":
        c.customer_id = value
    elif name == "channel":
        c.channel = value
    elif name == "purpose":
        c.purpose = value
    return c


def context_resolve_country(c: RoutingContext) -> CountryResolution:
    """The context's resolved country."""
    return resolve_country(
        c.country_signals, c.country_precedence if c.country_precedence is not None else DEFAULT_PRECEDENCE
    )


@dataclass(frozen=True)
class AttrValue:
    """A normalised attribute value: kind text, bool, set or money, with the matching field set."""

    kind: Literal["text", "bool", "set", "money"]
    text: str = ""
    flag: bool = False
    set: tuple[str, ...] = ()
    money: Money | None = None


def _text_value(s: str | None) -> AttrValue | None:
    return None if s is None else AttrValue(kind="text", text=s)


def _bool_value(b: bool | None) -> AttrValue | None:
    return None if b is None else AttrValue(kind="bool", flag=b)


def context_value(c: RoutingContext, attribute: str, country: CountryResolution) -> AttrValue | None:
    """The attribute's value, normalised for comparison (country and currency codes upper-cased;
    methods, channel and purpose lower-cased; everything else exact). None = missing."""

    def lower(s: str | None) -> AttrValue | None:
        return None if s is None or s == "" else AttrValue(kind="text", text=ascii_lower(trim_space(s)))

    def signal(name: str) -> AttrValue | None:
        return _text_value(country.signals.get(name))

    if attribute == "customer.country":
        return _text_value(country.value)
    if attribute == "billing.country":
        return signal("billing")
    if attribute == "ip.country":
        return signal("ip")
    if attribute == "phone.country":
        return signal("phone")
    if attribute == "ip.anonymous":
        return AttrValue(kind="bool", flag=country.ip_anonymous)
    if attribute == "customer.id":
        return _text_value(c.customer_id)
    if attribute == "customer.groups":
        return None if len(c.groups) == 0 else AttrValue(kind="set", set=tuple(sorted_set(c.groups)))
    if attribute == "customer.returning":
        return _bool_value(c.returning)
    if attribute == "currency":
        return AttrValue(kind="text", text=c.amount.currency)
    if attribute == "amount":
        return AttrValue(kind="money", money=c.amount)
    if attribute == "methods":
        methods: list[str] = []
        for raw in c.methods:
            m = ascii_lower(trim_space(raw))
            if m != "":
                methods.append(m)
        return None if len(methods) == 0 else AttrValue(kind="set", set=tuple(sorted_set(methods)))
    if attribute == "scope":
        return _text_value(c.scope)
    if attribute in ("tenant.id", "tenant.plan", "tenant.type"):
        key = attribute[len("tenant.") :]
        return AttrValue(kind="text", text=c.tenant[key]) if key in c.tenant else None
    if attribute == "channel":
        return lower(c.channel)
    if attribute == "purpose":
        return lower(c.purpose)
    if attribute == "on_behalf_of":
        return _bool_value(c.on_behalf_of)
    if attribute.startswith("metadata."):
        key = attribute[len("metadata.") :]
        if key in c.metadata:
            return AttrValue(kind="text", text=c.metadata[key])
    return None


def context_redacted(c: RoutingContext) -> dict[str, Json]:
    """The context as stored on an intent: the customer id, metadata and raw signals are dropped (the
    trace keeps only the attribute names conditions referenced and country codes)."""
    country = context_resolve_country(c)
    out: dict[str, Json] = {
        "amount": to_value(c.amount),
        "currency": c.amount.currency,
    }
    if country.value is not None:
        out["customer.country"] = country.value
    if len(c.methods) > 0:
        out["methods"] = list(c.methods)
    if len(c.groups) > 0:
        out["customer.groups"] = sorted_set(c.groups)
    if c.channel is not None:
        out["channel"] = c.channel
    if c.purpose is not None:
        out["purpose"] = c.purpose
    for k, v in c.tenant.items():
        out["tenant." + k] = v
    return out


ATTRIBUTES: tuple[str, ...] = (
    "customer.country",
    "customer.id",
    "customer.groups",
    "customer.returning",
    "billing.country",
    "ip.country",
    "ip.anonymous",
    "phone.country",
    "currency",
    "amount",
    "methods",
    "scope",
    "tenant.id",
    "tenant.plan",
    "tenant.type",
    "channel",
    "purpose",
    "on_behalf_of",
    "now",
)
"""The attributes a rule may name (metadata.<key> aside)."""

POST_HOC_ATTRIBUTES: tuple[str, ...] = ("card.bin_country", "payer.country")
"""Attributes known only after the provider reports them: never routing inputs."""

_METADATA_KEY = re.compile(r"[A-Za-z0-9_.-]+")


def is_attribute(attribute: str) -> bool:
    """Whether attribute is in the vocabulary."""
    if attribute in ATTRIBUTES:
        return True
    if not attribute.startswith("metadata."):
        return False
    key = attribute[len("metadata.") :]
    return key != "" and len(key) <= 64 and _METADATA_KEY.fullmatch(key) is not None


def is_country_attribute(attribute: str) -> bool:
    """Country attributes' operands are upper-cased country codes."""
    return attribute in ("customer.country", "billing.country", "ip.country", "phone.country")


def is_lowercase_attribute(attribute: str) -> bool:
    """Attributes compared lower-cased."""
    return attribute in ("methods", "channel", "purpose")


def is_redacted_attribute(attribute: str) -> bool:
    """Attributes whose actual value the trace never records."""
    return attribute == "customer.id" or attribute.startswith("metadata.")
