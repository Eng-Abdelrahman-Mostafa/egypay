"""Routing with rules: the decision taken for an intent, the exchange rates locked for it, and the
attempts it starts.

With no routing rules anywhere, nothing here runs: routing is exactly 0.2's. With rules, an
intent's plan (which rules matched, the route, the constraints, the resolved country) is taken
once, stored on the intent, and reused by every later call; the facts of the moment (circuits,
credentials, rates) are applied again each time. Rates are locked per intent and currency for
EGYPAY_FX_QUOTE_TTL seconds.
"""

from __future__ import annotations

import copy
import re
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from typing import TYPE_CHECKING

from egypay import intents as _intents
from egypay.fx import Rate, Rounding, new_rate
from egypay.gateway.checkout import CheckoutRequest, new_reference
from egypay.gateway.config import missing_keys
from egypay.gateway.ctx import Ctx, background
from egypay.gateway.ctx import now as ctx_now
from egypay.gateway.errors import err_config, err_no_gateway, err_not_allowed, err_unavailable
from egypay.gateway.json import decode_json, encode_json, to_value
from egypay.gateway.money import Money, parse_currency
from egypay.gateway.scope import CENTRAL_OWNER, Owner
from egypay.routing import (
    Candidate,
    Decision,
    EvaluateOptions,
    FxFacts,
    GatewayFact,
    GatewayFacts,
    Limit,
    MergedRules,
    Plan,
    RoutingContext,
    RuleLayer,
    context_from_request,
    decision_candidate,
    decision_route,
    gateway_facts_local_currency,
    limit_stricter,
    merge,
    merged_rules_is_legacy,
    new_limit,
    plan_fixed_currencies,
    plan_for,
    plan_from_value,
    plan_json,
    refilter,
)
from egypay.routing.routing import SkippedGateway
from egypay.store import intents as _intents_store

if TYPE_CHECKING:
    from egypay.intents import GatewayOption
    from egypay.payments import Payments, StartedPayment
    from egypay.routing.rules import MoneySpec
    from egypay.store.intents import PaymentIntent, Quote
    from egypay.store.store import NewTransaction


@dataclass
class RoutedColumns:
    """What a rules-routed attempt records besides a plain one."""

    base_amount: Money | None = None
    fx_quote_id: int | None = None
    routing_rule: str | None = None


def fill_routed(c: RoutedColumns | None, n: NewTransaction, intent: PaymentIntent | None) -> None:
    """Copy the columns (and the intent) onto a new transaction; None columns add only the
    intent."""
    if intent is not None:
        n.intent_id = intent.id
    if c is None:
        return
    n.base_amount = c.base_amount
    n.fx_quote_id = c.fx_quote_id
    n.routing_rule = c.routing_rule


@dataclass
class _LockedQuote:
    currency: str
    id: int
    reference: str


@dataclass
class _IntentRouting:
    """The routing state of an intent, ready to use."""

    plan: Plan
    decision: Decision
    quotes: list[_LockedQuote]


def _quote_for(r: _IntentRouting, currency: str) -> _LockedQuote | None:
    for q in r.quotes:
        if q.currency == currency:
            return q
    return None


def _columns(r: _IntentRouting, intent: PaymentIntent, candidate: Candidate) -> RoutedColumns:
    out = RoutedColumns(base_amount=None, fx_quote_id=None, routing_rule=r.decision.route_rule)
    if candidate.currency != intent.amount.currency:
        out.base_amount = intent.amount
        quote = _quote_for(r, candidate.currency)
        if quote is not None:
            out.fx_quote_id = quote.id
    return out


def _quote_rate(q: Quote) -> Rate | None:
    try:
        rate = new_rate(
            parse_currency(q.base_currency), parse_currency(q.presentment_currency), q.rate, q.per
        )
    except Exception:
        return None
    if q.rate_date is not None:
        rate.on = q.rate_date
    rate.provider = q.rate_provider
    return rate


def _equal_fold(a: str, b: str) -> bool:
    return a.lower() == b.lower()


_INTEGER = re.compile(r"[+-]?[0-9]+")
_I64_MAX = (1 << 63) - 1
_I64_MIN = -(1 << 63)


