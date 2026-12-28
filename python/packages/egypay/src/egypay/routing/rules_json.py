"""The rule model's JSON. It is decoded by hand from generic values so it is exactly as strict as
the schema: unknown fields, missing required fields, null where a value is required, wrong types
and unknown enum values are all errors. Optional fields accept null as absent.
"""

from __future__ import annotations

import builtins
import re
from collections.abc import Sequence
from typing import Any, TypeVar

from egypay.gateway.errors import err_config
from egypay.gateway.json import JsonNumber, decode_json, is_object, js_number_string, to_value
from egypay.routing.ascii import parse_int64, sort_strings
from egypay.routing.rules import (
    COND_ALL,
    COND_ANY,
    COND_NOT,
    FALLBACK_DEFAULT,
    FALLBACK_NONE,
    KIND_CONSTRAIN,
    KIND_ROUTE,
    OPERATORS,
    PICKER_LISTED,
    PICKER_LISTED_THEN_CONFIGURED,
    USE_GATEWAYS,
    USE_NONE,
    USE_SETTINGS_ROUTE,
    Action,
    Condition,
    CurrencyChoice,
    DefaultRoute,
    Leaf,
    MoneySpec,
    RouteEntry,
    Rule,
    RuleEntry,
    RulePatch,
    RuleSet,
    SurchargeSpec,
    currency_choice_code,
    new_action,
    new_default_route,
    new_leaf,
    new_rule,
    new_surcharge_spec,
    parse_currency_choice,
    rule_set_check_shape,
)

T = TypeVar("T", bound=str)


class RulesDecodeError(Exception):
    """A decode error (the message names the field)."""


def _fail(message: str) -> RulesDecodeError:
    return RulesDecodeError(message)


class JsonFields:
    """A JSON object with the name used in error messages."""

    def __init__(self, m: dict[builtins.str, Any], what: builtins.str) -> None:
        self.m = m
        self.what = what

    def only(self, *allowed: builtins.str) -> None:
        """Rejects keys outside allowed."""
        for key in self.m:
            if key not in allowed:
                raise _fail(f"{self.what}: unknown field `{key}`")

    def has(self, key: builtins.str) -> bool:
        return key in self.m

    def present(self, key: builtins.str) -> Any:
        """The value of an optional field (absent or null: None)."""
        return self.m.get(key)

    def str(self, key: builtins.str) -> builtins.str:
        if not self.has(key):
            raise _fail(f"{self.what}: missing field `{key}`")
        v = self.m[key]
        if not isinstance(v, str):
            raise _fail(f"{self.what}: `{key}` must be a string")
        return v

    def opt_str(self, key: builtins.str) -> builtins.str | None:
        v = self.present(key)
        if v is None:
            return None
        if not isinstance(v, str):
            raise _fail(f"{self.what}: `{key}` must be a string")
        return v

    def bool_or(self, key: builtins.str, default: bool) -> bool:
        if not self.has(key):
            return default
        v = self.m[key]
        if not isinstance(v, bool):
            raise _fail(f"{self.what}: `{key}` must be a boolean")
        return v

    def strs(self, key: builtins.str) -> list[builtins.str]:
        """A defaulted list: absent is empty, null is an error."""
        if not self.has(key):
            return []
        return _string_list(self.m[key], f"{self.what}.{key}")

    def opt_strs(self, key: builtins.str) -> list[builtins.str] | None:
        """An optional list: absent or null is None, otherwise a list."""
        v = self.present(key)
        if v is None:
            return None
        return _string_list(v, f"{self.what}.{key}")


def as_object(value: Any, what: str) -> JsonFields:
    """value as an object, or an error naming what."""
    if not is_object(value):
        raise _fail(f"{what} must be an object")
    return JsonFields(value, what)


def _string_list(v: Any, what: str) -> list[str]:
    if not isinstance(v, list):
        raise _fail(f"{what} must be an array")
    out: list[str] = []
    for item in v:
        if not isinstance(item, str):
            raise _fail(f"{what} must hold strings")
        out.append(item)
    return out


def enum_of(o: JsonFields, key: str, allowed: Sequence[T]) -> T:
    """A required enum field."""
    s = o.str(key)
    for a in allowed:
        if s == a:
            return a
    raise _fail(f"{o.what}: unknown variant `{s}` for `{key}`")


