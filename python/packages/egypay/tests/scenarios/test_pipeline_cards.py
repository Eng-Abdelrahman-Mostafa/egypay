"""Port of go/scenarios_pipeline_cards_test.go: Kashier's saved-card pipeline (saving, charging,
ambiguous charges and 3-D Secure)."""

from __future__ import annotations

from collections.abc import Callable
from dataclasses import dataclass, replace

import pytest
from egypay.gateway.checkout import CheckoutRequest, Customer, new_checkout_request
from egypay.gateway.ctx import with_transport
from egypay.gateway.errors import as_error
from egypay.gateway.gateway import IncomingRequest
from egypay.gateway.http import OutgoingRequest
from egypay.gateway.json import decode_json, encode_json, text
from egypay.gateway.money import egp
from egypay.store import store
from egypay.testing.egypaytest import Harness
from egypay.testing.providers import FIXTURES, Provider, fixture, signed_webhook, test_config

from scenarios.helpers import (
    PIPELINE_REFERENCE,
    expect_2xx,
    find,
    pipeline_harnesses,
    post_webhook,
    raw_fixture,
    with_app_key,
)

PIPE_ORDERS_URL = "https://test-fep.kashier.io/v3/orders"


@dataclass
class PipeAnswer:
    """A scripted provider answer that wins over the fixtures."""

    pattern: str
    status: int
    body: str


def pipe_kashier(reference: str, *first: PipeAnswer) -> Provider:
    """Kashier's API from its fixtures, with the transaction record moved to reference, after the
    answers in first."""
    p = Provider()
    for a in first:
        p.respond_status(a.pattern, a.status, a.body)
    for path, pattern in FIXTURES:
        if pattern == "" or not path.startswith("kashier/"):
            continue
        body = raw_fixture(path)
        if path == "kashier/transactions.json":
            body = body.replace('"0000000000"', '"' + reference + '"')
        p.respond(pattern, body)
    return p


def pipe_customer(base: Customer, id: str, phone: str) -> Customer:
    return replace(
        base, id=id, first_name="Test", last_name="Customer", email="customer@example.com", phone=phone
    )


def pipe_save_card_checkout(id: str, phone: str) -> CheckoutRequest:
    """A save-card checkout of 10000 with reference pay_fixture."""
    request = new_checkout_request(egp(10000))
    request.reference = PIPELINE_REFERENCE
    request.customer = pipe_customer(request.customer, id, phone)
    request.options = {**request.options, "save_card": True}
    return request


def pipe_charge(reference: str, id: str, phone: str) -> CheckoutRequest:
    request = new_checkout_request(egp(10000))
    request.reference = reference
    request.customer = pipe_customer(request.customer, id, phone)
    return request


def pipe_kashier_harnesses(fn: Callable[[Harness], None]) -> None:
    """Run fn on every engine with kashier configured from its test config and an application key
    for card tokens."""

    def body(h: Harness) -> None:
        with_app_key(h)
        fn(h)

    pipeline_harnesses("kashier", None, body)


def pipe_saved_card_checkout(h: Harness, provider: Provider, id: str, phone: str) -> IncomingRequest:
    """Run the saved-card checkout for the customer and post the signed paid webhook (2xx), with
    provider answering."""
    h.context = with_transport(h.context, provider)
    h.payments().checkout("kashier", pipe_save_card_checkout(id, phone), h.context)
    hook = signed_webhook(test_config("kashier"), fixture("kashier/webhook_paid.json"))
    status, body = post_webhook(h, "kashier", hook)
    expect_2xx(status, body, "saved-card webhook")
    assert find(h, PIPELINE_REFERENCE).status == "paid", "saved-card checkout"
    return hook


def pipe_sent(p: Provider, match: Callable[[OutgoingRequest], bool]) -> int:
    return len([r for r in p.sent() if match(r)])


def pipe_saved_card(h: Harness, id: str, phone: str) -> int:
    """Save the customer's card through the saved-card checkout and return its id."""
    pipe_saved_card_checkout(h, pipe_kashier(PIPELINE_REFERENCE), id, phone)
    cards = h.payments().saved_cards("01000000000", h.context)
    assert len(cards) == 1
    return cards[0].id


@pytest.mark.scenario("S-PIPE-015")
def test_kashier_saves_the_card_then_charges_it() -> None:
    def body(h: Harness) -> None:
        provider = pipe_kashier(PIPELINE_REFERENCE)
        hook = pipe_saved_card_checkout(h, provider, "01000000000", "01234567891")
        assert pipe_sent(provider, lambda r: "/v3/cards/customer" in r.url) > 0, (
            "the customer's cards were fetched"
        )
        cards = h.payments().saved_cards("01000000000", h.context)
        assert len(cards) == 1
        assert cards[0].provider == "kashier"
        assert cards[0].last_four == "2346"
        # The provider retries: one card.
        status, text_ = post_webhook(h, "kashier", hook)
        expect_2xx(status, text_, "repeated webhook")
        assert len(h.payments().saved_cards("01000000000", h.context)) == 1, "cards after the retry"

        # Charging it settles on creation, from what Kashier says it charged.
        charged = h.payments().charge_saved_card(
            cards[0].id, pipe_charge("pay_charge", "01000000000", "01234567891"), h.context
        )
        assert charged.payment.status == "paid"
        assert charged.payment.provider_reference == "00000000-0000-4000-8000-000000000008"

        def carries_token(r: OutgoingRequest) -> bool:
            if r.url != PIPE_ORDERS_URL or r.body is None:
                return False
            try:
                sent = decode_json(r.body)
            except ValueError:
                return False
            return text(sent, "/paymentMethod/card/cardToken") == "00000000-0000-4000-8000-000000000001"

        assert pipe_sent(provider, carries_token) == 1, "orders that carried the card token"

    pipe_kashier_harnesses(body)


