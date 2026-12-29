"""Port of node/packages/egypay/test/scenarios/international.test.ts (go/scenarios_international_test.go)."""

from __future__ import annotations

import json
from collections.abc import Callable
from dataclasses import replace
from datetime import UTC, datetime

import pytest
from egypay.config import Config
from egypay.db.database import to_big_int
from egypay.drivers.paypal import HEADERS as PAYPAL_HEADERS
from egypay.drivers.stripe import SIGNATURE_HEADER as STRIPE_SIGNATURE_HEADER
from egypay.drivers.stripe import signature_header_value as stripe_signature_header_value
from egypay.events import PaymentDisputed, PaymentSucceeded
from egypay.gateway.checkout import CheckoutRequest, Customer, action_link, new_checkout_request
from egypay.gateway.ctx import with_transport
from egypay.gateway.gateway import IncomingRequest, new_refund_request
from egypay.gateway.http import OutgoingRequest
from egypay.gateway.json import decode_json, encode_json
from egypay.gateway.keys import StaticKeyStore
from egypay.store import store
from egypay.testing.egypaytest import Harness, config, engines
from egypay.testing.providers import Provider, fake_provider, fixture, signed_webhook, test_config, test_env

from scenarios.helpers import (
    RACE_TASKS,
    find,
    paid_once,
    parallel,
    provider_with,
    race_webhooks,
    raw_fixture,
    usd,
    with_app_key,
)

PAYPAL_TEST_REFERENCE = "pay_ABCDEFGHJKMNPQRSTVWXYZ23"
"""The payment the recorded PayPal fixtures belong to (order 5O190127TN364715T, capture
2GG279541U471931P)."""

PAYPAL_CERT_URL = "https://api.sandbox.paypal.com/v1/notifications/certs/CERT-egypay-test"
"""The certificate URL the recorded PayPal deliveries name."""

PAYPAL_TOLERANCE = {"EGYPAY_PAYPAL_WEBHOOK_TOLERANCE": "0"}


def world_rule(gateway: str) -> str:
    return (
        '{"version":"1","rules":[{"id":"world","kind":"route",'
        '"when":{"all":[{"attr":"customer.country","op":"exists"}]},'
        f'"then":{{"gateways":[{{"gateway":"{gateway}"}}],"country_sensitive":true}}}}]}}'
    )


def international_area(driver: str, extra: dict[str, str] | None) -> Callable[[], Config]:
    def make() -> Config:
        e = test_env(driver, None)
        e["EGYPAY_DRIVERS"] = driver
        return config({**e, **(extra or {})})

    return make


def stripe_provider(h: Harness) -> Provider:
    """Stripe answered from its fixtures, with the test clock set to now: the signed webhook
    helper signs at the current time, inside Stripe's replay window."""
    h.clock.set(datetime.now(UTC))
    http = fake_provider("stripe")
    h.context = with_transport(h.context, http)
    return http


def outgoing_header(r: OutgoingRequest, name: str) -> str:
    for header in r.headers:
        if header.name.lower() == name.lower():
            return header.value
    return ""


def sent_to(p: Provider, suffix: str) -> list[OutgoingRequest]:
    return [r for r in p.sent() if r.url.endswith(suffix)]


def body_text(r: OutgoingRequest) -> str:
    return "" if r.body is None else r.body.decode("utf-8")


def usd_request(minor: int, reference: str) -> CheckoutRequest:
    request = new_checkout_request(usd(minor))
    if reference != "":
        request.reference = reference
    request.return_url = "https://shop.example/return"
    return request


def country_request(minor: int, country: str, key: str) -> CheckoutRequest:
    request = usd_request(minor, "")
    request.idempotency_key = key
    request.customer = replace(request.customer, country=country)
    return request


def deliver_concurrently(h: Harness, driver: str, request: IncomingRequest) -> None:
    """Deliver request RACE_TASKS times at once; every delivery must answer 200."""
    statuses = [0] * RACE_TASKS

    def task(i: int) -> None:
        statuses[i] = h.payments().handle_webhook(driver, request, h.context).status

    parallel(RACE_TASKS, task, h.db)
    for status in statuses:
        assert status == 200, f"{driver}: statuses {','.join(str(s) for s in statuses)}"


def review_rows(h: Harness, id: int) -> int:
    n = h.db.scalar(
        f"select count(*) as n from {h.db.quote(store.OUTBOX)} where payment_transaction_id = ? and kind = 'needs_review'",
        [store.id_param(id)],
    )
    return to_big_int(n)


