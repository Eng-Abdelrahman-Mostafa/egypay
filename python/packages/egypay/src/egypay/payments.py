"""The payment service: checkouts, inquiries, refunds, voids, captures, cancellations, manual
marks and reconciliation, kept in step with the providers."""

from __future__ import annotations

import hashlib
import re
from collections.abc import Callable
from dataclasses import dataclass, field
from datetime import timedelta
from typing import TYPE_CHECKING, Any, Literal

from egypay.gateway._strings import js_trim
from egypay.gateway.checkout import (
    Action,
    Checkout,
    CheckoutRequest,
    checkout_frontend,
    primary_method,
    random_token,
    validate_checkout_request,
)
from egypay.gateway.ctx import Ctx, background
from egypay.gateway.errors import (
    EgypayError,
    err_circuit_open,
    err_framework,
    err_idempotency_conflict,
    err_invalid_request,
    err_invalid_state,
    err_not_found,
    err_provider,
    err_refund_exceeds_paid,
    err_unsupported,
)
from egypay.gateway.gateway import (
    IncomingRequest,
    Inquiry,
    OperationResult,
    OperationStatus,
    RefundRequest,
    WebhookEvent,
    supports,
)
from egypay.gateway.json import to_value
from egypay.gateway.method import Method, method_json
from egypay.gateway.money import Money, money_decimal
from egypay.gateway.scope import CENTRAL_OWNER, Owner, Scope
from egypay.gateway.status import Status, can_transition, is_paid
from egypay.store import store

if TYPE_CHECKING:
    from egypay.cards import SavedCard
    from egypay.gateway.config import AmountPolicy
    from egypay.gateway.gateway import CardToken
    from egypay.intents import GatewayOption, Selection
    from egypay.manager import Driver, Egypay
    from egypay.outbox import DeliveryReport, OutboxRows
    from egypay.payouts import Payouts
    from egypay.routed import RoutedColumns
    from egypay.routing import Decision, MergedRules, Report, RoutingContext, RuleEntry, RuleSet
    from egypay.routing.routing import Route, SkippedGateway
    from egypay.store.intents import PaymentIntent
    from egypay.store.store import OutboxEntry, PaymentRefund, PaymentTransaction, Source, TransactionEvent
    from egypay.webhook import RetryReport, WebhookOutcome, WebhookResponse


@dataclass
class StartedPayment:
    """A checkout's outcome: the stored payment and what the frontend does next."""

    payment: PaymentTransaction
    checkout: Checkout
    replayed: bool = False
    """True when an idempotency key returned an earlier checkout."""
    intent: PaymentIntent | None = None
    """The intent the payment is an attempt of (routed checkouts and the picker)."""
    skipped: list[SkippedGateway] = field(default_factory=list)
    """The gateways a routed checkout passed over before this one, in order."""

    def frontend(self) -> dict[str, Any]:
        """What a frontend needs to continue the checkout."""
        return checkout_frontend(self.checkout)


@dataclass
class ReconcileFailure:
    """A payment reconciliation could not inquire."""

    reference: str
    error: str


@dataclass
class ReconcileReport:
    """What a reconciliation did."""

    checked: int = 0
    changed: int = 0
    failed: list[ReconcileFailure] = field(default_factory=list)


@dataclass(kw_only=True)
class Update:
    """A reported status change, from a webhook, an inquiry, an operation or a person."""

    status: Status
    raw_status: str | None = None
    amount: Money | None = None
    refunded: Money | None = None
    provider_reference: str | None = None
    transaction_id: str | None = None
    method: Method | None = None
    payload: Any = None
    source: Source
    note: str | None = None
    policy: AmountPolicy = "exact"
    card: CardToken | None = None
    payer_country: str | None = None
    settled: Money | None = None
    customer_paid: Money | None = None


def status_update(status: Status, source: Source) -> Update:
    """An update moving to status, from source, carrying nothing else (internal)."""
    return Update(status=status, source=source)


def from_inquiry(inquiry: Inquiry) -> Update:
    """What an inquiry reports, as an update (internal)."""
    return Update(
        status=inquiry.status,
        source="inquiry",
        raw_status=inquiry.raw_status,
        amount=inquiry.amount,
        refunded=inquiry.refunded,
        provider_reference=inquiry.provider_reference,
        transaction_id=inquiry.transaction_id,
        method=inquiry.method,
        payload=inquiry.raw,
        card=inquiry.card,
        payer_country=inquiry.payer_country,
        settled=inquiry.settled,
        customer_paid=inquiry.customer_paid,
    )


def from_webhook(event: WebhookEvent) -> Update:
    """What a webhook reports, as an update (internal). A refund or void event's amount is the
    refund's, not the payment's, so it is checked only for payment events."""
    u = Update(
        status=event.status,
        source="webhook",
        raw_status=event.raw_status,
        provider_reference=event.provider_reference,
        transaction_id=event.transaction_id,
        method=event.method,
        payload=event.raw,
        payer_country=event.payer_country,
    )
    if event.kind == "payment":
        u.amount = event.amount
        u.card = event.card
    return u


@dataclass
class Applied:
    """The outcome of applying an update (internal)."""

    payment: PaymentTransaction | None = None
    changed: bool = False
    mismatch: bool = False


def fingerprint(provider: str, request: CheckoutRequest) -> str:
    """What a checkout asked for, so an idempotency key reused for a different payment is
    refused: sha256 of "provider|amount minor|currency|method kinds"."""
    kinds = [m.type for m in request.methods]
    text = f"{provider}|{request.amount.minor}|{request.amount.currency}|{','.join(kinds)}"
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def _timestamp_column(status: str) -> str:
    match status:
        case "authorized":
            return "authorized_at"
        case "paid":
            return "paid_at"
        case "failed":
            return "failed_at"
        case "refunded" | "partially_refunded":
            return "refunded_at"
        case "voided":
            return "voided_at"
        case "expired":
            return "expired_at"
        case "cancelled":
            return "cancelled_at"
    return ""