def _clamp64(n: int) -> int | None:
    return None if n > _I64_MAX or n < _I64_MIN else n


def _spec_minor(spec: MoneySpec | None, code: str) -> int | None:
    if spec is None or not _equal_fold(spec.currency, code):
        return None
    return _clamp64(int(spec.minor)) if _INTEGER.fullmatch(spec.minor) else None


def _wrap_div(n: int, d: int) -> int:
    """Go's int64 (a*b+c)/d: the product wraps at 64 bits, the division truncates."""
    wrapped = ((n + (1 << 63)) % (1 << 64)) - (1 << 63)
    q = abs(wrapped) // abs(d)
    return q if (wrapped >= 0) == (d > 0) else -q


def rule_surcharge(plan: Plan, gateway_name: str, method: str, amount: Money) -> int:
    """A surcharge from the rules for gateway_name/method ('' = none) on amount (presentment
    currency)."""
    total = 0
    code = amount.currency
    for spec in plan.surcharge or []:
        if (
            (spec.gateway is not None and spec.gateway != gateway_name)
            or (spec.method is not None and (method == "" or spec.method != method))
            or (spec.currency is not None and not _equal_fold(spec.currency, code))
        ):
            continue
        part = 0
        if spec.bps is not None and _INTEGER.fullmatch(spec.bps):
            bps = _clamp64(int(spec.bps))
            # Half-up on the basis points, like the fee schedule.
            if bps is not None:
                part = _intents.saturating_add(part, _wrap_div(amount.minor * bps + 5_000, 10_000))
        fixed = _spec_minor(spec.fixed, code)
        if fixed is not None:
            part = _intents.saturating_add(part, fixed)
        minimum = _spec_minor(spec.min, code)
        if minimum is not None:
            part = max(part, minimum)
        maximum = _spec_minor(spec.max, code)
        if maximum is not None:
            part = min(part, maximum)
        total = _intents.saturating_add(total, max(part, 0))
    return total


def _request_kinds(request: CheckoutRequest) -> list[str]:
    return [m.type for m in request.methods]


def _scope_name(owner: Owner) -> str:
    return "central" if owner == CENTRAL_OWNER else "tenant"


def rule_layers(p: Payments, ctx: Ctx, owner: Owner) -> list[RuleLayer]:
    """The routing rule layers for owner from every source: the central ones, and for a tenant
    its own (internal)."""
    sources = p.e.rules_sources()
    owners: list[Owner] = [CENTRAL_OWNER]
    if owner != CENTRAL_OWNER:
        owners.append(owner)
    layers: list[RuleLayer] = []
    for layer_owner in owners:
        for source in sources:
            sctx = p.in_(ctx, layer_owner) if source.uses_storage() else ctx
            layers.extend(source.rules(sctx, layer_owner))
    return layers


def routing_rules(p: Payments, ctx: Ctx = background) -> MergedRules:
    """The merged routing rules of p's scope (locked central rules, then the tenant's, then the
    rest of the central ones). With none anywhere, the result is legacy and routing is exactly
    0.2's. A source's error (configured rules that don't parse) fails closed."""
    return _merged_rules(p, ctx, p.owner(ctx))


def _merged_rules(p: Payments, ctx: Ctx, owner: Owner) -> MergedRules:
    layers = rule_layers(p, ctx, owner)
    merged, diagnostics = merge(layers)
    for d in diagnostics:
        p.e.log().warn("egypay routing rules: " + d.message, {"code": d.code})
    return merged