def opt_enum(o: JsonFields, key: str, allowed: Sequence[T]) -> T | None:
    """An optional enum field."""
    if o.present(key) is None:
        return None
    return enum_of(o, key, allowed)


def decode_rule_set(value: Any) -> RuleSet:
    """Parses a rule set from a generic JSON value strictly (without the shape checks)."""
    o = as_object(value, "rule set")
    o.only("version", "rules", "default")
    version = o.str("version")
    if not o.has("rules"):
        raise _fail("rule set: missing field `rules`")
    items = o.m["rules"]
    if not isinstance(items, list):
        raise _fail("rule set: `rules` must be an array")
    rules = [decode_rule_entry(item) for item in items]
    d = o.present("default")
    return RuleSet(version=version, rules=rules, default=None if d is None else decode_default_route(d))


def decode_rule_entry(value: Any) -> RuleEntry:
    """Parses a rule or a patch."""
    is_obj = is_object(value)
    patch = is_obj
    if is_obj:
        for key in value:
            if key not in ("id", "enabled"):
                patch = False
    if patch:
        o = JsonFields(value, "rule patch")
        id = o.str("id")
        if not o.has("enabled"):
            raise _fail("rule patch: missing field `enabled`")
        enabled = o.bool_or("enabled", False)
        return RuleEntry(rule=None, patch=RulePatch(id=id, enabled=enabled))
    return RuleEntry(rule=decode_rule(value), patch=None)


def decode_rule(value: Any) -> Rule:
    """Parses a rule strictly."""
    o = as_object(value, "rule")
    o.only("id", "description", "kind", "priority", "enabled", "locked", "when", "then")
    id = o.str("id")
    o.what = "rule `" + id + "`"
    description = o.opt_str("description")
    kind = enum_of(o, "kind", [KIND_ROUTE, KIND_CONSTRAIN])
    r = new_rule(id, kind)
    r.description = description
    if o.has("priority"):
        try:
            r.priority = _decode_int_string(o.m["priority"])
        except RulesDecodeError as error:
            raise _fail(f"{o.what}: {error}") from None
    r.enabled = o.bool_or("enabled", True)
    r.locked = o.bool_or("locked", False)
    when = o.present("when")
    if when is not None:
        r.when = decode_condition(when)
    if not o.has("then"):
        raise _fail(f"{o.what}: missing field `then`")
    r.then = decode_action(o.m["then"])
    return r


def _number_source(v: Any) -> str:
    if isinstance(v, JsonNumber):
        return v.text
    if isinstance(v, float):
        return js_number_string(v)
    return str(v)


def _is_number(v: Any) -> bool:
    return isinstance(v, JsonNumber | int | float) and not isinstance(v, bool)


def _decode_int_string(v: Any) -> int:
    """An integer written as a decimal string (numbers accepted)."""
    if isinstance(v, str):
        n = parse_int64(v)
        if n is None:
            raise _fail(f"`{v}` is not an integer")
        return n
    if _is_number(v):
        n = parse_int64(_number_source(v))
        if n is None:
            raise _fail("priority must be an integer")
        return n
    raise _fail("priority must be an integer string")


def decode_condition(value: Any) -> Condition:
    """Parses a condition strictly."""
    if not is_object(value):
        raise _fail("a condition must be an object")
    m: dict[str, Any] = value

    def only(key: str) -> bool:
        return len(m) == 1 and key in m

    if only("all") or only("any"):
        is_any = "any" in m
        key = "any" if is_any else "all"
        items = m[key]
        if not isinstance(items, list):
            raise _fail(f"`{key}` must be an array of conditions")
        return Condition(
            kind=COND_ANY if is_any else COND_ALL, children=[decode_condition(c) for c in items], leaf=None
        )
    if only("not"):
        return Condition(kind=COND_NOT, children=[decode_condition(m["not"])], leaf=None)
    return Condition(kind="leaf", children=[], leaf=decode_leaf(m))


