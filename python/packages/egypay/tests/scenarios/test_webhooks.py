"""Port of node/packages/egypay/test/scenarios/webhooks.test.ts (go/scenarios_webhooks_test.go)."""

from __future__ import annotations

from typing import Any

import pytest
from egypay.config import from_env, map_env
from egypay.drivers.fake import TEST_SECRET, paid_webhook, webhook
from egypay.events import (
    AmountMismatch,
    PaymentNeedsReview,
    PaymentRefunded,
    PaymentSucceeded,
    WebhookReceived,
    WebhookRejected,
)
from egypay.gateway.checkout import new_checkout_request
from egypay.gateway.gateway import IncomingRequest
from egypay.gateway.json import encode_json
from egypay.gateway.money import egp
from egypay.manager import NOOP_LOGGER, Egypay
from egypay.store import store
from egypay.testing.egypaytest import Harness, engines

from scenarios.helpers import (
    expect_code,
    expect_status,
    find,
    merge_env,
    refund_of,
    routing_area,
    routing_env,
)


@pytest.mark.scenario("S-WH-001")
def test_a_signed_webhook_settles_once() -> None:
    def body(h: Harness) -> None:
        reference = h.checkout(25000).payment.reference
        hook = paid_webhook(reference, egp(25000))
        expect_status(h.post("/egypay/webhooks/fake", hook).status, 200, "first webhook")
        assert find(h, reference).status == "paid"
        assert h.events.count(PaymentSucceeded) == 1
        expect_status(h.post("/egypay/webhooks/fake", hook).status, 200, "replay")
        assert h.events.count(PaymentSucceeded) == 1
        assert any(e.duplicate for e in h.events.of(WebhookReceived))
        receipts = h.receipts()
        assert len(receipts) == 1
        assert receipts[0].status == "processed"
        assert receipts[0].attempts == 1
        expect_status(h.send("GET", "/egypay/webhooks/fake", hook).status, 200, "GET webhook")

    engines(None, body)


@pytest.mark.scenario("S-WH-002")
def test_forged_webhooks_are_refused() -> None:
    def body(h: Harness) -> None:
        reference = h.checkout(10000).payment.reference
        payload: dict[str, Any] = {
            "event_id": "evt_" + reference + "_paid",
            "reference": reference,
            "transaction_id": "txn_" + reference,
            "status": "paid",
            "amount_minor": 10000,
            "currency": "EGP",
        }
        unsigned = IncomingRequest.post(encode_json(payload)).with_header("content-type", "application/json")
        expect_status(h.post("/egypay/webhooks/fake", unsigned).status, 401, "unsigned")
        expect_status(
            h.post("/egypay/webhooks/fake", webhook("another-secret", payload)).status, 401, "other secret"
        )
        tampered = webhook(TEST_SECRET, payload)
        payload["amount_minor"] = 1
        tampered.body = encode_json(payload).encode("utf-8")
        expect_status(h.post("/egypay/webhooks/fake", tampered).status, 401, "tampered")
        valid = paid_webhook(reference, egp(10000))
        expect_status(h.post("/egypay/webhooks/nope", valid).status, 404, "unknown driver")
        expect_status(h.post("/egypay/webhooks/paymob", valid).status, 401, "unconfigured driver")

        assert find(h, reference).status == "pending"
        assert h.count(store.RECEIPTS) == 0
        rejected = h.events.of(WebhookRejected)
        assert len(rejected) == 5
        assert any(r.reason == "invalid signature" and r.status == 401 for r in rejected)
        assert h.events.count(PaymentSucceeded) == 0

    engines(None, body)


@pytest.mark.scenario("S-WH-003")
def test_amounts_must_match() -> None:
    def body(h: Harness) -> None:
        reference = h.checkout(30000).payment.reference
        expect_status(
            h.post("/egypay/webhooks/fake", paid_webhook(reference, egp(300))).status, 200, "short amount"
        )
        assert find(h, reference).status == "pending"
        assert h.events.count(AmountMismatch) == 1
        no_amount = webhook(
            TEST_SECRET, {"event_id": "evt_no_amount", "reference": reference, "status": "paid"}
        )
        expect_status(h.post("/egypay/webhooks/fake", no_amount).status, 200, "no amount")
        assert find(h, reference).status == "pending"
        mismatches = h.events.of(AmountMismatch)
        assert len(mismatches) == 2
        assert mismatches[1].received is None
        unknown = paid_webhook("pay_unknown", egp(100))
        expect_status(h.post("/egypay/webhooks/fake", unknown).status, 200, "unknown payment")
        receipts = h.receipts()
        assert any(r.status == "ignored" and r.event_key == "evt_pay_unknown_paid" for r in receipts)

    engines(None, body)


