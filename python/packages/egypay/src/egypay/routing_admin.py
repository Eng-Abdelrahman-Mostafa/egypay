"""The routing admin: validating, storing and exporting a scope's routing rules, the opt-in admin
routes (/{prefix}/routing/simulate, validate, rules, rules/{id}) behind the admin gate, and the
routing commands (egypay:routing:simulate, egypay:routing:validate, egypay:routing:export).
"""

from __future__ import annotations

import dataclasses
import re
from collections.abc import Mapping, Sequence
from typing import TYPE_CHECKING, Any, cast

from egypay import commands as _commands
from egypay import routes as _routes
from egypay.fx import Rate
from egypay.gateway._strings import js_trim
from egypay.gateway.ctx import Ctx, background
from egypay.gateway.errors import Code, EgypayError, err_invalid_request
from egypay.gateway.json import JsonNumber, decode_json, encode_json, is_object, to_value
from egypay.gateway.money import Money, money_decimal, money_from_decimal, parse_currency
from egypay.routed import gateway_facts, rule_layers
from egypay.routing.context import (
    CountryResolution,
    context_from_spec,
    new_context,
    with_channel,
    with_group,
    with_methods,
    with_purpose,
)
from egypay.routing.evaluate import Candidate, Decision, TraceStep
from egypay.routing.merge import Diagnostic, MergedRules, merge
from egypay.routing.rules import (
    PICKER_LISTED_THEN_CONFIGURED,
    RuleBuilder,
    RuleEntry,
    RuleSet,
    new_route_entry,
    new_rule_set_builder,
)
from egypay.routing.rules_json import (
    default_route_json_value,
    rule_entry_json_value,
    rule_json_value,
    rule_set_json_value,
)
from egypay.routing.validate import Report, report_is_ok, validate, validate_json
from egypay.routing_state import AdminRequest, admin_actor, header_map
from egypay.rules_sources import DatabaseRules, rule_entry_from

if TYPE_CHECKING:
    from egypay.commands import Console, Flags, FlagSpec
    from egypay.manager import Egypay
    from egypay.payments import Payments
    from egypay.routes import HttpRequest, HttpResponse


def _message_of(error: object) -> str:
    return str(error)


# ---- the payment service's routing admin -------------------------------------------------------


def validate_routing_rules(p: Payments, ctx: Ctx = background) -> Report:
    """Validate the scope's merged routing rules against its live gateways; what merging the
    layers ignored (a tenant rule naming a locked central rule) is added to the warnings."""
    owner = p.owner(ctx)
    layers = rule_layers(p, ctx, owner)
    rules, merging = merge(layers)
    facts = gateway_facts(p, ctx, owner)
    report = validate(rules, facts, p.e.rates().is_available())
    report.warnings.extend(merging)
    return report


def validate_rule_set(p: Payments, document: Any, ctx: Ctx = background) -> Report:
    """Validate a rule set document against the scope's live gateways."""
    facts = gateway_facts(p, ctx, p.owner(ctx))
    return validate_json(document, facts, p.e.rates().is_available())


def put_routing_rule(
    p: Payments,
    entry: RuleEntry,
    position: int | None = None,
    updated_by: str | None = None,
    ctx: Ctx = background,
) -> Report:
    """Validate a rule and, when it has no errors, store it in the payment_routing_rules table for
    the scope (at position, None: its place or last), recording who changed it. The report is
    returned either way."""
    document = {"version": "1", "rules": [rule_entry_json_value(entry)]}
    report = validate_rule_set(p, to_value(document), ctx)
    if not report_is_ok(report):
        return report
    owner = p.owner(ctx)
    DatabaseRules().put(p.in_(ctx, owner), owner, entry, position, updated_by)
    return report


def delete_routing_rule(p: Payments, id: str, ctx: Ctx = background) -> bool:
    """Remove a stored rule of the scope; False when there was none."""
    owner = p.owner(ctx)
    deleted: bool = DatabaseRules().delete(p.in_(ctx, owner), owner, id)
    return deleted