@pytest.mark.scenario("S-INTL-001")
def test_s_intl_001_parallel_stripe_webhooks() -> None:
    def body(h: Harness) -> None:
        http = stripe_provider(h)
        payments = h.payments()
        started = payments.checkout("stripe", usd_request(2073, "pay_fixture"), h.context)
        action = started.checkout.action
        assert (
            None if action is None else action_link(action)
        ) == "https://checkout.stripe.com/c/pay/cs_test_fixture"
        create = http.sent()[0]
        assert outgoing_header(create, "Stripe-Version") == "2026-12-16.endive"
        assert outgoing_header(create, "Idempotency-Key") == "egypay:pay_fixture:checkout"

        signing = test_config("stripe")
        paid = fixture("stripe/webhook_paid.json")
        request = signed_webhook(signing, paid)
        race_webhooks(h, "stripe", request, "pay_fixture")
        paid_once(h, "pay_fixture")
        assert payments.handle_webhook("stripe", request, h.context).status == 200, "redelivery"
        payment = paid_once(h, "pay_fixture")
        assert h.events.count(PaymentSucceeded) == 1
        assert payment.amount == usd(2073)

        # A dispute, delivered many times at once: one event.
        dispute = signed_webhook(signing, fixture("stripe/webhook_dispute.json"))
        deliver_concurrently(h, "stripe", dispute)
        assert h.events.count(PaymentDisputed) == 1

        # A forged delivery is refused before anything is looked up.
        forged = IncomingRequest.post(encode_json(paid)).with_header(
            STRIPE_SIGNATURE_HEADER, stripe_signature_header_value("whsec_other", 1, b"{}")
        )
        assert payments.handle_webhook("stripe", forged, h.context).status == 401, "forged delivery"

        refund_request = new_refund_request(usd(500))
        refund_request.refund_reference = "rf_stripe"
        refund = payments.refund("pay_fixture", refund_request, h.context)
        assert refund.status == "succeeded"
        calls = sent_to(http, "/v1/refunds")
        assert len(calls) == 1
        assert outgoing_header(calls[0], "Idempotency-Key") == "egypay:rf_stripe:refund"

        # Stripe's own refund event, delivered many times at once, counts nothing twice.
        refunded = {
            "id": "evt_test_fixture_refunded",
            "object": "event",
            "api_version": "2026-12-16.endive",
            "type": "charge.refunded",
            "data": {
                "object": {
                    "id": "ch_test_fixture",
                    "object": "charge",
                    "amount": 2073,
                    "amount_refunded": 500,
                    "currency": "usd",
                    "payment_intent": "pi_test_fixture",
                    "metadata": {"egypay_reference": "pay_fixture"},
                }
            },
        }
        race_webhooks(h, "stripe", signed_webhook(signing, refunded), "pay_fixture")
        payment = find(h, "pay_fixture")
        assert payment.status == "partially_refunded"
        assert payment.refunded == usd(500)

    engines(international_area("stripe", None), body)


@pytest.mark.scenario("S-INTL-002")
def test_s_intl_002_a_stripe_card_saved_from_the_webhook() -> None:
    def body(h: Harness) -> None:
        with_app_key(h)
        http = stripe_provider(h)
        payments = h.payments()
        customer = Customer(
            id="cust-1",
            first_name="Test",
            last_name="Customer",
            email="c@example.com",
            phone="0123",
            city=None,
            street=None,
            country=None,
        )
        request = usd_request(2073, "pay_fixture")
        request.customer = customer
        request.options["save_card"] = True
        payments.checkout("stripe", request, h.context)
        form = body_text(http.sent()[0])
        assert "customer_creation=always" in form
        assert "payment_intent_data%5Bsetup_future_usage%5D=off_session" in form

        # Only the signed webhook arrives: the card comes from the inquiry it triggers.
        webhook = signed_webhook(test_config("stripe"), fixture("stripe/webhook_paid.json"))
        assert payments.handle_webhook("stripe", webhook, h.context).status == 200, "webhook"
        payment = paid_once(h, "pay_fixture")
        inquiry = next((r for r in http.sent() if r.method == "GET"), None)
        assert inquiry is not None, "no inquiry"
        for expand in (
            "expand%5B%5D=payment_intent&",
            "expand%5B%5D=payment_intent.latest_charge.balance_transaction",
            "expand%5B%5D=payment_intent.payment_method",
        ):
            assert expand in inquiry.url + "&", f"inquiry lacks {expand}"
        assert payment.payer_country == "DE"
        assert payment.settled == usd(1983)
        cards = payments.saved_cards("cust-1", h.context)
        assert len(cards) == 1
        assert cards[0].provider_customer == "cus_test_fixture"
        assert cards[0].last_four == "4242"

        charge = usd_request(2073, "pay_charge")
        charge.customer = customer
        charged = payments.charge_saved_card(cards[0].id, charge, h.context)
        assert charged.payment.status == "paid"
        calls = sent_to(http, "/v1/payment_intents")
        assert len(calls) == 1, "off-session charges"
        form = body_text(calls[0])
        for f in (
            "customer=cus_test_fixture",
            "payment_method=pm_test_fixture",
            "off_session=true",
            "confirm=true",
        ):
            assert f in form, f"charge form lacks {f}"
        assert outgoing_header(calls[0], "Idempotency-Key") == "egypay:pay_charge:charge"

    engines(international_area("stripe", None), body)


