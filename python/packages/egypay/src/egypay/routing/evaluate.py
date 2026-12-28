"""The pure evaluation: rules + context + clock -> a Plan (what is snapshotted on an intent), and
plan + gateway facts -> a Decision (re-run whenever the snapshot is used).

Nothing here does I/O (beyond loading the built-in country table once) or reads a clock or a
global: the same inputs give the same decision in every language port (the conformance vectors
under spec/vectors/egypay/routing pin it).
"""

from __future__ import annotations

import json
import re
from collections.abc import Callable, Sequence
from dataclasses import dataclass, field, replace
from datetime import UTC, datetime
from pathlib import Path
from typing import Any, Literal, TypeAlias, TypeVar
from zoneinfo import ZoneInfo, available_timezones

from egypay.fx import FxError, Rate, RateTable, Rounding, convert, is_rounding
from egypay.gateway.errors import EgypayError
from egypay.gateway.json import JsonNumber, is_object, js_number_string
from egypay.gateway.money import Money, parse_currency
from egypay.routing.ascii import (
    ascii_equal_fold,
    ascii_lower,
    ascii_upper,
    contains,
    parse_int64,
    parse_uint,
    sort_strings,
    sorted_set,
    trim_space,
)
from egypay.routing.context import (
    AttrValue,
    CountryResolution,
    RoutingContext,
    context_redacted,
    context_resolve_country,
    context_value,
    is_country_attribute,
    is_lowercase_attribute,
    is_redacted_attribute,
    parse_country_source,
)
from egypay.routing.merge import MergedRules, merged_rules_hash, merged_rules_is_legacy
from egypay.routing.rules import (
    COND_ALL,
    COND_ANY,
    COND_NOT,
    CURRENCY_BASE,
    CURRENCY_LOCAL,
    FALLBACK_DEFAULT,
    FALLBACK_NONE,
    KIND_CONSTRAIN,
    KIND_ROUTE,
    OP_ANY,
    OP_BETWEEN,
    OP_CONTAINS_ALL,
    OP_DISJOINT,
    OP_EQ,
    OP_EXISTS,
    OP_IN,
    OP_INTERSECTS,
    OP_MISSING,
    OP_NE,
    OP_NOT_IN,
    OP_TIME,
    PICKER_LISTED,
    PICKER_LISTED_THEN_CONFIGURED,
    USE_GATEWAYS,
    USE_SETTINGS_ROUTE,
    Condition,
    CurrencyChoice,
    DefaultRoute,
    Fallback,
    Leaf,
    Picker,
    RouteEntry,
    Rule,
    SurchargeSpec,
    action_markup,
    currency_choice_code,
    money_spec_minor_units,
    new_route_entry,
    parse_currency_choice,
    parse_u32,
)
from egypay.routing.rules_json import (
    as_object,
    decode_action,
    decode_currency_choice,
    decode_default_route,
    decode_route_entries,
    default_route_json_value,
    entries_json_value,
    enum_of,
    surcharge_json_value,
)

Json: TypeAlias = Any
T = TypeVar("T")

HALF_UP = Rounding.HALF_UP


@dataclass
class Limit:
    """A minimum and/or maximum in one currency (minor units as decimal strings)."""

    min_minor: str | None = None
    max_minor: str | None = None


@dataclass
class GatewayFact:
    """What evaluation knows about one gateway of the owner."""

    driver: str = ""
    """The driver behind the config name."""
    configured: bool = False
    """The owner has every required credential."""
    enabled: bool = True
    """Option enabled (default true)."""
    circuit_open: bool = False
    """The circuit breaker is open."""
    methods: list[str] = field(default_factory=list)
    """The method kinds it offers (the driver's, narrowed by option methods); empty = unknown."""
    currencies: list[str] | None = None
    """The presentment currencies it takes (the fact sheet narrowed by option currencies); None = any."""
    method_currencies: dict[str, list[str]] = field(default_factory=dict)
    """Methods available only in some currencies."""
    limits: dict[str, Limit] = field(default_factory=dict)
    """Per-currency limits ({"USD": {"min_minor": "50"}})."""
    granularity: dict[str, str] = field(default_factory=dict)
    """The per-currency step ({"KWD": "10"})."""
    default_currency: str | None = None
    """The currency it settles in by default, when it has one."""
    label: str | None = None
    """The display name."""


def new_gateway_fact(driver: str = "") -> GatewayFact:
    """A fact with its defaults (enabled, the rest empty)."""
    return GatewayFact(driver=driver)


def gateway_fact_takes(f: GatewayFact, currency: str) -> bool:
    """Whether the gateway takes currency."""
    if f.currencies is None:
        return True
    return any(ascii_equal_fold(c, currency) for c in f.currencies)


def gateway_fact_step(f: GatewayFact, currency: str) -> int:
    """The step amounts in currency must be a multiple of."""
    if currency in f.granularity:
        step = parse_int64(f.granularity[currency])
        if step is not None and step > 0:
            return step
    return 1


def new_limit(min: int | None, max: int | None) -> Limit:
    """A limit (None: no bound)."""
    return Limit(min_minor=None if min is None else str(min), max_minor=None if max is None else str(max))


def _parse_opt_int(text: str | None) -> int | None:
    return None if text is None else parse_int64(text)


def limit_min(limit: Limit) -> int | None:
    """The minimum, when set and well-formed."""
    return _parse_opt_int(limit.min_minor)


def limit_max(limit: Limit) -> int | None:
    """The maximum, when set and well-formed."""
    return _parse_opt_int(limit.max_minor)