def _refund_status(refunded: int, amount: int) -> Status:
    return Status.REFUNDED if refunded >= amount else Status.PARTIALLY_REFUNDED


def _message_of(error: object) -> str:
    return str(error)


def _ambiguous(error: object) -> bool:
    return isinstance(error, EgypayError) and error.is_ambiguous()


def _tenant_missing(found: object) -> bool:
    """Whether a tenant resolver's answer says there is no such tenant."""
    return found is None


class Payments:
    """Stores payments and keeps them in step with the providers. It works on one scope's records
    (the current owner by default)."""

    def __init__(self, e: Egypay, scope_value: Scope = Scope.current) -> None:
        self.e = e
        self.scope_value = scope_value

    def egypay(self) -> Egypay:
        """The manager."""
        return self.e

    def scope(self, scope: Scope) -> Payments:
        """The service on another scope's records."""
        return Payments(self.e, scope)

    def current_scope(self) -> Scope:
        """The service's scope."""
        return self.scope_value

    def owner(self, ctx: Ctx = background) -> Owner:
        """The owner the service's scope stands for in ctx."""
        from egypay import scope as _scope

        return _scope.owner_of(ctx, self.scope_value)

    def in_(self, ctx: Ctx, owner: Owner) -> Ctx:
        """ctx bound to the database owner's records live in, running as owner (internal; the TS
        ``in``, a Python keyword)."""
        from egypay import scope as _scope

        return _scope.with_tenant(self.e.storage(ctx, owner), owner)

    def _url(self, kind: str, provider: str, owner: Owner) -> str:
        config = self.e.config()
        url = config.app_url.rstrip("/") + "/" + config.prefix + "/" + kind + "/" + provider
        if owner != CENTRAL_OWNER:
            url += "/" + owner
        return url

    def webhook_url(self, provider: str, ctx: Ctx = background) -> str:
        """The webhook URL of a gateway for the service's owner."""
        return self._url("webhooks", provider, self.owner(ctx))

    def return_url(self, provider: str, ctx: Ctx = background) -> str:
        """The return URL of a gateway for the service's owner."""
        return self._url("return", provider, self.owner(ctx))

    def payouts(self) -> Payouts:
        """The payout service for this scope."""
        from egypay import payouts as _payouts

        return _payouts.Payouts(self)

    def saved_cards(self, customer: str, ctx: Ctx = background) -> list[SavedCard]:
        """The active cards saved for customer in this scope, newest first."""
        from egypay import cards as _cards

        return _cards.saved_cards(self, customer, ctx)

    def delete_saved_card(self, id: int, ctx: Ctx = background) -> None:
        """Forget a saved card (the token is erased)."""
        from egypay import cards as _cards

        _cards.delete_saved_card(self, id, ctx)

    def charge_saved_card(
        self, card_id: int, request: CheckoutRequest, ctx: Ctx = background
    ) -> StartedPayment:
        """Charge saved card card_id; the request's customer id must be the card's customer. It
        runs on the gateway that saved the card and is stored like any checkout."""
        from egypay import cards as _cards

        return _cards.charge_saved_card(self, card_id, request, ctx)

    def driver_for(self, owner: Owner, name: str, ctx: Ctx = background) -> Driver:
        """A gateway with owner's credentials (and owner's egypay settings)."""
        driver = self.e.driver_for(owner, name, ctx)
        return self.e.with_owner_settings(ctx, owner, driver)

    def checkout(self, provider: str, request: CheckoutRequest, ctx: Ctx = background) -> StartedPayment:
        """Start a payment on provider ('' for the default gateway): reserve the row, call the
        provider outside any transaction and store the outcome."""
        from egypay import scope as _scope

        owner = self.owner(ctx)
        if provider == "":
            provider = self.e.default_driver_name(_scope.with_tenant(ctx, owner))
        return self.start(ctx, owner, provider, request, None)

    def start(
        self, ctx: Ctx, owner: Owner, provider: str, request: CheckoutRequest, saved_card: CardToken | None
    ) -> StartedPayment:
        """A plain checkout (internal)."""
        return self.start_attempt(ctx, owner, provider, request, None, saved_card, None)

    def start_attempt(
        self,
        ctx: Ctx,
        owner: Owner,
        provider: str,
        request: CheckoutRequest,
        intent: PaymentIntent | None,
        saved_card: CardToken | None,
        routed: RoutedColumns | None,
    ) -> StartedPayment:
        """start for an attempt of intent (None: a plain checkout); routed carries what a
        rules-routed attempt records (internal)."""
        from egypay import cards as _cards
        from egypay import outbox as _outbox
        from egypay import routed as _routed

        validate_checkout_request(request)
        beneficiary = ""
        if request.on_behalf_of is not None:
            if owner != CENTRAL_OWNER or request.on_behalf_of == "":
                raise err_invalid_request("only the central application collects on behalf of a tenant")
            tenants = self.e.tenancy()
            if tenants is not None:
                try:
                    found = tenants.tenant(ctx, request.on_behalf_of)
                except Exception as error:
                    raise err_framework(_message_of(error), error) from error
                if _tenant_missing(found):
                    raise err_not_found(f"tenant `{request.on_behalf_of}`")
            beneficiary = request.on_behalf_of
        driver = self.driver_for(owner, provider, ctx)
        kinds = [m.type for m in request.methods]
        # A rules-routed attempt was checked against per-currency limits by the decision.
        from egypay.manager import availability

        availability(driver, request.amount, kinds, routed is None)
        if not driver.circuit_closed(ctx):
            raise err_circuit_open(provider)
        tenant = owner
        print_ = fingerprint(provider, request)
        sctx = self.in_(ctx, owner)

        if intent is None and request.idempotency_key is not None:
            key = request.idempotency_key
            existing = store.find_by_idempotency_key(sctx, tenant, key)
            if existing is not None:
                started = _replay(existing, print_, key)
                if started is not None:
                    return started
                store.remove_by_idempotency_key(sctx, tenant, key)

        if request.webhook_url is None:
            request.webhook_url = self._url("webhooks", provider, owner)
        if request.return_url is None:
            request.return_url = self._url("return", provider, owner)
        # A provider that keeps customers (Stripe) reuses the one it made for this customer.
        _cards.with_provider_customer(sctx, tenant, provider, request)
        metadata: dict[str, Any] = dict(request.metadata or {})
        save = (request.options or {}).get("save_card")
        if save is True or save == "true":
            metadata["egypay_save_card"] = True
        new_transaction = store.NewTransaction(
            tenant_id=tenant,
            provider=provider,
            driver=driver.config().driver,
            reference=request.reference,
            idempotency_key=request.idempotency_key,
            fingerprint=print_,
            amount=request.amount,
            method=primary_method(request),
            description=request.description,
            customer=to_value(request.customer),
            metadata=metadata,
            beneficiary_id=beneficiary,
        )
        _routed.fill_routed(routed, new_transaction, intent)
        id_ = store.insert_transaction(sctx, new_transaction)
        if id_ is None:
            # Lost a race on the idempotency key, or the reference is taken.
            if request.idempotency_key is not None:
                existing = store.find_by_idempotency_key(sctx, tenant, request.idempotency_key)
                if existing is not None:
                    started = _replay(existing, print_, request.idempotency_key)
                    if started is not None:
                        return started
            raise err_invalid_request(f"payment reference `{request.reference}` is already used")
        row_id: int = id_

        try:
            if saved_card is not None:
                checkout = driver.charge_saved(request, saved_card, ctx)
            else:
                checkout = driver.checkout(request, ctx)
        except Exception as error:
            try:
                self.record_failed_start(sctx, row_id, error)
            except Exception as record_error:
                self.e.log().error(
                    "egypay could not record a failed checkout",
                    {"reference": request.reference, "error": _message_of(record_error)},
                )
            raise

        settled = checkout.status in (Status.PAID, Status.AUTHORIZED)
        created = checkout.status

        def store_checkout() -> OutboxRows:
            out = _outbox.OutboxRows()
            store.update(
                sctx,
                row_id,
                {
                    "provider_reference": checkout.provider_reference,
                    "action": store.json_text(checkout.action),
                    "raw_request": store.json_text(checkout.raw_request),
                    "raw_response": store.json_text(checkout.raw_response),
                },
            )
            # A webhook may already have moved the payment on: only a payment still pending takes
            # the creation status.
            if created == Status.REQUIRES_ACTION:
                store.update_if_status(sctx, row_id, Status.PENDING, {"status": created})
            to = Status.PENDING if settled else created
            history = store.record_event(sctx, row_id, None, to, "checkout", None, None, None)
            payment = store.find_id(sctx, row_id)
            if payment is not None:
                out.mirror(sctx, payment, history)
            return out

        out = store.transaction(sctx, store_checkout)
        _outbox.deliver(self, ctx, owner, out)
        payment: PaymentTransaction | None
        if settled:
            # A charge that settled on creation (a saved card): the same checks and events as a
            # webhook.
            u = status_update(created, "checkout")
            u.policy = driver.config().amount_policy()
            u.amount = checkout.amount
            u.provider_reference = checkout.provider_reference
            payment = self.apply(ctx, owner, row_id, u).payment
        else:
            payment = store.find_id(sctx, row_id)
        if payment is None:
            raise err_not_found(f"payment `{request.reference}`")
        self.e.log().info(
            "egypay checkout stored",
            {"provider": provider, "reference": payment.reference, "status": payment.status},
        )
        return StartedPayment(payment, checkout)

    def record_failed_start(self, sctx: Ctx, id: int, cause: object) -> None:
        """Record a checkout the provider call failed (internal)."""
        message = _message_of(cause)
        unknown = _ambiguous(cause)

        def record() -> None:
            if unknown:
                store.update(sctx, id, {"last_error": message})
                store.record_event(
                    sctx,
                    id,
                    Status.PENDING,
                    Status.PENDING,
                    "checkout",
                    None,
                    "outcome unknown, left for reconciliation: " + message,
                    None,
                )
                return
            store.update(
                sctx, id, {"status": Status.FAILED, "failed_at": store.now(sctx), "last_error": message}
            )
            store.record_event(sctx, id, Status.PENDING, Status.FAILED, "checkout", None, message, None)

        store.transaction(sctx, record)

    def find(self, reference: str, ctx: Ctx = background) -> PaymentTransaction | None:
        """The payment with reference (None when there is none)."""
        owner = self.owner(ctx)
        return store.find(self.in_(ctx, owner), owner, reference)

    def find_or_fail(self, reference: str, ctx: Ctx = background) -> PaymentTransaction:
        """The payment with reference (`not_found` when there is none)."""
        payment = self.find(reference, ctx)
        if payment is None:
            raise err_not_found(f"payment `{reference}`")
        return payment

    def history(self, reference: str, ctx: Ctx = background) -> list[TransactionEvent]:
        """A payment's status history, oldest first."""
        payment = self.find_or_fail(reference, ctx)
        return store.history(self.in_(ctx, payment.tenant_id), payment.id)

    def refunds(self, reference: str, ctx: Ctx = background) -> list[PaymentRefund]:
        """A payment's refunds, oldest first."""
        payment = self.find_or_fail(reference, ctx)
        return store.refunds_of(self.in_(ctx, payment.tenant_id), payment.id)

    def outbox(self, reference: str, ctx: Ctx = background) -> list[OutboxEntry]:
        """A payment's outbox entries, oldest first."""
        payment = self.find_or_fail(reference, ctx)
        return store.outbox_for(self.in_(ctx, payment.tenant_id), payment.id)

    def sync(self, reference: str, ctx: Ctx = background) -> PaymentTransaction | None:
        """Inquire the provider and apply what it reports."""
        payment = self.find_or_fail(reference, ctx)
        return self.sync_payment(ctx, payment).payment

    def remember_ids(
        self,
        ctx: Ctx,
        payment: PaymentTransaction,
        provider_reference: str | None,
        transaction_id: str | None,
    ) -> PaymentTransaction:
        """Store the provider's ids a verified webhook named, when the payment lacks them
        (internal)."""
        values: dict[str, Any] = {}
        if payment.provider_reference is None and provider_reference is not None and provider_reference != "":
            values["provider_reference"] = provider_reference
        if payment.transaction_id is None and transaction_id is not None and transaction_id != "":
            values["transaction_id"] = transaction_id
        if len(values) == 0:
            return payment
        sctx = self.in_(ctx, payment.tenant_id)
        store.update(sctx, payment.id, values)
        found = store.find_id(sctx, payment.id)
        if found is None:
            raise err_not_found(f"payment #{payment.id}")
        return found

    def sync_payment(self, ctx: Ctx, payment: PaymentTransaction) -> Applied:
        """Inquire a payment and apply what the provider reports (internal)."""
        if store.is_mirror(payment):
            raise err_invalid_state(
                payment.reference, "a mirror", "inquired (it follows the collecting payment)"
            )
        owner = payment.tenant_id
        driver = self.driver_for(owner, payment.provider, ctx)
        inquiry = driver.inquire(store.payment_ref(payment), ctx)
        if inquiry.completion is not None and inquiry.status in (Status.PENDING, Status.REQUIRES_ACTION):
            completed = self.complete_once(ctx, owner, payment, driver)
            if completed is not None:
                inquiry = completed
        u = from_inquiry(inquiry)
        u.policy = driver.config().amount_policy()
        return self.apply(ctx, owner, payment.id, u)

    def complete_once(
        self, ctx: Ctx, owner: Owner, payment: PaymentTransaction, driver: Driver
    ) -> Inquiry | None:
        """Ask the provider to complete a payment that needs it, once (claimed under the row, so
        parallel inquiries don't complete twice)."""
        from egypay import intents as _intents

        stale_seconds = 120
        sctx = self.in_(ctx, owner)

        def claim() -> bool:
            if not _intents.intent_allows_completion(sctx, payment):
                return False
            return bool(store.claim_completion(sctx, payment.id, stale_seconds))

        claimed = store.transaction(sctx, claim)
        if not claimed:
            return None
        try:
            return driver.complete(store.payment_ref(payment), ctx)
        except Exception as error:
            if not _ambiguous(error):
                # The provider certainly did nothing: the next sync may try again.
                store.update(sctx, payment.id, {"completion_requested_at": None})
            raise

    def apply(self, ctx: Ctx, owner: Owner, id: int, u: Update) -> Applied:
        """Apply an update under the payment's row lock and deliver the events it produced
        (internal)."""
        from egypay import cards as _cards
        from egypay import outbox as _outbox

        sctx = self.in_(ctx, owner)

        def locked() -> tuple[Applied, OutboxRows]:
            result, out = apply_locked(sctx, id, u)
            _cards.keep_card(self, sctx, u, result)
            return result, out

        result, out = store.transaction(sctx, locked)
        _outbox.deliver(self, ctx, owner, out)
        return result

    def refund(self, reference: str, request: RefundRequest, ctx: Ctx = background) -> PaymentRefund:
        """Refund (part of) a payment. The amount is reserved under the payment's row before the
        provider is called, so parallel refunds never exceed it; a refund reference already used
        returns that refund."""
        payment = self.find_or_fail(reference, ctx)
        owner = payment.tenant_id
        if store.is_mirror(payment):
            raise err_invalid_state(
                payment.reference, "a mirror", "refunded here (refund the collecting payment)"
            )
        if request.amount.minor <= 0:
            raise err_invalid_request("a refund amount must be positive")
        if request.amount.currency != payment.amount.currency:
            raise err_invalid_request(
                f"a {payment.amount.currency} payment cannot be refunded in {request.amount.currency}"
            )
        if request.refund_reference == "":
            request.refund_reference = "ref_" + random_token(24)
        sctx = self.in_(ctx, owner)
        existing = store.find_refund(sctx, payment.tenant_id, request.refund_reference)
        if existing is not None:
            if existing.payment_transaction_id != payment.id or existing.amount_minor != request.amount.minor:
                raise err_idempotency_conflict(request.refund_reference)
            return existing
        driver = self.driver_for(owner, payment.provider, ctx)
        caps = driver.capabilities()
        if not supports(caps, "refund"):
            raise err_unsupported(driver.config().driver, "refund")
        refund_reference = request.refund_reference

        def reserve() -> PaymentRefund | None:
            current = store.lock(sctx, payment.id)
            if current.status not in (Status.PAID, Status.PARTIALLY_REFUNDED):
                raise err_invalid_state(current.reference, current.status, "refunded")
            refunds = store.refunds_of(sctx, current.id)
            in_flight = 0
            for r in refunds:
                if r.status == "pending":
                    in_flight += r.amount_minor
            refundable = current.amount.minor - current.refunded.minor - in_flight
            if request.amount.minor > refundable:
                raise err_refund_exceeds_paid(
                    money_decimal(request.amount),
                    money_decimal(Money(minor=max(refundable, 0), currency=current.amount.currency)),
                )
            if not caps.partial_refunds and request.amount.minor != refundable:
                raise err_invalid_request(f"`{current.provider}` only refunds the full remaining amount")
            reserved = store.insert_refund(
                sctx, current, refund_reference, refund_reference, request.amount, request.reason
            )
            if reserved is None:
                raise err_idempotency_conflict(refund_reference)
            return reserved

        held = store.transaction(sctx, reserve)
        if held is None:
            raise err_idempotency_conflict(refund_reference)
        try:
            result = driver.refund(store.payment_ref(payment), request, ctx)
        except Exception as error:
            # A timeout or an unreadable answer may hide a refund the provider made: the
            # reservation stays pending until complete_refund settles it, so a retry can't refund
            # twice. A clear refusal releases it.
            store.update_refund(
                sctx,
                held.id,
                {"status": "pending" if _ambiguous(error) else "failed", "last_error": _message_of(error)},
            )
            raise
        return self.finish_refund(ctx, owner, held, result.status, result.provider_id, result.raw)

    def complete_refund(
        self,
        refund_reference: str,
        status: OperationStatus,
        provider_id: str | None = None,
        ctx: Ctx = background,
    ) -> PaymentRefund:
        """Settle a refund whose outcome was unknown (the provider confirmed it later)."""
        owner = self.owner(ctx)
        refund = store.find_refund(self.in_(ctx, owner), owner, refund_reference)
        if refund is None:
            raise err_not_found(f"refund `{refund_reference}`")
        return self.finish_refund(ctx, owner, refund, status, provider_id, None)

    def finish_refund(
        self,
        ctx: Ctx,
        owner: Owner,
        refund: PaymentRefund,
        status: OperationStatus,
        provider_id: str | None,
        raw: Any,
    ) -> PaymentRefund:
        """Record what the provider said about a reserved refund (internal)."""
        from egypay import outbox as _outbox

        sctx = self.in_(ctx, owner)

        def finish() -> tuple[PaymentRefund, OutboxRows]:
            out = _outbox.OutboxRows()
            current = store.lock(sctx, refund.payment_transaction_id)
            stored = store.find_refund(sctx, refund.tenant_id, refund.refund_reference)
            if stored is None:
                raise err_not_found(f"refund `{refund.refund_reference}`")
            if stored.status != "pending":
                return stored, out
            values: dict[str, Any] = {}
            if provider_id is not None:
                values["provider_id"] = provider_id
            if raw is not None:
                values["raw"] = store.json_text(raw)
            match status:
                case "pending":
                    store.update_refund(sctx, stored.id, values)
                case "failed":
                    store.update_refund(sctx, stored.id, {**values, "status": "failed"})
                case "succeeded":
                    store.update_refund(sctx, stored.id, {**values, "status": "succeeded"})
                    # The refunded total is the larger of what the provider last reported and the
                    # refunds egypay recorded as succeeded; never their sum.
                    recorded = 0
                    for r in store.refunds_of(sctx, current.id):
                        if r.status == "succeeded":
                            recorded += r.amount_minor
                    refunded = min(max(current.refunded.minor, recorded), current.amount.minor)
                    next_ = _refund_status(refunded, current.amount.minor)
                    moves = can_transition(current.status, next_)
                    change: dict[str, Any] = {"refunded_minor": refunded, "refunded_at": store.now(sctx)}
                    if moves:
                        change["status"] = next_
                    store.update(sctx, current.id, change)
                    to = next_ if moves else current.status
                    amount = store.refund_amount(stored)
                    note = f"refund {stored.refund_reference} of {money_decimal(amount)}"
                    history = store.record_event(
                        sctx, current.id, current.status, to, "refund", None, note, raw
                    )
                    payment = store.find_id(sctx, current.id)
                    if payment is None:
                        raise err_not_found(f"payment #{current.id}")
                    out.status_changed(
                        sctx, payment, current.status, "refund", amount, stored.refund_reference, history
                    )
            stored = store.find_refund(sctx, refund.tenant_id, refund.refund_reference)
            if stored is None:
                raise err_not_found(f"refund `{refund.refund_reference}`")
            return stored, out

        done, out = store.transaction(sctx, finish)
        _outbox.deliver(self, ctx, owner, out)
        if done.status == "failed":
            provider = ""
            try:
                found = store.find_id(sctx, done.payment_transaction_id)
                provider = found.provider if found is not None else ""
            except Exception:
                pass  # the error names no provider
            raise err_provider(provider, 0, "", f"refund `{done.refund_reference}` failed")
        return done

    def _operate(
        self,
        ctx: Ctx,
        reference: str,
        operation: Literal["void", "capture", "cancel"],
        allowed: tuple[Status, ...],
        target: Status,
        source: Source,
        call: Callable[[Driver, PaymentTransaction], OperationResult],
    ) -> PaymentTransaction:
        payment = self.find_or_fail(reference, ctx)
        verb = "voided" if operation == "void" else "captured" if operation == "capture" else "cancelled"
        if payment.status not in allowed or store.is_mirror(payment):
            raise err_invalid_state(
                payment.reference, "a mirror" if store.is_mirror(payment) else payment.status, verb
            )
        owner = payment.tenant_id
        driver = self.driver_for(owner, payment.provider, ctx)
        result = call(driver, payment)
        match result.status:
            case "succeeded":
                u = status_update(target, source)
                u.payload = result.raw
                applied = self.apply(ctx, owner, payment.id, u)
                if applied.payment is None:
                    raise err_not_found(f"payment `{reference}`")
                return applied.payment
            case "pending":
                return payment
        raise err_provider(
            driver.config().driver, 0, "", f"the provider did not accept the {operation} request"
        )

    def void(self, reference: str, ctx: Ctx = background) -> PaymentTransaction:
        """Void an authorized or paid payment."""
        return self._operate(
            ctx,
            reference,
            "void",
            (Status.AUTHORIZED, Status.PAID),
            Status.VOIDED,
            "void",
            lambda d, payment: d.void(store.payment_ref(payment), ctx),
        )

    def capture(
        self, reference: str, amount: Money | None = None, ctx: Ctx = background
    ) -> PaymentTransaction:
        """Capture an authorized payment (amount None: all of it)."""
        return self._operate(
            ctx,
            reference,
            "capture",
            (Status.AUTHORIZED,),
            Status.PAID,
            "capture",
            lambda d, payment: d.capture(
                store.payment_ref(payment), amount if amount is not None else payment.amount, ctx
            ),
        )

    def cancel(self, reference: str, ctx: Ctx = background) -> PaymentTransaction:
        """Cancel an open payment."""
        return self._operate(
            ctx,
            reference,
            "cancel",
            (Status.PENDING, Status.REQUIRES_ACTION),
            Status.CANCELLED,
            "cancel",
            lambda d, payment: d.cancel(store.payment_ref(payment), ctx),
        )

    def mark(self, reference: str, status: Status, note: str, ctx: Ctx = background) -> PaymentTransaction:
        """Move a payment to status by hand (a payment taken at a branch...), with a note in its
        history. Only forward moves are allowed."""
        payment = self.find_or_fail(reference, ctx)
        if store.is_mirror(payment):
            raise err_invalid_state(
                payment.reference, "a mirror", "marked here (mark the collecting payment)"
            )
        if not can_transition(payment.status, status):
            raise err_invalid_state(payment.reference, payment.status, "marked " + status)
        u = status_update(status, "manual")
        u.note = note
        result = self.apply(ctx, payment.tenant_id, payment.id, u)
        if result.payment is None:
            raise err_not_found(f"payment `{reference}`")
        return result.payment

    def reconcile(self, older_than_ms: int, limit: int, ctx: Ctx = background) -> ReconcileReport:
        """Inquire open payments untouched for older_than_ms (at most limit, oldest first, no older
        than the configured maximum age), then deliver events whose delivery failed earlier."""
        owner = self.owner(ctx)
        sctx = self.in_(ctx, owner)
        at = store.now(sctx)
        before = at - timedelta(milliseconds=older_than_ms)
        max_age = min(self.e.config().reconcile_max_age_days, 36_500)
        not_before = at - timedelta(days=max_age)
        open_ = store.stale_open(sctx, before, not_before, limit, owner)
        report = ReconcileReport()
        for payment in open_:
            report.checked += 1
            try:
                result = self.sync_payment(ctx, payment)
            except Exception as error:
                store.touch(sctx, payment.id)
                report.failed.append(ReconcileFailure(payment.reference, _message_of(error)))
                continue
            if result.changed:
                report.changed += 1
            else:
                store.touch(sctx, payment.id)
        # Events whose delivery failed earlier.
        self.deliver_outbox(60_000, limit, ctx)
        return report

    # Webhooks (webhook.py).

    def handle_webhook(
        self, provider: str, request: IncomingRequest, ctx: Ctx = background
    ) -> WebhookResponse:
        """Verify a webhook for provider, store it once and apply it. The signature is checked
        before anything is looked up or stored."""
        from egypay import webhook as _webhook

        return _webhook.handle_webhook(self, ctx, provider, request)

    def handle_any_webhook(self, request: IncomingRequest, ctx: Ctx = background) -> WebhookResponse:
        """Accept a webhook on the shared callback URL: the one gateway whose signature verifies
        it (of EGYPAY_CALLBACK_GATEWAYS, or every configured gateway) takes it."""
        from egypay import webhook as _webhook

        return _webhook.handle_any_webhook(self, ctx, request)

    def process_receipt(self, id: int, ctx: Ctx = background) -> WebhookOutcome:
        """Process a stored webhook receipt (the queued job's work)."""
        from egypay import webhook as _webhook

        return _webhook.process_receipt(self, ctx, id)

    def retry_webhooks(
        self, older_than_ms: int, limit: int, max_attempts: int, ctx: Ctx = background
    ) -> RetryReport:
        """Process again the owner's receipts whose processing failed (last tried more than
        older_than_ms ago, at most limit, fewer than max_attempts tries)."""
        from egypay import webhook as _webhook

        return _webhook.retry_webhooks(self, ctx, older_than_ms, limit, max_attempts)

    # Outbox (outbox.py).

    def deliver_outbox(self, older_than_ms: int, limit: int, ctx: Ctx = background) -> DeliveryReport:
        """Deliver the service owner's events whose delivery failed (rows last touched more than
        older_than_ms ago, at most limit)."""
        from egypay import outbox as _outbox

        return _outbox.deliver_outbox(self, ctx, older_than_ms, limit)

    # Intents (intents.py) and the rules-routed checkout (routed.py).

    def create_intent(self, request: CheckoutRequest, ctx: Ctx = background) -> PaymentIntent:
        """Create an intent for request (an idempotency key returns the same intent)."""
        from egypay import intents as _intents

        return _intents.create_intent(self, request, ctx)

    def intent(self, reference: str, ctx: Ctx = background) -> PaymentIntent | None:
        """An intent of this scope by reference (None when there is none)."""
        from egypay import intents as _intents

        return _intents.find_scope_intent(self, reference, ctx)

    def attempts(self, intent_reference: str, ctx: Ctx = background) -> list[PaymentTransaction]:
        """The attempts of an intent, oldest first."""
        from egypay import intents as _intents

        return _intents.attempts(self, intent_reference, ctx)

    def cancel_intent(self, intent_reference: str, ctx: Ctx = background) -> PaymentIntent:
        """Cancel an open intent."""
        from egypay import intents as _intents

        return _intents.cancel_intent(self, intent_reference, ctx)

    def checkout_routed(
        self, request: CheckoutRequest, route: Route | None = None, ctx: Ctx = background
    ) -> StartedPayment:
        """Collect request through route's gateways (None: the configured route, or the routing
        rules)."""
        from egypay import intents as _intents

        return _intents.checkout_routed(self, request, route, ctx)

    def checkout_routed_with(
        self, request: CheckoutRequest, context: RoutingContext | None, ctx: Ctx = background
    ) -> StartedPayment:
        """Collect request with the routing rules and an explicit routing context."""
        from egypay import intents as _intents

        return _intents.checkout_routed_with(self, request, context, ctx)

    def options(self, intent_reference: str, ctx: Ctx = background) -> list[GatewayOption]:
        """Every gateway x method that could take an intent now, for a picker."""
        from egypay import intents as _intents

        return _intents.options(self, intent_reference, ctx)

    def execute(self, intent_reference: str, selection: Selection, ctx: Ctx = background) -> StartedPayment:
        """Run the customer's choice for an intent."""
        from egypay import intents as _intents

        return _intents.execute(self, intent_reference, selection, ctx)

    def refund_in_base(
        self, reference: str, base_amount: Money, request: RefundRequest, ctx: Ctx = background
    ) -> PaymentRefund:
        """Refund an amount in the intent's (base) currency."""
        from egypay import intents as _intents

        return _intents.refund_in_base(self, reference, base_amount, request, ctx)

    def routing_rules(self, ctx: Ctx = background) -> MergedRules:
        """The merged routing rules of this scope."""
        from egypay import routed as _routed

        return _routed.routing_rules(self, ctx)

    def decision(self, intent_reference: str, ctx: Ctx = background) -> Decision | None:
        """The routing decision of an intent with today's facts (None when the scope has no
        rules)."""
        from egypay import routed as _routed

        return _routed.decision(self, intent_reference, ctx)

    def refresh_decision(
        self, intent_reference: str, context: RoutingContext | None = None, ctx: Ctx = background
    ) -> Decision | None:
        """Take an intent's routing decision again with the current rules."""
        from egypay import routed as _routed

        return _routed.refresh_decision(self, intent_reference, context, ctx)

    def simulate(self, context: RoutingContext, ctx: Ctx = background) -> Decision:
        """Evaluate the scope's rules for a routing context without storing anything."""
        from egypay import routed as _routed

        return _routed.simulate(self, context, ctx)

    def validate_routing_rules(self, ctx: Ctx = background) -> Report:
        """Validate the scope's merged routing rules against its live gateways; what merging the
        layers ignored (a tenant rule naming a locked central rule) is added to the warnings."""
        from egypay import routing_admin as _admin

        return _admin.validate_routing_rules(self, ctx)

    def validate_rule_set(self, document: Any, ctx: Ctx = background) -> Report:
        """Validate a rule set document against the scope's live gateways."""
        from egypay import routing_admin as _admin

        return _admin.validate_rule_set(self, document, ctx)

    def put_routing_rule(
        self,
        entry: RuleEntry,
        position: int | None = None,
        updated_by: str | None = None,
        ctx: Ctx = background,
    ) -> Report:
        """Validate a rule and, when it has no errors, store it in the payment_routing_rules table
        for this scope (at position, None: its place or last), recording who changed it. The
        report is returned either way."""
        from egypay import routing_admin as _admin

        return _admin.put_routing_rule(self, entry, position, updated_by, ctx)

    def delete_routing_rule(self, id: str, ctx: Ctx = background) -> bool:
        """Remove a stored rule of this scope; False when there was none."""
        from egypay import routing_admin as _admin

        return _admin.delete_routing_rule(self, id, ctx)

    def export_routing_rules(self, ctx: Ctx = background) -> RuleSet:
        """The rule set that routes exactly as the current (0.2) route does."""
        from egypay import routing_admin as _admin

        return _admin.export_routing_rules(self, ctx)