@pytest.mark.scenario("S-INTL-003")
def test_s_intl_003_a_stripe_card_from_another_country() -> None:
    def body(h: Harness) -> None:
        stripe_provider(h)
        started = h.payments().checkout_routed(country_request(2073, "FR", "order-fr"), None, h.context)
        reference = started.payment.reference
        assert started.payment.routing_rule == "world"
        paid = decode_json(raw_fixture("stripe/webhook_paid.json").replace("pay_fixture", reference))
        request = signed_webhook(test_config("stripe"), paid)
        # One delivery first, so the webhook (not a racing inquiry) settles it.
        assert h.payments().handle_webhook("stripe", request, h.context).status == 200, "webhook"
        race_webhooks(h, "stripe", request, reference)
        payment = paid_once(h, reference)
        assert payment.payer_country == "DE"
        assert payment.needs_review is True
        assert review_rows(h, payment.id) == 1

    engines(international_area("stripe", {"EGYPAY_ROUTING_RULES": world_rule("stripe")}), body)


def paypal_delivery(name: str) -> IncomingRequest:
    """A recorded, signed PayPal webhook delivery."""
    file = json.loads(raw_fixture("paypal/deliveries.json"))
    delivery = file["deliveries"].get(name)
    if delivery is None:
        raise AssertionError(f"no PayPal delivery {name}")
    request = IncomingRequest.post(delivery["body"]).with_header("content-type", "application/json")
    for header, value in delivery["headers"].items():
        request.with_header(header, value)
    return request


def paypal_harnesses(extra: dict[str, str], fn: Callable[[Harness, Provider], None]) -> None:
    """The PayPal area setup: the key store serves the test certificate."""

    def body(h: Harness) -> None:
        cert = raw_fixture("paypal/test-cert.pem").encode("utf-8")
        h.egypay.set_key_store(StaticKeyStore({PAYPAL_CERT_URL: cert}))
        http = fake_provider("paypal")
        h.context = with_transport(h.context, http)
        fn(h, http)

    engines(international_area("paypal", extra), body)


def start_paypal(h: Harness) -> None:
    started = h.payments().checkout("paypal", usd_request(2073, PAYPAL_TEST_REFERENCE), h.context)
    action = started.checkout.action
    assert (None if action is None else action_link(action)) == (
        "https://www.sandbox.paypal.com/checkoutnow?token=5O190127TN364715T"
    )


def _sync_ignoring(h: Harness, reference: str) -> Callable[[int], None]:
    def task(_: int) -> None:
        try:
            h.payments().sync(reference, h.context)
        except Exception:
            pass

    return task


@pytest.mark.scenario("S-INTL-004")
def test_s_intl_004_parallel_paypal_webhooks() -> None:
    def body(h: Harness, http: Provider) -> None:
        start_paypal(h)
        request = paypal_delivery("capture_completed")
        race_webhooks(h, "paypal", request, PAYPAL_TEST_REFERENCE)
        paid_once(h, PAYPAL_TEST_REFERENCE)
        assert h.payments().handle_webhook("paypal", request, h.context).status == 200, "redelivery"
        paid_once(h, PAYPAL_TEST_REFERENCE)
        assert h.events.count(PaymentSucceeded) == 1

        # One changed byte and the signature no longer holds.
        changed = bytearray(request.body)
        changed[len(changed) - 10] ^= 1
        forged = IncomingRequest.post(bytes(changed))
        for name in PAYPAL_HEADERS:
            forged.with_header(name, request.header(name) or "")
        assert h.payments().handle_webhook("paypal", forged, h.context).status == 401, "forged delivery"

    paypal_harnesses(PAYPAL_TOLERANCE, body)