def limit_stricter(limit: Limit, other: Limit) -> Limit:
    """The stricter of two limits."""

    def pick(a: int | None, b: int | None, larger: bool) -> int | None:
        if a is not None and b is not None:
            return a if (a > b) == larger else b
        return a if a is not None else b

    return new_limit(
        pick(limit_min(limit), limit_min(other), True), pick(limit_max(limit), limit_max(other), False)
    )


@dataclass
class FxFacts:
    """The FX inputs of an evaluation."""

    rounding: Rounding = HALF_UP
    markup_bps: int = 0
    """The configured markup in basis points (a rule's wins)."""


@dataclass
class GatewayFacts:
    """Everything evaluation needs to know at the moment it runs: the owner's gateways, the rates (for
    a stored intent: its locked quotes), FX settings, the settings route and the country -> currency
    table."""

    gateways: dict[str, GatewayFact] = field(default_factory=dict)
    """By config name."""
    rates: list[Rate] = field(default_factory=list)
    fx: FxFacts = field(default_factory=FxFacts)
    settings_route: list[str] = field(default_factory=list)
    """The 0.2 route (egypay.route setting, EGYPAY_ROUTE, else the default gateway)."""
    country_currency: dict[str, str] = field(default_factory=dict)
    """Country -> currency (empty: the built-in table)."""


def new_gateway_facts() -> GatewayFacts:
    """No gateways, no rates."""
    return GatewayFacts()


def fx_facts_json(f: FxFacts) -> dict[str, str]:
    """The JSON form of FX facts (markup_bps as a string)."""
    return {"rounding": str(f.rounding or HALF_UP), "markup_bps": str(f.markup_bps)}


_builtin: dict[str, str] | None = None


def _builtin_country_currency() -> dict[str, str]:
    global _builtin
    if _builtin is None:
        path = Path(__file__).resolve().parent.parent / "data" / "country-currency.json"
        table: dict[str, str] = json.loads(path.read_text(encoding="utf-8"))
        _builtin = dict(table)
    return _builtin


def gateway_facts_local_currency(f: GatewayFacts, country: str) -> str | None:
    """The currency of country."""
    if country in f.country_currency:
        return f.country_currency[country]
    return _builtin_country_currency().get(country)


# ---- reading facts ----------------------------------------------------------------------------


def _decode_strings(v: Any, what: str) -> list[str] | None:
    if v is None:
        return None
    if not isinstance(v, list) or any(not isinstance(s, str) for s in v):
        raise ValueError(f"{what} must be an array of strings")
    return list(v)


def _decode_string(v: Any, what: str) -> str | None:
    if v is None:
        return None
    if not isinstance(v, str):
        raise ValueError(f"{what} must be a string")
    return v


def _decode_bool(v: Any, what: str, default: bool) -> bool:
    if v is None:
        return default
    if not isinstance(v, bool):
        raise ValueError(f"{what} must be a boolean")
    return v


def _decode_map(v: Any, what: str, item: Callable[[Any, str], T]) -> dict[str, T]:
    out: dict[str, T] = {}
    if v is None:
        return out
    if not is_object(v):
        raise ValueError(f"{what} must be an object")
    for k, x in v.items():
        out[k] = item(x, f"{what}.{k}")
    return out


def _decode_limit(x: Any, w: str) -> Limit:
    if x is None:
        return new_limit(None, None)
    if not is_object(x):
        raise ValueError(f"{w} must be an object")
    return Limit(
        min_minor=_decode_string(x.get("min_minor"), f"{w}.min_minor"),
        max_minor=_decode_string(x.get("max_minor"), f"{w}.max_minor"),
    )


def gateway_fact_from_value(value: Any) -> GatewayFact:
    """Reads a gateway fact (enabled defaults to true, the rest to empty)."""
    f = new_gateway_fact()
    if value is None:
        return f
    if not is_object(value):
        raise ValueError("a gateway fact must be an object")
    o: dict[str, Any] = value
    f.driver = _decode_string(o.get("driver"), "driver") or ""
    f.configured = _decode_bool(o.get("configured"), "configured", False)
    f.enabled = _decode_bool(o.get("enabled"), "enabled", True)
    f.circuit_open = _decode_bool(o.get("circuit_open"), "circuit_open", False)
    f.methods = _decode_strings(o.get("methods"), "methods") or []
    f.currencies = _decode_strings(o.get("currencies"), "currencies")
    f.method_currencies = _decode_map(
        o.get("method_currencies"), "method_currencies", lambda x, w: _decode_strings(x, w) or []
    )
    f.limits = _decode_map(o.get("limits"), "limits", _decode_limit)
    f.granularity = _decode_map(o.get("granularity"), "granularity", lambda x, w: _decode_string(x, w) or "")
    f.default_currency = _decode_string(o.get("default_currency"), "default_currency")
    f.label = _decode_string(o.get("label"), "label")
    return f


def rate_from_value(value: Any) -> Rate:
    """Reads a rate ({"from", "to", "rate", "per", "on", "provider"})."""
    if not is_object(value):
        raise ValueError("a rate must be an object")
    o: dict[str, Any] = value

    def currency(key: str) -> str:
        return parse_currency(_decode_string(o.get(key), key) or "")

    return Rate(
        from_=currency("from"),
        to=currency("to"),
        rate=_decode_string(o.get("rate"), "rate") or "",
        per=_decode_string(o.get("per"), "per") or "",
        on=_decode_string(o.get("on"), "on"),
        provider=_decode_string(o.get("provider"), "provider") or "",
    )


def _number_source(v: Any) -> str:
    if isinstance(v, JsonNumber):
        return v.text
    if isinstance(v, float):
        return js_number_string(v)
    return str(v)


