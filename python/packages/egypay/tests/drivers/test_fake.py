"""The fake driver: recording, scripted outcomes and signed webhooks."""

from __future__ import annotations

import pytest
from egypay.drivers import lookup_driver
from egypay.drivers.fake import (
    SIGNATURE_HEADER,
    TEST_SECRET,
    FakeGateway,
    fake_config,
    new_fake,
    paid_webhook,
    token_for,
    webhook,
)
from egypay.gateway import (
    AwaitApprovalAction,
    Code,
    EgypayError,
    IncomingRequest,
    PaymentRef,
    RedirectAction,
    ReferenceCodeAction,
    Status,
    background,
    egp,
    err_provider,
    is_code,
    kiosk,
    new_card_token,
    new_checkout_request,
    new_refund_request,
    simple_method,
)


def _ref(reference: str, minor: int = 10_000) -> PaymentRef:
    return PaymentRef(reference=reference, provider_reference=None, transaction_id=None, amount=egp(minor))


def test_registered() -> None:
    assert isinstance(lookup_driver("fake"), FakeGateway)


def test_checkout_redirects_and_records() -> None:
    fake = new_fake()
    request = new_checkout_request(egp(10_000), reference="pay_1")
    checkout = fake.checkout(background, fake_config(), request)
    assert checkout.provider == "fake"
    assert checkout.provider_reference == "fake_pay_1"
    assert checkout.status == Status.PENDING
    assert checkout.action == RedirectAction("https://fake.egypay.test/checkout/pay_1")
    assert checkout.raw_response == {"id": "fake_pay_1"}
    assert [c.reference for c in fake.checkouts()] == ["pay_1"]
    # The recorded request is a copy.
    assert fake.checkouts()[0] is not request


def test_reference_code_methods() -> None:
    fake = new_fake()
    fawry = new_checkout_request(egp(100), reference="pay_1", methods=[simple_method("fawry_reference")])
    action = fake.checkout(background, fake_config(), fawry).action
    assert action == ReferenceCodeAction("900005007", "fawry", None, None)
    booth = new_checkout_request(egp(100), reference="pay_2", methods=[kiosk("aman")])
    action = fake.checkout(background, fake_config(), booth).action
    assert isinstance(action, ReferenceCodeAction)
    assert action.network == "kiosk"


def test_checkout_validates() -> None:
    with pytest.raises(EgypayError) as info:
        new_fake().checkout(background, fake_config(), new_checkout_request(egp(0)))
    assert is_code(info.value, Code.INVALID_REQUEST)


def test_inquire_scripted_status_and_refunds() -> None:
    fake = new_fake()
    fake.checkout(background, fake_config(), new_checkout_request(egp(10_000), reference="pay_1"))
    inquiry = fake.inquire(background, fake_config(), _ref("pay_1"))
    assert inquiry.status == Status.PENDING
    assert inquiry.transaction_id == "txn_pay_1"
    fake.set_status("pay_1", Status.PAID)
    fake.record_refund("pay_1", egp(4_000))
    inquiry = fake.inquire(background, fake_config(), _ref("pay_1"))
    assert inquiry.status == Status.PARTIALLY_REFUNDED
    assert inquiry.refunded == egp(4_000)
    fake.refund(background, fake_config(), _ref("pay_1"), new_refund_request(egp(6_000)))
    assert fake.inquire(background, fake_config(), _ref("pay_1")).status == Status.REFUNDED
    assert fake.inquiries() == ["pay_1", "pay_1", "pay_1"]
    assert [r.amount for r in fake.refunds()] == [egp(4_000), egp(6_000)]


def test_saved_card() -> None:
    fake = new_fake()
    request = new_checkout_request(egp(500), reference="pay_1", options={"save_card": True})
    fake.checkout(background, fake_config(), request)
    fake.set_status("pay_1", "paid")
    card = fake.inquire(background, fake_config(), _ref("pay_1", 500)).card
    assert card is not None
    assert card.token == token_for("pay_1")
    assert (card.last_four, card.brand) == ("4242", "visa")

    charge = fake.charge_saved(
        background, fake_config(), new_checkout_request(egp(700), reference="pay_2"), card
    )
    assert charge.status == Status.PAID
    assert charge.action == AwaitApprovalAction("saved_card", None)
    assert fake.inquire(background, fake_config(), _ref("pay_2", 700)).status == Status.PAID
    assert [(c.reference, c.token) for c in fake.saved_card_charges()] == [("pay_2", "tok_pay_1")]

    with pytest.raises(EgypayError) as info:
        fake.charge_saved(background, fake_config(), new_checkout_request(egp(1)), new_card_token("bad"))
    assert is_code(info.value, Code.PROVIDER)


def test_fail_next_and_fail_checkouts() -> None:
    fake = new_fake()
    fake.fail_next(err_provider("fake", 500, "boom", "down"))
    with pytest.raises(EgypayError):
        fake.inquire(background, fake_config(), _ref("pay_1"))
    # Only the next call fails.
    assert fake.inquire(background, fake_config(), _ref("pay_1")).status == Status.PENDING

    fake.fail_checkouts(err_provider("fake", 503, "", "unavailable"))
    for _ in range(2):
        with pytest.raises(EgypayError):
            fake.checkout(background, fake_config(), new_checkout_request(egp(100)))
    fake.clear_checkout_failures()
    fake.checkout(background, fake_config(), new_checkout_request(egp(100)))
    assert len(fake.checkouts()) == 1


def test_void_capture_cancel() -> None:
    fake = new_fake()
    assert fake.void(background, fake_config(), _ref("pay_1")).provider_id == "fake_void_pay_1"
    assert fake.voids() == ["pay_1"]
    captured = fake.capture(background, fake_config(), _ref("pay_1"), egp(300))
    assert (captured.status, captured.amount) == ("succeeded", egp(300))
    fake.cancel(background, fake_config(), _ref("pay_2"))
    assert fake.inquire(background, fake_config(), _ref("pay_2")).status == Status.CANCELLED


def test_signed_webhooks() -> None:
    fake = new_fake()
    event = fake.parse_webhook(background, fake_config(), paid_webhook("pay_1", egp(10_000)))
    assert event.status == Status.PAID
    assert event.event_key == "evt_pay_1_paid"
    assert event.reference == "pay_1"
    assert event.provider_reference == "fake_pay_1"
    assert event.transaction_id == "txn_pay_1"
    assert event.amount == egp(10_000)
    assert event.kind == "payment"

    refund = webhook(TEST_SECRET, {"status": "refunded", "reference": "pay_1", "kind": "refund"})
    event = fake.parse_webhook(background, fake_config(), refund)
    assert event.kind == "refund"
    assert len(event.event_key) == 64  # sha256 of the body without an event_id

    forged = webhook("wrong-secret", {"status": "paid", "reference": "pay_1"})
    with pytest.raises(EgypayError) as info:
        fake.parse_webhook(background, fake_config(), forged)
    assert is_code(info.value, Code.INVALID_SIGNATURE)

    unsigned = IncomingRequest.post(b'{"status":"paid"}')
    with pytest.raises(EgypayError) as info:
        fake.parse_webhook(background, fake_config(), unsigned)
    assert is_code(info.value, Code.MISSING_SIGNATURE)
    assert paid_webhook("pay_1", egp(1)).header(SIGNATURE_HEADER) is not None


def test_verify_return_is_unsigned() -> None:
    outcome = new_fake().verify_return(background, fake_config(), IncomingRequest.get("reference=pay_1"))
    assert outcome.reference == "pay_1"
    assert not outcome.verified
