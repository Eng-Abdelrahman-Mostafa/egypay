"""Port of node/packages/egypay/test/scenarios/tenancy.test.ts (go/scenarios_tenancy_test.go)."""

from __future__ import annotations

import pytest
from egypay.drivers.fake import TEST_SECRET, paid_webhook, webhook
from egypay.events import PaymentSucceeded, WebhookRejected
from egypay.gateway.checkout import new_checkout_request
from egypay.gateway.money import egp
from egypay.outbox import DeliveryReport
from egypay.scope import StaticTenants, TenantCredentials, TenantData, with_tenant
from egypay.testing.egypaytest import Harness, engines

from scenarios.helpers import expect_code, expect_status


def tenant_data(secret: str) -> TenantData:
    """A tenant's egypay data with its own fake secret."""
    return {"default": "fake", "drivers": {"fake": {"secret": secret}}}


@pytest.mark.scenario("S-TEN-001")
def test_each_tenant_is_verified_with_its_own_secret() -> None:
    def body(h: Harness) -> None:
        tenants = StaticTenants({"acme": tenant_data("acme-secret"), "globex": tenant_data("globex-secret")})
        h.egypay.set_tenancy(tenants)
        acme = with_tenant(h.context, "acme")
        started = h.payments().checkout("", new_checkout_request(egp(9000)), acme)
        reference = started.payment.reference
        assert started.payment.tenant_id == "acme"
        assert h.payments().webhook_url("fake", acme) == "https://shop.test/egypay/webhooks/fake/acme"
        payload = {
            "event_id": "evt_" + reference + "_paid",
            "reference": reference,
            "transaction_id": "txn_" + reference,
            "status": "paid",
            "amount_minor": 9000,
            "currency": "EGP",
        }

        def post(path: str, secret: str) -> int:
            return h.post(path, webhook(secret, payload)).status

        expect_status(post("/egypay/webhooks/fake/acme", TEST_SECRET), 401, "central secret to acme")
        expect_status(post("/egypay/webhooks/fake/acme", "globex-secret"), 401, "globex secret to acme")
        assert h.events.count(WebhookRejected) == 2
        expect_status(post("/egypay/webhooks/fake/globex", "globex-secret"), 200, "globex")
        expect_status(post("/egypay/webhooks/fake", TEST_SECRET), 200, "central")
        assert h.events.count(PaymentSucceeded) == 0, "a tenant that does not own the payment settled it"
        expect_status(post("/egypay/webhooks/fake/acme", "acme-secret"), 200, "acme")
        assert h.events.count(PaymentSucceeded) == 1
        assert h.payments().find_or_fail(reference, acme).status == "paid"
        assert h.payments().find(reference, h.context) is None, "the central application sees acme's payment"
        expect_status(post("/egypay/webhooks/fake/999999", "acme-secret"), 404, "unknown tenant")

    engines(None, body)


@pytest.mark.scenario("S-TEN-002")
def test_no_fallback_to_the_central_account() -> None:
    def body(h: Harness) -> None:
        tenants = StaticTenants({"bare": None})
        h.egypay.set_tenancy(tenants)
        driver = h.egypay.driver_for("bare", "fake", h.context)
        expect_code(lambda: driver.config().secret("secret"), "not_configured")

        fallback = TenantCredentials(tenants, True)
        config = fallback.resolve(h.context, "bare", "fake", h.egypay.config())
        assert config.secret("secret") == TEST_SECRET

        bare = with_tenant(h.context, "bare")
        h.egypay.resolve_credentials_with(fallback)
        reference = h.payments().checkout("fake", new_checkout_request(egp(1000)), bare).payment.reference
        h.egypay.resolve_credentials_with(TenantCredentials(tenants))
        status = h.post("/egypay/webhooks/fake/bare", paid_webhook(reference, egp(1000))).status
        expect_status(status, 401, "central secret to the bare tenant")

    engines(None, body)


@pytest.mark.scenario("S-BEHALF-003")
def test_a_failing_listener_is_retried_from_the_outbox() -> None:
    def body(h: Harness) -> None:
        h.egypay.set_tenancy(StaticTenants({"acme": None}))
        reference = h.checkout(6000).payment.reference
        h.fake.set_status(reference, "paid")
        h.events.fail_on(PaymentSucceeded, RuntimeError("listener down"))
        payment = h.payments().sync(reference, h.context)
        assert payment is not None
        assert payment.status == "paid"
        rows = h.outbox_rows()
        assert len(rows) == 1
        assert rows[0].status == "pending"
        assert rows[0].last_error is not None
        assert h.events.count(PaymentSucceeded) == 0, "the failing listener recorded the event"
        h.events.fail_on(PaymentSucceeded, None)
        result = h.payments().deliver_outbox(-60_000, 10, h.context)
        assert result == DeliveryReport(tried=1, delivered=1)
        assert h.events.count(PaymentSucceeded) == 1
        rows = h.outbox_rows()
        assert rows[0].status == "delivered"
        result = h.payments().deliver_outbox(-60_000, 10, h.context)
        assert result.tried == 0
        assert h.events.count(PaymentSucceeded) == 1

    engines(None, body)
