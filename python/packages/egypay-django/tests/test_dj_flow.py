"""The provider-facing routes end to end on a real Django project: forged webhooks, the fake
driver's checkout and signed paid webhook (settled exactly once), the single callback URL, the
return page, the status route, signals and transactions."""

from __future__ import annotations

from typing import Any

import egypay_django
import pytest
from django.db import transaction
from django.test import Client
from egypay.drivers.fake import SIGNATURE_HEADER, FakeGateway, paid_webhook, webhook
from egypay.gateway.checkout import new_checkout_request
from egypay.gateway.errors import EgypayError
from egypay.gateway.money import Money, egp
from egypay.gateway.status import Status
from egypay_django.signals import payment_succeeded

pytestmark = pytest.mark.django_db(transaction=True, databases="__all__")


def _checkout(minor: int) -> str:
    started = egypay_django.payments().checkout(
        "", new_checkout_request(Money(minor, "EGP")), egypay_django.context()
    )
    return str(started.payment.reference)


def _post(client: Client, path: str, request: Any) -> Any:
    extra = {f"HTTP_{name.upper().replace('-', '_')}": value for name, value in request.headers.items()}
    extra.pop("HTTP_CONTENT_TYPE", None)
    return client.generic(
        "POST", path, request.body, content_type=request.headers.get("content-type", ""), **extra
    )


def _count(alias: str, sql: str, params: list[Any]) -> int:
    database = egypay_django.egypay().database()
    assert database is not None
    return int(database.scalar(sql, params) or 0)


def test_forged_webhook_is_refused_before_any_lookup(alias: str, received: Any) -> None:
    client = Client(enforce_csrf_checks=True)
    forged = webhook("not-the-secret", {"event_id": "evt_x", "reference": "pay_nothing", "status": "paid"})
    response = _post(client, "/payments/webhooks/fake", forged)
    assert response.status_code == 401
    unsigned = client.post("/payments/webhooks/fake", b"{}", content_type="application/json")
    assert unsigned.status_code == 401
    assert _count(alias, "select count(*) as n from payment_webhook_receipts", []) == 0
    assert "WebhookRejected" in received.names()


def test_checkout_and_signed_webhook_settle_exactly_once(
    alias: str, fake: FakeGateway, received: Any
) -> None:
    paid: list[str] = []

    def on_paid(sender: Any, event: Any, ctx: Any, **kwargs: Any) -> None:
        paid.append(event.payment.reference)

    payment_succeeded.connect(on_paid, weak=False, dispatch_uid="flow-paid")
    try:
        reference = _checkout(7000)
        assert len(fake.checkouts()) == 1
        client = Client(enforce_csrf_checks=True)  # webhooks are CSRF-exempt
        first = _post(client, "/payments/webhooks/fake", paid_webhook(reference, egp(7000)))
        assert first.status_code == 200
        again = _post(client, "/payments/webhooks/fake", paid_webhook(reference, egp(7000)))
        assert again.status_code == 200
    finally:
        payment_succeeded.disconnect(dispatch_uid="flow-paid")
    assert paid == [reference]
    assert received.names().count("PaymentSucceeded") == 1
    found = egypay_django.payments().find(reference, egypay_django.context())
    assert found is not None and found.status == "paid"
    settled = _count(
        alias,
        "select count(*) as n from payment_transaction_events e join payment_transactions t "
        "on t.id = e.payment_transaction_id where t.reference = ? and e.to_status = 'paid'",
        [reference],
    )
    assert settled == 1
    status = Client().get(f"/payments/transactions/{reference}")
    assert status.status_code == 200 and status["Content-Type"] == "application/json"
    assert '"paid"' in status.content.decode()


def test_single_callback_url_and_return_page(alias: str, fake: FakeGateway) -> None:
    reference = _checkout(1500)
    client = Client()
    response = _post(client, "/payments/callback", paid_webhook(reference, egp(1500)))
    assert response.status_code == 200
    other = _checkout(900)
    fake.set_status(other, "paid")
    back = client.get(f"/payments/return/fake?reference={other}")
    assert back.status_code == 303
    assert back["Location"] == f"/paid?reference={other}&status=paid"
    assert client.get("/payments/transactions/pay_nothing").status_code == 404
    assert client.get("/payments/webhooks/fake/acme").status_code == 404  # no tenancy
    assert client.post("/payments/return/fake/").status_code == 303  # trailing slash accepted


