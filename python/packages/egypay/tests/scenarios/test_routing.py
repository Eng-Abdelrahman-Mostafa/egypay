"""Port of go/scenarios_routing_test.go (S-ROUTE-007 lives in test_webhooks.py)."""

from __future__ import annotations

from collections.abc import Callable

import pytest
from egypay.config import Config, from_env, map_env
from egypay.drivers.fake import FakeGateway, paid_webhook
from egypay.events import PaymentNeedsReview, PaymentSucceeded
from egypay.fees import fixed, new_schedule, percent_bps
from egypay.gateway.checkout import CheckoutRequest, new_checkout_request
from egypay.gateway.errors import EgypayError, err_connection_refused, err_provider, err_timed_out
from egypay.gateway.method import card
from egypay.gateway.money import egp
from egypay.intents import GatewayOption, new_selection
from egypay.routing.routing import new_route
from egypay.testing.egypaytest import Harness, engines, rejection

from scenarios.helpers import expect_code, expect_status, find, merge_env, routing_area, routing_env


def routing_with(extra: dict[str, str]) -> Callable[[], Config]:
    """The routing area setup with extra variables."""
    return lambda: from_env(map_env(merge_env(routing_env(), extra)))


def routing_fakes(h: Harness) -> tuple[FakeGateway, FakeGateway, FakeGateway]:
    """The area's three gateways' provider sides."""
    h.fake = h.egypay.fake("fake")
    return h.fake, h.egypay.fake("backup"), h.egypay.fake("spare")


def egp_order(minor: int) -> CheckoutRequest:
    return new_checkout_request(egp(minor))


def keyed(request: CheckoutRequest, key: str) -> CheckoutRequest:
    request.idempotency_key = key
    return request


def checkouts(g: FakeGateway, want: int, what: str) -> None:
    assert len(g.checkouts()) == want, f"{what}: checkout calls"


@pytest.mark.scenario("S-ROUTE-001")
def test_s_route_001_the_primary_takes_the_payment() -> None:
    def run(h: Harness) -> None:
        primary, backup, _ = routing_fakes(h)
        started = h.payments().checkout_routed(egp_order(10000), None, h.context)
        assert started.payment.provider == "fake"
        assert len(started.skipped) == 0
        assert started.intent is not None
        checkouts(primary, 1, "fake")
        checkouts(backup, 0, "backup")

    engines(routing_area, run)


@pytest.mark.scenario("S-ROUTE-002")
def test_s_route_002_a_refused_connection_fails_over() -> None:
    def run(h: Harness) -> None:
        primary, backup, spare = routing_fakes(h)
        primary.fail_checkouts(err_connection_refused("fake"))
        payments = h.payments()
        started = payments.checkout_routed(egp_order(10000), None, h.context)
        assert started.payment.provider == "backup"
        assert len(started.skipped) == 1
        assert started.skipped[0].gateway == "fake"
        skipped_reference = started.skipped[0].reference
        assert skipped_reference is not None
        # The refused attempt is stored as failed: the provider never saw it.
        assert find(h, skipped_reference).status == "failed", "refused attempt"
        checkouts(backup, 1, "backup")
        checkouts(spare, 0, "spare")
        assert started.intent is not None
        attempts = payments.attempts(started.intent.reference, h.context)
        assert len(attempts) == 2

    engines(routing_area, run)


@pytest.mark.scenario("S-ROUTE-003")
def test_s_route_003_only_certain_refusals_fail_over() -> None:
    def run(h: Harness) -> None:
        primary, backup, _ = routing_fakes(h)
        payments = h.payments()

        # A 4xx refusal proves the provider holds nothing.
        primary.fail_checkouts(err_provider("fake", 422, "", "merchant disabled"))
        started = payments.checkout_routed(egp_order(5000), None, h.context)
        assert started.payment.provider == "backup"

        # A timeout may hide a payment the provider created: routing stops.
        primary.fail_checkouts(err_timed_out("fake"))
        error = rejection(lambda: payments.checkout_routed(egp_order(6000), None, h.context))
        assert isinstance(error, EgypayError)
        assert error.code == "http"
        assert error.timeout is True, "expected a timeout"
        checkouts(backup, 1, "backup after a timeout")

        # So does a server error.
        primary.fail_checkouts(err_provider("fake", 503, "", "unavailable"))
        expect_code(lambda: payments.checkout_routed(egp_order(7000), None, h.context), "provider")
        checkouts(backup, 1, "backup after a 503")

    engines(routing_area, run)


@pytest.mark.scenario("S-ROUTE-004")
def test_s_route_004_a_retry_after_an_unknown_outcome() -> None:
    def run(h: Harness) -> None:
        primary, backup, _ = routing_fakes(h)
        primary.fail_checkouts(err_timed_out("fake"))
        payments = h.payments()

        def request() -> CheckoutRequest:
            return keyed(egp_order(8000), "order-80")

        assert rejection(lambda: payments.checkout_routed(request(), None, h.context)), (
            "the timed-out checkout succeeded"
        )
        primary.clear_checkout_failures()

        # Same key again: the first attempt may still be paid at the provider.
        expect_code(lambda: payments.checkout_routed(request(), None, h.context), "invalid_state")
        checkouts(backup, 0, "backup")
        checkouts(primary, 0, "fake")

        # Once reconciliation learns the provider never took it, a new attempt may start.
        intent = payments.create_intent(request(), h.context)
        attempts = payments.attempts(intent.reference, h.context)
        stuck = attempts[0].reference
        primary.set_status(stuck, "failed")
        payments.sync(stuck, h.context)
        retried = payments.checkout_routed(request(), None, h.context)
        assert retried.replayed is False
        assert retried.payment.provider == "fake"

    engines(routing_area, run)


