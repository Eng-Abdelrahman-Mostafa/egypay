"""Payment intents: what is to be paid, before (and across) gateways.

Three ways to collect one intent:

  - Routed: checkout_routed tries the route's gateways in order, failing over only when the
    provider certainly holds nothing (see the routing module).
  - Picker: create_intent, then options lists every gateway x method that can take it (label,
    logo, surcharge, fees, limits) for the customer to choose, then execute runs the choice.
  - Two-step: the same calls, from a payment page that offers wallets, reference codes, cards
    and the rest after the order exists.

Every attempt is a payment of its own (its own reference, pinned to its gateway, settled only by
that gateway's verified callbacks or inquiries). The first paid attempt pays the intent; a later
paid attempt is flagged needs_review (the customer paid twice).
"""

from __future__ import annotations

import dataclasses
import hashlib
from collections.abc import Callable
from dataclasses import dataclass
from typing import TYPE_CHECKING, Any

from egypay import manager as _manager
from egypay import payments as _payments
from egypay import routed as _routed
from egypay.fees import Breakdown
from egypay.fx import FxError, Rate, refund_share
from egypay.gateway.checkout import (
    CheckoutRequest,
    checkout_request_json,
    new_reference,
    parse_checkout_request,
    validate_checkout_request,
)
from egypay.gateway.config import missing_keys
from egypay.gateway.ctx import Ctx, background
from egypay.gateway.errors import (
    EgypayError,
    err_circuit_open,
    err_config,
    err_framework,
    err_idempotency_conflict,
    err_invalid_request,
    err_invalid_state,
    err_not_found,
    err_unavailable,
)
from egypay.gateway.gateway import ProviderMethod, RefundRequest
from egypay.gateway.json import decode_json, is_object, to_value
from egypay.gateway.method import Method
from egypay.gateway.money import Money
from egypay.gateway.scope import CENTRAL_OWNER, Owner
from egypay.gateway.status import is_paid
from egypay.routing.routing import Route, SkippedGateway, new_route
from egypay.store import intents as _intents_store
from egypay.store import store

if TYPE_CHECKING:
    from egypay.manager import Driver
    from egypay.payments import Payments, StartedPayment, Update
    from egypay.routing import Role, RoutingContext
    from egypay.store.intents import PaymentIntent
    from egypay.store.store import PaymentRefund, PaymentTransaction


class Selection:
    """The customer's choice in the picker: a gateway, optionally a method, and options for the
    attempt."""

    __slots__ = ("gateway", "method", "options")

    def __init__(
        self, gateway: str, method: Method | None = None, options: dict[str, Any] | None = None
    ) -> None:
        self.gateway = gateway
        self.method = method
        self.options: dict[str, Any] = {} if options is None else options

    def with_method(self, method: Method) -> Selection:
        """Choose a method."""
        return Selection(self.gateway, method, self.options)

    def with_option(self, key: str, value: Any) -> Selection:
        """Add an option for the attempt."""
        return Selection(self.gateway, self.method, {**self.options, key: value})

    def __repr__(self) -> str:
        return f"Selection(gateway={self.gateway!r}, method={self.method!r}, options={self.options!r})"


def new_selection(gateway_name: str) -> Selection:
    """Choose gateway."""
    return Selection(gateway_name)


@dataclass
class GatewayOption:
    """One gateway x method the picker offers for an intent."""

    gateway: str
    driver: str
    label: str
    logo: str
    method: str
    """The method kind."""
    total: Money
    """What the customer pays (the amount plus the surcharge)."""
    surcharge: Money
    """What is added for this gateway and method."""
    fees: Breakdown
    """The fees on the total."""
    min: Money | None
    """The gateway's configured limits."""
    max: Money | None
    available: bool
    """Whether it can be chosen now; reason says why not."""
    reason: str | None
    provider_method: Method | None = None
    """The provider's own method, when it lists them."""
    provider_charge: Money | None = None
    """What the provider collects on top of the amount."""
    provider_label: str | None = None
    """The provider's label for the method."""
    base_amount: Money | None = None
    """The intent's amount when the total is in another currency (omitted from JSON when None)."""
    rate: Rate | None = None
    """The exchange rate used (omitted from JSON when None)."""
    role: Role | None = None
    """route or picker_only (rules routing only; omitted from JSON when None)."""

    def to_json(self) -> dict[str, Any]:
        out: dict[str, Any] = {
            "gateway": self.gateway,
            "driver": self.driver,
            "label": self.label,
            "logo": self.logo,
            "method": self.method,
            "total": self.total,
            "surcharge": self.surcharge,
            "fees": self.fees,
            "min": self.min,
            "max": self.max,
            "available": self.available,
            "reason": self.reason,
            "provider_method": self.provider_method,
            "provider_charge": self.provider_charge,
            "provider_label": self.provider_label,
        }
        if self.base_amount is not None:
            out["base_amount"] = self.base_amount
        if self.rate is not None:
            out["rate"] = self.rate
        if self.role is not None:
            out["role"] = self.role
        return out