def gateway_facts(p: Payments, ctx: Ctx, owner: Owner) -> GatewayFacts:
    """What every gateway of owner can do now (internal)."""
    config = p.e.config()
    facts = GatewayFacts(
        gateways={},
        rates=[],
        fx=FxFacts(rounding=config.routing.fx.rounding, markup_bps=config.routing.fx.markup_bps),
        settings_route=[],
        country_currency={},
    )
    s = p.e.owner_settings(owner, ctx)
    if s is not None:
        facts.settings_route = s.route_order().gateways()
    elif len(config.routing.route) == 0:
        facts.settings_route = [config.default]
    else:
        facts.settings_route = list(config.routing.route)
    names = list(facts.settings_route)
    for name in sorted(config.drivers.keys()):
        if name not in names:
            names.append(name)
    for name in names:
        try:
            driver = p.driver_for(owner, name, ctx)
        except Exception:
            continue
        dc = driver.config()
        caps = driver.capabilities()
        allowed = dc.methods() or []
        configured = dc.currencies() or []
        currencies: list[str] | None
        if caps.currencies.currencies is None and len(configured) == 0:
            currencies = None
        elif caps.currencies.currencies is None:
            currencies = list(configured)
        elif len(configured) == 0:
            currencies = list(caps.currencies.currencies)
        else:
            currencies = [c for c in caps.currencies.currencies if c in configured]
        limits: dict[str, Limit] = {}
        for currency, minimum in caps.currencies.minimums.items():
            limits[currency] = new_limit(minimum, None)
        # min_minor/max_minor are in the gateway's own currency (limits_currency, else its single
        # configured currency, else EGP as in 0.2).
        min_minor = dc.min_minor()
        max_minor = dc.max_minor()
        if min_minor is not None or max_minor is not None:
            limits_currency = "EGP"
            v = dc.get("limits_currency")
            if v is not None and v != "":
                limits_currency = v.upper()
            elif len(configured) == 1:
                limits_currency = configured[0]
            limit = new_limit(min_minor, max_minor)
            existing = limits.get(limits_currency)
            if existing is not None:
                limit = limit_stricter(existing, limit)
            limits[limits_currency] = limit
        methods = [m for m in caps.methods if len(allowed) == 0 or m in allowed]
        granularity = {c: str(step) for c, step in caps.currencies.granularity.items()}
        fact = GatewayFact(
            driver=dc.driver,
            configured=len(missing_keys(driver.gateway().config_keys(), dc)) == 0,
            enabled=dc.is_enabled(),
            circuit_open=not driver.circuit_closed(ctx),
            methods=methods,
            currencies=currencies,
            method_currencies=caps.currencies.method_currencies,
            limits=limits,
            granularity=granularity,
            default_currency=None,
            label=dc.label(),
        )
        default_currency = dc.get("currency")
        if default_currency is not None and default_currency != "":
            fact.default_currency = default_currency.upper()
        facts.gateways[name] = fact
    return facts


def _parse_plan(text: str) -> Plan:
    return plan_from_value(to_value(decode_json(text)))


def _date_only(at: datetime) -> str:
    return at.astimezone(UTC).strftime("%Y-%m-%d")


def _routing_for(
    p: Payments,
    ctx: Ctx,
    owner: Owner,
    intent: PaymentIntent,
    routing_context: RoutingContext | None,
    methods: list[str],
) -> _IntentRouting | None:
    """The routing of an open intent: its stored plan (taken now when it has none and the scope
    has rules), with today's facts and the rates locked for it. None: no rules, 0.2 routing."""
    template = _intents.intent_template(intent)

    def context_for() -> RoutingContext:
        c = copy.copy(routing_context) if routing_context is not None else context_from_request(template)
        c.amount = intent.amount
        return c

    if intent.routing_decision is not None:
        try:
            plan = _parse_plan(intent.routing_decision)
        except Exception as error:
            raise err_config(f"intent {intent.reference} routing: {error}") from error
        current = context_for()
    else:
        rules = _merged_rules(p, ctx, owner)
        if merged_rules_is_legacy(rules):
            return None
        current = context_for()
        if current.scope is None:
            current.scope = _scope_name(owner)
        plan = plan_for(rules, current, ctx_now(ctx), EvaluateOptions())
        plan = _store_plan(p, ctx, owner, intent, plan)
    if plan.legacy:
        return None
    if len(methods) > 0:
        current.methods = list(methods)
    facts = gateway_facts(p, ctx, owner)
    quotes = _lock_rates(p, ctx, owner, intent, plan, facts)
    decision = refilter(plan, current, facts)

    def set_quote(candidates: list[Candidate]) -> None:
        for candidate in candidates:
            if candidate.rate is None:
                continue
            for q in quotes:
                if q.currency == candidate.currency:
                    candidate.quote = q.reference
                    break

    set_quote(decision.candidates)
    set_quote(decision.dropped)
    return _IntentRouting(plan=plan, decision=decision, quotes=quotes)