def decode_leaf(m: dict[str, Any]) -> Leaf:
    """Parses a leaf condition strictly."""
    o = JsonFields(m, "condition")
    o.only("attr", "op", "value", "values", "min", "max", "days", "from", "to", "tz")
    leaf = new_leaf(o.str("attr"), enum_of(o, "op", OPERATORS))
    value = o.present("value")
    if value is not None:
        leaf.value = value
    leaf.values = o.opt_strs("values")
    leaf.min = _decode_opt_money_spec(o, "min")
    leaf.max = _decode_opt_money_spec(o, "max")
    leaf.days = o.opt_strs("days")
    leaf.from_ = o.opt_str("from")
    leaf.to = o.opt_str("to")
    leaf.tz = o.opt_str("tz")
    return leaf


def _decode_opt_money_spec(o: JsonFields, key: str) -> MoneySpec | None:
    v = o.present(key)
    if v is None:
        return None
    m = as_object(v, f"{o.what}.{key}")
    m.only("minor", "currency")
    return MoneySpec(minor=m.str("minor"), currency=m.str("currency"))


def decode_money_spec(value: Any) -> MoneySpec:
    """Parses an amount strictly ({"minor", "currency"}, both strings)."""
    spec = _decode_opt_money_spec(JsonFields({"amount": value}, "money"), "amount")
    if spec is None:
        raise _fail("money: expected an object")
    return spec


def decode_currency_choice(o: JsonFields, key: str) -> CurrencyChoice | None:
    """An optional currency choice field (base, local or a three-letter code)."""
    text = o.opt_str(key)
    if text is None:
        return None
    choice = parse_currency_choice(text)
    code = currency_choice_code(choice)
    if code is not None and not is_alpha3(code):
        raise _fail(f"`{text}` is not `base`, `local` or a currency code")
    return choice


_ALPHA3 = re.compile(r"[A-Za-z]{3}", re.ASCII)


def is_alpha3(code: str) -> bool:
    """Whether code is three ASCII letters."""
    return _ALPHA3.fullmatch(code) is not None


def decode_action(value: Any) -> Action:
    """Parses an action strictly."""
    o = as_object(value, "then")
    o.only(
        "gateways",
        "fallback",
        "picker",
        "currency",
        "deny",
        "allow_only",
        "methods",
        "deny_methods",
        "surcharge",
        "country_sensitive",
        "markup_bps",
        "tags",
    )
    a = new_action()
    if o.has("gateways"):
        a.gateways = decode_route_entries(o.m["gateways"])
    a.fallback = opt_enum(o, "fallback", [FALLBACK_NONE, FALLBACK_DEFAULT])
    a.picker = opt_enum(o, "picker", [PICKER_LISTED, PICKER_LISTED_THEN_CONFIGURED])
    a.currency = decode_currency_choice(o, "currency")
    a.deny = o.strs("deny")
    a.allow_only = o.strs("allow_only")
    a.methods = o.opt_strs("methods")
    a.deny_methods = o.strs("deny_methods")
    surcharge = o.present("surcharge")
    if surcharge is not None:
        if not isinstance(surcharge, list):
            raise _fail("`surcharge` must be an array")
        a.surcharge = [decode_surcharge(s) for s in surcharge]
    a.country_sensitive = o.bool_or("country_sensitive", False)
    a.markup_bps = o.opt_str("markup_bps")
    a.tags = o.strs("tags")
    return a


def decode_route_entries(v: Any) -> list[RouteEntry]:
    """Parses a list of route entries strictly."""
    if not isinstance(v, list):
        raise _fail("`gateways` must be an array")
    out: list[RouteEntry] = []
    for item in v:
        o = as_object(item, "route entry")
        o.only("gateway", "methods", "currency", "currency_fallback", "label")
        out.append(
            RouteEntry(
                gateway=o.str("gateway"),
                methods=o.opt_strs("methods"),
                currency=decode_currency_choice(o, "currency"),
                currency_fallback=o.opt_str("currency_fallback"),
                label=o.opt_str("label"),
            )
        )
    return out


def decode_surcharge(v: Any) -> SurchargeSpec:
    """Parses a surcharge rule strictly."""
    o = as_object(v, "surcharge")
    o.only("name", "bps", "fixed", "min", "max", "gateway", "method", "currency")
    s = new_surcharge_spec()
    s.name = o.opt_str("name")
    s.bps = o.opt_str("bps")
    s.gateway = o.opt_str("gateway")
    s.method = o.opt_str("method")
    s.currency = o.opt_str("currency")
    s.fixed = _decode_opt_money_spec(o, "fixed")
    s.min = _decode_opt_money_spec(o, "min")
    s.max = _decode_opt_money_spec(o, "max")
    return s


