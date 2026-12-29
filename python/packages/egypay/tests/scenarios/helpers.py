"""Helpers shared by the scenario tests (the Go test package's shared functions).

The core is synchronous: :func:`expect_code` takes a callable (``lambda: ...``), and
:func:`parallel` runs its tasks on threads (each thread gets its own database connection).
"""

from __future__ import annotations

from collections.abc import Callable
from concurrent.futures import ThreadPoolExecutor
from dataclasses import replace
from typing import TYPE_CHECKING, Any

import pytest
from egypay.config import Config, from_env, map_env
from egypay.db.database import Database, to_big_int
from egypay.drivers.fake import TEST_SECRET
from egypay.gateway.checkout import new_checkout_request
from egypay.gateway.config import DriverConfig
from egypay.gateway.ctx import with_transport
from egypay.gateway.form import QueryPair, encode_form
from egypay.gateway.gateway import IncomingRequest, RefundRequest, new_refund_request
from egypay.gateway.money import Money, egp
from egypay.settings.crypt import Cipher, Crypt, generate_key, new_crypt
from egypay.store import store
from egypay.testing.egypaytest import Harness, code, config, engines, env
from egypay.testing.providers import (
    FIXTURES,
    Provider,
    fake_provider,
    fixture,
    raw_fixture,
    signed_webhook,
    test_config,
    test_env,
)

if TYPE_CHECKING:
    from egypay.store.store import PaymentTransaction

__all__ = [
    "PIPELINE_REFERENCE",
    "RACE_TASKS",
    "TIMEOUT",
    "expect_2xx",
    "expect_code",
    "expect_status",
    "find",
    "merge_env",
    "paid_once",
    "paid_payment",
    "paid_transitions",
    "parallel",
    "pipeline_harnesses",
    "post_webhook",
    "provider_with",
    "race_webhooks",
    "raw_fixture",
    "refund_of",
    "routing_area",
    "routing_env",
    "settles",
    "signing_config",
    "start_pipeline",
    "status_changed_rows",
    "usd",
    "with_app_key",
]

TIMEOUT = 120
"""The per-test timeout (seconds) of tests that loop over the engines."""


def expect_code(fn: Callable[[], object], expected: str) -> None:
    """Assert fn raises an egypay error with the expected code ('' when it must not raise)."""
    got = code(fn)
    assert got == expected


def refund_of(minor: int, reference: str) -> RefundRequest:
    r = new_refund_request(egp(minor))
    if reference != "":
        r.refund_reference = reference
    return r


def paid_payment(h: Harness, minor: int) -> PaymentTransaction:
    """A checked out payment settled by an inquiry that reports paid."""
    started = h.checkout(minor)
    h.fake.set_status(started.payment.reference, "paid")
    payment = h.payments().sync(started.payment.reference, h.context)
    assert payment is not None
    assert payment.status == "paid"
    return payment


def find(h: Harness, reference: str) -> PaymentTransaction:
    return h.payments().find_or_fail(reference, h.context)


def expect_status(got: int, want: int, what: str) -> None:
    assert got == want, what


def merge_env(base: dict[str, str], extra: dict[str, str]) -> dict[str, str]:
    return {**base, **extra}


def routing_env() -> dict[str, str]:
    """The routing area setup: fake (default), backup and spare, all on the fake driver with the
    test secret, routed in that order."""
    return merge_env(
        env(),
        {
            "EGYPAY_DRIVERS": "backup,spare",
            "EGYPAY_BACKUP_DRIVER": "fake",
            "EGYPAY_BACKUP_SECRET": TEST_SECRET,
            "EGYPAY_BACKUP_LABEL": "Backup cards",
            "EGYPAY_BACKUP_LOGO": "backup",
            "EGYPAY_SPARE_DRIVER": "fake",
            "EGYPAY_SPARE_SECRET": TEST_SECRET,
            "EGYPAY_ROUTE": "fake,backup,spare",
        },
    )


def routing_area() -> Config:
    return from_env(map_env(routing_env()))


PIPELINE_REFERENCE = "pay_fixture"


def post_webhook(h: Harness, driver: str, request: IncomingRequest) -> tuple[int, str]:
    """Post a provider's webhook (its query, headers and body) to the driver's route: the status
    and body of the answer."""
    path = "/egypay/webhooks/" + driver
    if len(request.query) > 0:
        # url.Values.Encode sorts by key.
        pairs = sorted(request.query, key=lambda p: p.name)
        path += "?" + encode_form([QueryPair(p.name, p.value) for p in pairs])
    response = h.post(path, request)
    return response.status, response.body


def _pipeline_request() -> Any:
    request = new_checkout_request(egp(10000))
    request.reference = PIPELINE_REFERENCE
    request.customer = replace(
        request.customer,
        first_name="Test",
        last_name="Customer",
        email="customer@example.com",
        phone="01234567891",
    )
    return request