def fx_facts_from_value(value: Any) -> FxFacts:
    """Reads FX facts: rounding (default half_up) and markup_bps (a string or a number)."""
    out = FxFacts(rounding=HALF_UP, markup_bps=0)
    if value is None:
        return out
    if not is_object(value):
        raise ValueError("fx must be an object")
    o: dict[str, Any] = value
    rounding = o.get("rounding")
    if rounding is not None:
        if not isinstance(rounding, str) or not is_rounding(rounding):
            raise ValueError(f"unknown rounding mode `{rounding}`")
        out.rounding = Rounding(rounding)
    markup = o.get("markup_bps")
    if isinstance(markup, str):
        n = parse_u32(markup)
        if n is None:
            raise ValueError(f"markup_bps: `{markup}` is not a u32")
        out.markup_bps = n
    elif isinstance(markup, JsonNumber | int | float) and not isinstance(markup, bool):
        m = parse_uint(_number_source(markup), 32)
        if m is None:
            raise ValueError("markup_bps: not a u32")
        out.markup_bps = m
    elif markup is not None:
        raise ValueError("markup_bps: expected an integer string")
    return out


def gateway_facts_from_value(value: Any) -> GatewayFacts:
    """Reads gateway facts (absent fields are empty)."""
    f = new_gateway_facts()
    if value is None:
        return f
    if not is_object(value):
        raise ValueError("facts must be an object")
    o: dict[str, Any] = value
    f.gateways = _decode_map(o.get("gateways"), "gateways", lambda x, _w: gateway_fact_from_value(x))
    rates = o.get("rates")
    if rates is not None:
        if not isinstance(rates, list):
            raise ValueError("rates must be an array")
        f.rates = [rate_from_value(r) for r in rates]
    if "fx" in o:
        f.fx = fx_facts_from_value(o["fx"])
    f.settings_route = _decode_strings(o.get("settings_route"), "settings_route") or []
    f.country_currency = _decode_map(
        o.get("country_currency"), "country_currency", lambda x, w: _decode_string(x, w) or ""
    )
    return f


# ---- plans and decisions ----------------------------------------------------------------------

Role: TypeAlias = Literal["route", "picker_only"]
"""Route or picker_only."""

ROLE_ROUTE: Role = "route"
"""Tried by a routed checkout, in order."""
ROLE_PICKER_ONLY: Role = "picker_only"
"""Offered by the picker only (picker listed_then_configured)."""


@dataclass
class RouteRule:
    """The route of a matched route rule."""

    id: str
    gateways: list[RouteEntry]
    currency: CurrencyChoice | None
    """Its default currency."""
    fallback: Fallback
    """What happens when every entry is unavailable."""
    picker: Picker


@dataclass
class RouteSource:
    """Where the route of a plan comes from: a matched route rule (rule set) or the rule set's
    default."""

    rule: RouteRule | None = None
    """The matched route rule; None: no route rule matched."""


def route_source_json(s: RouteSource) -> dict[str, Any]:
    """The tagged JSON form: {"type": "rule", ...} or {"type": "default"}."""
    if s.rule is None:
        return {"type": "default"}
    out: dict[str, Any] = {
        "type": "rule",
        "id": s.rule.id,
        "gateways": entries_json_value(s.rule.gateways),
        "fallback": s.rule.fallback,
        "picker": s.rule.picker,
    }
    if s.rule.currency is not None:
        out["currency"] = s.rule.currency
    return out


def route_source_from_value(value: Any) -> RouteSource:
    """Reads the tagged form."""
    o = as_object(value, "route")
    kind = o.str("type")
    if kind == "default":
        return RouteSource(rule=None)
    if kind != "rule":
        raise ValueError(f"route: unknown variant `{kind}`")
    id = o.str("id")
    gateways = decode_route_entries(o.m.get("gateways"))
    currency = decode_currency_choice(o, "currency")
    fallback = enum_of(o, "fallback", [FALLBACK_NONE, FALLBACK_DEFAULT])
    picker = enum_of(o, "picker", [PICKER_LISTED, PICKER_LISTED_THEN_CONFIGURED])
    return RouteSource(
        rule=RouteRule(id=id, gateways=gateways, currency=currency, fallback=fallback, picker=picker)
    )


@dataclass
class TraceCondition:
    """One condition's outcome, for the trace (the actual value is omitted for customer.id and
    metadata.*)."""

    attr: str
    op: str
    actual: Json
    """The value it had (normalised), when not redacted (None: none)."""
    result: bool


@dataclass
class TraceStep:
    """One rule's outcome, for the trace."""

    rule: str
    """The rule id."""
    kind: str
    """route / constrain."""
    matched: bool
    skipped: str | None = None
    """Why it wasn't evaluated (disabled, earlier_route_matched), in verbose traces."""
    conditions: list[TraceCondition] = field(default_factory=list)
    """The leaf conditions."""


@dataclass
class ForcedCurrency:
    """A currency forced by a constraint, with its id (JSON: [choice, rule])."""

    choice: CurrencyChoice
    rule: str


@dataclass
class Plan:
    """Steps 1-3 of the evaluation: what is stored on an intent. Optional sets are None when absent
    (an empty set is present and empty)."""

    rules_hash: str
    """The SHA-256 of the canonical merged rule set."""
    legacy: bool
    """No rules and the settings route; routing behaves exactly as in 0.2."""
    route: RouteSource
    """The matched route rule, or the default."""
    default: DefaultRoute
    """The default route (for fallback default and when no rule matched)."""
    constraints: list[str]
    """The matched constraint ids, in evaluation order."""
    deny: dict[str, str]
    """The gateways denied, with the first constraint that denied them."""
    allow_only: list[str] | None
    """The intersection of allow_only lists (None: no constraint has one)."""
    allow_methods: list[str] | None
    """The intersection of method allow-lists (None: none)."""
    deny_methods: list[str]
    """The union of deny_methods."""
    forced_currency: ForcedCurrency | None
    surcharge: list[SurchargeSpec] | None
    """A surcharge override from the first matching constraint that has one."""
    markup_bps: int | None
    """An FX markup from the matching rules (constraint first, then the route rule)."""
    country_sensitive: bool
    """The route rule says the country decides the price."""
    tags: list[str]
    """The tags of every matched rule."""
    country: CountryResolution
    """The resolved country."""
    context: dict[str, Json]
    """The redacted context."""
    steps: list[TraceStep]
    """The rules' outcomes."""