def _store_plan(p: Payments, ctx: Ctx, owner: Owner, intent: PaymentIntent, plan: Plan) -> Plan:
    """Store plan on the intent unless another request stored one first (that one wins)."""
    text = encode_json(plan_json(plan), sort_keys=False)
    context_text = encode_json(plan.context)
    stored = _intents_store.store_plan(
        p.in_(ctx, owner), intent.id, text, plan.rules_hash, plan.country.value, context_text
    )
    if stored is None or stored.routing_decision is None:
        return plan
    try:
        return _parse_plan(stored.routing_decision)
    except Exception as error:
        raise err_config(f"intent routing: {error}") from error


def _wanted_currencies(plan: Plan, facts: GatewayFacts) -> list[str]:
    wanted = plan_fixed_currencies(plan)
    if plan.country.value is not None:
        local = gateway_facts_local_currency(facts, plan.country.value)
        if local is not None and local not in wanted:
            wanted.append(local)
            wanted.sort()
    return wanted


def _lock_rates(
    p: Payments, ctx: Ctx, owner: Owner, intent: PaymentIntent, plan: Plan, facts: GatewayFacts
) -> list[_LockedQuote]:
    """Lock (or reuse) a rate from the intent's currency to every currency the plan may present
    in, and put them in facts."""
    base = intent.amount.currency
    wanted = [c for c in _wanted_currencies(plan, facts) if c != base]
    out: list[_LockedQuote] = []
    if len(wanted) == 0:
        return out
    rates = p.e.rates()
    settings = p.e.config().routing.fx
    sctx = p.in_(ctx, owner)
    at = ctx_now(ctx)
    today = _date_only(at)
    for currency in wanted:
        try:
            to = parse_currency(currency)
        except Exception:
            continue
        latest = _intents_store.latest_quote(sctx, owner, intent.id, currency)
        if latest is not None and latest.expires_at > at:
            reused = _quote_rate(latest)
            if reused is not None:
                facts.rates.append(reused)
                out.append(_LockedQuote(currency=currency, id=latest.id, reference=latest.reference))
                continue
        rate = rates.rate(ctx, base, to, today)
        if rate is None:
            continue
        generation = latest.generation + 1 if latest is not None else 1
        markup = plan.markup_bps if plan.markup_bps is not None else settings.markup_bps
        rounding = settings.rounding or Rounding.HALF_UP
        # A concurrent request may insert the same generation first: its quote wins.
        quote = _insert_quote(
            sctx,
            tenant_id=owner,
            reference="fxq_" + new_reference()[4:],
            intent_id=intent.id,
            generation=generation,
            base_minor=intent.amount.minor,
            base_currency=base,
            presentment_currency=currency,
            rate=rate.rate,
            per=rate.per,
            rate_date=rate.on,
            rate_provider=rate.provider,
            rounding=str(rounding),
            markup_bps=markup,
            expires_at=at + timedelta(seconds=max(settings.quote_ttl_seconds, 60)),
        )
        if quote is not None:
            stored = _quote_rate(quote)
            if stored is not None:
                facts.rates.append(stored)
                out.append(_LockedQuote(currency=currency, id=quote.id, reference=quote.reference))
    return out


def _insert_quote(
    ctx: Ctx,
    *,
    tenant_id: str,
    reference: str,
    intent_id: int,
    generation: int,
    base_minor: int,
    base_currency: str,
    presentment_currency: str,
    rate: str,
    per: str,
    rate_date: str | None,
    rate_provider: str,
    rounding: str,
    markup_bps: int,
    expires_at: datetime,
) -> Quote | None:
    """store.intents.insert_quote with a quote that has no id yet (TS: Omit<Quote, 'id'>)."""
    return _intents_store.insert_quote(
        ctx,
        _intents_store.Quote(
            id=0,
            tenant_id=tenant_id,
            reference=reference,
            intent_id=intent_id,
            generation=generation,
            base_minor=base_minor,
            base_currency=base_currency,
            presentment_currency=presentment_currency,
            rate=rate,
            per=per,
            rate_date=rate_date,
            rate_provider=rate_provider,
            rounding=rounding,
            markup_bps=markup_bps,
            expires_at=expires_at,
        ),
    )