@pytest.mark.scenario("S-WH-004")
def test_refund_webhooks_take_the_provider_total() -> None:
    def body(h: Harness) -> None:
        reference = h.checkout(10000).payment.reference
        expect_status(
            h.post("/egypay/webhooks/fake", paid_webhook(reference, egp(10000))).status, 200, "paid"
        )
        h.payments().refund(reference, refund_of(3000, ""), h.context)
        refund = webhook(
            TEST_SECRET,
            {
                "event_id": "r1",
                "kind": "refund",
                "reference": reference,
                "status": "refunded",
                "amount_minor": 3000,
                "currency": "EGP",
            },
        )
        expect_status(h.post("/egypay/webhooks/fake", refund).status, 200, "refund webhook")
        p = find(h, reference)
        assert p.status == "partially_refunded"
        assert p.refunded.minor == 3000
        assert h.events.count(PaymentRefunded) == 1

    engines(None, body)


@pytest.mark.scenario("S-WH-006")
def test_the_return_route_inquires() -> None:
    def body(h: Harness) -> None:
        reference = h.checkout(6000).payment.reference
        url = "/egypay/return/fake?reference=" + reference + "&status=paid"
        response = h.get(url)
        expect_status(response.status, 303, "pending return")
        assert response.headers["location"] == "/pending?reference=" + reference + "&status=pending"
        assert find(h, reference).status == "pending"
        assert len(h.fake.inquiries()) == 1
        h.fake.set_status(reference, "paid")
        response = h.get(url)
        assert response.headers["location"] == "/paid?reference=" + reference + "&status=paid"
        assert find(h, reference).status == "paid"
        failed = h.checkout(6000).payment.reference
        h.fake.set_status(failed, "failed")
        location = h.get("/egypay/return/fake?reference=" + failed).headers["location"]
        assert location == "/failed?reference=" + failed + "&status=failed"
        assert (
            h.get("/egypay/return/fake?reference=pay_nope").headers["location"] == "/pending?status=unknown"
        )

    engines(None, body)


@pytest.mark.scenario("S-ROUTE-007")
def test_a_disabled_gateway_still_settles() -> None:
    def body(h: Harness) -> None:
        h.egypay.fake("backup")
        started = h.payments().checkout("backup", new_checkout_request(egp(4000)), h.context)

        # The application restarts with EGYPAY_BACKUP_ENABLED=false, on the same database.
        disabled_config = from_env(map_env(merge_env(routing_env(), {"EGYPAY_BACKUP_ENABLED": "false"})))
        h.egypay = Egypay(disabled_config).set_database(h.db).set_events(h.events).set_logger(NOOP_LOGGER)
        h.egypay.fake("backup")
        expect_code(
            lambda: h.payments().checkout("backup", new_checkout_request(egp(4000)), h.context), "unavailable"
        )
        webhook_status = h.post(
            "/egypay/webhooks/backup", paid_webhook(started.payment.reference, egp(4000))
        ).status
        expect_status(webhook_status, 200, "webhook")
        assert find(h, started.payment.reference).status == "paid"

    engines(routing_area, body)


@pytest.mark.scenario("S-ROUTE-011")
def test_a_payment_after_a_failure_needs_review() -> None:
    def body(h: Harness) -> None:
        reference = h.checkout(2500).payment.reference
        h.fake.set_status(reference, "expired")
        h.payments().sync(reference, h.context)
        expect_status(
            h.post("/egypay/webhooks/fake", paid_webhook(reference, egp(2500))).status, 200, "webhook"
        )
        p = find(h, reference)
        assert p.status == "paid"
        assert p.needs_review is True
        assert h.events.count(PaymentNeedsReview) == 1

    engines(routing_area, body)