def _country_json(c: CountryResolution) -> dict[str, Any]:
    return {"value": c.value, "source": c.source, "signals": dict(c.signals), "ip_anonymous": c.ip_anonymous}


def plan_json(p: Plan) -> dict[str, Any]:
    """The plan as stored (JSON value)."""
    return {
        "rules_hash": p.rules_hash,
        "legacy": p.legacy,
        "route": route_source_json(p.route),
        "default": default_route_json_value(p.default),
        "constraints": p.constraints,
        "deny": p.deny,
        "allow_only": p.allow_only,
        "allow_methods": p.allow_methods,
        "deny_methods": p.deny_methods,
        "forced_currency": [p.forced_currency.choice, p.forced_currency.rule] if p.forced_currency else None,
        "surcharge": [surcharge_json_value(s) for s in p.surcharge] if p.surcharge is not None else None,
        "markup_bps": p.markup_bps,
        "country_sensitive": p.country_sensitive,
        "tags": p.tags,
        "country": _country_json(p.country),
        "context": p.context,
        "steps": [trace_step_json(s) for s in p.steps],
    }


def trace_step_json(s: TraceStep) -> dict[str, Any]:
    """A trace step's JSON (skipped and conditions omitted when empty)."""
    out: dict[str, Any] = {"rule": s.rule, "kind": s.kind, "matched": s.matched}
    if s.skipped is not None:
        out["skipped"] = s.skipped
    if len(s.conditions) > 0:
        conditions: list[dict[str, Any]] = []
        for c in s.conditions:
            tc: dict[str, Any] = {"attr": c.attr, "op": c.op, "result": c.result}
            if c.actual is not None:
                tc["actual"] = c.actual
            conditions.append(tc)
        out["conditions"] = conditions
    return out


def plan_from_value(value: Any) -> Plan:
    """Reads a stored plan (surcharge specs are read leniently, as stored)."""
    if not is_object(value):
        raise ValueError("a plan must be an object")
    o: dict[str, Any] = value

    def strings(key: str) -> list[str] | None:
        return _decode_strings(o.get(key), key)

    forced = o.get("forced_currency")
    forced_currency: ForcedCurrency | None = None
    if forced is not None:
        pair = _decode_strings(forced, "forced_currency") or []
        if len(pair) != 2:
            raise ValueError("forced_currency must be [currency, rule]")
        forced_currency = ForcedCurrency(choice=parse_currency_choice(pair[0]), rule=pair[1])
    surcharge = o.get("surcharge")
    markup = o.get("markup_bps")
    markup_bps: int | None = None
    if markup is not None:
        n = parse_uint(_number_source(markup), 32)
        if n is None:
            raise ValueError("markup_bps must be a u32")
        markup_bps = n
    route = o.get("route")
    default = o.get("default")
    context = o.get("context")
    steps = o.get("steps")
    return Plan(
        rules_hash=_decode_string(o.get("rules_hash"), "rules_hash") or "",
        legacy=_decode_bool(o.get("legacy"), "legacy", False),
        route=RouteSource(rule=None) if route is None else route_source_from_value(route),
        default=DefaultRoute(use="", gateways=[], picker=None)
        if default is None
        else decode_default_route(default),
        constraints=strings("constraints") or [],
        deny=_decode_map(o.get("deny"), "deny", lambda x, w: _decode_string(x, w) or ""),
        allow_only=strings("allow_only"),
        allow_methods=strings("allow_methods"),
        deny_methods=strings("deny_methods") or [],
        forced_currency=forced_currency,
        surcharge=None if surcharge is None else decode_action({"surcharge": surcharge}).surcharge,
        markup_bps=markup_bps,
        country_sensitive=_decode_bool(o.get("country_sensitive"), "country_sensitive", False),
        tags=strings("tags") or [],
        country=_country_resolution_from_value(o.get("country")),
        context=_object_or_empty(context),
        steps=[_trace_step_from_value(s) for s in steps] if isinstance(steps, list) else [],
    )


def _object_or_empty(value: Any) -> dict[str, Json]:
    return dict(value) if isinstance(value, dict) else {}


def _country_resolution_from_value(value: Any) -> CountryResolution:
    out = CountryResolution(value=None, source=None, signals={}, ip_anonymous=False)
    if not is_object(value):
        return out
    o: dict[str, Any] = value
    out.value = _decode_string(o.get("value"), "country.value")
    source = _decode_string(o.get("source"), "country.source")
    out.source = None if source is None else parse_country_source(source)
    out.signals = _decode_map(o.get("signals"), "country.signals", _decode_string)
    out.ip_anonymous = _decode_bool(o.get("ip_anonymous"), "country.ip_anonymous", False)
    return out


