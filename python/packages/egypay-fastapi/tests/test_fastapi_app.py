"""egypay in a real FastAPI application, end to end, on every configured engine: checkout, signed
and forged webhooks, the single callback URL, returns, the status lookup, the routing admin
routes behind the application's dependency, the health route and the outbox worker."""

from __future__ import annotations

import time
from collections.abc import Iterator

import pytest
from egypay.events import PaymentSucceeded
from egypay.routes import HttpRequest
from egypay.testing import testdb
from egypay_fastapi_testapp import SIGNATURE_HEADER, Booted, boot, engine_params, hand_written, sign


@pytest.fixture(scope="module", params=engine_params())
def b(request: pytest.FixtureRequest) -> Iterator[Booted]:
    engine: testdb.Engine = request.param
    with boot(engine) as booted:
        yield booted


def post_webhook(b: Booted, body: bytes, signature: str, path: str = "/egypay/webhooks/fake") -> int:
    response = b.client.post(
        path, content=body, headers={"content-type": "application/json", SIGNATURE_HEADER: signature}
    )
    status: int = response.status_code
    return status


def wait_for(condition: object, timeout: float = 10.0) -> bool:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if callable(condition) and condition():
            return True
        time.sleep(0.05)
    return False


def test_settles_a_payment_from_a_webhook_signed_over_its_exact_bytes_exactly_once(b: Booted) -> None:
    reference = b.checkout(5000)
    body = hand_written(reference, 5000)
    assert post_webhook(b, body, sign(body)) == 200
    assert b.status(reference) == "paid"
    assert len(b.events.succeeded(reference)) == 1

    # The provider sends it again: acknowledged, never settled twice.
    assert post_webhook(b, body, sign(body)) == 200
    assert b.status(reference) == "paid"
    assert len(b.events.succeeded(reference)) == 1
    to_paid = [e for e in b.payments().history(reference, b.egypay.bind()) if e.to_status == "paid"]
    assert len(to_paid) == 1


def test_rejects_a_forged_webhook_with_401_and_changes_nothing(b: Booted) -> None:
    reference = b.checkout(3000)
    before = b.receipts()
    events_before = len(b.events.recorder.all())
    body = hand_written(reference, 3000)

    assert post_webhook(b, body, sign(body, "not-the-secret")) == 401
    # A body changed after signing.
    tampered = body.replace(b"3000", b"30")
    assert post_webhook(b, tampered, sign(body)) == 401
    # No signature at all.
    response = b.client.post(
        "/egypay/webhooks/fake", content=body, headers={"content-type": "application/json"}
    )
    assert response.status_code == 401
    # The single callback URL verifies before anything is looked up too.
    assert post_webhook(b, body, sign(body, "not-the-secret"), "/egypay/callback") == 401

    assert b.status(reference) == "pending"
    assert b.receipts() == before
    assert not any(
        getattr(getattr(e, "payment", None), "reference", None) == reference for e in b.events.recorder.all()
    )
    assert len(b.events.succeeded(reference)) == 0
    assert len(b.events.recorder.all()) >= events_before


def test_the_single_callback_url_settles_from_the_raw_body(b: Booted) -> None:
    reference = b.checkout(7000)
    body = hand_written(reference, 7000)
    response = b.client.post(
        "/egypay/callback", content=body, headers={"content-type": "text/plain", SIGNATURE_HEADER: sign(body)}
    )
    assert response.status_code == 200
    assert b.status(reference) == "paid"
    assert len(b.events.succeeded(reference)) == 1


def test_the_return_route_redirects_to_the_page_of_the_payments_status(b: Booted) -> None:
    reference = b.checkout(1500)
    pending = b.client.get(f"/egypay/return/fake?reference={reference}", follow_redirects=False)
    assert pending.status_code == 303
    assert pending.headers["location"] == f"/pending?reference={reference}&status=pending"

    body = hand_written(reference, 1500)
    assert post_webhook(b, body, sign(body)) == 200
    paid = b.client.post(
        "/egypay/return/fake",
        content=f"reference={reference}",
        headers={"content-type": "application/x-www-form-urlencoded"},
        follow_redirects=False,
    )
    assert paid.status_code == 303
    assert paid.headers["location"] == f"/paid?reference={reference}&status=paid"