def _intent_fingerprint(request: CheckoutRequest) -> str:
    text = f"intent|{request.amount.minor}|{request.amount.currency}"
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def allows_failover(error: object) -> bool:
    """Whether a failure proves the provider holds nothing (routing may move on; internal)."""
    return isinstance(error, EgypayError) and error.allows_failover()


def _method_kind(method: Method | None) -> str:
    return "default" if method is None else method.type


def _message_of(error: object) -> str:
    return str(error)


def with_intent(
    s: StartedPayment, intent: PaymentIntent | None, skipped: list[SkippedGateway] | None = None
) -> StartedPayment:
    """The started payment with its intent (and the gateways passed over; internal)."""
    return _payments.StartedPayment(
        s.payment, s.checkout, s.replayed, intent, s.skipped if skipped is None else skipped
    )


def create_intent(p: Payments, request: CheckoutRequest, ctx: Ctx = background) -> PaymentIntent:
    """Create an intent for request (its amount, currency, customer, items, description, metadata
    and options become every attempt's). With an idempotency key, the same key returns the same
    intent (a different amount or currency is idempotency_conflict)."""
    return _open_intent(p, ctx, p.owner(ctx), request)


def _open_intent(p: Payments, ctx: Ctx, owner: Owner, request: CheckoutRequest) -> PaymentIntent:
    validate_checkout_request(request)
    tenant = owner
    sctx = p.in_(ctx, owner)
    fingerprint = _intent_fingerprint(request)
    if request.idempotency_key is not None:
        existing = _intents_store.find_intent_by_key(sctx, tenant, request.idempotency_key)
        if existing is not None:
            if existing.fingerprint is None or existing.fingerprint != fingerprint:
                raise err_idempotency_conflict(request.idempotency_key)
            return existing
    beneficiary = ""
    if request.on_behalf_of is not None:
        if owner != CENTRAL_OWNER or request.on_behalf_of == "":
            raise err_invalid_request("only the central application collects on behalf of a tenant")
        tenants = p.e.tenancy()
        if tenants is not None:
            try:
                found = tenants.tenant(ctx, request.on_behalf_of)
            except Exception as error:
                raise err_framework(_message_of(error), error) from error
            if found is None:
                raise err_not_found(f"tenant `{request.on_behalf_of}`")
        beneficiary = request.on_behalf_of
    reference = "pi_" + new_reference()[4:]
    template = dataclasses.replace(request, reference="", idempotency_key=None)
    intent = _intents_store.insert_intent(
        sctx,
        _intents_store.NewIntent(
            tenant_id=tenant,
            reference=reference,
            idempotency_key=request.idempotency_key,
            fingerprint=fingerprint,
            amount=request.amount,
            description=request.description,
            customer=to_value(request.customer),
            items=to_value(request.items),
            metadata=request.metadata,
            template=to_value(checkout_request_json(template)),
            beneficiary_id=beneficiary,
        ),
    )
    if intent is not None:
        return intent
    # Lost a race on the idempotency key.
    key = request.idempotency_key or ""
    raced = _intents_store.find_intent_by_key(sctx, tenant, key)
    if raced is None:
        raise err_idempotency_conflict(key)
    return raced


def find_scope_intent(p: Payments, reference: str, ctx: Ctx = background) -> PaymentIntent | None:
    """An intent of p's scope by reference (None when there is none)."""
    owner = p.owner(ctx)
    return _intents_store.find_intent(p.in_(ctx, owner), owner, reference)


def intent_or_fail(p: Payments, ctx: Ctx, reference: str) -> PaymentIntent:
    """The intent with reference (`not_found` when there is none; internal)."""
    intent = find_scope_intent(p, reference, ctx)
    if intent is None:
        raise err_not_found(f"payment intent `{reference}`")
    return intent


