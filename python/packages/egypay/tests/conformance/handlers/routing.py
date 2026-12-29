"""The routing operations: evaluate, refilter, merge, validate, resolve_country."""

from __future__ import annotations

from datetime import UTC, datetime
from typing import Any

from egypay.gateway import Ctx, Json, JsonObject, decode_json, encode_json, is_object
from egypay.routing import (
    Decision,
    Diagnostic,
    Report,
    RuleLayer,
    context_from_spec,
    context_resolve_country,
    gateway_facts_from_value,
    merge,
    merged_rules_canonical_json,
    merged_rules_hash,
    plan_for,
    plan_from_value,
    plan_json,
    refilter,
    report_error_codes,
    report_warning_codes,
    rule_layer_from_value,
    validate,
    validate_json,
)

from ..vectors import Case, Handler, str_


def _layers(input: JsonObject) -> list[RuleLayer]:
    """input.layers, else input.rules as the one central config layer."""
    raw: Json = (
        input["layers"]
        if "layers" in input
        else [{"owner": "central", "source": "config", "rules": input.get("rules")}]
    )
    if raw is None:
        return []
    if not isinstance(raw, list):
        raise ValueError("layers must be an array")
    return [rule_layer_from_value(layer) for layer in raw]


def _now_of(input: JsonObject) -> datetime:
    text = str_(input, "now")
    try:
        at = datetime.fromisoformat(text)
    except ValueError:
        raise ValueError(f"bad now `{text}`") from None
    return at if at.tzinfo is not None else at.replace(tzinfo=UTC)


def _normalized(value: Any) -> str:
    """A JSON value with its keys in a stable order, for multiset comparison."""
    return encode_json(value)


def _same_multiset(a: list[Any], b: list[Any]) -> bool:
    if len(a) != len(b):
        return False
    return sorted(_normalized(x) for x in a) == sorted(_normalized(x) for x in b)


def _summary(decision: Decision, expected: JsonObject, diagnostics: list[str] | None) -> JsonObject:
    """The decision as the vectors record it. methods appear only for gateways whose expected
    candidate has them; constraints, fallback_used, legacy and diagnostics only when the case pins
    them; dropped compares as a multiset."""
    wants_methods: set[str] = set()
    expected_candidates = expected.get("candidates")
    for c in expected_candidates if isinstance(expected_candidates, list) else []:
        if is_object(c) and "methods" in c and isinstance(c.get("gateway"), str):
            wants_methods.add(c["gateway"])
    candidates: list[Json] = []
    for candidate in decision.candidates:
        out: JsonObject = {
            "gateway": candidate.gateway,
            "role": candidate.role,
            "currency": candidate.currency,
            "amount": str(candidate.amount.minor) if candidate.amount is not None else None,
        }
        if candidate.gateway in wants_methods:
            out["methods"] = list(candidate.methods)
        candidates.append(out)
    dropped: list[Json] = [{"gateway": c.gateway, "reason": c.reason} for c in decision.dropped]
    want = expected.get("dropped")
    if isinstance(want, list) and _same_multiset(dropped, want):
        dropped = want
    got: JsonObject = {
        "route_rule": decision.route_rule,
        "error": decision.error,
        "candidates": candidates,
        "dropped": dropped,
    }
    optional: JsonObject = {
        "constraints": list(decision.constraints),
        "fallback_used": decision.fallback_used,
        "legacy": decision.legacy,
        "diagnostics": diagnostics,
    }
    for key, value in optional.items():
        if key in expected:
            got[key] = value
    return got


def _codes(items: list[Diagnostic]) -> list[str]:
    return [d.code for d in items]


def _expected_of(c: Case) -> JsonObject:
    return c.expected if is_object(c.expected) else {}


def _evaluate(_ctx: Ctx, c: Case) -> Any:
    input = c.input
    merged, diagnostics = merge(_layers(input))
    rc = context_from_spec(input.get("context"))
    now = _now_of(input)
    facts = gateway_facts_from_value(input.get("facts"))
    plan = plan_for(merged, rc, now)
    return _summary(refilter(plan, rc, facts), _expected_of(c), _codes(diagnostics))


def _refilter(_ctx: Ctx, c: Case) -> Any:
    input = c.input
    merged, _ = merge(_layers(input))
    rc = context_from_spec(input.get("context"))
    now = _now_of(input)
    snapshot = plan_for(merged, rc, now)
    # The snapshot is stored as JSON and read back.
    stored = plan_from_value(decode_json(encode_json(plan_json(snapshot))))
    expected = _expected_of(c)
    out: JsonObject = {}
    for source, target in (("facts_at_snapshot", "at_snapshot"), ("facts", "after")):
        facts = gateway_facts_from_value(input.get(source))
        want = expected.get(target)
        out[target] = _summary(refilter(stored, rc, facts), want if isinstance(want, dict) else {}, None)
    return out


def _merge(_ctx: Ctx, c: Case) -> Any:
    merged, diagnostics = merge(_layers(c.input))
    expected = _expected_of(c)
    out: JsonObject = {}
    if "order" in expected:
        out["order"] = [r.rule.id for r in merged.rules]
    expected_gateways = expected.get("gateways")
    if isinstance(expected_gateways, dict):
        gateways: JsonObject = {}
        for id in expected_gateways:
            found = next((r for r in merged.rules if r.rule.id == id), None)
            gateways[id] = [g.gateway for g in found.rule.then.gateways] if found is not None else []
        out["gateways"] = gateways
    if "diagnostics" in expected:
        out["diagnostics"] = _codes(diagnostics)
    if "canonical" in expected:
        out["canonical"] = merged_rules_canonical_json(merged)
    if "rules_hash" in expected:
        out["rules_hash"] = merged_rules_hash(merged)
    return out


def _validate(_ctx: Ctx, c: Case) -> Any:
    input = c.input
    facts = gateway_facts_from_value(input.get("facts"))
    fx_available = input.get("fx_available") is True
    report: Report
    if "document" in input:
        report = validate_json(input["document"], facts, fx_available)
    else:
        merged, diagnostics = merge(_layers(input))
        report = validate(merged, facts, fx_available)
        report.warnings.extend(diagnostics)
    return {"errors": report_error_codes(report), "warnings": report_warning_codes(report)}


def _resolve_country(_ctx: Ctx, c: Case) -> Any:
    input = c.input
    spec: JsonObject = {
        "amount": {"minor": "100", "currency": "EGP"},
        "country_signals": input.get("signals"),
    }
    if "precedence" in input:
        spec["country_precedence"] = input["precedence"]
    resolution = context_resolve_country(context_from_spec(spec))
    return {"value": resolution.value, "source": resolution.source, "ip_anonymous": resolution.ip_anonymous}


HANDLERS: dict[str, Handler] = {
    "routing.evaluate": _evaluate,
    "routing.refilter": _refilter,
    "routing.merge": _merge,
    "routing.validate": _validate,
    "routing.resolve_country": _resolve_country,
}
