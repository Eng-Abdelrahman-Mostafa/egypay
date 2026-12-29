"""Port of go/scenarios_concurrency_test.go: parallel webhooks, inquiries and refunds settle
exactly once (real threads, each on its own database connection)."""

from __future__ import annotations

import pytest
from egypay.drivers.fake import SIGNATURE_HEADER, TEST_SECRET, paid_webhook, webhook
from egypay.events import PaymentStatusChanged, PaymentSucceeded, WebhookRejected
from egypay.gateway.checkout import CheckoutRequest, new_checkout_request
from egypay.gateway.gateway import IncomingRequest
from egypay.gateway.json import encode_json
from egypay.gateway.money import egp
from egypay.store import store
from egypay.testing.egypaytest import Harness, code_of, config_with, engines, fresh

from scenarios.helpers import (
    expect_code,
    expect_status,
    find,
    paid_payment,
    paid_transitions,
    parallel,
    refund_of,
    status_changed_rows,
)


def distinct_paid_webhook(reference: str, minor: int, event: str) -> IncomingRequest:
    return webhook(
        TEST_SECRET,
        {
            "event_id": event,
            "reference": reference,
            "transaction_id": "txn_" + reference,
            "status": "paid",
            "amount_minor": minor,
            "currency": "EGP",
        },
    )


def database_flow(h: Harness) -> None:
    """S-DB-001's flow on one engine."""

    def request() -> CheckoutRequest:
        r = new_checkout_request(egp(12000))
        r.idempotency_key = "pg-1"
        return r

    first = h.payments().checkout("", request(), h.context)
    second = h.payments().checkout("", request(), h.context)
    assert second.replayed is True
    assert second.payment.reference == first.payment.reference
    reference = first.payment.reference
    hook = paid_webhook(reference, egp(12000))
    expect_status(h.post("/egypay/webhooks/fake", hook).status, 200, "webhook")
    expect_status(h.post("/egypay/webhooks/fake", hook).status, 200, "webhook again")
    assert find(h, reference).status == "paid"
    h.payments().refund(reference, refund_of(10000, ""), h.context)
    expect_code(lambda: h.payments().refund(reference, refund_of(2001, ""), h.context), "refund_exceeds_paid")
    p = find(h, reference)
    assert p.status == "partially_refunded"
    assert p.refunded.minor == 10000
    assert len(h.payments().history(reference, h.context)) == 3
    h.clock.advance(30 * 60_000)
    late = h.checkout(500).payment.reference
    h.fake.set_status(late, "expired")
    h.clock.advance(30 * 60_000)
    report = h.payments().reconcile(15 * 60_000, 10, h.context)
    assert report.checked == 1
    assert report.changed == 1


@pytest.mark.scenario("S-CONC-001")
def test_identical_webhooks_settle_once() -> None:
    def body(h: Harness) -> None:
        payment = h.checkout(12000).payment
        hook = paid_webhook(payment.reference, egp(12000))
        codes = [0] * 12

        def task(i: int) -> None:
            codes[i] = h.post("/egypay/webhooks/fake", hook).status

        parallel(12, task, h.db)
        for i, status in enumerate(codes):
            assert status == 200, f"delivery {i}"
        assert find(h, payment.reference).status == "paid"
        assert paid_transitions(h, payment.id) == 1
        assert status_changed_rows(h, payment.id) == 1
        assert h.events.count(PaymentSucceeded) == 1
        assert h.count(store.RECEIPTS) == 1

    engines(None, body)


@pytest.mark.scenario("S-CONC-002")
def test_distinct_events_and_an_inquiry_settle_once() -> None:
    def body(h: Harness) -> None:
        payment = h.checkout(13000).payment
        h.fake.set_status(payment.reference, "paid")
        codes = [0] * 12
        sync_error: list[BaseException] = []

        def task(i: int) -> None:
            if i == 12:
                try:
                    h.payments().sync(payment.reference, h.context)
                except Exception as error:
                    sync_error.append(error)
                return
            hook = distinct_paid_webhook(payment.reference, 13000, f"evt_{i}")
            codes[i] = h.post("/egypay/webhooks/fake", hook).status

        parallel(13, task, h.db)
        assert sync_error == []
        for i, status in enumerate(codes):
            assert status == 200, f"delivery {i}"
        assert find(h, payment.reference).status == "paid"
        assert paid_transitions(h, payment.id) == 1
        assert status_changed_rows(h, payment.id) == 1
        assert h.events.count(PaymentSucceeded) == 1

    engines(None, body)


@pytest.mark.scenario("S-CONC-003")
def test_out_of_order_webhooks_never_go_backwards() -> None:
    def body(h: Harness) -> None:
        reference = h.checkout(14000).payment.reference
        for i, status in enumerate(["paid", "pending", "failed"]):
            hook = webhook(
                TEST_SECRET,
                {
                    "event_id": f"evt_order_{i}",
                    "reference": reference,
                    "status": status,
                    "amount_minor": 14000,
                    "currency": "EGP",
                },
            )
            expect_status(h.post("/egypay/webhooks/fake", hook).status, 200, status)
        assert find(h, reference).status == "paid"
        assert h.events.count(PaymentStatusChanged) == 1

    engines(None, body)