def _replay(existing: PaymentTransaction, print_: str, key: str) -> StartedPayment | None:
    """Answer a checkout whose idempotency key was used before: the earlier checkout (same
    request), None to start again (the earlier one failed before reaching the provider), or an
    error."""
    if existing.fingerprint is None or existing.fingerprint != print_:
        raise err_idempotency_conflict(key)
    if existing.action is None:
        if existing.status == Status.FAILED:
            return None
        status = (
            "awaiting the provider's confirmation" if existing.last_error is not None else "being created"
        )
        raise err_invalid_state(existing.reference, status, "checked out again")
    return started_from(existing, existing.action, True)


def started_from(payment: PaymentTransaction, action: Action, replayed: bool) -> StartedPayment:
    """The checkout a stored payment stands for (internal)."""
    return StartedPayment(
        payment,
        Checkout(
            provider=payment.provider,
            reference=payment.reference,
            provider_reference=payment.provider_reference,
            status=payment.status,
            action=action,
            amount=payment.amount,
            raw_request=payment.raw_request,
            raw_response=payment.raw_response,
        ),
        replayed,
    )


def _amount_problem(current: PaymentTransaction, u: Update, settles: bool) -> str:
    if not settles:
        return ""
    checked = u.source in ("webhook", "inquiry", "checkout")
    if u.amount is None:
        return f"amount missing: the provider reported {u.status} without an amount" if checked else ""
    ok = u.amount.currency == current.amount.currency
    if ok:
        ok = (
            u.amount.minor >= current.amount.minor
            if u.policy == "at_least"
            else u.amount.minor == current.amount.minor
        )
    if ok:
        return ""
    at_least = "at least " if u.policy == "at_least" else ""
    return (
        f"amount mismatch: expected {at_least}{money_decimal(current.amount)} {current.amount.currency}, "
        f"provider reported {money_decimal(u.amount)} {u.amount.currency} as {u.status}"
    )


