"""Rule validation: the error and warning codes shared with the other ports.

errors:   schema, duplicate_id, unknown_attribute, unknown_operator, bad_operand,
          post_hoc_attribute, invalid_country, invalid_currency, invalid_timezone, range_empty,
          unknown_gateway, currency_unsupported, method_unsupported, fx_unavailable,
          fixed_fee_without_currency, empty_route
warnings: gateway_not_configured, unreachable_rule, conflicting_currency,
          locked_override_ignored, not_operator_on_missing, no_catch_all
"""

from __future__ import annotations

import re
from dataclasses import dataclass, field
from typing import Any

from egypay.gateway.errors import EgypayError
from egypay.gateway.json import is_object
from egypay.routing.ascii import ascii_equal_fold, ascii_lower, ascii_upper, sorted_set, trim_space
from egypay.routing.context import POST_HOC_ATTRIBUTES, is_attribute, is_country_attribute, normalize_country
from egypay.routing.evaluate import WEEKDAY_NAMES, GatewayFact, GatewayFacts, gateway_fact_takes, is_time_zone
from egypay.routing.merge import Diagnostic, MergedRules, new_diagnostic, single
from egypay.routing.rules import (
    COND_ALL,
    COND_ANY,
    COND_LEAF,
    COND_NOT,
    CURRENCY_BASE,
    CURRENCY_LOCAL,
    KIND_CONSTRAIN,
    KIND_ROUTE,
    OP_ANY,
    OP_BETWEEN,
    OP_CONTAINS_ALL,
    OP_DISJOINT,
    OP_EQ,
    OP_EXISTS,
    OP_INTERSECTS,
    OP_MISSING,
    OP_NE,
    OP_TIME,
    USE_NONE,
    Condition,
    CurrencyChoice,
    Leaf,
    RouteEntry,
    Rule,
    action_markup,
    currency_choice_code,
    is_op,
    money_spec_minor_units,
    rule_check_shape,
)
from egypay.routing.rules_json import decode_rule_set, is_alpha3


@dataclass
class Report:
    """Validation results."""

    errors: list[Diagnostic] = field(default_factory=list)
    """Problems that make the rules unusable."""
    warnings: list[Diagnostic] = field(default_factory=list)
    """Things that are probably not what was meant."""


def report_is_ok(r: Report) -> bool:
    """No errors."""
    return len(r.errors) == 0


def report_error_codes(r: Report) -> list[str]:
    """The error codes, sorted and unique."""
    return sorted_set(d.code for d in r.errors)


def report_warning_codes(r: Report) -> list[str]:
    """The warning codes, sorted and unique."""
    return sorted_set(d.code for d in r.warnings)


def _add_error(r: Report, code: str, rule: str, message: str) -> None:
    r.errors.append(new_diagnostic(code, rule, message))


def _add_warning(r: Report, code: str, rule: str, message: str) -> None:
    r.warnings.append(new_diagnostic(code, rule, message))


def validate_json(value: Any, facts: GatewayFacts, fx_available: bool) -> Report:
    """Validates a rule-set document as a generic JSON value (what an admin form or a config file
    holds): the shape first, then everything validate checks."""
    report = Report()
    # Codes a typed parse would fold into schema.
    if is_object(value):
        rules = value.get("rules")
        if isinstance(rules, list):
            ids: set[str] = set()
            for rule in rules:
                m: dict[str, Any] = rule if is_object(rule) else {}
                id = m["id"] if isinstance(m.get("id"), str) else ""
                if id != "":
                    if id in ids:
                        _add_error(report, "duplicate_id", id, f"rule id `{id}` appears twice")
                    ids.add(id)
                if "when" in m:
                    _scan_operators(m["when"], id, report)
    if len(report.errors) > 0:
        return report
    try:
        rule_set = decode_rule_set(value)
    except Exception as error:
        _add_error(report, "schema", "", f"invalid routing rules: {error}")
        return report
    if rule_set.version != "1":
        _add_error(report, "schema", "", f'version `{rule_set.version}` is not supported (expected "1")')
        return report
    rest = validate(single(rule_set), facts, fx_available)
    report.errors.extend(rest.errors)
    report.warnings.extend(rest.warnings)
    return report


def _scan_operators(condition: Any, rule: str, report: Report) -> None:
    if not is_object(condition):
        return
    m: dict[str, Any] = condition
    for key in ("all", "any"):
        children = m.get(key)
        if isinstance(children, list):
            for child in children:
                _scan_operators(child, rule, report)
    if "not" in m:
        _scan_operators(m["not"], rule, report)
    op = m.get("op")
    if isinstance(op, str) and not is_op(op):
        _add_error(report, "unknown_operator", rule, f"unknown operator `{op}`")


