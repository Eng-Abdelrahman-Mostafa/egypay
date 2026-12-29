"""Port of go/scenarios_routing_ext_test.go."""

from __future__ import annotations

import pytest
from egypay.config import Config
from egypay.drivers.fake import TEST_SECRET, paid_webhook
from egypay.gateway.checkout import CheckoutRequest, new_checkout_request
from egypay.gateway.money import egp
from egypay.gateway.scope import CENTRAL_OWNER
from egypay.intents import new_selection
from egypay.migrations import migrate, settings_table_migrations
from egypay.scope import SCOPE_CENTRAL, StaticTenants, tenant_scope
from egypay.settings_provider import new_database_settings
from egypay.testing.egypaytest import Harness, config, engines

from scenarios.helpers import RACE_TASKS, parallel, routing_area


def egp_order(minor: int) -> CheckoutRequest:
    return new_checkout_request(egp(minor))


@pytest.mark.scenario("S-CONC-009")
def test_s_conc_009_two_paid_attempts_of_one_intent_pay_it_once() -> None:
    def run(h: Harness) -> None:
        h.fake = h.egypay.fake("fake")
        h.egypay.fake("backup")
        h.egypay.fake("spare")
        payments = h.payments()
        intent = payments.create_intent(egp_order(7000), h.context)
        first = payments.execute(intent.reference, new_selection("fake"), h.context)
        second = payments.execute(intent.reference, new_selection("backup"), h.context)
        attempts = [first, second]

        statuses = [0] * RACE_TASKS

        def task(i: int) -> None:
            attempt = attempts[i % 2]
            webhook = paid_webhook(attempt.payment.reference, egp(7000))
            statuses[i] = h.payments().handle_webhook(attempt.payment.provider, webhook, h.context).status

        parallel(RACE_TASKS, task, h.db)
        for status in statuses:
            assert status == 200, f"statuses {','.join(str(s) for s in statuses)}"

        stored = payments.attempts(intent.reference, h.context)
        assert len(stored) == 2
        paid = payments.intent(intent.reference, h.context)
        assert paid is not None
        assert paid.status == "paid"
        assert paid.paid_transaction_id is not None
        flagged: list[int] = []
        for attempt in stored:
            assert attempt.status == "paid", f"attempt {attempt.reference}"
            if attempt.needs_review:
                flagged.append(attempt.id)
        assert len(flagged) == 1, f"flagged {','.join(str(f) for f in flagged)}"
        assert flagged[0] != paid.paid_transaction_id

    engines(routing_area, run)


@pytest.mark.scenario("S-SET-002")
def test_s_set_002_the_routing_order_is_a_setting_per_owner() -> None:
    def settings_config() -> Config:
        return config(
            {
                "EGYPAY_DRIVERS": "backup",
                "EGYPAY_BACKUP_DRIVER": "fake",
                "EGYPAY_BACKUP_SECRET": TEST_SECRET,
                "EGYPAY_ROUTE": "fake,backup",
            }
        )

    def run(h: Harness) -> None:
        h.egypay.fake("fake")
        h.egypay.fake("backup")
        # The tenant's own accounts for both gateways (its tenant data).
        h.egypay.set_tenancy(
            StaticTenants(
                {"acme": {"drivers": {"fake": {"secret": TEST_SECRET}, "backup": {"secret": TEST_SECRET}}}}
            )
        )
        migrate(h.db, settings_table_migrations())
        provider = new_database_settings()
        h.egypay.set_settings_providers(provider)
        ctx = h.db_context()
        provider.put(ctx, "acme", "egypay", "route", ["backup", "fake"], False)
        # The central application caps the primary for everyone (a locked value).
        provider.put(ctx, CENTRAL_OWNER, "egypay", "gateways", {"fake": {"max_minor": 5000}}, True)
        assert len(provider.load(ctx, "acme", "egypay")) > 0, "the tenant's settings"

        central = h.payments().scope(SCOPE_CENTRAL)
        assert central.checkout_routed(egp_order(1000), None, h.context).payment.provider == "fake", (
            "central 1000"
        )
        theirs = central.scope(tenant_scope("acme"))
        p = theirs.checkout_routed(egp_order(1000), None, h.context).payment
        assert p.provider == "backup", "acme 1000"
        assert p.tenant_id == "acme"
        # Over the central cap: the primary is skipped.
        assert central.checkout_routed(egp_order(6000), None, h.context).payment.provider == "backup", (
            "central 6000"
        )

    engines(settings_config, run)