def settles(driver: str, options: dict[str, str] | None) -> None:
    """Check out 10000 EGP on driver against its fixtures, then post the signed paid webhook twice:
    the payment is paid, and stays paid."""

    def body(h: Harness) -> None:
        h.context = with_transport(h.context, fake_provider(driver))
        started = h.payments().checkout(driver, _pipeline_request(), h.context)
        assert started.payment.status == "pending"
        folder = "paymob" if driver == "paymob_legacy" else driver
        webhook = signed_webhook(signing_config(driver, options), fixture(folder + "/webhook_paid.json"))
        for attempt in range(2):
            status, text = post_webhook(h, driver, webhook)
            if status < 200 or status > 299:
                errors = [r.last_error for r in h.receipts() if r.last_error is not None]
                pytest.fail(f"webhook {attempt} answered {status} {text}; receipt errors {errors!r}")
            assert find(h, PIPELINE_REFERENCE).status == "paid", f"after webhook {attempt}"

    engines(lambda: config(test_env(driver, options)), body)


def pipeline_harnesses(driver: str, options: dict[str, str] | None, fn: Callable[[Harness], None]) -> None:
    """Run fn on every engine with driver configured from its test config plus options (and the
    fake driver as the default)."""
    engines(lambda: config(test_env(driver, options)), fn)


def start_pipeline(h: Harness, driver: str) -> str:
    """Check out 10000 EGP on driver with reference pay_fixture."""
    started = h.payments().checkout(driver, _pipeline_request(), h.context)
    assert started.payment.status == "pending"
    reference: str = started.payment.reference
    return reference


def signing_config(driver: str, options: dict[str, str] | None) -> DriverConfig:
    c = test_config(driver)
    for k, v in (options or {}).items():
        c.option(k, v)
    return c


def expect_2xx(status: int, body: str, what: str) -> None:
    if status < 200 or status > 299:
        pytest.fail(f"{what} answered {status} {body}")


def paid_transitions(h: Harness, id: int) -> int:
    """The history rows that moved payment id to paid from another status."""
    n = h.db.scalar(
        f"select count(*) as n from {h.db.quote(store.EVENTS)} where payment_transaction_id = ?"
        " and to_status = 'paid' and (from_status is null or from_status <> 'paid')",
        [id],
    )
    return to_big_int(n)


def status_changed_rows(h: Harness, id: int) -> int:
    n = h.db.scalar(
        f"select count(*) as n from {h.db.quote(store.OUTBOX)} where payment_transaction_id = ?"
        " and kind = 'status_changed'",
        [id],
    )
    return to_big_int(n)


def parallel(n: int, task: Callable[[int], None], db: Database | None = None) -> None:
    """Run n tasks at once (on threads) and wait for them all; the first failure is raised. With
    db, each thread closes its connection to it when its task ends (servers cap connections)."""

    def run(i: int) -> None:
        try:
            task(i)
        finally:
            if db is not None:
                db.release()

    with ThreadPoolExecutor(max_workers=n) as pool:
        futures = [pool.submit(run, i) for i in range(n)]
    errors = [f.exception() for f in futures]
    for error in errors:
        if error is not None:
            raise error


def provider_with(
    driver: str, first: list[tuple[str, str]], edit: Callable[[str, str], str] | None
) -> Provider:
    """A Provider answering driver's API with its fixtures, after the answers in first (they win),
    with edit applied to each fixture's text."""
    p = Provider()
    for pattern, body in first:
        p.respond(pattern, body)
    for path, pattern in FIXTURES:
        if pattern == "" or not path.startswith(driver + "/"):
            continue
        text = raw_fixture(path)
        if edit is not None:
            text = edit(path, text)
        p.respond(pattern, text)
    return p


def with_app_key(h: Harness) -> Crypt:
    """Give the harness's manager a fresh application key for card tokens and payout
    destinations."""
    crypt = new_crypt(generate_key(Cipher.AES256CBC))
    h.egypay.set_encrypter(crypt)
    return crypt


RACE_TASKS = 16
"""How many tasks the race scenarios run at once."""


def race_webhooks(h: Harness, driver: str, request: IncomingRequest, reference: str) -> None:
    """Deliver request to driver RACE_TASKS times at once, one task in four running an inquiry
    instead; every delivery must answer 200."""
    statuses = [0] * RACE_TASKS

    def task(i: int) -> None:
        if i % 4 == 3:
            # An inquiry racing the webhooks may fail on a transient lock; the webhooks must still
            # settle exactly once.
            try:
                h.payments().sync(reference, h.context)
            except Exception:
                pass
            statuses[i] = 200
            return
        statuses[i] = h.payments().handle_webhook(driver, request, h.context).status

    parallel(RACE_TASKS, task, h.db)
    for i, status in enumerate(statuses):
        assert status == 200, f"{driver}: delivery {i} (all: {','.join(str(s) for s in statuses)})"


def paid_once(h: Harness, reference: str) -> PaymentTransaction:
    """Check reference is paid with one transition to paid and one status_changed row."""
    payment = find(h, reference)
    assert payment.status == "paid"
    assert paid_transitions(h, payment.id) == 1
    assert status_changed_rows(h, payment.id) == 1
    return payment


def usd(minor: int) -> Money:
    """minor cents of USD."""
    return Money(minor, "USD")
