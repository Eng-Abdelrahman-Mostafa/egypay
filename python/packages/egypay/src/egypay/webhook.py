"""Webhooks: verified, stored once (payment_webhook_receipts), then applied or queued."""

from __future__ import annotations

from dataclasses import dataclass
from datetime import timedelta
from typing import TYPE_CHECKING, Any, Literal, Protocol, TypeAlias

from egypay.gateway.ctx import Ctx, background, unix_now
from egypay.gateway.errors import Code, EgypayError, err_invalid_signature, err_not_found, err_stale_callback
from egypay.gateway.gateway import IncomingRequest, WebhookAck, WebhookEvent, supports
from egypay.gateway.json import encode_json
from egypay.gateway.scope import CENTRAL_OWNER, Owner, Scope
from egypay.store import store

if TYPE_CHECKING:
    from egypay.manager import Egypay
    from egypay.payments import Applied, Payments
    from egypay.store.store import PaymentTransaction, WebhookReceipt

_RECEIPT_STALE_SECONDS = 300
"""A webhook receipt claimed this long ago by a worker that never finished is claimed again."""

WebhookOutcomeKind: TypeAlias = Literal[
    "processed", "amount_mismatch", "queued", "duplicate", "ignored", "rejected", "failed"
]
"""What happened to a webhook."""


@dataclass
class WebhookOutcome:
    """What happened to a webhook: its kind, the payment's reference (processed, amount mismatch)
    or a reason (ignored, rejected, failed)."""

    kind: WebhookOutcomeKind
    reference: str = ""
    reason: str = ""


def _outcome(kind: WebhookOutcomeKind, *, reference: str = "", reason: str = "") -> WebhookOutcome:
    return WebhookOutcome(kind, reference, reason)


@dataclass
class WebhookResponse:
    """The HTTP answer to a webhook and what happened to it."""

    status: int
    content_type: str
    body: str
    outcome: WebhookOutcome


@dataclass
class RetryReport:
    """What retry_webhooks did: how many receipts it tried and how many succeeded."""

    tried: int = 0
    succeeded: int = 0

    def __getitem__(self, key: str) -> int:
        value: int = getattr(self, key)
        return value


class ProcessWebhook:
    """The queued processing of a stored webhook receipt."""

    def __init__(self, receipt_id: int, tenant_id: str) -> None:
        self.receipt_id = receipt_id
        self.tenant_id = tenant_id

    def to_json(self) -> dict[str, Any]:
        """The job as JSON."""
        return {"receipt_id": self.receipt_id, "tenant_id": self.tenant_id}

    def run(self, e: Egypay, ctx: Ctx = background) -> None:
        """Process the receipt with e."""
        from egypay import scope as _scope

        e.payments().scope(_scope_of_owner(self.tenant_id)).process_receipt(
            self.receipt_id, _scope.with_tenant(ctx, self.tenant_id)
        )


class JobDispatcher(Protocol):
    """Queues webhook processing (EGYPAY_WEBHOOK_QUEUE); the worker calls
    Payments.process_receipt in the job's tenant (ProcessWebhook.run)."""

    def dispatch_webhook(self, ctx: Ctx, job: ProcessWebhook, queue: str) -> None: ...


def _scope_of_owner(owner: Owner) -> Scope:
    return Scope.central if owner == CENTRAL_OWNER else Scope.tenant(owner)


def _message_of(error: object) -> str:
    return str(error)


def _reject_reason(error: object) -> str:
    if not isinstance(error, EgypayError):
        return _message_of(error)
    match error.code:
        case Code.UNKNOWN_DRIVER:
            return "unknown payment driver"
        case Code.NOT_CONFIGURED:
            return "payment driver not configured"
        case Code.MISSING_SIGNATURE:
            return "missing signature"
        case Code.INVALID_SIGNATURE:
            return "invalid signature"
        case Code.STALE_CALLBACK:
            return "stale callback"
    return error.message


def _webhook_status(error: object) -> int:
    return error.webhook_status() if isinstance(error, EgypayError) else 500


def _error_body(reason: str) -> str:
    return encode_json({"error": reason})


def _reject(p: Payments, ctx: Ctx, provider: str, owner: Owner, error: object) -> WebhookResponse:
    from egypay import events as _events
    from egypay import scope as _scope

    status = _webhook_status(error)
    reason = _reject_reason(error)
    e = p.egypay()
    e.log().warn(
        "egypay webhook rejected", {"provider": provider, "tenant": owner, "status": status, "reason": reason}
    )
    e.dispatch_logged(
        _scope.with_tenant(ctx, owner), _events.WebhookRejected(provider, owner, reason, status)
    )
    return WebhookResponse(
        status, "application/json", _error_body(reason), _outcome("rejected", reason=reason)
    )