def decode_default_route(v: Any) -> DefaultRoute:
    """Parses a default route strictly."""
    o = as_object(v, "default")
    o.only("use", "gateways", "picker")
    d = new_default_route()
    if o.has("use"):
        d.use = enum_of(o, "use", [USE_SETTINGS_ROUTE, USE_GATEWAYS, USE_NONE])
    if o.has("gateways"):
        d.gateways = decode_route_entries(o.m["gateways"])
    d.picker = opt_enum(o, "picker", [PICKER_LISTED, PICKER_LISTED_THEN_CONFIGURED])
    return d


def parse_rule_set(text: bytes | str) -> RuleSet:
    """Parses a rule set from JSON text and checks its shape; a config error when it doesn't match the
    schema."""
    try:
        value = decode_json(text)
    except (ValueError, RecursionError) as error:
        raise err_config(f"invalid routing rules: {error}") from None
    return rule_set_from_value(value)


def rule_set_from_value(value: Any) -> RuleSet:
    """Parses a rule set from a generic JSON value and checks its shape."""
    try:
        rule_set = decode_rule_set(value)
    except RulesDecodeError as error:
        raise err_config(f"invalid routing rules: {error}") from None
    rule_set_check_shape(rule_set)
    return rule_set


# ---- encoding ---------------------------------------------------------------------------------

JsonValue = dict[str, Any]


def rule_set_json_value(s: RuleSet) -> JsonValue:
    """The rule set as a generic JSON value (the shape the decoder reads: optional fields omitted when
    absent, empty lists omitted where the schema defaults them, priority as a string)."""
    out: JsonValue = {"version": s.version, "rules": [rule_entry_json_value(e) for e in s.rules]}
    if s.default is not None:
        out["default"] = default_route_json_value(s.default)
    return out


def rule_entry_json_value(e: RuleEntry) -> JsonValue:
    """The entry as a generic JSON value."""
    if e.patch is not None:
        return {"id": e.patch.id, "enabled": e.patch.enabled}
    if e.rule is not None:
        return rule_json_value(e.rule)
    return {}


def rule_json_value(r: Rule) -> JsonValue:
    """The rule as a generic JSON value."""
    out: JsonValue = {
        "id": r.id,
        "kind": r.kind,
        "priority": str(r.priority),
        "enabled": r.enabled,
        "locked": r.locked,
        "then": action_json_value(r.then),
    }
    if r.description is not None:
        out["description"] = r.description
    if r.when is not None:
        out["when"] = condition_json_value(r.when)
    return out


def condition_json_value(c: Condition) -> JsonValue:
    """The condition as a generic JSON value."""
    if c.kind == COND_ALL:
        return {"all": [condition_json_value(x) for x in c.children]}
    if c.kind == COND_ANY:
        return {"any": [condition_json_value(x) for x in c.children]}
    if c.kind == COND_NOT:
        return {"not": None if len(c.children) == 0 else condition_json_value(c.children[0])}
    return leaf_json_value(c.leaf) if c.leaf is not None else {}


def leaf_json_value(leaf: Leaf) -> JsonValue:
    """The leaf as a generic JSON value."""
    out: JsonValue = {"attr": leaf.attr, "op": leaf.op}
    if leaf.value is not None:
        out["value"] = leaf.value
    if leaf.values is not None:
        out["values"] = list(leaf.values)
    if leaf.min is not None:
        out["min"] = money_spec_json_value(leaf.min)
    if leaf.max is not None:
        out["max"] = money_spec_json_value(leaf.max)
    if leaf.days is not None:
        out["days"] = list(leaf.days)
    if leaf.from_ is not None:
        out["from"] = leaf.from_
    if leaf.to is not None:
        out["to"] = leaf.to
    if leaf.tz is not None:
        out["tz"] = leaf.tz
    return out


def money_spec_json_value(m: MoneySpec) -> JsonValue:
    """The amount as a generic JSON value."""
    return {"minor": m.minor, "currency": m.currency}


