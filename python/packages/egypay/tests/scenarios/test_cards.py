"""Port of go/scenarios_cards_test.go: saved cards and payouts."""

from __future__ import annotations

from dataclasses import replace

import pytest
from egypay.drivers.fake import TEST_SECRET, token_for, webhook
from egypay.events import PaymentSucceeded
from egypay.gateway.checkout import CheckoutRequest, new_checkout_request
from egypay.gateway.errors import err_timed_out
from egypay.gateway.money import egp
from egypay.payouts import (
    PAYOUT_PENDING,
    PAYOUT_SUCCEEDED,
    PayoutRequest,
    new_fake_payouts,
    new_payout_request,
)
from egypay.store import store
from egypay.testing.egypaytest import Harness, code, engines

from scenarios.helpers import expect_code, expect_status, find, with_app_key


def card_checkout(minor: int, customer: str, save: bool) -> CheckoutRequest:
    request = new_checkout_request(egp(minor))
    request.customer = replace(
        request.customer,
        id=customer,
        first_name="Mona",
        last_name="Adel",
        email="mona@example.test",
        phone="+201000000000",
    )
    if save:
        request.options = {**request.options, "save_card": True}
    return request


def save_a_card(h: Harness, customer: str) -> str:
    """Check out 1000 for customer with save_card and settle it with a signed webhook carrying the
    fake's token for the reference."""
    reference = (
        h.payments().checkout("fake", card_checkout(1000, customer, True), h.context).payment.reference
    )
    hook = webhook(
        TEST_SECRET,
        {
            "reference": reference,
            "status": "paid",
            "amount_minor": 1000,
            "currency": "EGP",
            "card_token": token_for(reference),
            "card_last_four": "4242",
            "card_brand": "visa",
        },
    )
    expect_status(h.post("/egypay/webhooks/fake", hook).status, 200, "saving webhook")
    return reference


@pytest.mark.scenario("S-CARD-001")
def test_a_saved_card_is_charged_on_its_gateway_for_its_customer_only() -> None:
    def body(h: Harness) -> None:
        with_app_key(h)
        payments = h.payments()
        first = save_a_card(h, "cust-1")

        cards = payments.saved_cards("cust-1", h.context)
        assert len(cards) == 1
        card = cards[0]
        assert card.last_four == "4242"
        assert card.provider == "fake"
        assert card.reference == first
        assert card.token is not None
        assert card.token != token_for(first)
        assert token_for(first) not in card.token, "the token is stored in plain text"
        assert "token" not in card.to_json(), "the serialized card has its token"
        assert token_for(first) not in repr(card), "the card prints its token"

        again = webhook(
            TEST_SECRET,
            {
                "event_id": "evt_again",
                "reference": first,
                "status": "paid",
                "amount_minor": 1000,
                "currency": "EGP",
                "card_token": token_for(first),
            },
        )
        expect_status(h.post("/egypay/webhooks/fake", again).status, 200, "second webhook")
        assert len(payments.saved_cards("cust-1", h.context)) == 1, "cards after the second webhook"

        charged = payments.charge_saved_card(card.id, card_checkout(7500, "cust-1", False), h.context)
        assert charged.payment.status == "paid"
        assert charged.payment.provider == "fake"
        charges = h.fake.saved_card_charges()
        assert len(charges) == 1
        assert charges[0].reference == charged.payment.reference
        assert charges[0].token == token_for(first)
        assert h.events.count(PaymentSucceeded) == 2

        expect_code(
            lambda: payments.charge_saved_card(card.id, card_checkout(7500, "cust-2", False), h.context),
            "invalid_request",
        )

        payments.delete_saved_card(card.id, h.context)
        assert len(payments.saved_cards("cust-1", h.context)) == 0, "cards after deleting"
        expect_code(
            lambda: payments.charge_saved_card(card.id, card_checkout(7500, "cust-1", False), h.context),
            "not_found",
        )

    engines(None, body)