def decision(p: Payments, intent_reference: str, ctx: Ctx = background) -> Decision | None:
    """The routing decision of an intent with today's facts (with its trace); None when the scope
    has no rules."""
    intent = _intents.intent_or_fail(p, ctx, intent_reference)
    r = _routing_for(p, ctx, p.owner(ctx), intent, None, [])
    return None if r is None else r.decision


def refresh_decision(
    p: Payments,
    intent_reference: str,
    routing_context: RoutingContext | None = None,
    ctx: Ctx = background,
) -> Decision | None:
    """Take the intent's routing decision again with the current rules (after a rules change, or
    a new country signal). Refused while an attempt is in doubt."""
    intent = _intents.intent_or_fail(p, ctx, intent_reference)
    _intents.require_open(intent)
    owner = p.owner(ctx)
    # An attempt without a page (being created, or timed out) blocks any change.
    _intents.reusable_attempt(p, ctx, owner, intent, "", None)
    _intents_store.update_intent(p.in_(ctx, owner), intent.id, {"routing_decision": None, "rules_hash": None})
    intent = _intents.intent_or_fail(p, ctx, intent_reference)
    r = _routing_for(p, ctx, owner, intent, routing_context, [])
    return None if r is None else r.decision


def simulate(p: Payments, routing_context: RoutingContext, ctx: Ctx = background) -> Decision:
    """Evaluate the scope's rules for routing_context without storing anything (a dry run; rates
    come from the rate source, unlocked)."""
    owner = p.owner(ctx)
    rules = _merged_rules(p, ctx, owner)
    c = copy.copy(routing_context)
    if c.scope is None:
        c.scope = _scope_name(owner)
    plan = plan_for(rules, c, ctx_now(ctx), EvaluateOptions(verbose=True))
    facts = gateway_facts(p, ctx, owner)
    wanted = _wanted_currencies(plan, facts)
    rates = p.e.rates()
    today = _date_only(ctx_now(ctx))
    for currency in wanted:
        try:
            to = parse_currency(currency)
        except Exception:
            continue
        if to == c.amount.currency:
            continue
        rate = rates.rate(ctx, c.amount.currency, to, today)
        if rate is not None:
            facts.rates.append(rate)
    return refilter(plan, c, facts)


def _reload_intent(p: Payments, ctx: Ctx, owner: Owner, intent: PaymentIntent) -> PaymentIntent:
    """The intent with intent's id, falling back to intent."""
    return _intents_store.find_intent_id(p.in_(ctx, owner), intent.id) or intent


def checkout_by_rules(
    p: Payments,
    ctx: Ctx,
    owner: Owner,
    intent: PaymentIntent,
    request: CheckoutRequest,
    routing_context: RoutingContext | None,
) -> StartedPayment | None:
    """The rules path of a routed checkout; None when the scope has no rules (internal)."""
    r = _routing_for(p, ctx, owner, intent, routing_context, _request_kinds(request))
    if r is None:
        return None
    template = _intents.intent_template(intent)
    template.methods = list(request.methods)
    skipped: list[SkippedGateway] = []
    last_error: Exception | None = None
    for candidate in decision_route(r.decision):
        attempt = _intents.clone_request(template)
        attempt.reference = new_reference()
        amount = candidate.amount if candidate.amount is not None else intent.amount
        extra = rule_surcharge(r.plan, candidate.gateway, "", amount)
        attempt.amount = Money(_intents.saturating_add(amount.minor, extra), amount.currency)
        if extra > 0:
            attempt.metadata["egypay_surcharge_minor"] = extra
        if r.decision.route_rule is not None:
            attempt.metadata["egypay_routing_rule"] = r.decision.route_rule
        reference = attempt.reference
        try:
            started = p.start_attempt(
                ctx, owner, candidate.gateway, attempt, intent, None, _columns(r, intent, candidate)
            )
        except Exception as error:
            if not _intents.allows_failover(error):
                raise
            p.e.log().warn(
                "egypay routed past a gateway", {"gateway": candidate.gateway, "error": str(error)}
            )
            skipped.append(_intents.skipped_gateway(p, ctx, owner, candidate.gateway, reference, error))
            last_error = error
            continue
        return _intents.with_intent(started, _reload_intent(p, ctx, owner, intent), skipped)
    if last_error is not None:
        raise last_error
    raise err_no_gateway()