def export_routing_rules(p: Payments, ctx: Ctx = background) -> RuleSet:
    """The rule set that routes exactly as the current (0.2) route does."""
    facts = gateway_facts(p, ctx, p.owner(ctx))

    def build(rule: RuleBuilder) -> None:
        for name in facts.settings_route:
            rule.gateway(new_route_entry(name))
        rule.picker(PICKER_LISTED_THEN_CONFIGURED).description("The route before rules (exported)")

    return new_rule_set_builder().route("current-route", build).build()


# ---- JSON (Go's encoding of the routing types) -------------------------------------------------


def _sort_key(key: str) -> bytes:
    return key.encode("utf-8", errors="surrogatepass")


def _sorted_maps(value: Any) -> Any:
    """Plain objects with their keys sorted, recursively (Go marshals maps sorted)."""
    if isinstance(value, list):
        return [_sorted_maps(v) for v in value]
    if isinstance(value, dict):
        return {key: _sorted_maps(value[key]) for key in sorted(value, key=_sort_key)}
    return value


def _money_json(m: Money) -> dict[str, Any]:
    return {"minor": m.minor, "currency": m.currency}


def _rate_json(r: Rate) -> dict[str, Any]:
    out: dict[str, Any] = {"from": r.from_, "to": r.to, "rate": r.rate, "per": r.per}
    if r.on is not None:
        out["on"] = r.on
    out["provider"] = r.provider
    return out


def diagnostic_json(d: Diagnostic) -> dict[str, Any]:
    """A diagnostic as Go writes it (rule omitted when none)."""
    out: dict[str, Any] = {"code": d.code}
    if d.rule is not None:
        out["rule"] = d.rule
    out["message"] = d.message
    return out


def _candidate_json(c: Candidate) -> dict[str, Any]:
    out: dict[str, Any] = {
        "gateway": c.gateway,
        "role": c.role,
        "methods": list(c.methods),
        "currency": c.currency,
    }
    if c.amount is not None:
        out["amount"] = _money_json(c.amount)
    if c.rate is not None:
        out["rate"] = _rate_json(c.rate)
    if c.quote is not None:
        out["quote"] = c.quote
    if c.label is not None:
        out["label"] = c.label
    out["available"] = c.available
    if c.reason is not None:
        out["reason"] = c.reason
    return out


def _country_json(c: CountryResolution) -> dict[str, Any]:
    return {
        "value": c.value,
        "source": c.source,
        "signals": _sorted_maps(dict(c.signals)),
        "ip_anonymous": c.ip_anonymous,
    }


def _step_json(s: TraceStep) -> dict[str, Any]:
    out: dict[str, Any] = {"rule": s.rule, "kind": s.kind, "matched": s.matched}
    if s.skipped is not None:
        out["skipped"] = s.skipped
    if len(s.conditions) > 0:
        conditions: list[dict[str, Any]] = []
        for c in s.conditions:
            condition: dict[str, Any] = {"attr": c.attr, "op": c.op}
            if c.actual is not None:
                condition["actual"] = _sorted_maps(c.actual)
            condition["result"] = c.result
            conditions.append(condition)
        out["conditions"] = conditions
    return out


def decision_json(d: Decision) -> dict[str, Any]:
    """A decision as Go writes it (its fields in order, empty optional fields omitted)."""
    return {
        "rules_hash": d.rules_hash,
        "route_rule": d.route_rule,
        "constraints": list(d.constraints),
        "candidates": [_candidate_json(c) for c in d.candidates],
        "dropped": [_candidate_json(c) for c in d.dropped],
        "fallback_used": d.fallback_used,
        "error": d.error,
        "country_sensitive": d.country_sensitive,
        "tags": list(d.tags),
        "country": _country_json(d.country),
        "context": _sorted_maps(d.context),
        "steps": [_step_json(s) for s in d.steps],
        "legacy": d.legacy,
    }


def merged_rules_json(m: MergedRules) -> dict[str, Any]:
    """Merged rules as Go writes them."""
    return {
        "rules": [
            {
                "rule": _sorted_maps(rule_json_value(r.rule)),
                "layer_rank": r.layer_rank,
                "source_order": r.source_order,
                "position": r.position,
                "source": r.source,
            }
            for r in m.rules
        ],
        "default": _sorted_maps(default_route_json_value(m.default)),
    }