def attempts(p: Payments, intent_reference: str, ctx: Ctx = background) -> list[PaymentTransaction]:
    """The attempts of an intent, oldest first."""
    intent = intent_or_fail(p, ctx, intent_reference)
    return _intents_store.intent_attempts(p.in_(ctx, p.owner(ctx)), intent.id)


def cancel_intent(p: Payments, intent_reference: str, ctx: Ctx = background) -> PaymentIntent:
    """Cancel an open intent (no new attempts start; attempts already started still settle, and
    a late payment is flagged for review)."""
    intent = intent_or_fail(p, ctx, intent_reference)
    sctx = p.in_(ctx, p.owner(ctx))

    def cancel() -> None:
        current = _intents_store.lock_intent(sctx, intent.id)
        if current.status == "paid":
            raise err_invalid_state(current.reference, "paid", "cancelled")
        _intents_store.update_intent(sctx, intent.id, {"status": "cancelled"})

    store.transaction(sctx, cancel)
    return intent_or_fail(p, ctx, intent_reference)


def intent_template(intent: PaymentIntent) -> CheckoutRequest:
    """The checkout request every attempt of intent starts from: a new reference, no
    idempotency key, the intent's amount (internal)."""
    try:
        request = parse_checkout_request(decode_json(intent.template))
    except Exception as error:
        raise err_config(f"intent {intent.reference}: {_message_of(error)}") from error
    request.reference = new_reference()
    request.idempotency_key = None
    request.amount = intent.amount
    if not is_object(request.metadata):
        request.metadata = {}
    if not is_object(request.options):
        request.options = {}
    return request


def clone_request(request: CheckoutRequest) -> CheckoutRequest:
    """A copy of request deep enough to change its reference, amount, methods, metadata and
    options (internal)."""
    return dataclasses.replace(
        request,
        methods=list(request.methods),
        items=list(request.items),
        metadata=dict(request.metadata),
        options=dict(request.options),
    )


def require_open(intent: PaymentIntent) -> None:
    """Refuse an intent that is not open (internal)."""
    if not _intents_store.intent_is_open(intent):
        raise err_invalid_state(intent.reference, intent.status, "paid again")


def reusable_attempt(
    p: Payments,
    ctx: Ctx,
    owner: Owner,
    intent: PaymentIntent,
    gateway_name: str | None,
    method: str | None,
) -> StartedPayment | None:
    """An attempt of intent that is still open and can be shown again (same gateway and method, a
    page or code the customer can still use). gateway_name None and method None match any
    (internal)."""
    attempt_list = _intents_store.intent_attempts(p.in_(ctx, owner), intent.id)

    def is_open(a: PaymentTransaction) -> bool:
        return a.status in ("pending", "requires_action")

    # An attempt still open without a page or code is being created, or its outcome is unknown
    # (a timeout): the provider may hold a payment, so no other attempt starts until
    # reconciliation settles it.
    for a in attempt_list:
        if is_open(a) and a.action is None:
            status = "awaiting the provider's confirmation" if a.last_error is not None else "being created"
            raise err_invalid_state(a.reference, status, "followed by another attempt of " + intent.reference)
    for a in reversed(attempt_list):
        if not is_open(a) or a.action is None:
            continue
        if gateway_name is not None and a.provider != gateway_name:
            continue
        if method is not None and _method_kind(a.method) != method:
            continue
        return with_intent(_payments.started_from(a, a.action, True), intent)
    return None


def checkout_routed(
    p: Payments, request: CheckoutRequest, route: Route | None = None, ctx: Ctx = background
) -> StartedPayment:
    """Collect request through the gateways of route (None: the owner's route setting, else
    EGYPAY_ROUTE, else the default gateway), primary first; with routing rules and no explicit
    route, the rules decide.

    A gateway is skipped when it is unavailable, and routing moves on after a failure only when
    the provider certainly holds nothing (EgypayError.allows_failover). Any other failure (a
    timeout, a server error) stops routing and is raised: the attempt stays pending for
    reconciliation, and no second gateway is charged. With an idempotency key, a repeat returns
    the open attempt instead of starting another.
    """
    return _routed_checkout(p, ctx, request, route, None)