def test_writes_join_django_transactions(alias: str, fake: FakeGateway, received: Any) -> None:
    reference = _checkout(2500)
    received.events.clear()
    payments = egypay_django.payments()
    ctx = egypay_django.context()

    class Rollback(Exception):
        pass

    with pytest.raises(Rollback), transaction.atomic(using=alias):
        payments.mark(reference, Status.PAID, "paid at the counter", ctx)
        assert received.names() == []  # events wait for the commit
        raise Rollback
    found = payments.find(reference, ctx)
    assert found is not None and found.status == "pending"
    assert received.names() == []

    with transaction.atomic(using=alias):
        payments.mark(reference, Status.PAID, "paid at the counter", ctx)
        assert received.names() == []
    assert "PaymentSucceeded" in received.names()
    found = payments.find(reference, ctx)
    assert found is not None and found.status == "paid"


def test_provider_calls_are_refused_inside_a_bound_transaction(alias: str, fake: FakeGateway) -> None:
    def start() -> object:
        return egypay_django.payments().checkout(
            "", new_checkout_request(Money(100, "EGP")), egypay_django.context()
        )

    with pytest.raises(EgypayError) as raised:
        egypay_django.atomic(start)
    assert "inside a database transaction" in raised.value.message
    assert fake.checkouts() == []


def test_signature_header_is_read_from_the_raw_body(alias: str, fake: FakeGateway) -> None:
    reference = _checkout(3000)
    request = paid_webhook(reference, egp(3000))
    # The same JSON re-serialized (other spacing) no longer matches the signature.
    tampered = request.body.replace(b",", b", ")
    extra: dict[str, Any] = {
        "HTTP_" + SIGNATURE_HEADER.upper().replace("-", "_"): request.headers[SIGNATURE_HEADER]
    }
    response = Client().generic(
        "POST", "/payments/webhooks/fake", tampered, content_type="application/json", **extra
    )
    assert response.status_code == 401


def test_provider_views_are_csrf_exempt_and_outside_atomic_requests() -> None:
    from egypay_django import views

    for view in (views.webhook, views.callback, views.return_view, views.status):
        assert getattr(view, "csrf_exempt", False)
        assert set(getattr(view, "_non_atomic_requests", set())) >= {"default"}
    assert not getattr(views.routing_admin, "csrf_exempt", False)


def test_mysql_session_is_utc(alias: str) -> None:
    from django.db import connections

    if connections[alias].vendor != "mysql":
        pytest.skip("MySQL only")
    connections[alias].close()
    database = egypay_django.egypay().database()
    assert database is not None
    assert database.scalar("select @@session.time_zone as tz") == "+00:00"


def _settings_credentials(e: Any) -> None:
    from egypay import new_settings_credentials
    from egypay.settings import new_credential_map

    credentials = new_settings_credentials(egypay_django.settings_provider())
    e.resolve_credentials_with(
        credentials.map("fake", new_credential_map("payments_fake").secret("secret", "secret"))
    )


def test_a_secret_from_the_settings_table_verifies_webhooks(alias: str, settings: Any) -> None:
    from egypay.drivers.fake import TEST_SECRET

    settings.EGYPAY = {**settings.EGYPAY, "FAKE_SECRET": None, "CONFIGURE": _settings_credentials}
    egypay_django.settings_provider().put(
        egypay_django.context(), "", "payments_fake", "secret", "from-the-settings-table", False
    )
    reference = _checkout(4200)
    payload = {
        "event_id": f"evt_{reference}",
        "reference": reference,
        "transaction_id": f"txn_{reference}",
        "status": "paid",
        "amount_minor": 4200,
        "currency": "EGP",
    }
    client = Client()
    assert _post(client, "/payments/webhooks/fake", webhook(TEST_SECRET, payload)).status_code == 401
    assert (
        _post(client, "/payments/webhooks/fake", webhook("from-the-settings-table", payload)).status_code
        == 200
    )
    payment = egypay_django.payments().find(reference, egypay_django.context())
    assert payment is not None and str(payment.status) == "paid"