def handle_webhook(p: Payments, ctx: Ctx, provider: str, request: IncomingRequest) -> WebhookResponse:
    """Verify a webhook for provider, store it once and apply it. The signature is checked before
    anything is looked up or stored."""
    owner = p.owner(ctx)
    try:
        ack, event = _verify(p, ctx, owner, provider, request)
    except Exception as error:
        return _reject(p, ctx, provider, owner, error)
    return _receive(p, ctx, owner, provider, "route", ack, event)


def handle_any_webhook(p: Payments, ctx: Ctx, request: IncomingRequest) -> WebhookResponse:
    """Accept a webhook on the shared callback URL: the one gateway whose signature verifies it
    (of EGYPAY_CALLBACK_GATEWAYS, or every configured gateway) takes it."""
    from egypay import config as _config

    owner = p.owner(ctx)
    config = p.egypay().config()
    candidates = (
        config.callback_gateways if len(config.callback_gateways) > 0 else _config.config_driver_names(config)
    )
    found: list[tuple[str, WebhookAck, WebhookEvent]] = []
    for name in candidates:
        # The header pre-filter only skips work; acceptance still needs a verified signature.
        try:
            driver = p.driver_for(owner, name, ctx)
            claims = driver.claims_webhook(request)
        except Exception:
            continue
        if not claims:
            continue
        try:
            ack, event = _verify(p, ctx, owner, name, request)
            found.append((name, ack, event))
        except Exception:
            pass  # not this gateway's
    if len(found) != 1:
        driver_name = "several gateways (ambiguous)" if len(found) > 1 else "no gateway"
        return _reject(p, ctx, "", owner, err_invalid_signature(driver_name))
    name, ack, event = found[0]
    return _receive(p, ctx, owner, name, "callback", ack, event)


def _verify(
    p: Payments, ctx: Ctx, owner: Owner, provider: str, request: IncomingRequest
) -> tuple[WebhookAck, WebhookEvent]:
    driver = p.driver_for(owner, provider, ctx)
    event = driver.verify_webhook(request, ctx)
    tolerance = driver.webhook_tolerance(p.egypay().config().webhook.tolerance)
    if tolerance > 0 and event.signed_at is not None:
        diff = abs(unix_now(ctx) - event.signed_at)
        if diff > tolerance:
            raise err_stale_callback(driver.config().driver)
    return driver.webhook_ack(), event


def _receive(
    p: Payments,
    ctx: Ctx,
    owner: Owner,
    provider: str,
    format_: str,
    ack: WebhookAck,
    event: WebhookEvent,
) -> WebhookResponse:
    from egypay import events as _events
    from egypay import scope as _scope

    def respond(o: WebhookOutcome) -> WebhookResponse:
        return WebhookResponse(ack.status, ack.content_type, ack.body, o)

    def failed(error: object) -> WebhookResponse:
        return WebhookResponse(
            500,
            "application/json",
            '{"error":"processing failed"}',
            _outcome("failed", reason=_message_of(error)),
        )

    e = p.egypay()
    tenant = owner
    sctx = p.in_(ctx, owner)
    try:
        fresh = store.insert_receipt(sctx, tenant, provider, event, format_)
        found = store.find_receipt(sctx, tenant, provider, event.event_key)
        if found is None:
            raise err_not_found("webhook receipt")
        receipt = found
    except Exception as error:
        e.log().error(
            "egypay could not store a webhook receipt", {"provider": provider, "error": _message_of(error)}
        )
        return failed(error)
    e.dispatch_logged(
        _scope.with_tenant(ctx, tenant), _events.WebhookReceived(provider, tenant, event, not fresh)
    )

    if not fresh and receipt.status in ("processed", "ignored"):
        return respond(_outcome("duplicate"))
    config = e.config()
    if config.webhook.queue:
        queue = e.queue()
        if queue is not None:
            # A repeat of an unprocessed event queues again: the job's claim lets one run.
            try:
                queue.dispatch_webhook(ctx, ProcessWebhook(receipt.id, tenant), config.webhook.queue_name)
            except Exception as error:
                return failed(error)
            return respond(_outcome("queued"))
    try:
        return respond(_process(p, ctx, receipt))
    except Exception as error:
        return failed(error)


def process_receipt(p: Payments, ctx: Ctx, id: int) -> WebhookOutcome:
    """Process a stored webhook receipt (the queued job's work)."""
    owner = p.owner(ctx)
    receipt = store.find_receipt_id(p.in_(ctx, owner), id)
    if receipt is None:
        raise err_not_found(f"webhook receipt #{id}")
    if receipt.status in ("processed", "ignored"):
        return _outcome("duplicate")
    return _process(p, ctx, receipt)