def validate(rules: MergedRules, facts: GatewayFacts, fx_available: bool) -> Report:
    """Validates merged rules against the owner's gateways. fx_available: a rate source is
    registered."""
    report = Report()
    route_catch_all = ""
    forced_currencies: list[tuple[str, str]] = []
    has_catch_all = False
    for merged in rules.rules:
        rule = merged.rule
        try:
            rule_check_shape(rule)
        except EgypayError as error:
            code = (
                "empty_route" if rule.kind == KIND_ROUTE and len(rule.then.gateways) == 0 else "bad_operand"
            )
            _add_error(report, code, rule.id, error.message)
        if rule.when is not None:
            _check_condition(rule.when, rule, report)
        _check_action(rule, facts, fx_available, report)
        if not rule.enabled:
            continue
        if rule.kind == KIND_ROUTE:
            if route_catch_all != "":
                _add_warning(
                    report,
                    "unreachable_rule",
                    rule.id,
                    f"route rule `{rule.id}` never runs: `{route_catch_all}` matches everything before it",
                )
            if _is_catch_all(rule.when):
                has_catch_all = True
                if route_catch_all == "":
                    route_catch_all = rule.id
        elif rule.kind == KIND_CONSTRAIN:
            if rule.then.currency is not None:
                forced_currencies.append((rule.then.currency, rule.id))
    if len({currency for currency, _ in forced_currencies}) > 1:
        for _, rule_id in forced_currencies:
            _add_warning(
                report,
                "conflicting_currency",
                rule_id,
                "constraints force different currencies; the first matching one wins",
            )
    if rules.default.use == USE_NONE and not has_catch_all:
        _add_warning(
            report,
            "no_catch_all",
            "",
            "the default is `none` and no route rule matches everything: some checkouts get no gateway",
        )
    for entry in rules.default.gateways:
        _check_entry("default", entry, None, facts, fx_available, report)
    return report


def _is_catch_all(when: Condition | None) -> bool:
    if when is None:
        return True
    if when.kind == COND_LEAF:
        return when.leaf is not None and when.leaf.op == OP_ANY
    if when.kind == COND_ALL:
        return all(_is_catch_all(c) for c in when.children)
    return False


def _always_present(attribute: str) -> bool:
    """Attributes that always have a value."""
    return attribute in ("currency", "amount", "now", "ip.anonymous")


def _check_condition(condition: Condition, rule: Rule, report: Report) -> None:
    if condition.kind in (COND_ALL, COND_ANY):
        for child in condition.children:
            _check_condition(child, rule, report)
    elif condition.kind == COND_NOT:
        if len(condition.children) == 0:
            return
        child = condition.children[0]
        if child.kind == COND_LEAF and child.leaf is not None and not _always_present(child.leaf.attr):
            op = child.leaf.op
            if op not in (OP_EXISTS, OP_MISSING, OP_ANY):
                _add_warning(
                    report,
                    "not_operator_on_missing",
                    rule.id,
                    f"`not` around `{op}` is also true when `{child.leaf.attr}` is missing; "
                    "`not_in`/`ne` are false then",
                )
        _check_condition(child, rule, report)
    elif condition.kind == COND_LEAF:
        if condition.leaf is not None:
            _check_leaf(condition.leaf, rule, report)


_DIGITS = re.compile(r"[0-9]+", re.ASCII)


def _parse_u8(text: str) -> int | None:
    """Go's strconv.ParseUint(text, 10, 8) after an optional '+'."""
    t = text[1:] if text.startswith("+") else text
    if not _DIGITS.fullmatch(t):
        return None
    v = int(t)
    return None if v > 255 else v


def _is_hhmm(text: str | None) -> bool:
    if text is None:
        return True
    t = text
    if len(t) != 5 or t[2] != ":":
        return False
    h = _parse_u8(t[:2])
    m = _parse_u8(t[3:])
    return h is not None and m is not None and h <= 24 and m < 60 and (t[:2] != "24" or t[3:] == "00")


def _check_leaf(leaf: Leaf, rule: Rule, report: Report) -> None:
    id = rule.id
    if leaf.attr in POST_HOC_ATTRIBUTES:
        _add_error(
            report, "post_hoc_attribute", id, f"`{leaf.attr}` is known only after the payment; it can't route"
        )
        return
    if not is_attribute(leaf.attr):
        _add_error(report, "unknown_attribute", id, f"unknown attribute `{leaf.attr}`")
        return
    set_attribute = leaf.attr in ("customer.groups", "methods")

    def bad(what: str) -> None:
        _add_error(report, "bad_operand", id, what)

    op = leaf.op
    if op in (OP_EQ, OP_NE):
        if set_attribute:
            bad(f"`{leaf.attr}` is a set: use intersects / contains_all")
    elif op in (OP_INTERSECTS, OP_DISJOINT, OP_CONTAINS_ALL):
        if not set_attribute:
            bad(f"`{leaf.op}` on `{leaf.attr}` (not a set)")
    elif op == OP_BETWEEN:
        if leaf.attr != "amount":
            bad("`between` applies only to `amount`")
    elif op == OP_TIME:
        if leaf.tz is not None and not is_time_zone(leaf.tz):
            _add_error(report, "invalid_timezone", id, f"unknown time zone `{leaf.tz}`")
        days_ok = all(day in WEEKDAY_NAMES for day in (leaf.days or []))
        if not days_ok or not _is_hhmm(leaf.from_) or not _is_hhmm(leaf.to):
            bad("`time` needs days mon…sun and HH:MM bounds")
    operands = list(leaf.values or [])
    if isinstance(leaf.value, str):
        operands.append(leaf.value)
    if is_country_attribute(leaf.attr):
        for value in operands:
            if normalize_country(value) is None:
                _add_error(report, "invalid_country", id, f"`{value}` is not an ISO 3166-1 alpha-2 code")
    if leaf.attr == "currency":
        for value in operands:
            if not _is_currency(value):
                _add_error(report, "invalid_currency", id, f"`{value}` is not an ISO 4217 code")
    if leaf.op == OP_BETWEEN:
        currencies: set[str] = set()
        bounds: list[int] = []
        for bound in (leaf.min, leaf.max):
            if bound is None:
                continue
            if not _is_currency(bound.currency):
                _add_error(report, "invalid_currency", id, f"`{bound.currency}` is not an ISO 4217 code")
            currencies.add(ascii_upper(trim_space(bound.currency)))
            minor = money_spec_minor_units(bound)
            if minor is not None:
                bounds.append(minor)
            else:
                bad(f"`{bound.minor}` is not minor units")
        empty = len(currencies) > 1 or (
            leaf.min is not None and leaf.max is not None and len(bounds) == 2 and bounds[0] >= bounds[1]
        )
        if empty:
            _add_error(
                report, "range_empty", id, "`between` with min ≥ max, or bounds in different currencies"
            )