def apply_locked(ctx: Ctx, id: int, u: Update) -> tuple[Applied, OutboxRows]:
    """Apply an update to the payment under its row lock: the forward-only status machine, the
    amount check, refund totals, timestamps, history and outbox rows (internal)."""
    from egypay import intents as _intents
    from egypay import outbox as _outbox

    out = _outbox.OutboxRows()
    current = store.lock(ctx, id)

    def reload() -> PaymentTransaction:
        payment = store.find_id(ctx, id)
        if payment is None:
            raise err_not_found(f"payment #{id}")
        return payment

    from_ = current.status

    # Settling needs the provider's amount and currency to match the stored ones.
    settles = u.status in (Status.PAID, Status.AUTHORIZED) and can_transition(current.status, u.status)
    problem = _amount_problem(current, u, settles)
    if problem != "":
        store.update(ctx, id, {"last_error": problem})
        history = store.record_event(
            ctx, id, from_, current.status, u.source, u.raw_status, problem, u.payload
        )
        payment = reload()
        out.mismatch(ctx, payment, u, history)
        return Applied(payment, False, True), out

    values: dict[str, Any] = {}
    touched = False
    if current.provider_reference is None and u.provider_reference is not None and u.provider_reference != "":
        values["provider_reference"] = u.provider_reference
        touched = True
    if (
        u.transaction_id is not None
        and u.transaction_id != ""
        and current.transaction_id != u.transaction_id
        and (
            current.transaction_id is None
            or (u.status in (Status.PAID, Status.AUTHORIZED) and not is_paid(current.status))
        )
    ):
        values["transaction_id"] = u.transaction_id
        touched = True

    # Refund totals reported by the provider (refunds made outside egypay, or inquiries).
    target: Status = u.status
    refunded = current.refunded.minor
    if (
        u.refunded is not None
        and u.refunded.currency == current.amount.currency
        and u.refunded.minor > current.refunded.minor
    ):
        refunded = min(u.refunded.minor, current.amount.minor)
    elif u.status == Status.REFUNDED:
        if current.refunded.minor == 0:
            # Refunded outside egypay with no total reported: the provider says all of it.
            refunded = current.amount.minor
        else:
            # Some providers flag any refund as "refunded": the stored total stands.
            target = _refund_status(current.refunded.minor, current.amount.minor)
    refund_delta = refunded - current.refunded.minor
    refund_progress = refund_delta > 0 and (is_paid(current.status) or is_paid(u.status))
    if refund_progress:
        target = _refund_status(refunded, current.amount.minor)
        values["refunded_minor"] = refunded
        values["refunded_at"] = store.now(ctx)
        touched = True

    transition = can_transition(current.status, target)
    review = ""
    if transition:
        values["status"] = target
        column = _timestamp_column(target)
        if column not in ("", "refunded_at"):
            values[column] = store.now(ctx)
        if u.method is not None:
            values["method"] = store.json_text(method_json(u.method))
        if settles and u.amount is not None:
            values["paid_minor"] = u.amount.minor
        if target == Status.PAID and current.status in (Status.FAILED, Status.EXPIRED, Status.CANCELLED):
            review = f"paid after it was {current.status}: the customer may have paid twice"
        touched = True
    if (transition or touched) and u.raw_status is not None:
        values["raw_status"] = u.raw_status
    if touched:
        ok = store.update_if_status(ctx, id, current.status, values)
        if not ok:
            # Another writer changed the status between the read and this write: its change stands.
            return Applied(reload(), False, False), out

    # What the provider reports about the payer and the settlement, kept once.
    extra: dict[str, Any] = {}
    if current.payer_country is None and u.payer_country is not None:
        country = normalize_country(u.payer_country)
        if country != "":
            extra["payer_country"] = country
    if current.settled is None and u.settled is not None:
        extra["settled_minor"] = u.settled.minor
        extra["settled_currency"] = u.settled.currency
    if current.customer_paid is None and u.customer_paid is not None:
        extra["customer_paid_minor"] = u.customer_paid.minor
        extra["customer_paid_currency"] = u.customer_paid.currency
    if len(extra) > 0:
        store.update(ctx, id, extra)
    review = _intents.intent_review(ctx, current, u, transition, target, review)
    if review != "":
        store.flag_review(ctx, id, review)

    history = 0
    recorded = False
    if transition or refund_progress:
        to = target if transition else current.status
        note: str | None = None
        if u.note is not None and review != "":
            note = u.note + "; " + review
        elif u.note is not None:
            note = u.note
        elif review != "":
            note = review
        history = store.record_event(ctx, id, from_, to, u.source, u.raw_status, note, u.payload)
        recorded = True
    payment = reload()
    if recorded:
        amount = Money(minor=refund_delta, currency=current.amount.currency) if refund_delta > 0 else None
        out.status_changed(ctx, payment, current.status, u.source, amount, None, history)
        if review != "":
            out.review(ctx, payment, review, history)
    elif review != "":
        # Flagged without a status change: the history records why, and the review is announced.
        history = store.record_event(
            ctx, id, from_, current.status, u.source, u.raw_status, review, u.payload
        )
        out.review(ctx, payment, review, history)
    return Applied(payment, transition, False), out


_COUNTRY = re.compile(r"[A-Z]{2}")


def normalize_country(value: str) -> str:
    """An ISO 3166-1 alpha-2 code upper-cased ('' when it isn't one)."""
    code = js_trim(value).upper()
    return code if _COUNTRY.fullmatch(code) else ""


__all__ = [
    "Applied",
    "Payments",
    "ReconcileFailure",
    "ReconcileReport",
    "StartedPayment",
    "Update",
    "apply_locked",
    "fingerprint",
    "from_inquiry",
    "from_webhook",
    "normalize_country",
    "started_from",
    "status_update",
]