def _process(p: Payments, ctx: Ctx, receipt: WebhookReceipt) -> WebhookOutcome:
    owner: Owner = receipt.tenant_id
    sctx = p.in_(ctx, owner)
    claimed = store.claim_receipt(sctx, receipt.id, _RECEIPT_STALE_SECONDS)
    # Another delivery (or worker) is processing it, or already did.
    if not claimed:
        return _outcome("duplicate")
    try:
        result = _process_inner(p, ctx, owner, receipt)
    except Exception as error:
        p.egypay().log().error(
            "egypay webhook processing failed",
            {"provider": receipt.provider, "receipt": str(receipt.id), "error": _message_of(error)},
        )
        store.mark_receipt(sctx, receipt.id, "failed", None, _message_of(error))
        raise
    match result.kind:
        case "processed":
            store.mark_receipt(sctx, receipt.id, "processed", result.reference, None)
        case "amount_mismatch":
            store.mark_receipt(sctx, receipt.id, "processed", result.reference, "amount mismatch")
        case "ignored":
            store.mark_receipt(sctx, receipt.id, "ignored", None, result.reason)
    return result


def _process_inner(p: Payments, ctx: Ctx, owner: Owner, receipt: WebhookReceipt) -> WebhookOutcome:
    from egypay import cards as _cards
    from egypay import payments as _payments

    event = store.receipt_event(receipt)
    sctx = p.in_(ctx, owner)
    payment = store.find_for_provider(
        sctx,
        receipt.tenant_id,
        receipt.provider,
        event.reference,
        event.provider_reference,
        event.transaction_id,
    )
    if payment is None:
        return _outcome("ignored", reason="no payment of this owner and provider matches the webhook")
    if event.kind == "dispute":
        return _dispute(p, ctx, owner, payment, event)
    driver = p.driver_for(owner, receipt.provider, ctx)
    caps = driver.capabilities()
    # A refund or void event carries the refund's amount, not the payment's totals: when the
    # provider can be asked, its inquiry settles the totals instead. An event that asks for the
    # merchant's completion call goes through the inquiry, which completes it once.
    trust_payload = (
        caps.signature_covers_outcome
        and event.completion is None
        and (event.kind == "payment" or not supports(caps, "inquire"))
    )
    result: Applied
    if trust_payload:
        u = _payments.from_webhook(event)
        u.policy = driver.config().amount_policy()
        result = p.apply(ctx, owner, payment.id, u)
        # A paid payment that asked to save the card, on a webhook without a card: the driver's
        # inquiry is where it finds the card (best effort).
        _cards.look_up_card(p, ctx, owner, event, driver, result)
    else:
        # The signature proves who sent it, not what happened: ask the provider, with the ids the
        # (verified) callback carries.
        payment = p.remember_ids(ctx, payment, event.provider_reference, event.transaction_id)
        result = p.sync_payment(ctx, payment)
    reference = result.payment.reference if result.payment is not None else ""
    if result.mismatch:
        return _outcome("amount_mismatch", reference=reference)
    return _outcome("processed", reference=reference)


def _dispute(
    p: Payments, ctx: Ctx, owner: Owner, payment: PaymentTransaction, event: WebhookEvent
) -> WebhookOutcome:
    from egypay import events as _events
    from egypay import scope as _scope

    if event.dispute is None:
        return _outcome("ignored", reason="a dispute event without a dispute")
    d = event.dispute
    note = "dispute " + d.id + " " + d.state
    sctx = p.in_(ctx, owner)
    status = payment.status

    def record() -> None:
        store.record_event(sctx, payment.id, status, status, "webhook", event.raw_status, note, event.raw)
        store.flag_review(sctx, payment.id, "dispute: " + d.id + " (" + d.state + ")")

    store.transaction(sctx, record)
    updated: PaymentTransaction | None = None
    try:
        updated = store.find_id(sctx, payment.id)
    except Exception:
        pass  # the payment as it was
    p.egypay().dispatch_logged(
        _scope.with_tenant(ctx, owner),
        _events.PaymentDisputed(updated if updated is not None else payment, d, event.amount),
    )
    return _outcome("processed", reference=payment.reference)


def retry_webhooks(p: Payments, ctx: Ctx, older_than_ms: int, limit: int, max_attempts: int) -> RetryReport:
    """Process again the owner's receipts whose processing failed (last tried more than
    older_than_ms ago, at most limit, fewer than max_attempts tries); how many it tried and how
    many succeeded."""
    owner = p.owner(ctx)
    before = store.now(ctx) - timedelta(milliseconds=older_than_ms)
    receipts = store.retryable_receipts(p.in_(ctx, owner), owner, before, limit, max_attempts)
    succeeded = 0
    for receipt in receipts:
        try:
            _process(p, ctx, receipt)
            succeeded += 1
        except Exception:
            pass  # counted as not succeeded
    return RetryReport(tried=len(receipts), succeeded=succeeded)


__all__ = [
    "JobDispatcher",
    "ProcessWebhook",
    "RetryReport",
    "WebhookOutcome",
    "WebhookOutcomeKind",
    "WebhookResponse",
    "handle_any_webhook",
    "handle_webhook",
    "process_receipt",
    "retry_webhooks",
]