def _trace_step_from_value(value: Any) -> TraceStep:
    if not is_object(value):
        raise ValueError("a trace step must be an object")
    o: dict[str, Any] = value
    conditions = o.get("conditions")
    out_conditions: list[TraceCondition] = []
    if isinstance(conditions, list):
        for c in conditions:
            m: dict[str, Any] = c if is_object(c) else {}
            out_conditions.append(
                TraceCondition(
                    attr=_decode_string(m.get("attr"), "attr") or "",
                    op=_decode_string(m.get("op"), "op") or "",
                    actual=m.get("actual"),
                    result=_decode_bool(m.get("result"), "result", False),
                )
            )
    return TraceStep(
        rule=_decode_string(o.get("rule"), "rule") or "",
        kind=_decode_string(o.get("kind"), "kind") or "",
        matched=_decode_bool(o.get("matched"), "matched", False),
        skipped=_decode_string(o.get("skipped"), "skipped"),
        conditions=out_conditions,
    )


def plan_fixed_currencies(p: Plan) -> list[str]:
    """Every presentment currency the plan names explicitly (not base, not local), sorted."""
    out: list[str] = []

    def add(c: CurrencyChoice | None) -> None:
        if c is None:
            return
        code = currency_choice_code(c)
        if code is not None:
            out.append(code)

    if p.forced_currency is not None:
        add(p.forced_currency.choice)
    if p.route.rule is not None:
        add(p.route.rule.currency)
        for entry in p.route.rule.gateways:
            add(entry.currency)
            if entry.currency_fallback is not None:
                out.append(ascii_upper(entry.currency_fallback))
    for entry in p.default.gateways:
        add(entry.currency)
    return sorted_set(out)


@dataclass
class Candidate:
    """A gateway of a decision."""

    gateway: str
    role: Role
    """route or picker_only."""
    methods: list[str]
    """The method kinds offered through it (empty: the gateway's own, unknown here)."""
    currency: str
    """The presentment currency."""
    amount: Money | None = None
    """The presentment amount (before any surcharge), when computed."""
    rate: Rate | None = None
    """The rate used, when converted."""
    quote: str | None = None
    """The locked quote's reference, for a stored intent."""
    label: str | None = None
    """The route entry's label."""
    available: bool = False
    """Whether it can be used."""
    reason: str | None = None
    """Why not (closed vocabulary: denied_by:<rule>, not_in_allow_only, not_configured, disabled,
    circuit_open, currency_unsupported:<CUR>, method_unavailable, below_minimum, above_maximum,
    rate_not_found, amount_too_small)."""


@dataclass
class Decision:
    """The routing decision: candidates in order, what was dropped and why, and the trace."""

    rules_hash: str
    route_rule: str | None
    """The matched route rule (None: the default route)."""
    constraints: list[str]
    """The matched constraints."""
    candidates: list[Candidate]
    """The usable gateways, route role first."""
    dropped: list[Candidate]
    """The gateways that were considered and dropped."""
    fallback_used: bool
    """The route's fallback default was used."""
    error: str | None
    """no_gateway when no route candidate is usable."""
    country_sensitive: bool
    """The route rule says the country decides the price."""
    tags: list[str]
    """The tags of the matched rules."""
    country: CountryResolution
    context: dict[str, Json]
    """The redacted context."""
    steps: list[TraceStep]
    legacy: bool
    """No rules; routing behaves exactly as in 0.2."""


def decision_route(d: Decision) -> list[Candidate]:
    """The candidates a routed checkout tries, in order."""
    return [c for c in d.candidates if c.role == ROLE_ROUTE]


def decision_candidate(d: Decision, gateway_name: str) -> Candidate | None:
    """The candidate for gateway."""
    for c in d.candidates:
        if c.gateway == gateway_name:
            return c
    return None


def decision_trace(d: Decision) -> dict[str, Any]:
    """The trace as JSON (the section 5.7 shape)."""
    return {
        "rules_hash": d.rules_hash,
        "context": d.context,
        "country_resolution": _country_json(d.country),
        "steps": [trace_step_json(s) for s in d.steps],
        "route": {"rule": d.route_rule, "fallback_used": d.fallback_used},
        "candidates": d.candidates,
        "dropped": d.dropped,
        "error": d.error,
    }


@dataclass
class EvaluateOptions:
    """The options of an evaluation."""

    verbose: bool = False
    """Records rules that weren't evaluated (disabled, after the first route match)."""


def _intersect(existing: list[str] | None, items: list[str]) -> list[str]:
    if existing is None:
        return items
    return [item for item in existing if item in items]


def _lower_all(items: Sequence[str]) -> list[str]:
    return [ascii_lower(item) for item in items]


