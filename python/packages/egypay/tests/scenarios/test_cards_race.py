"""Port of go/scenarios_cards_race_test.go: Kashier card webhooks and saved-card charges raced
on real threads (each on its own database connection) save one card and settle once."""

from __future__ import annotations

from collections.abc import Callable
from dataclasses import replace
from typing import Any

import pytest
from egypay.events import PaymentSucceeded
from egypay.gateway.checkout import CheckoutRequest, new_checkout_request
from egypay.gateway.ctx import with_transport
from egypay.gateway.gateway import IncomingRequest
from egypay.gateway.json import encode_json
from egypay.gateway.money import egp
from egypay.store import store
from egypay.testing.egypaytest import Harness, config, engines
from egypay.testing.providers import Provider, fixture, signed_webhook, test_config, test_env

from scenarios.helpers import (
    PIPELINE_REFERENCE,
    expect_status,
    find,
    paid_transitions,
    parallel,
    provider_with,
    status_changed_rows,
    with_app_key,
)

CARD_RACE_TASKS = 16
CARD_RACE_CUSTOMER = "01000000000"
KASHIER_ORDERS_URL = "https://test-fep.kashier.io/v3/orders"


def kashier_card_harnesses(fn: Callable[[Harness], None]) -> None:
    """Run fn on every engine with kashier configured from its test config."""

    def c() -> Any:
        return config({**test_env("kashier", None), "EGYPAY_DRIVERS": "backup,kashier"})

    def body(h: Harness) -> None:
        with_app_key(h)
        fn(h)

    engines(c, body)


def kashier_card_provider(reference: str, amount100: bool, first: list[tuple[str, str]]) -> Provider:
    """Kashier's API from its fixtures with the transaction record of reference, after the answers
    in first."""

    def edit(_path: str, body: str) -> str:
        body = body.replace('"0000000000"', '"' + reference + '"')
        if amount100:
            body = body.replace('"105"', '"100"')
        return body

    return provider_with("kashier", first, edit)


def kashier_request(reference: str, save: bool) -> CheckoutRequest:
    request = new_checkout_request(egp(10000))
    request.reference = reference
    request.customer = replace(
        request.customer,
        id=CARD_RACE_CUSTOMER,
        first_name="Test",
        last_name="Customer",
        email="c@example.com",
        phone="0123",
    )
    if save:
        request.options = {**request.options, "save_card": True}
    return request


def race_kashier_webhooks(h: Harness, request: IncomingRequest, reference: str) -> None:
    """Deliver request to kashier CARD_RACE_TASKS times at once, with inquiries mixed in (an
    inquiry may fail on a transient lock; the webhooks must still settle once)."""
    codes = [0] * CARD_RACE_TASKS

    def task(i: int) -> None:
        if i % 4 == 3:
            try:
                h.payments().sync(reference, h.context)
            except Exception:
                pass
            codes[i] = 200
            return
        codes[i] = h.post("/egypay/webhooks/kashier", request).status

    parallel(CARD_RACE_TASKS, task, h.db)
    for i, status in enumerate(codes):
        assert status == 200, f"task {i} answered {status} ({','.join(str(c) for c in codes)})"


def settled_once(h: Harness, reference: str) -> None:
    """reference is paid with one transition to paid and one status_changed row."""
    payment = find(h, reference)
    assert payment.status == "paid", reference
    assert paid_transitions(h, payment.id) == 1, f"{reference}: transitions to paid"
    assert status_changed_rows(h, payment.id) == 1, f"{reference}: status_changed outbox rows"


def cards_of(h: Harness, customer: str) -> int:
    n = h.db.scalar(
        f"select count(*) as n from {h.db.quote(store.SAVED_CARDS)} where customer = ?", [customer]
    )
    return int(n)


def orders_sent(p: Provider) -> int:
    return len([r for r in p.sent() if r.url == KASHIER_ORDERS_URL])


@pytest.mark.scenario("S-CONC-011")
def test_parallel_kashier_webhooks_save_one_card_and_settle_once() -> None:
    def body(h: Harness) -> None:
        provider = kashier_card_provider(PIPELINE_REFERENCE, False, [])
        h.context = with_transport(h.context, provider)
        payments = h.payments()
        reference = payments.checkout(
            "kashier", kashier_request(PIPELINE_REFERENCE, True), h.context
        ).payment.reference
        hook = signed_webhook(test_config("kashier"), fixture("kashier/webhook_paid.json"))
        race_kashier_webhooks(h, hook, reference)
        settled_once(h, reference)
        assert cards_of(h, CARD_RACE_CUSTOMER) == 1, "saved cards"

        cards = payments.saved_cards(CARD_RACE_CUSTOMER, h.context)
        assert len(cards) == 1, "listed cards"
        ok = [False] * CARD_RACE_TASKS

        def task(i: int) -> None:
            try:
                payments.charge_saved_card(cards[0].id, kashier_request("pay_charge", False), h.context)
                ok[i] = True
            except Exception:
                ok[i] = False

        parallel(CARD_RACE_TASKS, task, h.db)
        assert any(ok), "no charge succeeded"
        settled_once(h, "pay_charge")
        assert orders_sent(provider) == 1, "the provider was charged"
        assert h.events.count(PaymentSucceeded) == 2

    kashier_card_harnesses(body)


@pytest.mark.scenario("S-CONC-013")
def test_parallel_webhooks_settle_a_3ds_token_charge_once() -> None:
    def body(h: Harness) -> None:
        signing = test_config("kashier")
        payments = h.payments()
        base = h.context

        # A card saved by an earlier payment.
        h.context = with_transport(base, kashier_card_provider(PIPELINE_REFERENCE, True, []))
        payments.checkout("kashier", kashier_request(PIPELINE_REFERENCE, True), h.context)
        paid = signed_webhook(signing, fixture("kashier/webhook_paid.json"))
        expect_status(h.post("/egypay/webhooks/kashier", paid).status, 200, "saving webhook")
        cards = payments.saved_cards(CARD_RACE_CUSTOMER, h.context)
        assert len(cards) == 1, "saved cards"

        # The charge waits for 3-D Secure.
        pending = fixture("kashier/pay_with_token.json")
        response = pending["response"]
        response["status"] = "AUTHENTICATION_INITIATED"
        response["authentication"] = {"redirectUrl": "https://test-fep.kashier.io/3ds/abc"}
        h.context = with_transport(
            base, kashier_card_provider("pay_3ds", True, [("*/v3/orders", encode_json(pending))])
        )
        started = payments.charge_saved_card(cards[0].id, kashier_request("pay_3ds", False), h.context)
        assert started.payment.status == "requires_action", "the 3-D Secure charge"

        hook = fixture("kashier/webhook_paid.json")
        data = hook["data"]
        data["merchantOrderId"] = "pay_3ds"
        data["kashierOrderId"] = "00000000-0000-4000-8000-000000000008"
        data["transactionId"] = "TX-3DS"
        signed = signed_webhook(signing, hook)
        race_kashier_webhooks(h, signed, "pay_3ds")
        settled_once(h, "pay_3ds")
        assert h.events.count(PaymentSucceeded) == 2

    kashier_card_harnesses(body)