@pytest.mark.scenario("S-CARD-002")
def test_cards_are_kept_only_when_asked_and_for_a_payment_that_succeeded() -> None:
    def body(h: Harness) -> None:
        with_app_key(h)
        payments = h.payments()
        reference = payments.checkout(
            "fake", card_checkout(1000, "cust-3", False), h.context
        ).payment.reference
        hook = webhook(
            TEST_SECRET,
            {
                "reference": reference,
                "status": "paid",
                "amount_minor": 1000,
                "currency": "EGP",
                "card_token": "tok_x",
            },
        )
        expect_status(h.post("/egypay/webhooks/fake", hook).status, 200, "paid webhook")
        assert find(h, reference).status == "paid"
        assert len(payments.saved_cards("cust-3", h.context)) == 0, "a card was saved without being asked"

        reference = payments.checkout(
            "fake", card_checkout(1000, "cust-3", True), h.context
        ).payment.reference
        hook = webhook(TEST_SECRET, {"reference": reference, "status": "failed", "card_token": "tok_y"})
        expect_status(h.post("/egypay/webhooks/fake", hook).status, 200, "failed webhook")
        assert find(h, reference).status == "failed"
        assert len(payments.saved_cards("cust-3", h.context)) == 0, "a failed payment saved a card"
        assert h.count("payment_saved_cards") == 0

    engines(None, body)


@pytest.mark.scenario("S-CARD-003")
def test_payouts_are_idempotent_and_never_resent_when_the_outcome_is_unknown() -> None:
    def body(h: Harness) -> None:
        crypt = with_app_key(h)
        payouts = new_fake_payouts()
        h.egypay.extend_payouts(payouts)
        service = h.payments().payouts()

        def request() -> PayoutRequest:
            return new_payout_request(egp(25000), "wallet", "01012345678", "payout-1").with_recipient_name(
                "Mona Adel"
            )

        sent = service.send("fake", request(), h.context)
        assert sent.destination_hint == "…5678"
        assert not (sent.destination == "01012345678" or "5678" in sent.destination), (
            "the destination is stored in plain text"
        )
        assert crypt.decrypt_string(sent.destination) == "01012345678"
        assert "destination" not in sent.to_json(), "the serialized payout has its destination"
        printed = str(request())
        assert "01012345678" not in printed, f"the request prints its destination: {printed}"
        assert "01012345678" not in repr(request()), "the request's repr has its destination"

        again = service.send("fake", request(), h.context)
        assert again.reference == sent.reference
        assert len(payouts.sent()) == 1

        expect_code(
            lambda: service.send(
                "fake", new_payout_request(egp(25000), "wallet", "01099999999", "payout-1"), h.context
            ),
            "idempotency_conflict",
        )

        payouts.fail_next(err_timed_out("fake"))

        def second() -> PayoutRequest:
            return new_payout_request(egp(1000), "wallet", "01011111111", "payout-2")

        assert code(lambda: service.send("fake", second(), h.context)) != "", (
            "a timed out payout reported success"
        )
        pending = service.send("fake", second(), h.context)
        assert pending.payout_status() == PAYOUT_PENDING
        assert pending.last_error is not None
        assert len(payouts.sent()) == 1, "provider sends"

        payouts.set_status(pending.reference, PAYOUT_SUCCEEDED)
        done = service.sync(pending.reference, h.context)
        assert done.payout_status() == PAYOUT_SUCCEEDED
        assert done.completed_at is not None
        assert h.count("payment_payouts") == 2

    engines(None, body)


@pytest.mark.scenario("S-CARD-004")
def test_payout_provider_calls_are_refused_inside_a_database_transaction() -> None:
    def body(h: Harness) -> None:
        with_app_key(h)
        payouts = new_fake_payouts()
        h.egypay.extend_payouts(payouts)
        service = h.payments().payouts()

        def request() -> PayoutRequest:
            return new_payout_request(egp(5000), "wallet", "01012345678", "payout-tx")

        # The refusal is kept and the transaction commits, so a row written before the check
        # would stay.
        refused = [""]

        def send_inside() -> None:
            refused[0] = code(lambda: service.send("fake", request(), h.context))

        store.transaction(h.egypay.bind(h.context), send_inside)
        assert refused[0] == "framework"
        assert len(payouts.sent()) == 0, "sends inside a transaction"
        assert h.count("payment_payouts") == 0, "a refused send stored payouts"

        sent = service.send("fake", request(), h.context)
        assert len(payouts.sent()) == 1
        assert sent.payout_status() == PAYOUT_PENDING

        payouts.set_status(sent.reference, PAYOUT_SUCCEEDED)

        def sync_inside() -> None:
            refused[0] = code(lambda: service.sync(sent.reference, h.context))

        store.transaction(h.egypay.bind(h.context), sync_inside)
        assert refused[0] == "framework"
        still = service.find(sent.reference, h.context)
        assert still is not None
        assert still.payout_status() == PAYOUT_PENDING

        done = service.sync(sent.reference, h.context)
        assert done.payout_status() == PAYOUT_SUCCEEDED

    engines(None, body)