def checkout_routed_with(
    p: Payments, request: CheckoutRequest, context: RoutingContext | None, ctx: Ctx = background
) -> StartedPayment:
    """Collect request with the scope's routing rules and an explicit routing context (country
    signals, customer groups, channel...). With no rules, this is checkout_routed."""
    return _routed_checkout(p, ctx, request, None, context)


def _routed_checkout(
    p: Payments,
    ctx: Ctx,
    request: CheckoutRequest,
    route: Route | None,
    routing_context: RoutingContext | None,
) -> StartedPayment:
    owner = p.owner(ctx)
    intent = _open_intent(p, ctx, owner, request)
    require_open(intent)
    reused = reusable_attempt(p, ctx, owner, intent, None, None)
    if reused is not None:
        return reused
    # An explicit route is 0.2 routing; without one, the scope's rules decide when it has any.
    if route is None or route.is_empty():
        started = _routed.checkout_by_rules(p, ctx, owner, intent, request, routing_context)
        if started is not None:
            return started
    chosen = route if route is not None and not route.is_empty() else settings_route(p, ctx, owner)
    template = intent_template(intent)
    template.methods = list(request.methods)
    skipped: list[SkippedGateway] = []
    last_error: Exception | None = None
    for name in chosen.gateways():
        attempt = clone_request(template)
        attempt.reference = new_reference()
        reference = attempt.reference
        try:
            started = p.start_attempt(ctx, owner, name, attempt, intent, None, None)
        except Exception as error:
            if not allows_failover(error):
                raise
            p.e.log().warn("egypay routed past a gateway", {"gateway": name, "error": _message_of(error)})
            skipped.append(skipped_gateway(p, ctx, owner, name, reference, error))
            last_error = error
            continue
        return with_intent(started, intent, skipped)
    if last_error is not None:
        raise last_error
    raise err_unavailable("route", "the route names no gateway")


def skipped_gateway(
    p: Payments, ctx: Ctx, owner: Owner, name: str, reference: str, cause: object
) -> SkippedGateway:
    """The gateway a routed checkout passed over (with its attempt's reference when one was
    stored; internal)."""
    stored = store.find(p.in_(ctx, owner), owner, reference)
    return SkippedGateway(
        gateway=name, reason=_message_of(cause), reference=reference if stored is not None else None
    )


def settings_route(p: Payments, ctx: Ctx, owner: Owner) -> Route:
    """The owner's route setting, else EGYPAY_ROUTE, else the default gateway (internal)."""
    s = p.e.owner_settings(owner, ctx)
    if s is not None:
        route: Route = s.route_order()
        return route
    config = p.e.config()
    if len(config.routing.route) == 0:
        return new_route(config.default)
    return new_route(*config.routing.route)


def _check(fn: Callable[[], None]) -> EgypayError | None:
    try:
        fn()
        return None
    except EgypayError as error:
        return error


@dataclass
class _Row:
    method: str
    listed: ProviderMethod | None


