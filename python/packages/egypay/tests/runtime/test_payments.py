"""Smoke tests of the payment runtime: checkout, webhooks, refunds, outbox redelivery and
exactly-once settlement under parallel deliveries, on every configured engine."""

from __future__ import annotations

from collections.abc import Iterator
from concurrent.futures import ThreadPoolExecutor

import pytest
from egypay.drivers.fake import paid_webhook, webhook
from egypay.events import PaymentRefunded, PaymentStatusChanged, PaymentSucceeded, WebhookRejected
from egypay.gateway.checkout import new_checkout_request
from egypay.gateway.ctx import Ctx
from egypay.gateway.errors import EgypayError, err_timed_out
from egypay.gateway.gateway import new_refund_request
from egypay.gateway.money import Money
from egypay.store import store
from egypay.testing.egypaytest import Harness, fresh
from egypay.testing.testdb import server
from egypay.webhook import ProcessWebhook

ENGINES = [e for e in ("sqlite", "mysql", "postgres") if server(e) is not None]  # type: ignore[arg-type]


@pytest.fixture(params=ENGINES)
def h(request: pytest.FixtureRequest) -> Iterator[Harness]:
    harness = fresh(request.param)
    assert harness is not None
    try:
        yield harness
    finally:
        harness.close()


def egp(minor: int) -> Money:
    return Money(minor, "EGP")


def test_checkout_webhook_duplicate_and_refunds(h: Harness) -> None:
    p = h.payments()
    started = h.checkout(1000)
    assert started.payment.status == "pending"
    ref = started.payment.reference

    first = p.handle_webhook("fake", paid_webhook(ref, egp(1000)), h.context)
    assert first.status == 200
    assert first.outcome.kind == "processed"
    assert first.outcome.reference == ref
    payment = p.find_or_fail(ref, h.context)
    assert payment.status == "paid"
    assert payment.transaction_id == "txn_" + ref

    again = p.handle_webhook("fake", paid_webhook(ref, egp(1000)), h.context)
    assert again.outcome.kind == "duplicate"
    assert h.events.count(PaymentSucceeded) == 1

    p.refund(ref, new_refund_request(egp(400)), h.context)
    assert p.find_or_fail(ref, h.context).status == "partially_refunded"
    with pytest.raises(EgypayError) as exceeded:
        p.refund(ref, new_refund_request(egp(601)), h.context)
    assert exceeded.value.code == "refund_exceeds_paid"
    p.refund(ref, new_refund_request(egp(600)), h.context)
    final = p.find_or_fail(ref, h.context)
    assert final.status == "refunded"
    assert final.refunded.minor == 1000
    assert h.events.count(PaymentRefunded) == 2
    # Every outbox row was delivered after its commit.
    assert all(row.status == "delivered" for row in h.outbox_rows())


def test_bad_signature_is_rejected_and_stores_nothing(h: Harness) -> None:
    p = h.payments()
    ref = h.checkout(1000).payment.reference
    forged = webhook(
        "not-the-secret",
        {"event_id": "evt_x", "reference": ref, "status": "paid", "amount_minor": 1000, "currency": "EGP"},
    )
    response = p.handle_webhook("fake", forged, h.context)
    assert response.status == 401
    assert response.outcome.kind == "rejected"
    assert h.count(store.RECEIPTS) == 0
    assert h.events.count(WebhookRejected) == 1
    assert p.find_or_fail(ref, h.context).status == "pending"


def test_amount_mismatch_never_settles(h: Harness) -> None:
    p = h.payments()
    ref = h.checkout(1000).payment.reference
    response = p.handle_webhook("fake", paid_webhook(ref, egp(999)), h.context)
    assert response.outcome.kind == "amount_mismatch"
    assert p.find_or_fail(ref, h.context).status == "pending"


def test_idempotency_key_replays_and_conflicts(h: Harness) -> None:
    p = h.payments()
    request = new_checkout_request(egp(500), idempotency_key="order-1")
    first = p.checkout("", request, h.context)
    again = p.checkout("", new_checkout_request(egp(500), idempotency_key="order-1"), h.context)
    assert again.replayed
    assert again.payment.reference == first.payment.reference
    assert len(h.fake.checkouts()) == 1
    with pytest.raises(EgypayError) as conflict:
        p.checkout("", new_checkout_request(egp(600), idempotency_key="order-1"), h.context)
    assert conflict.value.code == "idempotency_conflict"


def test_ambiguous_checkout_failure_stays_open(h: Harness) -> None:
    p = h.payments()
    h.fake.fail_next(err_timed_out("fake"))
    request = new_checkout_request(egp(700))
    with pytest.raises(EgypayError):
        p.checkout("", request, h.context)
    payment = p.find_or_fail(request.reference, h.context)
    assert payment.status == "pending"
    assert payment.last_error is not None