@pytest.mark.scenario("S-PIPE-016")
def test_kashier_keeps_no_card_missing_from_the_customers_list() -> None:
    def body(h: Harness) -> None:
        pipe_saved_card_checkout(h, pipe_kashier(PIPELINE_REFERENCE), "another-customer", "0123")
        assert h.payments().saved_cards("another-customer", h.context) == []

    pipe_kashier_harnesses(body)


@pytest.mark.scenario("S-PIPE-017")
def test_kashier_settles_when_the_card_lookup_fails() -> None:
    answers = [
        (500, '{"message": "down"}'),
        # Kashier hasn't recorded the payment yet.
        (200, '{"body": []}'),
    ]
    for answer_status, answer_body in answers:

        def body(h: Harness, answer_status: int = answer_status, answer_body: str = answer_body) -> None:
            provider = pipe_kashier(
                PIPELINE_REFERENCE,
                PipeAnswer("*/v3/payment/sessions/*/payment", answer_status, answer_body),
                PipeAnswer("*/v2/aggregator/transactions*", answer_status, answer_body),
            )
            # The signed outcome settles it, exactly as without a saved card.
            pipe_saved_card_checkout(h, provider, "01000000000", "01234567891")
            assert h.payments().saved_cards("01000000000", h.context) == []
            assert pipe_sent(provider, lambda r: "/v3/cards/customer" in r.url) == 0, (
                "the customer's cards were requested"
            )

        pipe_kashier_harnesses(body)


@pytest.mark.scenario("S-PIPE-018")
def test_an_ambiguous_token_charge_is_never_sent_twice() -> None:
    def body(h: Harness) -> None:
        card = pipe_saved_card(h, "01000000000", "01234567891")

        # The pay-with-token call breaks after it was sent: Kashier may have charged (its records
        # show the charge, for the amount asked).
        records = fixture("kashier/transactions.json")
        record = records["body"][0]
        record["merchantOrderId"] = "pay_charge"
        record["totalAuthorizedAmount"] = "100"
        record["totalCapturedAmount"] = "100"
        provider = pipe_kashier(
            "pay_charge",
            PipeAnswer("*/v3/orders", 502, "bad gateway"),
            PipeAnswer("*/v2/aggregator/transactions*", 200, encode_json(records)),
        )
        h.context = with_transport(h.context, provider)
        failure: Exception | None = None
        try:
            h.payments().charge_saved_card(
                card, pipe_charge("pay_charge", "01000000000", "01234567891"), h.context
            )
        except Exception as error:
            failure = error
        assert failure is not None, "the charge succeeded"
        ge = as_error(failure)
        assert ge.is_ambiguous() and not ge.allows_failover(), (
            f"charge error {ge.code} (ambiguous and no failover expected)"
        )
        payment = find(h, "pay_charge")
        assert payment.status == "pending"
        assert payment.provider_reference is None
        # Retrying the same reference doesn't charge again.
        try:
            h.payments().charge_saved_card(
                card, pipe_charge("pay_charge", "01000000000", "01234567891"), h.context
            )
        except Exception:
            pass
        assert pipe_sent(provider, lambda r: r.url == PIPE_ORDERS_URL) == 1, "charges sent"

        # Kashier's records show it went through: the sync settles it by the reference.
        synced = h.payments().sync("pay_charge", h.context)
        assert synced is not None
        assert synced.status == "paid"
        assert synced.provider_reference == "00000000-0000-4000-8000-000000000002"
        assert (
            pipe_sent(
                provider, lambda r: "/v2/aggregator/transactions" in r.url and "search=pay_charge" in r.url
            )
            > 0
        ), "the transaction search was made by the reference"
        assert pipe_sent(provider, lambda r: "/v3/payment/sessions/" in r.url) == 0, "session lookups"

    pipe_kashier_harnesses(body)


@pytest.mark.scenario("S-PIPE-019")
def test_a_token_charge_awaiting_3ds_settles_once() -> None:
    def body(h: Harness) -> None:
        card = pipe_saved_card(h, "01000000000", "01234567891")

        pending = fixture("kashier/pay_with_token.json")
        response = pending["response"]
        response["status"] = "AUTHENTICATION_INITIATED"
        response["authentication"] = {"redirectUrl": "https://test-fep.kashier.io/3ds/abc"}
        h.context = with_transport(
            h.context, pipe_kashier("pay_3ds", PipeAnswer("*/v3/orders", 200, encode_json(pending)))
        )
        started = h.payments().charge_saved_card(
            card, pipe_charge("pay_3ds", "01000000000", "0123"), h.context
        )
        assert started.payment.status == "requires_action"

        # The customer passes 3-D Secure; Kashier's signed webhook arrives, twice.
        paid = fixture("kashier/webhook_paid.json")
        data = paid["data"]
        data["merchantOrderId"] = "pay_3ds"
        data["kashierOrderId"] = "00000000-0000-4000-8000-000000000008"
        data["transactionId"] = "TX-3DS"
        hook = signed_webhook(test_config("kashier"), paid)
        for _ in range(2):
            status, text_ = post_webhook(h, "kashier", hook)
            expect_2xx(status, text_, "3-D Secure webhook")
        assert find(h, "pay_3ds").status == "paid"
        n = h.db.scalar(
            f"select count(*) as n from {h.db.quote(store.EVENTS)} where payment_transaction_id = ?"
            " and to_status = 'paid'",
            [started.payment.id],
        )
        assert int(n) == 1, "history rows to paid"

    pipe_kashier_harnesses(body)