def options(p: Payments, intent_reference: str, ctx: Ctx = background) -> list[GatewayOption]:
    """Every gateway x method that could take intent_reference now, for a picker: from the
    owner's route plus every gateway with credentials for the owner, each method the gateway
    offers (and is enabled for), with its label, logo, surcharge, fees and limits. Options that are
    disabled, out of range or behind an open circuit are included with available false and the
    reason; gateways without credentials are left out."""
    intent = intent_or_fail(p, ctx, intent_reference)
    owner = p.owner(ctx)
    by_rules = _routed.options_by_rules(p, ctx, owner, intent)
    if by_rules is not None:
        return by_rules
    s = p.e.owner_settings(owner, ctx)
    config = p.e.config()
    names: list[str] = s.route_order().gateways() if s is not None else list(config.routing.route)
    for name in sorted(config.drivers.keys()):
        if name not in names:
            names.append(name)
    schedule = p.e.fees()
    out: list[GatewayOption] = []
    for name in names:
        try:
            driver = p.driver_for(owner, name, ctx)
        except Exception:
            continue
        dc = driver.config()
        # A gateway without this owner's credentials isn't an option at all.
        if len(missing_keys(driver.gateway().config_keys(), dc)) > 0:
            continue
        allowed = dc.methods() or []

        def is_allowed(kind: str, allowed: list[str] = allowed) -> bool:
            return len(allowed) == 0 or kind in allowed

        # A provider that lists its own methods (with its own customer charges) for this amount is
        # asked; when it can't answer, the static method list stands.
        closed = driver.circuit_closed(ctx)
        listed: list[ProviderMethod] = []
        if closed:
            try:
                listed = driver.gateway().provider_methods(ctx, dc, intent.amount)
            except Exception as error:
                p.e.log().warn(
                    "egypay provider method list failed", {"gateway": name, "error": _message_of(error)}
                )
                listed = []
        rows: list[_Row] = []
        if len(listed) == 0:
            for method in driver.capabilities().methods:
                if is_allowed(method):
                    rows.append(_Row(method, None))
        else:
            for item in listed:
                if is_allowed(item.method.type):
                    rows.append(_Row(item.method.type, item))
        currency = intent.amount.currency
        for r in rows:
            surcharge = schedule.surcharge_for(name, intent.amount, r.method)
            total = Money(saturating_add(intent.amount.minor, surcharge.minor), currency)

            def available(driver: Driver = driver, total: Money = total, method: str = r.method) -> None:
                _manager.availability(driver, total, [method], True)

            problem = _check(available)
            if problem is None and not closed:
                problem = err_circuit_open(name)
            is_open = _intents_store.intent_is_open(intent)
            min_minor = dc.min_minor()
            max_minor = dc.max_minor()
            if problem is not None:
                reason: str | None = problem.message
            elif not is_open:
                reason = "the intent is " + intent.status
            else:
                reason = None
            option = GatewayOption(
                gateway=name,
                driver=dc.driver,
                label=dc.label(),
                logo=dc.logo(),
                method=r.method,
                total=total,
                surcharge=surcharge,
                fees=schedule.quote(name, total, r.method, False),
                min=None if min_minor is None else Money(min_minor, currency),
                max=None if max_minor is None else Money(max_minor, currency),
                available=problem is None and is_open,
                reason=reason,
                provider_method=None,
                provider_charge=None,
                provider_label=None,
            )
            if r.listed is not None:
                option.provider_method = r.listed.method
                option.provider_label = r.listed.label
                if r.listed.total.currency == currency:
                    charge = r.listed.total.minor - intent.amount.minor
                    option.provider_charge = Money(charge if charge > 0 else 0, currency)
            out.append(option)
    return out


_I64_MAX = (1 << 63) - 1
_I64_MIN = -(1 << 63)


def saturating_add(a: int, b: int) -> int:
    """a + b, saturating at the int64 bounds (internal)."""
    total = a + b
    if total > _I64_MAX:
        return _I64_MAX
    if total < _I64_MIN:
        return _I64_MIN
    return total


def execute(
    p: Payments, intent_reference: str, selection: Selection, ctx: Ctx = background
) -> StartedPayment:
    """Run the customer's choice for intent_reference: an attempt on the chosen gateway with the
    chosen method (and the gateway's surcharge added). Choosing the same gateway and method again
    returns the open attempt instead of starting another. No failover: the customer chose this
    gateway."""
    intent = intent_or_fail(p, ctx, intent_reference)
    require_open(intent)
    owner = p.owner(ctx)
    kind = _method_kind(selection.method)
    reused = reusable_attempt(p, ctx, owner, intent, selection.gateway, kind)
    if reused is not None:
        return reused
    request = intent_template(intent)
    if selection.method is not None:
        request.methods = [selection.method]
    for k, v in selection.options.items():
        request.options[k] = v
    chosen = selection.method.type if selection.method is not None else ""
    by_rules = _routed.execute_by_rules(
        p, ctx, owner, intent, clone_request(request), selection.gateway, chosen
    )
    if by_rules is not None:
        return by_rules
    extra = p.e.fees().surcharge_for(selection.gateway, intent.amount, chosen)
    if extra.minor > 0:
        request.amount = Money(saturating_add(intent.amount.minor, extra.minor), intent.amount.currency)
        request.metadata["egypay_surcharge_minor"] = extra.minor
    started = p.start_attempt(ctx, owner, selection.gateway, request, intent, None, None)
    return with_intent(started, intent)


def intent_allows_completion(ctx: Ctx, payment: PaymentTransaction) -> bool:
    """Whether an attempt may ask its provider to complete: not when another attempt of its
    intent already won, or another live attempt claimed a completion. Call it inside the
    transaction that claims."""
    if payment.intent_id is None:
        return True
    # The payment's row first, then the intent's: the order a status report takes them in, so a
    # completion claim and a settlement of the same attempt never wait on each other.
    store.lock(ctx, payment.id)
    intent = _intents_store.lock_intent(ctx, payment.intent_id)
    if intent.paid_transaction_id is not None and intent.paid_transaction_id != payment.id:
        return False
    for other in _intents_store.intent_attempts(ctx, payment.intent_id):
        if (
            other.id != payment.id
            and other.completion_requested_at is not None
            and other.status not in ("failed", "expired", "cancelled")
        ):
            return False
    return True