def report_json(report: Report) -> dict[str, Any]:
    """A validation report as the admin routes answer it: ok, errors and warnings."""
    return {
        "ok": report_is_ok(report),
        "errors": [diagnostic_json(d) for d in report.errors],
        "warnings": [diagnostic_json(d) for d in report.warnings],
    }


def _marshal(value: Any) -> str:
    """Go's json.Marshal text of value: struct order kept, <, > and & escaped."""
    text = encode_json(value, sort_keys=False)
    return text.replace("<", "\\u003c").replace(">", "\\u003e").replace("&", "\\u0026")


def marshal_indent(value: Any) -> str:
    """Go's json.MarshalIndent(value, "", "  ") text."""
    text = _marshal(value)
    out: list[str] = []
    depth = 0
    in_string = False

    def newline() -> str:
        return "\n" + "  " * depth

    i = 0
    n = len(text)
    while i < n:
        c = text[i]
        if in_string:
            out.append(c)
            if c == "\\":
                i += 1
                out.append(text[i])
            elif c == '"':
                in_string = False
            i += 1
            continue
        if c == '"':
            in_string = True
            out.append(c)
        elif c in "{[":
            close = "}" if c == "{" else "]"
            if i + 1 < n and text[i + 1] == close:
                out.append(c + close)
                i += 1
            else:
                depth += 1
                out.append(c + newline())
        elif c in "}]":
            depth -= 1
            out.append(newline() + c)
        elif c == ",":
            out.append(c + newline())
        elif c == ":":
            out.append(": ")
        else:
            out.append(c)
        i += 1
    return "".join(out)


# ---- routing admin routes ----------------------------------------------------------------------


def _admin_error(error: BaseException) -> HttpResponse:
    status = 500
    if isinstance(error, EgypayError):
        if error.code == Code.NOT_FOUND:
            status = 404
        elif error.code in (Code.INVALID_REQUEST, Code.CONFIG):
            status = 422
    message = _message_of(error) if status != 500 else "request failed"
    return _routes.respond_json(status, _marshal({"error": message}))


def _admin_json(status: int, value: Any) -> HttpResponse:
    return _routes.respond_json(status, _marshal(value))


def _parse_admin_body(body: bytes) -> Any:
    try:
        return decode_json(body)
    except Exception as error:
        raise err_invalid_request(f"the body is not JSON: {_message_of(error)}") from error


_INT64_TEXT = re.compile(r"-?[0-9]+")


def _int64_of(n: JsonNumber) -> int | None:
    """A JSON number that is a whole int64 (Go's json.Number.Int64), else None."""
    if not _INT64_TEXT.fullmatch(n.text):
        return None
    v = int(n.text)
    return v if -(2**63) <= v < 2**63 else None


def _header_mapping(headers: Any) -> Mapping[str, str | Sequence[str] | None] | None:
    """The request's headers as a mapping (routes also allows (name, value) pairs; the first
    value of a name wins, as header_map takes the first)."""
    if headers is None or isinstance(headers, Mapping):
        return cast(Mapping[str, str | Sequence[str] | None] | None, headers)
    out: dict[str, str | Sequence[str] | None] = {}
    for name, value in headers:
        if name.lower() not in {k.lower() for k in out}:
            out[name] = value
    return out


