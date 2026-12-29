"""Port of node/packages/egypay/test/scenarios/payments.test.ts (go/scenarios_payments_test.go)."""

from __future__ import annotations

import pytest
from egypay.events import AmountMismatch, PaymentRefunded, PaymentStatusChanged, PaymentSucceeded
from egypay.gateway.checkout import action_link, new_checkout_request
from egypay.gateway.errors import EgypayError, err_provider, err_timed_out
from egypay.gateway.gateway import new_refund_request
from egypay.gateway.json import JsonNumber
from egypay.gateway.money import Money, egp
from egypay.payments import StartedPayment
from egypay.store import store
from egypay.testing.egypaytest import Harness, engines, rejection

from scenarios.helpers import expect_code, find, paid_payment, refund_of


@pytest.mark.scenario("S-PAY-001")
def test_checkout_stores_a_pending_payment() -> None:
    def body(h: Harness) -> None:
        request = new_checkout_request(egp(15000))
        request.description = "Course"
        request.metadata = {"order_id": JsonNumber("42")}
        started = h.payments().checkout("fake", request, h.context)
        assert started.replayed is False
        payment = started.payment
        assert payment.status == "pending"
        assert payment.reference.startswith("pay_")
        assert payment.provider_reference == "fake_" + payment.reference
        order_id = (payment.metadata or {}).get("order_id")
        assert isinstance(order_id, JsonNumber)
        assert order_id.text == "42"
        assert started.frontend()["link"] == "https://fake.egypay.test/checkout/" + payment.reference
        sent = h.fake.checkouts()
        assert len(sent) == 1
        assert sent[0].webhook_url == "https://shop.test/egypay/webhooks/fake"
        assert sent[0].return_url == "https://shop.test/egypay/return/fake"
        found = find(h, payment.reference)
        assert found.amount == egp(15000)
        history = h.payments().history(payment.reference, h.context)
        assert len(history) == 1
        assert history[0].to_status == "pending"
        assert history[0].source == "checkout"
        expect_code(lambda: h.payments().find_or_fail("pay_missing", h.context), "not_found")

    engines(None, body)


@pytest.mark.scenario("S-PAY-002")
def test_idempotency_keys() -> None:
    def body(h: Harness) -> None:
        def checkout(minor: int, key: str) -> StartedPayment:
            request = new_checkout_request(egp(minor))
            request.idempotency_key = key
            return h.payments().checkout("", request, h.context)

        first = checkout(9900, "order-1")
        second = checkout(9900, "order-1")
        assert second.replayed is True
        assert second.payment.reference == first.payment.reference
        assert action_link(first.checkout.action) == action_link(second.checkout.action)
        assert len(h.fake.checkouts()) == 1
        conflict = rejection(lambda: checkout(10000, "order-1"))
        assert isinstance(conflict, EgypayError)
        assert conflict.code == "idempotency_conflict"
        assert conflict.detail == "order-1"

        h.fake.fail_next(err_provider("fake", 422, "refused", "refused"))
        expect_code(lambda: checkout(1000, "order-2"), "provider")
        rows = store.find_by_idempotency_key(h.egypay.bind(h.context), "", "order-2")
        assert rows is not None
        assert rows.status == "failed"
        retried = checkout(1000, "order-2")
        assert retried.replayed is False
        assert retried.payment.status == "pending"

        h.fake.fail_next(err_provider("fake", 502, "", "bad gateway"))
        expect_code(lambda: checkout(1000, "order-3"), "provider")
        row = store.find_by_idempotency_key(h.egypay.bind(h.context), "", "order-3")
        assert row is not None
        assert row.status == "pending"
        calls = len(h.fake.checkouts())
        expect_code(lambda: checkout(1000, "order-3"), "invalid_state")
        assert len(h.fake.checkouts()) == calls

        again = new_checkout_request(egp(500))
        again.reference = first.payment.reference
        expect_code(lambda: h.payments().checkout("", again, h.context), "invalid_request")

    engines(None, body)


@pytest.mark.scenario("S-PAY-003")
def test_inquiries_settle_and_never_go_backwards() -> None:
    def body(h: Harness) -> None:
        started = h.checkout(5000)
        reference = started.payment.reference
        h.fake.set_status(reference, "paid")
        payment = h.payments().sync(reference, h.context)
        assert payment is not None
        assert payment.status == "paid"
        assert payment.paid_at is not None
        assert h.events.count(PaymentSucceeded) == 1
        changes = h.events.of(PaymentStatusChanged)
        assert len(changes) == 1
        assert changes[0].from_ == "pending"
        assert changes[0].to == "paid"
        h.fake.set_status(reference, "failed")
        payment = h.payments().sync(reference, h.context)
        assert payment is not None
        assert payment.status == "paid"
        assert h.events.count(PaymentSucceeded) == 1
        assert len(h.payments().history(reference, h.context)) == 2

    engines(None, body)