def _is_currency(code: str) -> bool:
    return is_alpha3(trim_space(code))


def _check_action(rule: Rule, facts: GatewayFacts, fx_available: bool, report: Report) -> None:
    then = rule.then
    for name in [*then.deny, *then.allow_only]:
        if name not in facts.gateways:
            _add_error(report, "unknown_gateway", rule.id, f"unknown gateway `{name}`")
    if then.currency is not None:
        _check_choice(rule.id, then.currency, None, fx_available, report)
    for entry in then.gateways:
        _check_entry(rule.id, entry, then.currency, facts, fx_available, report)
    if then.markup_bps is not None and action_markup(then) is None:
        _add_error(report, "bad_operand", rule.id, "`markup_bps` must be a non-negative integer string")
    for surcharge in then.surcharge or []:
        if surcharge.fixed is not None and not _is_currency(surcharge.fixed.currency):
            _add_error(
                report, "fixed_fee_without_currency", rule.id, "a fixed surcharge must name its currency"
            )


def _check_choice(
    rule: str, choice: CurrencyChoice, fact: GatewayFact | None, fx_available: bool, report: Report
) -> None:
    if choice == CURRENCY_BASE:
        return
    if choice == CURRENCY_LOCAL:
        if not fx_available:
            _add_error(
                report,
                "fx_unavailable",
                rule,
                "`currency: local` converts, but no exchange-rate source is registered",
            )
        return
    code = choice
    if not _is_currency(code):
        _add_error(report, "invalid_currency", rule, f"`{code}` is not an ISO 4217 code")
        return
    if not fx_available:
        _add_error(
            report,
            "fx_unavailable",
            rule,
            f"presenting in {code} converts, but no exchange-rate source is registered",
        )
    if fact is not None and not gateway_fact_takes(fact, code):
        _add_error(report, "currency_unsupported", rule, f"the gateway doesn't take {code}")


def _check_entry(
    rule: str,
    entry: RouteEntry,
    route_currency: CurrencyChoice | None,
    facts: GatewayFacts,
    fx_available: bool,
    report: Report,
) -> None:
    fact = facts.gateways.get(entry.gateway)
    if fact is None:
        _add_error(report, "unknown_gateway", rule, f"unknown gateway `{entry.gateway}`")
        return
    if not fact.configured:
        _add_warning(
            report, "gateway_not_configured", rule, f"`{entry.gateway}` has no credentials for this owner"
        )
    choice = entry.currency if entry.currency is not None else route_currency
    if choice is not None:
        if entry.currency is not None:
            _check_choice(rule, entry.currency, fact, fx_available, report)
        else:
            code = currency_choice_code(choice)
            if code is not None and not gateway_fact_takes(fact, code):
                _add_error(report, "currency_unsupported", rule, f"`{entry.gateway}` doesn't take {code}")
    if entry.currency_fallback is not None:
        _check_choice(rule, ascii_upper(entry.currency_fallback), fact, fx_available, report)
    fixed = (currency_choice_code(choice) or "") if choice is not None else ""
    for raw in entry.methods or []:
        method = ascii_lower(raw)
        offered = len(fact.methods) == 0 or any(ascii_equal_fold(m, method) for m in fact.methods)
        if not offered:
            _add_error(report, "method_unsupported", rule, f"`{entry.gateway}` doesn't offer `{method}`")
            continue
        if method in fact.method_currencies and fixed != "":
            found = any(ascii_equal_fold(c, fixed) for c in fact.method_currencies[method])
            if not found:
                _add_error(
                    report,
                    "method_unsupported",
                    rule,
                    f"`{method}` on `{entry.gateway}` isn't available in {fixed}",
                )