@pytest.mark.scenario("S-ROUTE-005")
def test_s_route_005_a_repeated_routed_checkout_returns_the_open_attempt() -> None:
    def run(h: Harness) -> None:
        primary, _, _ = routing_fakes(h)
        payments = h.payments()
        first = payments.checkout_routed(keyed(egp_order(9000), "order-90"), None, h.context)
        again = payments.checkout_routed(keyed(egp_order(9000), "order-90"), None, h.context)
        assert again.replayed is True
        assert again.payment.reference == first.payment.reference
        checkouts(primary, 1, "fake")
        expect_code(
            lambda: payments.checkout_routed(keyed(egp_order(9100), "order-90"), None, h.context),
            "idempotency_conflict",
        )

    engines(routing_area, run)


@pytest.mark.scenario("S-ROUTE-006")
def test_s_route_006_unavailable_gateways_are_skipped() -> None:
    def run(h: Harness) -> None:
        primary, backup, spare = routing_fakes(h)
        payments = h.payments()
        started = payments.checkout_routed(egp_order(15000), None, h.context)
        assert started.payment.provider == "spare"
        assert [s.gateway for s in started.skipped] == ["fake", "backup"]
        checkouts(primary, 0, "fake")
        checkouts(backup, 0, "backup")
        checkouts(spare, 1, "spare")

        expect_code(lambda: payments.checkout("fake", egp_order(1000), h.context), "unavailable")

        # An explicit route wins over the configured one.
        started = payments.checkout_routed(egp_order(2000), new_route("backup"), h.context)
        assert started.payment.provider == "backup", "explicit route"

    engines(routing_with({"EGYPAY_FAKE_ENABLED": "false", "EGYPAY_BACKUP_MAX_MINOR": "10000"}), run)


@pytest.mark.scenario("S-ROUTE-008")
def test_s_route_008_the_circuit_opens_and_routing_moves_on() -> None:
    def run(h: Harness) -> None:
        primary, backup, _ = routing_fakes(h)
        primary.fail_checkouts(err_connection_refused("fake"))
        payments = h.payments()
        for i in range(2):
            started = payments.checkout_routed(egp_order(1000), None, h.context)
            assert len(started.skipped) > 0, f"checkout {i + 1}"
            assert started.skipped[0].reference is not None, f"checkout {i + 1}"
        # Open: the primary isn't tried at all now (no attempt is stored for it).
        started = payments.checkout_routed(egp_order(1000), None, h.context)
        assert started.payment.provider == "backup"
        assert "circuit" in started.skipped[0].reason
        assert started.skipped[0].reference is None
        checkouts(backup, 3, "backup")

    engines(routing_with({"EGYPAY_CIRCUIT_THRESHOLD": "2"}), run)


@pytest.mark.scenario("S-ROUTE-009")
def test_s_route_009_the_picker_lists_gateways_and_methods() -> None:
    def run(h: Harness) -> None:
        routing_fakes(h)
        h.egypay.set_fees(
            new_schedule()
            .surcharge(fixed(500).for_provider("backup").for_method("card"))
            .gateway(percent_bps(200).named("card processing"))
        )
        payments = h.payments()
        intent = payments.create_intent(egp_order(20000), h.context)
        options = payments.options(intent.reference, h.context)
        card_option: GatewayOption | None = None
        spare: GatewayOption | None = None
        for o in options:
            if o.gateway == "backup" and o.method == "card":
                card_option = o
            if o.gateway == "spare" and spare is None:
                spare = o
            assert o.gateway not in ("paymob", "kashier"), f"unconfigured gateway {o.gateway} listed"
        assert card_option is not None
        assert card_option.available is True
        assert card_option.label == "Backup cards"
        assert card_option.logo == "backup"
        assert card_option.surcharge == egp(500)
        assert card_option.total == egp(20500)
        assert card_option.fees.rules == ["card processing"]
        assert spare is not None
        assert spare.available is False
        assert spare.reason is not None
        assert "disabled" in spare.reason

        choice = new_selection("backup").with_method(card)
        started = payments.execute(intent.reference, choice, h.context)
        assert started.payment.provider == "backup"
        assert started.payment.amount == egp(20500)
        again = payments.execute(intent.reference, choice, h.context)
        assert again.replayed is True
        assert again.payment.reference == started.payment.reference

    engines(routing_with({"EGYPAY_SPARE_ENABLED": "false"}), run)


@pytest.mark.scenario("S-ROUTE-010")
def test_s_route_010_a_second_paid_attempt_is_flagged() -> None:
    def run(h: Harness) -> None:
        routing_fakes(h)
        payments = h.payments()
        intent = payments.create_intent(egp_order(30000), h.context)
        first = payments.execute(intent.reference, new_selection("fake"), h.context)
        second = payments.execute(intent.reference, new_selection("backup"), h.context)
        for attempt in (first, second):
            webhook = paid_webhook(attempt.payment.reference, egp(30000))
            expect_status(
                h.post("/egypay/webhooks/" + attempt.payment.provider, webhook).status,
                200,
                attempt.payment.provider,
            )
        paid = payments.intent(intent.reference, h.context)
        assert paid is not None
        assert paid.status == "paid"
        assert paid.paid_transaction_id == first.payment.id
        p = find(h, second.payment.reference)
        assert p.status == "paid"
        assert p.needs_review is True
        assert h.events.count(PaymentSucceeded) == 2
        assert h.events.count(PaymentNeedsReview) == 1
        expect_code(
            lambda: payments.execute(intent.reference, new_selection("spare"), h.context), "invalid_state"
        )

    engines(routing_area, run)