def serve_routing_admin(
    e: Egypay, r: HttpRequest, segments: list[str], ctx: Ctx = background
) -> HttpResponse:
    """Serve /{prefix}/routing/...: simulate, validate, rules (list) and rules/{id} (put). Off
    unless EGYPAY_ROUTING_ADMIN_ROUTES; every request goes through the gate (none installed: 403)."""
    if not e.config().routing.admin_routes or len(segments) == 0:
        return _routes.json_error(404, "not found")
    method = r.method.upper()
    action = segments[0]
    args = segments[1:]
    id = ""
    allowed = "POST"
    if action == "simulate" and len(args) <= 1:
        name = "simulate"
    elif action == "validate" and len(args) <= 1:
        name = "validate"
    elif action == "rules" and method == "GET" and len(args) <= 1:
        name = "rules.list"
        allowed = "GET"
    elif action == "rules" and method == "PUT" and 1 <= len(args) <= 2 and args[0] != "":
        name = "rules.put"
        allowed = "PUT"
        id = args[0]
        args = args[1:]
    else:
        return _routes.json_error(404, "not found")
    if method != allowed:
        return _routes.json_error(405, "method not allowed")
    tenant = args[0] if len(args) == 1 else ""
    if r.body is None:
        raw = b""
    elif isinstance(r.body, str):
        raw = r.body.encode("utf-8")
    else:
        raw = bytes(r.body)
    body = raw[: _routes.MAX_BODY]
    actor = admin_actor(ctx) or ""
    admitted = actor != ""
    gate = e.routing_admin_gate()
    if not admitted and gate is not None:
        result = gate(
            AdminRequest(
                method=method, action=name, tenant=tenant, headers=header_map(_header_mapping(r.headers))
            ),
            ctx,
        )
        if result is not None:
            actor = result
            admitted = True
    if not admitted:
        return _routes.respond_json(403, '{"error":"forbidden"}')
    entered = _routes.enter(e, ctx, tenant)
    if not isinstance(entered, tuple):
        return entered
    tctx, payments = entered
    try:
        if name == "simulate":
            value = _parse_admin_body(body)
            try:
                routing_context = context_from_spec(value)
            except Exception as error:
                raise err_invalid_request(_message_of(error)) from error
            return _admin_json(200, decision_json(payments.simulate(routing_context, tctx)))
        if name == "validate":
            if js_trim(body.decode("utf-8", errors="replace")) == "":
                report = payments.validate_routing_rules(tctx)
            else:
                report = payments.validate_rule_set(_parse_admin_body(body), tctx)
            return _admin_json(200 if report_is_ok(report) else 422, report_json(report))
        if name == "rules.list":
            return _admin_json(200, merged_rules_json(payments.routing_rules(tctx)))
        value = _parse_admin_body(body)
        if not is_object(value):
            raise err_invalid_request(f"rule `{id}`: expected an object")
        document: dict[str, Any] = dict(cast(dict[str, Any], value))
        position: int | None = None
        if "position" in document:
            n = document["position"]
            if isinstance(n, JsonNumber):
                position = _int64_of(n)
            del document["position"]
        document["id"] = id
        try:
            entry = rule_entry_from(document)
        except Exception as error:
            raise err_invalid_request(f"rule `{id}`: {_message_of(error)}") from error
        report = payments.put_routing_rule(entry, position, actor, tctx)
        return _admin_json(200 if report_is_ok(report) else 422, report_json(report))
    except Exception as error:
        return _admin_error(error)


# ---- routing commands --------------------------------------------------------------------------


class SimulateRoutingCommand:
    """egypay:routing:simulate shows which gateways the routing rules pick for a payment, and why.
    It writes nothing."""

    def __init__(self, e: Egypay) -> None:
        self.e = e

    def name(self) -> str:
        return "egypay:routing:simulate"

    def description(self) -> str:
        return "Show which gateways the routing rules pick for a payment, and why"

    def flags(self) -> list[FlagSpec]:
        spec = _commands.FlagSpec
        return [
            spec(name="amount", kind="string"),
            spec(name="currency", kind="string", default="EGP"),
            spec(name="country", kind="string"),
            spec(name="billing-country", kind="string"),
            spec(name="ip-country", kind="string"),
            spec(name="group", kind="list"),
            spec(name="channel", kind="string"),
            spec(name="purpose", kind="string"),
            spec(name="method", kind="list"),
            spec(name="tenant", kind="string"),
            spec(name="json", kind="bool"),
        ]

    def run(self, ctx: Ctx, flags: Flags, out: Console) -> int:
        def text(name: str) -> str:
            return cast(str, flags.get(name))

        def items(name: str) -> list[str]:
            return cast(list[str], flags.get(name))

        currency = parse_currency(text("currency").upper())
        amount = money_from_decimal(text("amount"), currency)
        routing_context = with_methods(new_context(amount), *items("method"))
        signals = dataclasses.replace(routing_context.country_signals)
        if text("country") != "":
            signals.explicit = text("country")
        if text("billing-country") != "":
            signals.billing = text("billing-country")
        if text("ip-country") != "":
            signals.ip = text("ip-country")
        routing_context.country_signals = signals
        for group in items("group"):
            with_group(routing_context, group)
        if text("channel") != "":
            with_channel(routing_context, text("channel"))
        if text("purpose") != "":
            with_purpose(routing_context, text("purpose"))
        tenant = text("tenant")
        octx, payments = _commands.in_owner(self.e, ctx, tenant)
        decision = payments.simulate(routing_context, octx)
        if flags.get("json") is True:
            out.line(marshal_indent(decision_json(decision)))
            return 1 if decision.error is not None else 0
        rule = decision.route_rule if decision.route_rule is not None else "(default route)"
        rules_hash = decision.rules_hash[:12] if len(decision.rules_hash) > 12 else decision.rules_hash
        country = decision.country.value if decision.country.value is not None else "unknown"
        out.line(f"{_commands.scope_label(tenant)}: rule {rule} (rules {rules_hash}), country {country}")
        rows: list[list[str]] = []
        for candidate in decision.candidates:
            shown = (
                money_decimal(candidate.amount) + " " + candidate.amount.currency
                if candidate.amount is not None
                else ""
            )
            rows.append([candidate.gateway, candidate.role, shown])
        out.table(["Gateway", "Role", "Amount"], rows)
        for dropped in decision.dropped:
            out.warn(f"dropped {dropped.gateway}: {dropped.reason or ''}")
        if decision.error is not None:
            out.error(decision.error)
            return 1
        return 0