def plan_for(
    rules: MergedRules, context: RoutingContext, now: datetime, options: EvaluateOptions | None = None
) -> Plan:
    """Runs steps 1-3: match the rules against the context."""
    verbose = options is not None and options.verbose
    country = context_resolve_country(context)
    plan = Plan(
        rules_hash=merged_rules_hash(rules),
        legacy=merged_rules_is_legacy(rules),
        route=RouteSource(rule=None),
        default=rules.default,
        constraints=[],
        deny={},
        allow_only=None,
        allow_methods=None,
        deny_methods=[],
        forced_currency=None,
        surcharge=None,
        markup_bps=None,
        country_sensitive=False,
        tags=[],
        country=country,
        context=context_redacted(context),
        steps=[],
    )
    constraint_markup: int | None = None
    route_markup: int | None = None
    routed = False

    def skip(rule: Rule, kind: str, why: str) -> None:
        if verbose:
            plan.steps.append(TraceStep(rule=rule.id, kind=kind, matched=False, skipped=why, conditions=[]))

    for merged in rules.rules:
        rule = merged.rule
        if not rule.enabled:
            skip(rule, rule.kind, "disabled")
            continue
        if rule.kind == KIND_ROUTE and routed:
            skip(rule, "route", "earlier_route_matched")
            continue
        conditions: list[TraceCondition] = []
        matched = rule.when is None or _matches(rule.when, context, country, now, conditions)
        plan.steps.append(
            TraceStep(rule=rule.id, kind=rule.kind, matched=matched, skipped=None, conditions=conditions)
        )
        if not matched:
            continue
        then = rule.then
        plan.tags.extend(then.tags)
        if rule.kind == KIND_CONSTRAIN:
            plan.constraints.append(rule.id)
            for g in then.deny:
                if g not in plan.deny:
                    plan.deny[g] = rule.id
            if len(then.allow_only) > 0:
                plan.allow_only = _intersect(plan.allow_only, sorted_set(then.allow_only))
            if then.methods is not None:
                plan.allow_methods = _intersect(plan.allow_methods, sorted_set(_lower_all(then.methods)))
            plan.deny_methods = sorted_set([*plan.deny_methods, *_lower_all(then.deny_methods)])
            if plan.forced_currency is None and then.currency is not None:
                plan.forced_currency = ForcedCurrency(choice=then.currency, rule=rule.id)
            if plan.surcharge is None and then.surcharge is not None:
                plan.surcharge = list(then.surcharge)
            if constraint_markup is None:
                constraint_markup = action_markup(then)
        elif rule.kind == KIND_ROUTE:
            routed = True
            plan.route = RouteSource(
                rule=RouteRule(
                    id=rule.id,
                    gateways=list(then.gateways),
                    currency=then.currency,
                    fallback=then.fallback if then.fallback is not None else FALLBACK_NONE,
                    picker=then.picker if then.picker is not None else PICKER_LISTED,
                )
            )
            plan.country_sensitive = then.country_sensitive
            route_markup = action_markup(then)
    plan.markup_bps = constraint_markup if constraint_markup is not None else route_markup
    return plan


def refilter(plan: Plan, context: RoutingContext, facts: GatewayFacts) -> Decision:
    """Runs steps 4-6: filter the plan's candidates with the facts of the moment."""
    decision = Decision(
        rules_hash=plan.rules_hash,
        route_rule=None,
        constraints=list(plan.constraints),
        candidates=[],
        dropped=[],
        fallback_used=False,
        error=None,
        country_sensitive=plan.country_sensitive,
        tags=list(plan.tags),
        country=plan.country,
        context=plan.context,
        steps=list(plan.steps),
        legacy=plan.legacy,
    )
    entries: list[RouteEntry]
    route_currency: CurrencyChoice | None = None
    fallback: Fallback = FALLBACK_NONE
    picker: Picker
    r = plan.route.rule
    if r is not None:
        decision.route_rule = r.id
        entries = r.gateways
        route_currency = r.currency
        fallback = r.fallback
        picker = r.picker
    else:
        entries, picker = _default_entries(plan, facts)
    f = _Filter(plan, context, facts)
    f.run(entries, route_currency, picker, decision)
    if not _has_route(decision.candidates) and fallback == FALLBACK_DEFAULT:
        decision.fallback_used = True
        fallback_decision = replace(decision, candidates=[], dropped=list(decision.dropped))
        def_entries, def_picker = _default_entries(plan, facts)
        f.run(def_entries, None, def_picker, fallback_decision)
        decision.candidates = fallback_decision.candidates
        decision.dropped = fallback_decision.dropped
    if not _has_route(decision.candidates):
        decision.error = "no_gateway"
    return decision


def _has_route(candidates: Sequence[Candidate]) -> bool:
    return any(c.role == ROLE_ROUTE for c in candidates)


def evaluate(
    rules: MergedRules,
    context: RoutingContext,
    facts: GatewayFacts,
    now: datetime,
    options: EvaluateOptions | None = None,
) -> Decision:
    """Runs steps 1-6 in one go."""
    return refilter(plan_for(rules, context, now, options), context, facts)


def _default_entries(plan: Plan, facts: GatewayFacts) -> tuple[list[RouteEntry], Picker]:
    default = plan.default
    picker: Picker = default.picker if default.picker is not None else PICKER_LISTED_THEN_CONFIGURED
    if default.use == USE_SETTINGS_ROUTE:
        return [new_route_entry(g) for g in facts.settings_route], picker
    if default.use == USE_GATEWAYS:
        return default.gateways, picker
    return [], picker