def _planned_country(decision: str) -> str | None:
    try:
        plan = to_value(decode_json(decision))
    except Exception:
        return None
    if not isinstance(plan, dict) or plan.get("country_sensitive") is not True:
        return None
    country = plan.get("country")
    if not isinstance(country, dict):
        return None
    value = country.get("value")
    return value if isinstance(value, str) else None


def intent_review(
    ctx: Ctx, current: PaymentTransaction, u: Update, transition: bool, target: str, review: str
) -> str:
    """The review reason of a status report for an attempt of an intent: a payer from another
    country than the one the route was chosen for, and a second paid attempt (the first paid
    attempt pays the intent). Runs under the payment's row lock."""
    if current.intent_id is None:
        return review
    reasons = [review] if review != "" else []

    reported = "" if u.payer_country is None else _payments.normalize_country(u.payer_country)
    paid_from = ""
    if transition and target == "paid":
        paid_from = reported
        if paid_from == "" and current.payer_country is not None:
            paid_from = current.payer_country
    elif not transition and is_paid(current.status) and current.payer_country is None:
        paid_from = reported
    if paid_from != "":
        found = _intents_store.find_intent_id(ctx, current.intent_id)
        if found is not None and found.routing_decision is not None:
            routed_country = _planned_country(found.routing_decision)
            if routed_country is not None and routed_country != paid_from:
                reasons.append(f"country_mismatch: routed {routed_country}, card {paid_from}")
    if transition and target == "paid":
        intent = _intents_store.lock_intent(ctx, current.intent_id)
        if intent.paid_transaction_id is not None:
            won = intent.paid_transaction_id == current.id
        else:
            won = _intents_store.claim_intent_paid(ctx, intent.id, current.id)
        if not won:
            reasons.append(
                f"intent {intent.reference} was already paid by another attempt: the customer paid twice"
            )
    return "; ".join(reasons)


def refund_in_base(
    p: Payments,
    reference: str,
    base_amount: Money,
    request: RefundRequest,
    ctx: Ctx = background,
) -> PaymentRefund:
    """Refund an amount in the intent's (base) currency from a payment collected in another one:
    the presentment amount is the proportional share (exact, half-up), and the last refund takes
    exactly what is left so the totals match. A payment in its intent's currency is refunded as
    is."""
    payment = p.find_or_fail(reference, ctx)
    out = dataclasses.replace(request)
    if payment.base_amount is None:
        out.amount = base_amount
        refunded: PaymentRefund = p.refund(reference, out, ctx)
        return refunded
    sctx = p.in_(ctx, payment.tenant_id)
    refunds = store.refunds_of(sctx, payment.id)
    base_before = 0
    presentment_before = 0
    for item in refunds:
        if item.status == "failed" or item.refund_reference == request.refund_reference:
            continue
        if item.base_amount_minor is not None:
            base_before += item.base_amount_minor
        presentment_before += item.amount_minor
    try:
        out.amount = refund_share(
            payment.base_amount,
            payment.amount,
            base_amount,
            Money(base_before, payment.base_amount.currency),
            Money(presentment_before, payment.amount.currency),
        )
    except FxError as error:
        raise error.gateway() from error
    refund: PaymentRefund = p.refund(reference, out, ctx)
    _intents_store.set_refund_base(sctx, refund.id, base_amount.minor)
    refund.base_amount_minor = base_amount.minor
    return refund


__all__ = [
    "GatewayOption",
    "Selection",
    "allows_failover",
    "attempts",
    "cancel_intent",
    "checkout_routed",
    "checkout_routed_with",
    "clone_request",
    "create_intent",
    "execute",
    "find_scope_intent",
    "intent_allows_completion",
    "intent_or_fail",
    "intent_review",
    "intent_template",
    "new_selection",
    "options",
    "refund_in_base",
    "require_open",
    "reusable_attempt",
    "saturating_add",
    "settings_route",
    "skipped_gateway",
    "with_intent",
]