class ValidateRoutingCommand:
    """egypay:routing:validate validates the routing rules against each scope's live gateways."""

    def __init__(self, e: Egypay) -> None:
        self.e = e

    def name(self) -> str:
        return "egypay:routing:validate"

    def description(self) -> str:
        return "Validate the routing rules against each scope's live gateways"

    def flags(self) -> list[FlagSpec]:
        return list(_commands.SCOPE_FLAGS)

    def run(self, ctx: Ctx, flags: Flags, out: Console) -> int:
        keys = _commands.scope_keys(self.e, ctx, flags)
        failures = 0
        for key in keys:
            octx, payments = _commands.in_owner(self.e, ctx, key)
            try:
                report = payments.validate_routing_rules(octx)
            except Exception as error:
                out.error(f"{_commands.scope_label(key)}: {_message_of(error)}")
                failures += 1
                continue

            def describe(d: Diagnostic, key: str = key) -> str:
                return f"{_commands.scope_label(key)}: {d.code} {d.rule if d.rule is not None else '-'}: {d.message}"

            for d in report.errors:
                out.error(describe(d))
            for d in report.warnings:
                out.warn(describe(d))
            if report_is_ok(report):
                out.line(f"{_commands.scope_label(key)}: ok ({len(report.warnings)} warnings)")
            else:
                failures += 1
        return 1 if failures > 0 else 0


class ExportRoutingCommand:
    """egypay:routing:export prints the rule set that routes exactly as the current (0.2) route
    does."""

    def __init__(self, e: Egypay) -> None:
        self.e = e

    def name(self) -> str:
        return "egypay:routing:export"

    def description(self) -> str:
        return "Print the rule set that routes exactly as the current route does"

    def flags(self) -> list[FlagSpec]:
        return [_commands.FlagSpec(name="tenant", kind="string")]

    def run(self, ctx: Ctx, flags: Flags, out: Console) -> int:
        octx, payments = _commands.in_owner(self.e, ctx, cast(str, flags.get("tenant")))
        rules = payments.export_routing_rules(octx)
        out.line(marshal_indent(_sorted_maps(rule_set_json_value(rules))))
        return 0


_routes.register_routing_admin(serve_routing_admin)
_commands.register_command(SimulateRoutingCommand)
_commands.register_command(ValidateRoutingCommand)
_commands.register_command(ExportRoutingCommand)


__all__ = [
    "ExportRoutingCommand",
    "SimulateRoutingCommand",
    "ValidateRoutingCommand",
    "decision_json",
    "delete_routing_rule",
    "diagnostic_json",
    "export_routing_rules",
    "marshal_indent",
    "merged_rules_json",
    "put_routing_rule",
    "report_json",
    "serve_routing_admin",
    "validate_routing_rules",
    "validate_rule_set",
]