class _Filter:
    def __init__(self, plan: Plan, context: RoutingContext, facts: GatewayFacts) -> None:
        self._plan = plan
        self._context = context
        self._facts = facts
        self._rates = RateTable(*facts.rates)

    def run(
        self,
        entries: Sequence[RouteEntry],
        route_currency: CurrencyChoice | None,
        picker: Picker,
        decision: Decision,
    ) -> None:
        seen: set[str] = set()
        items: list[tuple[RouteEntry, Role, CurrencyChoice | None]] = []
        for entry in entries:
            if entry.gateway not in seen:
                seen.add(entry.gateway)
                items.append(
                    (entry, ROLE_ROUTE, entry.currency if entry.currency is not None else route_currency)
                )
        if picker == PICKER_LISTED_THEN_CONFIGURED:
            names = list(self._facts.gateways.keys())
            sort_strings(names)
            for name in names:
                if name not in seen:
                    seen.add(name)
                    items.append((new_route_entry(name), ROLE_PICKER_ONLY, None))
        for entry, role, currency in items:
            candidate = self.candidate(entry, role, currency)
            if candidate.available:
                decision.candidates.append(candidate)
            else:
                decision.dropped.append(candidate)

    def candidate(self, entry: RouteEntry, role: Role, entry_currency: CurrencyChoice | None) -> Candidate:
        base = self._context.amount
        plan = self._plan
        candidate = Candidate(
            gateway=entry.gateway,
            role=role,
            methods=[],
            currency=base.currency,
            amount=None,
            rate=None,
            quote=None,
            label=entry.label,
            available=False,
            reason=None,
        )

        def drop(reason: str) -> Candidate:
            candidate.reason = reason
            return candidate

        if entry.gateway in plan.deny:
            return drop("denied_by:" + plan.deny[entry.gateway])
        if plan.allow_only is not None and not contains(plan.allow_only, entry.gateway):
            return drop("not_in_allow_only")
        fact = self._facts.gateways.get(entry.gateway)
        if fact is None or not fact.configured:
            return drop("not_configured")
        if candidate.label is None:
            candidate.label = fact.label
        if not fact.enabled:
            return drop("disabled")
        if fact.circuit_open:
            return drop("circuit_open")
        # The presentment currency: a constraint forces, else the entry, else the route, else base.
        choice: CurrencyChoice = CURRENCY_BASE
        if plan.forced_currency is not None:
            choice = plan.forced_currency.choice
        elif entry_currency is not None:
            choice = entry_currency
        currency: str
        if choice == CURRENCY_BASE:
            currency = base.currency
        elif choice == CURRENCY_LOCAL:
            local: str | None = None
            if plan.country.value is not None:
                local = gateway_facts_local_currency(self._facts, plan.country.value)
            if local is not None and gateway_fact_takes(fact, local):
                currency = local
            elif entry.currency_fallback is not None:
                currency = ascii_upper(entry.currency_fallback)
            elif local is not None:
                currency = local
            else:
                currency = base.currency
        else:
            currency = choice
        candidate.currency = currency
        if not gateway_fact_takes(fact, currency):
            return drop("currency_unsupported:" + currency)
        # Methods: the entry's (else the gateway's) ∩ allow-lists − denials, in this currency, ∩ the
        # requested ones. A gateway with no known methods and no listed ones offers its own.
        offered = _lower_all(fact.methods)
        requested: list[str] = []
        for raw in self._context.methods:
            m = ascii_lower(trim_space(raw))
            if m != "":
                requested.append(m)
        unknown = len(offered) == 0 and entry.methods is None
        methods: list[str]
        if unknown:
            methods = list(requested)
        elif entry.methods is not None:
            methods = [m for m in _lower_all(entry.methods) if len(offered) == 0 or m in offered]
        else:
            methods = list(offered)
        if plan.allow_methods is not None:
            allow = plan.allow_methods
            methods = [m for m in methods if m in allow]
        methods = [m for m in methods if m not in plan.deny_methods]
        methods = [
            m
            for m in methods
            if m not in fact.method_currencies
            or any(ascii_equal_fold(c, currency) for c in fact.method_currencies[m])
        ]
        if len(requested) > 0:
            methods = [m for m in methods if m in requested]
        if len(methods) == 0 and not (unknown and len(requested) == 0):
            return drop("method_unavailable")
        candidate.methods = methods
        # The amount, converted once with the gateway's step.
        try:
            to = parse_currency(currency)
        except EgypayError:
            return drop("currency_unsupported:" + currency)
        rate = self._rates.find(base.currency, to)
        if rate is None:
            return drop("rate_not_found")
        markup = 0
        if to != base.currency:
            markup = plan.markup_bps if plan.markup_bps is not None else self._facts.fx.markup_bps
        rounding = self._facts.fx.rounding or HALF_UP
        try:
            amount = convert(base, rate, rounding, markup, gateway_fact_step(fact, currency))
        except FxError as error:
            return drop(str(error.code))
        if to != base.currency:
            candidate.rate = rate
        candidate.amount = amount
        limit = fact.limits.get(currency)
        if limit is not None:
            low = limit_min(limit)
            if low is not None and amount.minor < low:
                return drop("below_minimum")
            high = limit_max(limit)
            if high is not None and amount.minor > high:
                return drop("above_maximum")
        candidate.available = True
        return candidate


def _matches(
    condition: Condition,
    context: RoutingContext,
    country: CountryResolution,
    now: datetime,
    trace: list[TraceCondition],
) -> bool:
    """Evaluates a condition tree, recording leaf outcomes."""
    if condition.kind == COND_ALL:
        return all(_matches(child, context, country, now, trace) for child in condition.children)
    if condition.kind == COND_ANY:
        return any(_matches(child, context, country, now, trace) for child in condition.children)
    if condition.kind == COND_NOT:
        if len(condition.children) == 0:
            return True
        return not _matches(condition.children[0], context, country, now, trace)
    leaf = condition.leaf
    if leaf is None:
        return False
    actual = context_value(context, leaf.attr, country) if leaf.attr != "now" else None
    result = _leaf_matches(leaf, actual, now)
    tc = TraceCondition(attr=leaf.attr, op=leaf.op, actual=None, result=result)
    if is_redacted_attribute(leaf.attr):
        pass  # never recorded
    elif leaf.attr == "now":
        tc.actual = _format_rfc3339_nano(now)
    elif actual is not None:
        tc.actual = _attr_json(actual)
    trace.append(tc)
    return result


def _format_rfc3339_nano(now: datetime) -> str:
    """A UTC instant as Go's RFC3339Nano (trailing zeros of the fraction trimmed), to the
    millisecond."""
    at = now.astimezone(UTC) if now.tzinfo is not None else now.replace(tzinfo=UTC)
    digits = f"{at.microsecond // 1000:03d}".rstrip("0")
    return at.strftime("%Y-%m-%dT%H:%M:%S") + ("." + digits if digits else "") + "Z"


def _attr_json(v: AttrValue) -> Json:
    if v.kind == "bool":
        return v.flag
    if v.kind == "set":
        return list(v.set)
    if v.kind == "money":
        assert v.money is not None
        return {"minor": str(v.money.minor), "currency": v.money.currency}
    return v.text