@pytest.mark.scenario("S-PAY-004")
def test_a_different_amount_is_never_settled() -> None:
    def body(h: Harness) -> None:
        started = h.checkout(50000)
        reference = started.payment.reference
        h.fake.set_status(reference, "paid")
        h.fake.set_amount(reference, egp(100))
        payment = h.payments().sync(reference, h.context)
        assert payment is not None
        assert payment.status == "pending"
        assert "amount mismatch" in (payment.last_error or "")
        mismatches = h.events.of(AmountMismatch)
        assert len(mismatches) == 1
        assert mismatches[0].expected == egp(50000)
        assert mismatches[0].received == egp(100)
        assert h.events.count(PaymentSucceeded) == 0
        history = h.payments().history(reference, h.context)
        assert "amount mismatch" in (history[-1].note or "")

    engines(None, body)


@pytest.mark.scenario("S-PAY-005")
def test_refunds() -> None:
    def body(h: Harness) -> None:
        payment = paid_payment(h, 10000)
        reference = payment.reference
        payments = h.payments()
        refund = payments.refund(reference, refund_of(3000, "r-1"), h.context)
        assert refund.status == "succeeded"
        payment = find(h, reference)
        assert payment.status == "partially_refunded"
        assert payment.refunded.minor == 3000
        assert len(h.fake.refunds()) == 1
        assert h.fake.refunds()[0].amount.minor == 3000
        again = payments.refund(reference, refund_of(3000, "r-1"), h.context)
        assert again.id == refund.id
        assert len(h.fake.refunds()) == 1
        expect_code(
            lambda: payments.refund(reference, refund_of(3100, "r-1"), h.context), "idempotency_conflict"
        )
        expect_code(lambda: payments.refund(reference, refund_of(7001, ""), h.context), "refund_exceeds_paid")
        expect_code(
            lambda: payments.refund(reference, new_refund_request(Money(100, "USD")), h.context),
            "invalid_request",
        )

        payments.refund(reference, refund_of(2000, ""), h.context)
        payment = find(h, reference)
        assert payment.status == "partially_refunded"
        assert payment.refunded.minor == 5000
        payments.refund(reference, refund_of(5000, ""), h.context)
        payment = find(h, reference)
        assert payment.status == "refunded"
        assert store.refundable(payment).minor == 0
        assert len(payments.refunds(reference, h.context)) == 3
        assert h.events.count(PaymentRefunded) == 3
        expect_code(lambda: payments.refund(reference, refund_of(1, ""), h.context), "invalid_state")

    engines(None, body)


@pytest.mark.scenario("S-PAY-006")
def test_a_refused_refund_releases_the_reservation() -> None:
    def body(h: Harness) -> None:
        payment = paid_payment(h, 10000)
        h.fake.fail_next(err_provider("fake", 400, "refund_rejected", "rejected"))
        expect_code(
            lambda: h.payments().refund(payment.reference, refund_of(10000, ""), h.context), "provider"
        )
        refunds = h.payments().refunds(payment.reference, h.context)
        assert len(refunds) == 1
        assert refunds[0].status == "failed"
        h.payments().refund(payment.reference, refund_of(10000, ""), h.context)
        assert find(h, payment.reference).status == "refunded"

    engines(None, body)


@pytest.mark.scenario("S-PAY-007")
def test_status_machine_operations() -> None:
    def body(h: Harness) -> None:
        payments = h.payments()
        pending = h.checkout(1000).payment.reference
        expect_code(lambda: payments.void(pending, h.context), "invalid_state")
        expect_code(lambda: payments.capture(pending, None, h.context), "invalid_state")
        cancelled = payments.cancel(pending, h.context)
        assert cancelled.status == "cancelled"
        assert cancelled.cancelled_at is not None

        authorized = h.checkout(2000).payment.reference
        h.fake.set_status(authorized, "authorized")
        payments.sync(authorized, h.context)
        captured = payments.capture(authorized, None, h.context)
        assert captured.status == "paid"
        voided = payments.void(authorized, h.context)
        assert voided.status == "voided"
        assert h.fake.voids() == [authorized]

        manual = h.checkout(3000).payment.reference
        marked = payments.mark(manual, "paid", "paid at the branch", h.context)
        assert marked.status == "paid"
        history = payments.history(manual, h.context)
        last = history[-1]
        assert last.note == "paid at the branch"
        assert last.source == "manual"
        expect_code(lambda: payments.mark(manual, "pending", "back", h.context), "invalid_state")

    engines(None, body)


