"""The management commands over egypay's console commands."""

from __future__ import annotations

from io import StringIO
from typing import Any

import egypay_django
import pytest
from django.core.management import call_command
from django.core.management.base import CommandError
from egypay.drivers.fake import FakeGateway

pytestmark = pytest.mark.django_db(transaction=True, databases="__all__")


def _run(*args: Any, **options: Any) -> str:
    out = StringIO()
    call_command(*args, stdout=out, stderr=StringIO(), **options)
    return out.getvalue()


def test_commands_run(alias: str, fake: FakeGateway) -> None:
    assert "default driver: fake" in _run("egypay_drivers")
    assert "central: 0 checked" in _run("egypay_reconcile", "--older-than", "1")
    assert "central:" in _run("egypay_outbox")
    assert "central: 0 retried" in _run("egypay_webhooks_retry", "--limit", "10")
    assert "central: ok" in _run("egypay_routing_validate")
    assert "egypay:outbox" in _run("egypay")
    assert "central:" in _run("egypay", "outbox", "--limit", "5")
    assert "central: ok" in _run("egypay", "egypay:routing:validate")
    assert "fake    | route | 100.00 EGP" in _run("egypay_routing_simulate", "--amount", "100.00")
    assert "rules" in _run("egypay_routing_export")
    # call_command keyword options map onto egypay's flags.
    assert "central: 0 checked" in _run("egypay_reconcile", older_than=1, limit=5)


def test_command_errors(alias: str) -> None:
    with pytest.raises(CommandError, match="invalid value"):
        _run("egypay_outbox", "--older-than", "-1")
    with pytest.raises(CommandError, match="tenancy"):
        _run("egypay_outbox", "--all-tenants")
    with pytest.raises(CommandError, match="no command"):
        _run("egypay", "nothing")


def test_outbox_delivers_failed_events(alias: str, fake: FakeGateway, received: Any) -> None:
    from egypay.gateway.checkout import new_checkout_request
    from egypay.gateway.money import Money
    from egypay.gateway.status import Status
    from egypay_django.signals import payment_succeeded

    def broken(sender: Any, **kwargs: Any) -> None:
        raise RuntimeError("the listener is down")

    started = egypay_django.payments().checkout(
        "", new_checkout_request(Money(4200, "EGP")), egypay_django.context()
    )
    reference = started.payment.reference
    payment_succeeded.connect(broken, weak=False, dispatch_uid="broken-listener")
    try:
        egypay_django.payments().mark(reference, Status.PAID, "at the counter", egypay_django.context())
    finally:
        payment_succeeded.disconnect(dispatch_uid="broken-listener")
    pending = [e for e in egypay_django.payments().outbox(reference, egypay_django.context())]
    assert any(e.status != "delivered" for e in pending)
    received.events.clear()
    database = egypay_django.egypay().database()
    assert database is not None
    database.execute(
        "update payment_outbox set updated_at = ? where status <> ?", ["2026-01-01 00:00:00", "delivered"]
    )
    output = _run("egypay_outbox", "--older-than", "1")
    assert "1 delivered" in output
    assert "PaymentSucceeded" in received.names()
    after = egypay_django.payments().outbox(reference, egypay_django.context())
    assert all(e.status == "delivered" for e in after)


def test_egypay_migrate_is_django_migrate(alias: str) -> None:
    output = _run("egypay_migrate", database=alias)
    assert "egypay_django" in output or "No migrations to apply" in output