def _operand(attribute: str, value: str) -> str:
    """Normalises a rule operand the way the attribute is normalised."""
    if is_country_attribute(attribute) or attribute == "currency":
        return ascii_upper(trim_space(value))
    if is_lowercase_attribute(attribute):
        return ascii_lower(trim_space(value))
    return value


def _disjoint(a: Sequence[str], b: Sequence[str]) -> bool:
    return not any(item in b for item in a)


def _leaf_matches(leaf: Leaf, actual: AttrValue | None, now: datetime) -> bool:
    """Evaluates one leaf. A missing attribute makes every operator false except missing (and any)."""
    op = leaf.op
    if op == OP_ANY:
        return True
    if op == OP_MISSING:
        return leaf.attr != "now" and actual is None
    if op == OP_TIME:
        return _time_matches(leaf, now)
    if actual is None:
        return False
    values = sorted_set(_operand(leaf.attr, v) for v in (leaf.values or []))
    if op == OP_EXISTS:
        return True
    if op in (OP_EQ, OP_NE) and actual.kind == "text":
        equal = isinstance(leaf.value, str) and _operand(leaf.attr, leaf.value) == actual.text
        return (op == OP_EQ) == equal
    if op in (OP_EQ, OP_NE) and actual.kind == "bool":
        equal = isinstance(leaf.value, bool) and leaf.value == actual.flag
        return (op == OP_EQ) == equal
    if op == OP_IN and actual.kind == "text":
        return actual.text in values
    if op == OP_NOT_IN and actual.kind == "text":
        return actual.text not in values
    if op in (OP_IN, OP_INTERSECTS) and actual.kind == "set":
        return not _disjoint(actual.set, values)
    if op in (OP_NOT_IN, OP_DISJOINT) and actual.kind == "set":
        return _disjoint(actual.set, values)
    if op == OP_CONTAINS_ALL and actual.kind == "set":
        return all(v in actual.set for v in values)
    if op == OP_BETWEEN and actual.kind == "money" and actual.money is not None:
        return _between(leaf, actual.money)
    return False


def _between(leaf: Leaf, amount: Money) -> bool:
    code = amount.currency
    for spec, is_min in ((leaf.min, True), (leaf.max, False)):
        if spec is None:
            continue
        if not ascii_equal_fold(trim_space(spec.currency), code):
            return False
        minor = money_spec_minor_units(spec)
        if minor is None:
            return False
        inside = amount.minor >= minor if is_min else amount.minor < minor
        if not inside:
            return False
    return True


def _parse_int32(text: str) -> int | None:
    """Go's strconv.ParseInt(text, 10, 32)."""
    v = parse_int64(text)
    if v is None or v > 2147483647 or v < -2147483648:
        return None
    return v


def _parse_hhmm(text: str) -> int | None:
    colon = text.find(":")
    if colon < 0:
        return None
    hours = _parse_int32(text[:colon])
    minutes = _parse_int32(text[colon + 1 :])
    if hours is None or minutes is None:
        return None
    if hours < 0 or hours > 24 or minutes < 0 or minutes >= 60 or hours * 60 + minutes > 24 * 60:
        return None
    return hours * 60 + minutes


WEEKDAY_NAMES: tuple[str, ...] = ("sun", "mon", "tue", "wed", "thu", "fri", "sat")
"""The day names, Sunday first."""

_zones: dict[str, ZoneInfo | None] = {}
_canonical_zones: dict[str, str] | None = None
_ZONE_NAME = re.compile(r"[A-Za-z][A-Za-z0-9_+\-/]*", re.ASCII)


def _zone_names() -> dict[str, str]:
    global _canonical_zones
    if _canonical_zones is None:
        _canonical_zones = {name.lower(): name for name in available_timezones()}
    return _canonical_zones


def _load_zone(name: str) -> ZoneInfo | None:
    """An IANA zone by name, matched case-insensitively like Intl (the empty name and "Local",
    which Go would accept, are not zones; offsets are not zone names either)."""
    if name == "" or name == "Local" or not _ZONE_NAME.fullmatch(name):
        return None
    if name not in _zones:
        zone: ZoneInfo | None
        try:
            zone = ZoneInfo(_zone_names().get(name.lower(), name))
        except (ValueError, OSError, LookupError):
            zone = None
        _zones[name] = zone
    return _zones[name]


def is_time_zone(tz: str) -> bool:
    """Whether tz is a known IANA zone."""
    return _load_zone(tz) is not None


def _time_matches(leaf: Leaf, now: datetime) -> bool:
    if leaf.tz is None:
        return False
    zone = _load_zone(leaf.tz)
    if zone is None:
        return False
    local = (now if now.tzinfo is not None else now.replace(tzinfo=UTC)).astimezone(zone)
    weekday = (local.weekday() + 1) % 7
    minute = local.hour * 60 + local.minute
    start = 0
    end = 24 * 60
    if leaf.from_ is not None:
        v = _parse_hhmm(leaf.from_)
        if v is None:
            return False
        start = v
    if leaf.to is not None:
        v = _parse_hhmm(leaf.to)
        if v is None:
            return False
        end = v
    today = WEEKDAY_NAMES[weekday]
    yesterday = WEEKDAY_NAMES[(weekday + 6) % 7]

    def day_listed(day: str) -> bool:
        return leaf.days is None or day in leaf.days

    if start <= end:
        return day_listed(today) and start <= minute < end
    # Spans midnight: the window belongs to the day it starts.
    return (day_listed(today) and minute >= start) or (day_listed(yesterday) and minute < end)
