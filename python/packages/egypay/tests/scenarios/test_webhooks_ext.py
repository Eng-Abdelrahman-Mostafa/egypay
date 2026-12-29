"""Port of node/packages/egypay/test/scenarios/webhooks_ext.test.ts (go/scenarios_webhooks_ext_test.go)."""

from __future__ import annotations

import json

import pytest
from egypay.drivers.fake import TEST_SECRET, paid_webhook, webhook
from egypay.gateway.checkout import new_checkout_request
from egypay.gateway.ctx import Ctx
from egypay.gateway.errors import err_http
from egypay.gateway.money import egp
from egypay.manager import Egypay
from egypay.testing.egypaytest import Harness, config_with, engines
from egypay.webhook import ProcessWebhook

from scenarios.helpers import expect_status, find


class SyncWebhookQueue:
    """Runs queued webhook processing at once, like Laravel's sync queue."""

    def __init__(self, e: Egypay) -> None:
        self.e = e
        self.queued = 0

    def dispatch_webhook(self, ctx: Ctx, job: ProcessWebhook, queue: str = "") -> None:
        self.queued += 1
        # A failing job leaves its receipt failed for the retry command, as a failed queued job does.
        try:
            job.run(self.e, ctx)
        except Exception:
            pass  # left failed


@pytest.mark.scenario("S-WH-005")
def test_queued_processing_and_retries() -> None:
    def body(h: Harness) -> None:
        queue = SyncWebhookQueue(h.egypay)
        h.egypay.set_queue(queue)
        reference = h.checkout(4000).payment.reference
        expect_status(
            h.post("/egypay/webhooks/fake", paid_webhook(reference, egp(4000))).status, 200, "paid webhook"
        )
        assert find(h, reference).status == "paid"
        assert queue.queued == 1

        # A refund event needs an inquiry; the provider is down, so processing fails.
        h.fake.fail_next(err_http("fake", "connection reset", False, True))
        refund = webhook(
            TEST_SECRET,
            {"event_id": "r-down", "kind": "refund", "reference": reference, "status": "refunded"},
        )
        h.post("/egypay/webhooks/fake", refund)
        last = h.receipts()[-1]
        assert last.status == "failed"
        assert last.event_key == "r-down"

        # The retry command picks it up once it's old enough.
        h.clock.advance(5 * 60_000)
        result = h.command("egypay:webhooks:retry --older-than 1")
        assert result.exit_code == 0, result.output
        assert "1 retried, 1 processed" in result.output
        last = h.receipts()[-1]
        assert last.status == "processed"

    engines(config_with({"EGYPAY_WEBHOOK_QUEUE": "true"}), body)


@pytest.mark.scenario("S-WH-007")
def test_the_status_route() -> None:
    def on(h: Harness) -> None:
        reference = h.checkout(7000).payment.reference
        response = h.get("/egypay/transactions/" + reference)
        expect_status(response.status, 200, "status route")
        body = json.loads(response.body)
        assert body["status"] == "pending"
        assert body["amount"] == "70.00"
        assert body["link"] == "https://fake.egypay.test/checkout/" + reference
        assert response.headers["cache-control"] == "no-store"
        expect_status(h.get("/egypay/transactions/pay_missing").status, 404, "missing payment")

    engines(None, on)

    def off(h: Harness) -> None:
        reference = h.checkout(7000).payment.reference
        expect_status(h.get("/egypay/transactions/" + reference).status, 404, "switched off")

    engines(config_with({"EGYPAY_STATUS_ROUTE": "false"}), off)


@pytest.mark.scenario("S-WH-008")
def test_tenant_urls_without_tenancy_are_not_found() -> None:
    def body(h: Harness) -> None:
        assert h.egypay.tenancy() is None
        reference = h.checkout(1000).payment.reference
        status = h.post("/egypay/webhooks/fake/acme", paid_webhook(reference, egp(1000))).status
        expect_status(status, 404, "tenant URL")
        assert find(h, reference).status == "pending"

    engines(None, body)


@pytest.mark.scenario("S-WH-009")
def test_drivers_and_reconcile_commands() -> None:
    def body(h: Harness) -> None:
        result = h.command("egypay:drivers")
        assert result.exit_code == 0
        assert "fake" in result.output
        assert "paymob" in result.output
        reference = h.checkout(8000).payment.reference
        h.fake.set_status(reference, "paid")
        h.clock.advance(30 * 60_000)
        result = h.command("egypay:reconcile")
        assert result.exit_code == 0, result.output
        assert "1 checked, 1 changed" in result.output
        assert find(h, reference).status == "paid"
        result = h.command("egypay:reconcile")
        assert result.exit_code == 0, result.output
        assert "0 checked" in result.output

    engines(None, body)


@pytest.mark.scenario("S-CONC-006")
def test_the_single_callback_identifies_the_gateway_by_signature() -> None:
    config = config_with(
        {
            "EGYPAY_DRIVERS": "backup",
            "EGYPAY_BACKUP_DRIVER": "fake",
            "EGYPAY_BACKUP_SECRET": "backup-secret",
            "EGYPAY_CALLBACK_GATEWAYS": "fake,backup",
        }
    )

    def body(h: Harness) -> None:
        h.egypay.fake("backup")
        payments = h.payments()
        started = payments.checkout("backup", new_checkout_request(egp(17000)), h.context)
        reference = started.payment.reference
        payload = {"reference": reference, "status": "paid", "amount_minor": 17000, "currency": "EGP"}

        # Signed with the primary's secret: it verifies as `fake`, which doesn't own the payment.
        expect_status(
            payments.handle_any_webhook(webhook(TEST_SECRET, payload), h.context).status, 200, "fake's secret"
        )
        assert find(h, reference).status == "pending"
        expect_status(
            payments.handle_any_webhook(webhook("nobody", payload), h.context).status, 401, "nobody's secret"
        )
        backup = payments.handle_any_webhook(webhook("backup-secret", payload), h.context).status
        expect_status(backup, 200, "backup's secret")
        assert find(h, reference).status == "paid"

    engines(config, body)