def action_json_value(a: Action) -> JsonValue:
    """The action as a generic JSON value."""
    out: JsonValue = {}
    if len(a.gateways) > 0:
        out["gateways"] = entries_json_value(a.gateways)
    if a.fallback is not None:
        out["fallback"] = a.fallback
    if a.picker is not None:
        out["picker"] = a.picker
    if a.currency is not None:
        out["currency"] = a.currency
    if len(a.deny) > 0:
        out["deny"] = list(a.deny)
    if len(a.allow_only) > 0:
        out["allow_only"] = list(a.allow_only)
    if len(a.deny_methods) > 0:
        out["deny_methods"] = list(a.deny_methods)
    if len(a.tags) > 0:
        out["tags"] = list(a.tags)
    if a.methods is not None:
        out["methods"] = list(a.methods)
    if a.surcharge is not None:
        out["surcharge"] = [surcharge_json_value(s) for s in a.surcharge]
    if a.country_sensitive:
        out["country_sensitive"] = True
    if a.markup_bps is not None:
        out["markup_bps"] = a.markup_bps
    return out


def entries_json_value(entries: Sequence[RouteEntry]) -> list[JsonValue]:
    """Route entries as generic JSON values."""
    return [route_entry_json_value(e) for e in entries]


def route_entry_json_value(e: RouteEntry) -> JsonValue:
    """The route entry as a generic JSON value."""
    out: JsonValue = {"gateway": e.gateway}
    if e.methods is not None:
        out["methods"] = list(e.methods)
    if e.currency is not None:
        out["currency"] = e.currency
    if e.currency_fallback is not None:
        out["currency_fallback"] = e.currency_fallback
    if e.label is not None:
        out["label"] = e.label
    return out


def surcharge_json_value(s: SurchargeSpec) -> JsonValue:
    """The surcharge as a generic JSON value."""
    out: JsonValue = {}
    for key in ("name", "bps", "gateway", "method", "currency"):
        v = getattr(s, key)
        if v is not None:
            out[key] = v
    for key in ("fixed", "min", "max"):
        m = getattr(s, key)
        if m is not None:
            out[key] = money_spec_json_value(m)
    return out


def default_route_json_value(d: DefaultRoute) -> JsonValue:
    """The default route as a generic JSON value."""
    out: JsonValue = {"use": d.use}
    if len(d.gateways) > 0:
        out["gateways"] = entries_json_value(d.gateways)
    if d.picker is not None:
        out["picker"] = d.picker
    return out


# ---- canonical JSON ---------------------------------------------------------------------------


def canonical(value: Any) -> str:
    """The canonical JSON text of a generic value: object keys sorted by their UTF-8 bytes, no white
    space, numbers written as strings."""
    out: list[str] = []
    _write_canonical(out, to_value(value))
    return "".join(out)


def _write_canonical(out: list[str], value: Any) -> None:
    if value is None:
        out.append("null")
    elif isinstance(value, bool):
        out.append("true" if value else "false")
    elif isinstance(value, JsonNumber):
        _write_string(out, value.text)
    elif isinstance(value, str):
        _write_string(out, value)
    elif isinstance(value, list):
        out.append("[")
        for i, item in enumerate(value):
            if i > 0:
                out.append(",")
            _write_canonical(out, item)
        out.append("]")
    else:
        keys = list(value.keys())
        sort_strings(keys)
        out.append("{")
        for i, k in enumerate(keys):
            if i > 0:
                out.append(",")
            _write_string(out, k)
            out.append(":")
            _write_canonical(out, value[k])
        out.append("}")


_ESCAPES = {'"': '\\"', "\\": "\\\\", "\b": "\\b", "\f": "\\f", "\n": "\\n", "\r": "\\r", "\t": "\\t"}


def _write_string(out: list[str], s: str) -> None:
    """Escapes like serde_json: quote, backslash and control characters only."""
    parts = ['"']
    for ch in s:
        esc = _ESCAPES.get(ch)
        if esc is not None:
            parts.append(esc)
        elif ord(ch) < 0x20:
            parts.append(f"\\u{ord(ch):04x}")
        else:
            parts.append(ch)
    parts.append('"')
    out.append("".join(parts))
