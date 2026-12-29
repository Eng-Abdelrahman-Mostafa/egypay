"""Port of go/scenarios_pipeline_ext_test.go: the other gateways' pipelines (settling by webhook
or inquiry, returns, refund webhooks and the shared callback)."""

from __future__ import annotations

from datetime import UTC, datetime

import pytest
from egypay.gateway.ctx import with_transport
from egypay.testing.egypaytest import Harness, config_with, engines
from egypay.testing.providers import Provider, fake_provider, fixture, signed_webhook, test_config, test_env

from scenarios.helpers import (
    expect_2xx,
    expect_status,
    find,
    merge_env,
    pipeline_harnesses,
    post_webhook,
    provider_with,
    settles,
    signing_config,
    start_pipeline,
)


def waits_for_the_inquiry(driver: str, inquiry: str, from_: str, to: str) -> None:
    """The inquiry fixture is edited so the payment isn't paid; the signed paid webhook answers 2xx
    and the payment stays pending."""

    def edit(path: str, body: str) -> str:
        if path != inquiry:
            return body
        if from_ not in body:
            pytest.fail(f"`{from_}` is not in {path}")
        return body.replace(from_, to)

    def body(h: Harness) -> None:
        h.context = with_transport(h.context, provider_with(driver, [], edit))
        reference = start_pipeline(h, driver)
        webhook = signed_webhook(test_config(driver), fixture(driver + "/webhook_paid.json"))
        status, text = post_webhook(h, driver, webhook)
        expect_2xx(status, text, "webhook")
        assert find(h, reference).status == "pending", f"{driver}: a webhook alone settled the payment"

    pipeline_harnesses(driver, None, body)


@pytest.mark.scenario("S-PIPE-005")
def test_geidea_settles_by_inquiry() -> None:
    settles("geidea", None)
    waits_for_the_inquiry(
        "geidea", "geidea/order.json", '"detailedStatus": "Paid"', '"detailedStatus": "Pending"'
    )


@pytest.mark.scenario("S-PIPE-006")
def test_paysky_settles_by_inquiry() -> None:
    settles("paysky", {"merchant_id": "45374", "terminal_id": "84949616"})


@pytest.mark.scenario("S-PIPE-007")
def test_paysky_waits_for_the_inquiry() -> None:
    options = {"merchant_id": "45374", "terminal_id": "84949616"}

    def body(h: Harness) -> None:
        empty = '{"Success": true, "Message": "", "TotalCountAllTransaction": 0, "Transactions": []}'
        h.context = with_transport(h.context, Provider().respond("*/FilterTransactions*", empty))
        reference = start_pipeline(h, "paysky")
        webhook = signed_webhook(signing_config("paysky", options), fixture("paysky/webhook_paid.json"))
        status, text = post_webhook(h, "paysky", webhook)
        expect_2xx(status, text, "webhook")
        assert find(h, reference).status == "pending"

    pipeline_harnesses("paysky", options, body)


@pytest.mark.scenario("S-PIPE-008")
def test_opay_settles() -> None:
    settles("opay", None)


@pytest.mark.scenario("S-PIPE-009")
def test_fawaterak_settles_by_inquiry() -> None:
    settles("fawaterak", None)
    waits_for_the_inquiry("fawaterak", "fawaterak/invoice_data.json", '"paid": 1', '"paid": 0')


@pytest.mark.scenario("S-PIPE-010")
def test_paytabs_settles() -> None:
    settles("paytabs", {"profile_id": "12345"})


@pytest.mark.scenario("S-PIPE-011")
def test_xpay_settles() -> None:
    def body(h: Harness) -> None:
        # XPay webhooks are signed now: the clock runs at the real time for the replay window.
        h.clock.set(datetime.now(UTC))
        h.context = with_transport(h.context, fake_provider("xpay"))
        reference = start_pipeline(h, "xpay")
        webhook = signed_webhook(test_config("xpay"), fixture("xpay/webhook_paid.json"))
        for attempt in range(2):
            status, text = post_webhook(h, "xpay", webhook)
            expect_2xx(status, text, "webhook")
            assert find(h, reference).status == "paid", f"after webhook {attempt}"

    pipeline_harnesses("xpay", None, body)