def execute_by_rules(
    p: Payments,
    ctx: Ctx,
    owner: Owner,
    intent: PaymentIntent,
    request: CheckoutRequest,
    gateway_name: str,
    method: str,
) -> StartedPayment | None:
    """The rules path of execute: the chosen gateway must be in the decision (internal)."""
    r = _routing_for(p, ctx, owner, intent, None, [method] if method != "" else [])
    if r is None:
        return None
    if gateway_name in r.plan.deny:
        raise err_not_allowed(gateway_name, "denied by rule " + r.plan.deny[gateway_name])
    if r.plan.allow_only is not None and gateway_name not in r.plan.allow_only:
        raise err_not_allowed(gateway_name, "not in the rules' allow-list")
    candidate = decision_candidate(r.decision, gateway_name)
    if candidate is None:
        for dropped in r.decision.dropped:
            if dropped.gateway == gateway_name:
                raise err_unavailable(gateway_name, dropped.reason or "")
        raise err_not_allowed(gateway_name, "not offered for this intent")
    amount = candidate.amount if candidate.amount is not None else intent.amount
    extra = _intents.saturating_add(
        p.e.fees().surcharge_for(gateway_name, amount, method).minor,
        rule_surcharge(r.plan, gateway_name, method, amount),
    )
    request.amount = Money(_intents.saturating_add(amount.minor, extra), amount.currency)
    if extra > 0:
        request.metadata["egypay_surcharge_minor"] = extra
    if r.decision.route_rule is not None:
        request.metadata["egypay_routing_rule"] = r.decision.route_rule
    started = p.start_attempt(ctx, owner, gateway_name, request, intent, None, _columns(r, intent, candidate))
    return _intents.with_intent(started, _reload_intent(p, ctx, owner, intent))


def options_by_rules(
    p: Payments, ctx: Ctx, owner: Owner, intent: PaymentIntent
) -> list[GatewayOption] | None:
    """The picker rows of the rules path; None when the scope has no rules (internal)."""
    r = _routing_for(p, ctx, owner, intent, None, [])
    if r is None:
        return None
    schedule = p.e.fees()
    out: list[GatewayOption] = []
    is_open = intent.status == "open"
    for candidate in [*r.decision.candidates, *r.decision.dropped]:
        if candidate.reason == "not_configured":
            continue
        try:
            driver = p.driver_for(owner, candidate.gateway, ctx)
        except Exception:
            continue
        config = driver.config()
        amount = candidate.amount if candidate.amount is not None else intent.amount
        methods = candidate.methods if len(candidate.methods) > 0 else list(driver.capabilities().methods)
        for method in methods:
            extra = _intents.saturating_add(
                schedule.surcharge_for(candidate.gateway, amount, method).minor,
                rule_surcharge(r.plan, candidate.gateway, method, amount),
            )
            total = Money(_intents.saturating_add(amount.minor, extra), amount.currency)
            reason = candidate.reason
            if reason is None and not is_open:
                reason = "the intent is " + intent.status
            option = _intents.GatewayOption(
                gateway=candidate.gateway,
                driver=config.driver,
                label=candidate.label if candidate.label is not None else config.label(),
                logo=config.logo(),
                method=method,
                total=total,
                surcharge=Money(extra, amount.currency),
                fees=schedule.quote(candidate.gateway, total, method, False),
                min=None,
                max=None,
                available=candidate.available and is_open,
                reason=reason,
                provider_method=None,
                provider_charge=None,
                provider_label=None,
                role=candidate.role,
            )
            if candidate.rate is not None:
                option.rate = candidate.rate
            if amount.currency != intent.amount.currency:
                option.base_amount = intent.amount
            out.append(option)
    return out


__all__ = [
    "RoutedColumns",
    "checkout_by_rules",
    "decision",
    "execute_by_rules",
    "fill_routed",
    "gateway_facts",
    "options_by_rules",
    "refresh_decision",
    "routing_rules",
    "rule_layers",
    "rule_surcharge",
    "simulate",
]