def test_failed_listener_is_redelivered(h: Harness) -> None:
    p = h.payments()
    ref = h.checkout(1000).payment.reference
    h.events.fail_on(PaymentSucceeded, RuntimeError("listener down"))
    p.handle_webhook("fake", paid_webhook(ref, egp(1000)), h.context)
    assert h.events.count(PaymentSucceeded) == 0
    h.events.fail_on(PaymentSucceeded, None)
    h.clock.advance(60_000)
    report = p.deliver_outbox(1_000, 100, h.context)
    assert report.delivered >= 1
    assert h.events.count(PaymentSucceeded) == 1


def test_parallel_identical_deliveries_settle_once(h: Harness) -> None:
    ref = h.checkout(1000).payment.reference
    p = h.payments()

    def deliver() -> str:
        try:
            return p.handle_webhook("fake", paid_webhook(ref, egp(1000)), h.context).outcome.kind
        finally:
            h.db.release()

    with ThreadPoolExecutor(max_workers=6) as pool:
        kinds = list(pool.map(lambda _: deliver(), range(6)))
    assert kinds.count("processed") == 1, kinds
    assert h.count(store.RECEIPTS) == 1
    assert h.events.count(PaymentSucceeded) == 1
    paid_changes = [e for e in h.events.of(PaymentStatusChanged) if e.to == "paid"]
    assert len(paid_changes) == 1
    history = p.history(ref, h.context)
    assert sum(1 for row in history if row.to_status == "paid") == 1


def test_events_wait_for_the_callers_commit(h: Harness) -> None:
    p = h.payments()
    ref = h.checkout(1000).payment.reference
    db_ctx = h.db_context()

    def inside() -> None:
        p.mark(ref, "paid", "taken at the branch", db_ctx)
        assert h.events.count(PaymentSucceeded) == 0

    h.db.transaction(inside)
    assert h.events.count(PaymentSucceeded) == 1
    assert p.find_or_fail(ref, h.context).status == "paid"


def test_a_rolled_back_caller_leaves_no_trace(h: Harness) -> None:
    p = h.payments()
    ref = h.checkout(1000).payment.reference
    outbox_before = len(h.outbox_rows())
    db_ctx = h.db_context()

    def inside() -> None:
        p.mark(ref, "paid", "taken at the branch", db_ctx)
        raise err_timed_out("rollback")

    with pytest.raises(EgypayError):
        h.db.transaction(inside)
    assert h.events.count(PaymentSucceeded) == 0
    assert len(h.outbox_rows()) == outbox_before
    assert p.find_or_fail(ref, h.context).status == "pending"


def test_no_provider_call_inside_a_transaction(h: Harness) -> None:
    p = h.payments()
    db_ctx = h.db_context()

    def inside() -> None:
        p.checkout("", new_checkout_request(egp(1000)), db_ctx)

    with pytest.raises(EgypayError) as refused:
        h.db.transaction(inside)
    assert refused.value.code == "framework"
    assert h.fake.checkouts() == []


def test_sync_and_reconcile_inquire_the_provider(h: Harness) -> None:
    p = h.payments()
    first = h.checkout(1000).payment.reference
    h.fake.set_status(first, "paid")
    synced = p.sync(first, h.context)
    assert synced is not None and synced.status == "paid"

    second = h.checkout(2000).payment.reference
    h.fake.set_status(second, "paid")
    h.clock.advance(5 * 60_000)
    report = p.reconcile(60_000, 10, h.context)
    assert (report.checked, report.changed, report.failed) == (1, 1, [])
    assert p.find_or_fail(second, h.context).status == "paid"


def test_capture_void_and_cancel(h: Harness) -> None:
    p = h.payments()
    authorized = h.checkout(1000).payment.reference
    p.mark(authorized, "authorized", "held", h.context)
    assert p.capture(authorized, None, h.context).status == "paid"
    assert p.void(authorized, h.context).status == "voided"
    with pytest.raises(EgypayError) as again:
        p.void(authorized, h.context)
    assert again.value.code == "invalid_state"

    pending = h.checkout(500).payment.reference
    assert p.cancel(pending, h.context).status == "cancelled"


class _Queue:
    def __init__(self) -> None:
        self.jobs: list[ProcessWebhook] = []

    def dispatch_webhook(self, ctx: Ctx, job: ProcessWebhook, queue: str) -> None:
        self.jobs.append(job)


def test_queued_webhooks_run_once(h: Harness) -> None:
    p = h.payments()
    ref = h.checkout(1000).payment.reference
    queue = _Queue()
    h.egypay.set_queue(queue)
    h.egypay.config().webhook.queue = True
    for _ in range(2):
        response = p.handle_webhook("fake", paid_webhook(ref, egp(1000)), h.context)
        assert response.outcome.kind == "queued"
    assert p.find_or_fail(ref, h.context).status == "pending"
    assert len(queue.jobs) == 2
    assert queue.jobs[0].to_json()["tenant_id"] == ""
    for job in queue.jobs:
        job.run(h.egypay, h.context)
    assert p.find_or_fail(ref, h.context).status == "paid"
    assert h.events.count(PaymentSucceeded) == 1
    assert [r.status for r in h.receipts()] == ["processed"]