@pytest.mark.scenario("S-PIPE-012")
def test_xpay_returns_and_refund_webhooks() -> None:
    def body(h: Harness) -> None:
        h.clock.set(datetime.now(UTC))
        h.context = with_transport(h.context, fake_provider("xpay"))
        reference = start_pipeline(h, "xpay")
        response = h.get("/egypay/return/xpay?session_id=cs_test_a1b2c3d4e5f6")
        expect_status(response.status, 303, "return")
        assert find(h, reference).status == "paid", "after the return"
        refund = {
            "id": "evt_test_refund_1",
            "object": "event",
            "api_version": "2026-12-10",
            "created": "2026-12-17T11:00:00.000Z",
            "type": "charge.refunded",
            "livemode": False,
            "data": {
                "object": {
                    "id": "ch_test_1a2b3c4d",
                    "object": "charge",
                    "amount": 10000,
                    "amountRefunded": 2500,
                    "currency": "EGP",
                    "refunded": False,
                    "paymentIntentId": "pi_test_9f8e7d6c5b4a",
                }
            },
            "request": None,
        }
        webhook = signed_webhook(test_config("xpay"), refund)
        status, text = post_webhook(h, "xpay", webhook)
        expect_2xx(status, text, "refund webhook")
        assert find(h, reference).status == "paid", "after the refund webhook"

    pipeline_harnesses("xpay", None, body)


@pytest.mark.scenario("S-PIPE-013")
def test_myfatoorah_settles_by_inquiry() -> None:
    settles("myfatoorah", None)
    waits_for_the_inquiry(
        "myfatoorah", "myfatoorah/invoice.json", '"Status": "SUCCESS"', '"Status": "INPROGRESS"'
    )


@pytest.mark.scenario("S-PIPE-014")
def test_myfatoorah_returns_and_refund_webhooks() -> None:
    def body(h: Harness) -> None:
        h.context = with_transport(h.context, fake_provider("myfatoorah"))
        reference = start_pipeline(h, "myfatoorah")
        response = h.get("/egypay/return/myfatoorah?reference=pay_fixture&paymentId=07077323798392274173")
        expect_status(response.status, 303, "return")
        assert find(h, reference).status == "paid", "after the return"
        webhook = signed_webhook(test_config("myfatoorah"), fixture("myfatoorah/webhook_refund.json"))
        status, text = post_webhook(h, "myfatoorah", webhook)
        expect_2xx(status, text, "refund webhook")
        assert find(h, reference).status == "paid", "after the refund webhook"

    pipeline_harnesses("myfatoorah", None, body)


@pytest.mark.scenario("S-PIPE-020")
def test_the_single_callback_tells_myfatoorah_from_kashier() -> None:
    env = merge_env(test_env("kashier"), test_env("myfatoorah"))
    env["EGYPAY_CALLBACK_GATEWAYS"] = "kashier,myfatoorah"

    def body(h: Harness) -> None:
        h.context = with_transport(h.context, fake_provider("myfatoorah"))
        reference = start_pipeline(h, "myfatoorah")
        payload = fixture("myfatoorah/webhook_paid.json")
        webhook = signed_webhook(test_config("myfatoorah"), payload)
        expect_status(h.payments().handle_any_webhook(webhook, h.context).status, 200, "shared callback")
        assert find(h, reference).status == "paid"
        forged = signed_webhook(
            test_config("myfatoorah").credential("webhook_secret", "not-the-secret"), payload
        )
        expect_status(h.payments().handle_any_webhook(forged, h.context).status, 401, "forged")

    engines(config_with(env), body)