@pytest.mark.scenario("S-CONC-004")
def test_forged_webhooks_are_never_stored() -> None:
    def body(h: Harness) -> None:
        reference = h.checkout(15000).payment.reference
        payload = {
            "event_id": "evt_forged",
            "reference": reference,
            "status": "paid",
            "amount_minor": 15000,
            "currency": "EGP",
        }
        other = {
            "event_id": "evt_other",
            "reference": "pay_other",
            "status": "paid",
            "amount_minor": 1,
            "currency": "EGP",
        }
        text = encode_json(payload)
        foreign = webhook(TEST_SECRET, other)
        borrowed = (
            IncomingRequest.post(text)
            .with_header("content-type", "application/json")
            .with_header(SIGNATURE_HEADER, foreign.header(SIGNATURE_HEADER) or "")
        )
        requests = [
            webhook("another-secret", payload),
            borrowed,
            IncomingRequest.post(text).with_header("content-type", "application/json"),
            IncomingRequest.post(text).with_header(SIGNATURE_HEADER, "zz"),
        ]
        for i, request in enumerate(requests):
            expect_status(h.post("/egypay/webhooks/fake", request).status, 401, f"forgery {i}")
        assert h.count(store.RECEIPTS) == 0
        assert find(h, reference).status == "pending"
        assert h.events.count(WebhookRejected) == 4
        assert h.events.count(PaymentSucceeded) == 0

    engines(None, body)


@pytest.mark.scenario("S-CONC-005")
def test_a_webhook_for_another_gateways_payment_is_ignored() -> None:
    c = config_with(
        {"EGYPAY_DRIVERS": "backup", "EGYPAY_BACKUP_DRIVER": "fake", "EGYPAY_BACKUP_SECRET": TEST_SECRET}
    )

    def body(h: Harness) -> None:
        reference = h.checkout(16000).payment.reference
        expect_status(
            h.post("/egypay/webhooks/backup", paid_webhook(reference, egp(16000))).status, 200, "backup"
        )
        assert find(h, reference).status == "pending"

    engines(c, body)


@pytest.mark.scenario("S-CONC-007")
def test_parallel_webhooks_and_inquiries_settle_once() -> None:
    def body(h: Harness) -> None:
        payment = h.checkout(50000).payment
        h.fake.set_status(payment.reference, "paid")
        identical = paid_webhook(payment.reference, egp(50000))
        failures = [""] * 16

        def task(i: int) -> None:
            match i % 3:
                case 0:
                    status = h.post("/egypay/webhooks/fake", identical).status
                    if status != 200:
                        failures[i] = f"identical webhook answered {status}"
                case 1:
                    hook = distinct_paid_webhook(payment.reference, 50000, f"evt_race_{i}")
                    status = h.post("/egypay/webhooks/fake", hook).status
                    if status != 200:
                        failures[i] = f"distinct webhook answered {status}"
                case _:
                    try:
                        h.payments().sync(payment.reference, h.context)
                    except Exception as error:
                        failures[i] = f"inquiry: {error}"

        parallel(16, task, h.db)
        for f in failures:
            assert f == ""
        assert find(h, payment.reference).status == "paid"
        assert paid_transitions(h, payment.id) == 1
        assert status_changed_rows(h, payment.id) == 1
        assert h.events.count(PaymentSucceeded) == 1

    engines(None, body)


@pytest.mark.scenario("S-CONC-008")
def test_parallel_refunds_never_exceed_the_payment() -> None:
    def body(h: Harness) -> None:
        payment = paid_payment(h, 10000)
        errors: list[BaseException | None] = [None] * 16

        def task(i: int) -> None:
            try:
                h.payments().refund(payment.reference, refund_of(3000, f"race-{i}"), h.context)
            except Exception as error:
                errors[i] = error

        parallel(16, task, h.db)
        succeeded = 0
        for error in errors:
            if error is None:
                succeeded += 1
            else:
                assert code_of(error) == "refund_exceeds_paid", str(error)
        p = find(h, payment.reference)
        assert succeeded == 3
        assert p.refunded.minor == 9000
        assert p.status == "partially_refunded"

    engines(None, body)


@pytest.mark.scenario("S-DB-001")
def test_postgresql() -> None:
    h = fresh("postgres")
    if h is None:
        pytest.skip("EGYPAY_TEST_POSTGRES_URL is not set")
    with h:
        database_flow(h)


@pytest.mark.scenario("S-DB-002")
def test_mysql() -> None:
    h = fresh("mysql")
    if h is None:
        pytest.skip("EGYPAY_TEST_MYSQL_URL is not set")
    with h:
        database_flow(h)