def test_status_route_and_unknown_tenants(b: Booted) -> None:
    reference = b.checkout(1200)
    assert b.client.get(f"/egypay/transactions/{reference}").json()["reference"] == reference
    assert b.client.get("/egypay/transactions/nope").status_code == 404
    assert b.client.get(f"/egypay/transactions/{reference}/acme").status_code == 404  # no tenancy
    assert b.client.post("/egypay/webhooks/fake/acme", content=b"{}").status_code == 404
    assert b.client.delete(f"/egypay/transactions/{reference}").status_code == 405


def test_at_most_a_mebibyte_of_body_is_read(b: Booted) -> None:
    reference = b.checkout(600)
    body = hand_written(reference, 600)
    padded = body[:-1] + b',"pad":"' + b"x" * (1 << 20) + b'"}'
    # Cut at 1 MiB like every egypay port: the signature over the whole body no longer verifies.
    assert post_webhook(b, padded, sign(padded)) == 401
    assert b.status(reference) == "pending"


def test_an_encoded_slash_is_not_routable(b: Booted) -> None:
    reference = b.checkout(650)
    body = hand_written(reference, 650)
    assert post_webhook(b, body, sign(body), "/egypay/webhooks/fake%2Fx") == 404
    admitted = b.client.put("/egypay/routing/rules/x%2Fb", content=b"{}", headers={"x-admin": "yes"})
    assert admitted.status_code == 404
    assert b.status(reference) == "pending"


def test_routing_admin_routes_are_protected_by_the_application_dependency(b: Booted) -> None:
    # No credentials: the dependency's own 401.
    missing = b.client.get("/egypay/routing/rules")
    assert missing.status_code == 401
    assert missing.headers["www-authenticate"] == "Admin"
    # Denied credentials: 403.
    denied = b.client.get("/egypay/routing/rules", headers={"x-admin": "no"})
    assert denied.status_code == 403
    assert denied.json() == {"error": "forbidden"}
    assert (
        b.client.post("/egypay/routing/simulate/t1", content=b"{}", headers={"x-admin": "no"}).status_code
        == 403
    )
    # Admitted: egypay's routing admin routes answer.
    admitted = b.client.get("/egypay/routing/rules", headers={"x-admin": "yes"})
    assert admitted.status_code == 200
    assert admitted.headers["content-type"].startswith("application/json")
    assert isinstance(admitted.json(), dict)
    validated = b.client.post("/egypay/routing/validate", content=b"", headers={"x-admin": "yes"})
    assert validated.status_code in (200, 422)
    # Straight to the core, without the dependency's actor, egypay's own gate refuses.
    assert b.egypay.serve(HttpRequest("GET", "/egypay/routing/rules")).status == 403


def test_health_route(b: Booted) -> None:
    response = b.client.get("/egypay/health")
    assert response.status_code == 200
    assert response.json() == {"status": "ok", "database": "ok", "worker": "running"}


def test_core_calls_run_off_the_event_loop(b: Booted) -> None:
    assert b.client.get("/shop/loop").json() == {"default": "fake"}
    reference = b.checkout(900)
    body = hand_written(reference, 900)
    assert post_webhook(b, body, sign(body)) == 200
    assert b.loop_threads, "the async endpoint ran"
    assert b.events.threads, "events were dispatched"
    assert b.events.threads.isdisjoint(b.loop_threads)


def test_the_worker_delivers_an_event_a_listener_failed(b: Booted) -> None:
    reference = b.checkout(4000)
    b.events.recorder.fail_on(PaymentSucceeded, RuntimeError("listener down"))
    try:
        body = hand_written(reference, 4000)
        assert post_webhook(b, body, sign(body)) == 200
        assert b.status(reference) == "paid"
        assert len(b.events.succeeded(reference)) == 0
        pending = [o for o in b.payments().outbox(reference, b.egypay.bind()) if o.status == "pending"]
        assert len(pending) >= 1
    finally:
        b.events.recorder.fail_on(PaymentSucceeded, None)
    # The lifespan's worker (every 0.2 s, rows older than 0 s) delivers it, once.
    assert wait_for(lambda: len(b.events.succeeded(reference)) == 1)
    assert wait_for(
        lambda: all(o.status != "pending" for o in b.payments().outbox(reference, b.egypay.bind()))
    )
    time.sleep(0.5)
    assert len(b.events.succeeded(reference)) == 1