@pytest.mark.scenario("S-INTL-005")
def test_s_intl_005_an_approved_paypal_order_is_captured_once() -> None:
    def body(h: Harness, http: Provider) -> None:
        start_paypal(h)
        # The return, the approval webhook and reconciliation all reach the order at once.
        parallel(RACE_TASKS, _sync_ignoring(h, PAYPAL_TEST_REFERENCE), h.db)
        paid_once(h, PAYPAL_TEST_REFERENCE)
        captures = sent_to(http, "/capture")
        assert len(captures) == 1, "capture calls"
        assert (
            outgoing_header(captures[0], "PayPal-Request-Id")
            == "egypay:" + PAYPAL_TEST_REFERENCE + ":complete"
        )
        assert h.events.count(PaymentSucceeded) == 1
        payment = find(h, PAYPAL_TEST_REFERENCE)
        assert payment.payer_country == "DE"
        assert payment.settled == usd(1970)
        assert payment.transaction_id == "2GG279541U471931P"

        # From now on PayPal reports the captured order.
        captured = raw_fixture("paypal/order_capture.json")
        after = provider_with(
            "paypal",
            [
                ("*/v2/checkout/orders/*/capture", captured),
                ("*/v2/checkout/orders/*", captured),
            ],
            None,
        )
        h.context = with_transport(h.context, after)
        refund_request = new_refund_request(usd(500))
        refund_request.refund_reference = "rf_paypal"
        refund = h.payments().refund(PAYPAL_TEST_REFERENCE, refund_request, h.context)
        assert refund.status == "succeeded"
        calls = sent_to(after, "/v2/payments/captures/2GG279541U471931P/refund")
        assert len(calls) == 1
        assert outgoing_header(calls[0], "PayPal-Request-Id") == "egypay:rf_paypal:refund"

        # PayPal's own refund event, many times at once: the total stays 5.00.
        race_webhooks(h, "paypal", paypal_delivery("capture_refunded"), PAYPAL_TEST_REFERENCE)
        payment = find(h, PAYPAL_TEST_REFERENCE)
        assert payment.status == "partially_refunded"
        assert payment.refunded == usd(500)

        # A reversal is a dispute: one event, however often it arrives.
        deliver_concurrently(h, "paypal", paypal_delivery("capture_reversed"))
        assert h.events.count(PaymentDisputed) == 1
        # One token for everything.
        tokens = len(sent_to(http, "/v1/oauth2/token")) + len(sent_to(after, "/v1/oauth2/token"))
        assert tokens <= 1, "token requests"

    paypal_harnesses(PAYPAL_TOLERANCE, body)


@pytest.mark.scenario("S-INTL-006")
def test_s_intl_006_parallel_paypal_approvals_capture_once() -> None:
    def body(h: Harness, http: Provider) -> None:
        start_paypal(h)
        race_webhooks(h, "paypal", paypal_delivery("order_approved"), PAYPAL_TEST_REFERENCE)
        paid_once(h, PAYPAL_TEST_REFERENCE)
        assert len(sent_to(http, "/capture")) == 1, "capture calls"
        assert h.events.count(PaymentSucceeded) == 1

    paypal_harnesses(PAYPAL_TOLERANCE, body)


@pytest.mark.scenario("S-INTL-007")
def test_s_intl_007_a_paypal_payer_from_another_country() -> None:
    def body(h: Harness, http: Provider) -> None:
        started = h.payments().checkout_routed(country_request(2073, "FR", "order-fr"), None, h.context)
        reference = started.payment.reference
        failures: list[BaseException] = []

        def task(_: int) -> None:
            try:
                h.payments().sync(reference, h.context)
            except Exception as error:
                failures.append(error)

        parallel(RACE_TASKS, task, h.db)
        assert len(failures) == 0, f"inquiries failed: {failures[0] if failures else ''}"
        payment = paid_once(h, reference)
        assert len(sent_to(http, "/capture")) == 1, "capture calls"
        assert payment.payer_country == "DE"
        assert payment.needs_review is True
        assert review_rows(h, payment.id) == 1

    paypal_harnesses({"EGYPAY_ROUTING_RULES": world_rule("paypal")}, body)
