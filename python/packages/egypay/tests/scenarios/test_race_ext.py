"""Port of go/scenarios_race_ext_test.go: MyFatoorah's paid and refund webhooks delivered many
times at once (real threads, each on its own database connection) count once."""

from __future__ import annotations

from collections.abc import Callable

import pytest
from egypay.events import PaymentSucceeded
from egypay.gateway.checkout import new_checkout_request
from egypay.gateway.ctx import with_transport
from egypay.gateway.money import egp
from egypay.store import store
from egypay.testing.egypaytest import Harness, config_with, engines
from egypay.testing.providers import Provider, fake_provider, fixture, signed_webhook, test_config, test_env

from scenarios.helpers import (
    PIPELINE_REFERENCE,
    expect_code,
    expect_status,
    find,
    paid_once,
    provider_with,
    race_webhooks,
    refund_of,
)


def my_fatoorah_harnesses(fn: Callable[[Harness], None]) -> None:
    engines(config_with(test_env("myfatoorah")), fn)


def my_fatoorah_refund_status(refund_status: str) -> Provider:
    """MyFatoorah's API from its fixtures, with the refund-status endpoint answering refund_status."""
    return provider_with("myfatoorah", [("*/v2/GetRefundStatus", refund_status)], None)


@pytest.mark.scenario("S-CONC-010")
def test_parallel_myfatoorah_webhooks_settle_once() -> None:
    def body(h: Harness) -> None:
        h.context = with_transport(h.context, fake_provider("myfatoorah"))
        request = new_checkout_request(egp(10000))
        request.reference = PIPELINE_REFERENCE
        reference = h.payments().checkout("myfatoorah", request, h.context).payment.reference
        hook = signed_webhook(test_config("myfatoorah"), fixture("myfatoorah/webhook_paid.json"))
        race_webhooks(h, "myfatoorah", hook, reference)
        paid_once(h, reference)
        assert h.events.count(PaymentSucceeded) == 1

    my_fatoorah_harnesses(body)


@pytest.mark.scenario("S-CONC-012")
def test_parallel_myfatoorah_refund_webhooks_count_once() -> None:
    def body(h: Harness) -> None:
        base = h.context
        config = test_config("myfatoorah")
        h.context = with_transport(
            base, my_fatoorah_refund_status('{"IsSuccess": true, "Data": {"RefundStatusResult": []}}')
        )
        request = new_checkout_request(egp(10000))
        request.reference = PIPELINE_REFERENCE
        h.payments().checkout("myfatoorah", request, h.context)
        paid = signed_webhook(config, fixture("myfatoorah/webhook_paid.json"))
        expect_status(h.payments().handle_webhook("myfatoorah", paid, h.context).status, 200, "paid webhook")
        # MyFatoorah takes the refund for review.
        refund = h.payments().refund(PIPELINE_REFERENCE, refund_of(2500, "rf_mf"), h.context)
        assert refund.status == "pending"

        # Approved: the signed refund webhook, delivered many times at once, and the refund status
        # now listing it.
        h.context = with_transport(
            base,
            my_fatoorah_refund_status(
                '{"IsSuccess": true, "Data": {"RefundStatusResult": [\n'
                '\t\t\t{"RefundId": 309963, "RefundStatus": "Refunded", "RefundAmount": 25,'
                ' "BaseCurrency": "EGP"}]}}'
            ),
        )
        hook = signed_webhook(config, fixture("myfatoorah/webhook_refund.json"))
        race_webhooks(h, "myfatoorah", hook, PIPELINE_REFERENCE)
        payment = find(h, PIPELINE_REFERENCE)
        assert payment.status == "partially_refunded"
        assert payment.refunded.minor == 2500
        n = h.db.scalar(
            f"select count(*) as n from {h.db.quote(store.EVENTS)} where payment_transaction_id = ?"
            " and to_status = 'partially_refunded'",
            [payment.id],
        )
        assert int(n) == 1

        # The application records its own refund's outcome: the total stays 2500, not 5000.
        h.payments().complete_refund("rf_mf", "succeeded", "309963", h.context)
        payment = find(h, PIPELINE_REFERENCE)
        assert payment.refunded.minor == 2500
        assert store.refundable(payment).minor == 7500
        expect_code(
            lambda: h.payments().refund(PIPELINE_REFERENCE, refund_of(7501, ""), h.context),
            "refund_exceeds_paid",
        )

    my_fatoorah_harnesses(body)
