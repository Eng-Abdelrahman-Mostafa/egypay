"""Port of node/packages/egypay/test/scenarios/package.test.ts (go/package_test.go): egypay installed
in an application (its database, HTTP routes, events, queue and commands)."""

from __future__ import annotations

import threading
from collections.abc import Callable, Iterable, Iterator
from dataclasses import dataclass, field
from typing import Any
from wsgiref.simple_server import WSGIRequestHandler, WSGIServer, make_server

import httpx
import pytest
from egypay.config import map_env
from egypay.db.database import Database, to_big_int
from egypay.drivers.fake import SIGNATURE_HEADER, paid_webhook, webhook
from egypay.events import EgypayEvent, PaymentSucceeded
from egypay.gateway.checkout import new_checkout_request
from egypay.gateway.ctx import Ctx, background
from egypay.gateway.gateway import IncomingRequest
from egypay.gateway.money import egp
from egypay.manager import Egypay
from egypay.package import Package
from egypay.scope import StaticTenants, TenantData, with_tenant
from egypay.store import store
from egypay.testing.egypaytest import env
from egypay.testing.testdb import fresh_database
from egypay.webhook import ProcessWebhook


class SyncQueue:
    """Runs queued webhook processing at once, like Laravel's sync queue connection."""

    def __init__(self) -> None:
        self.e: Egypay | None = None

    def dispatch_webhook(self, ctx: Ctx, job: ProcessWebhook, queue: str = "") -> None:
        assert self.e is not None
        job.run(self.e, ctx)


class SuccessListener:
    """Counts the PaymentSucceeded events the application's listener received."""

    def __init__(self) -> None:
        self.succeeded = 0

    def dispatch(self, event: EgypayEvent, ctx: Ctx | None = None) -> None:
        if isinstance(event, PaymentSucceeded):
            self.succeeded += 1


class _QuietHandler(WSGIRequestHandler):
    def log_message(self, format: str, *args: Any) -> None:
        pass


@dataclass
class App:
    pkg: Package
    e: Egypay
    db: Database
    url: str
    closers: list[Callable[[], None]] = field(default_factory=list)

    def close(self) -> None:
        for fn in reversed(self.closers):
            fn()


@pytest.fixture
def new_app() -> Iterator[Callable[..., App]]:
    """An application on a fresh SQLite database, migrated, with egypay's routes served over HTTP."""
    apps: list[App] = []

    def build(extra_env: dict[str, str] | None = None, **options: Any) -> App:
        database = fresh_database("sqlite")
        pkg = Package(env=map_env({**env(), **(extra_env or {})}), database=database.database, **options)
        pkg.migrate()

        def not_found(environ: dict[str, Any], start_response: Callable[..., Any]) -> Iterable[bytes]:
            start_response("404 Not Found", [("content-length", "0")])
            return [b""]

        server: WSGIServer = make_server("127.0.0.1", 0, pkg.handler(not_found), handler_class=_QuietHandler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()

        def stop() -> None:
            server.shutdown()
            server.server_close()
            thread.join()

        app = App(pkg, pkg.egypay, database.database, f"http://127.0.0.1:{server.server_port}")
        app.closers.append(database.cleanup)
        app.closers.append(stop)
        apps.append(app)
        return app

    yield build
    while apps:
        apps.pop().close()


def post_signed(app: App, path: str, request: IncomingRequest) -> None:
    response = httpx.post(
        app.url + path,
        headers={
            "content-type": "application/json",
            SIGNATURE_HEADER: request.headers.get(SIGNATURE_HEADER, ""),
        },
        content=request.body,
    )
    assert response.status_code == 200


def tenant_data(secret: str) -> TenantData:
    return {"default": "fake", "drivers": {"fake": {"secret": secret}}}


def test_runs_tenants_returns_listeners_and_the_queue(new_app: Callable[..., App]) -> None:
    listener = SuccessListener()
    queue = SyncQueue()

    def configure(e: Egypay) -> None:
        queue.e = e

    app = new_app(
        {"EGYPAY_WEBHOOK_QUEUE": "true"},
        tenancy=StaticTenants({"acme": tenant_data("acme-secret")}),
        events=listener,
        queue=queue,
        configure=configure,
    )
    ctx = background
    e = app.e
    provider = e.fake("fake")
    assert e.config().webhook.queue is True, "EGYPAY_WEBHOOK_QUEUE was not read"

    # A tenant's webhook on the raw route with the optional tenant segment, processed through the
    # (sync) queue, reaching the application's listener.
    acme = with_tenant(ctx, "acme")
    started = e.payments().checkout("", new_checkout_request(egp(4100)), acme)
    reference = started.payment.reference
    payload = {
        "event_id": "evt_" + reference,
        "reference": reference,
        "status": "paid",
        "amount_minor": 4100,
        "currency": "EGP",
    }
    post_signed(app, "/egypay/webhooks/fake/acme", webhook("acme-secret", payload))
    assert e.payments().find_or_fail(reference, acme).status == "paid"
    assert listener.succeeded == 1
    nobody = httpx.post(
        app.url + "/egypay/webhooks/fake/nobody", headers={"content-type": "application/json"}, content=b"{}"
    )
    assert nobody.status_code == 404

    # The return page inquires and redirects.
    central = e.payments().checkout("", new_checkout_request(egp(900)), ctx)
    provider.set_status(central.payment.reference, "paid")
    response = httpx.get(app.url + "/egypay/return/fake?reference=" + central.payment.reference)
    assert response.status_code == 303
    assert response.headers.get("location") == "/paid?reference=" + central.payment.reference + "&status=paid"
    assert listener.succeeded == 2


def test_installs_routes_commands_and_migrations(new_app: Callable[..., App]) -> None:
    app = new_app()
    ctx = background
    e = app.e
    e.fake("fake")
    started = e.payments().checkout("", new_checkout_request(egp(7000)), ctx)
    reference = started.payment.reference
    assert started.checkout.provider == "fake"
    post_signed(app, "/egypay/webhooks/fake", paid_webhook(reference, egp(7000)))
    assert e.payments().find_or_fail(reference, ctx).status == "paid"
    status = httpx.get(app.url + "/egypay/transactions/" + reference, headers={"accept": "application/json"})
    assert status.status_code == 200
    receipts = to_big_int(app.db.scalar(f"select count(*) as n from {app.db.quote(store.RECEIPTS)}"))
    assert receipts == 1

    def expect_command(line: str, contains: str) -> None:
        result = app.pkg.command(line, ctx)
        assert result.exit_code == 0, result.output
        assert contains in result.output

    expect_command("egypay:drivers", "fake")
    expect_command("egypay:reconcile --older-than 1", "central: 0 checked")
    expect_command("egypay:outbox", "central: 0 pending")
    expect_command("egypay:webhooks:retry", "central: 0 retried")