@pytest.mark.scenario("S-PAY-008")
def test_reconcile_stale_open_payments() -> None:
    def body(h: Harness) -> None:
        first = h.checkout(1000).payment.reference
        second = h.checkout(2000).payment.reference
        h.fake.set_status(first, "paid")
        h.fake.set_status(second, "expired")
        report = h.payments().reconcile(15 * 60_000, 100, h.context)
        assert report.checked == 0
        h.clock.advance(20 * 60_000)
        report = h.payments().reconcile(15 * 60_000, 100, h.context)
        assert report.checked == 2
        assert report.changed == 2
        assert find(h, first).status == "paid"
        assert find(h, second).status == "expired"

    engines(None, body)


@pytest.mark.scenario("S-PAY-009")
def test_an_ambiguous_refund_keeps_the_reservation() -> None:
    def body(h: Harness) -> None:
        payment = paid_payment(h, 10000)
        h.fake.fail_next(err_timed_out("fake"))
        expect_code(
            lambda: h.payments().refund(payment.reference, refund_of(10000, "r-timeout"), h.context), "http"
        )
        refunds = h.payments().refunds(payment.reference, h.context)
        assert len(refunds) == 1
        assert refunds[0].status == "pending"
        expect_code(
            lambda: h.payments().refund(payment.reference, refund_of(100, ""), h.context),
            "refund_exceeds_paid",
        )
        refund = h.payments().complete_refund("r-timeout", "succeeded", None, h.context)
        assert refund.status == "succeeded"
        assert find(h, payment.reference).status == "refunded"

    engines(None, body)


@pytest.mark.scenario("S-PAY-010")
def test_a_refund_is_counted_once() -> None:
    def body(h: Harness) -> None:
        payment = paid_payment(h, 10000)
        h.fake.fail_next(err_timed_out("fake"))
        expect_code(
            lambda: h.payments().refund(payment.reference, refund_of(3000, "r-late"), h.context), "http"
        )
        # The provider did refund it.
        h.fake.record_refund(payment.reference, egp(3000))
        synced = h.payments().sync(payment.reference, h.context)
        assert synced is not None
        assert synced.status == "partially_refunded"
        assert synced.refunded.minor == 3000
        h.payments().complete_refund("r-late", "succeeded", None, h.context)
        p = find(h, payment.reference)
        assert p.status == "partially_refunded"
        assert p.refunded.minor == 3000

    engines(None, body)


@pytest.mark.scenario("S-PAY-011")
def test_no_provider_calls_inside_transactions() -> None:
    def body(h: Harness) -> None:
        ctx = h.egypay.bind(h.context)
        expect_code(
            lambda: store.transaction(
                ctx, lambda: h.payments().checkout("fake", new_checkout_request(egp(10000)), ctx)
            ),
            "framework",
        )
        assert len(h.fake.checkouts()) == 0
        h.checkout(10000)
        assert len(h.fake.checkouts()) == 1

    engines(None, body)


def test_events_wait_for_the_callers_transaction() -> None:
    def body(h: Harness) -> None:
        rolled_back = h.checkout(1000).payment.reference
        ctx = h.egypay.bind(h.context)
        early = False

        def roll_back() -> None:
            nonlocal early
            h.payments().mark(rolled_back, "paid", "at the branch", ctx)
            if h.events.count(PaymentSucceeded) != 0:
                early = True
            raise RuntimeError("roll back")

        error = rejection(lambda: store.transaction(ctx, roll_back))
        assert early is False
        assert error is not None
        assert h.events.count(PaymentSucceeded) == 0
        assert find(h, rolled_back).status == "pending"
        committed = h.checkout(1000).payment.reference
        store.transaction(ctx, lambda: h.payments().mark(committed, "paid", "at the branch", ctx))
        assert h.events.count(PaymentSucceeded) == 1
        rows = h.outbox_rows()
        assert len(rows) == 1
        assert rows[0].status == "delivered"

    engines(None, body)
