"""The FastAPI application the tests run: egypay wired the way the README shows, on a fresh
database of each configured engine, with the fake driver as the default gateway."""

from __future__ import annotations

import threading
from collections.abc import Iterator
from contextlib import contextmanager
from dataclasses import dataclass, field
from typing import Any

from egypay.drivers.fake import SIGNATURE_HEADER, TEST_SECRET
from egypay.events import EgypayEvent, PaymentSucceeded
from egypay.gateway.checkout import new_checkout_request
from egypay.gateway.ctx import Ctx
from egypay.gateway.json import encode_json
from egypay.gateway.money import Money
from egypay.manager import NOOP_LOGGER, Egypay
from egypay.payments import Payments
from egypay.signature import hmac_sha256_hex
from egypay.testing import env as test_env
from egypay.testing import new_recorder, testdb
from egypay.testing.egypaytest import Recorder
from egypay_fastapi import create_egypay, egypay_lifespan, egypay_router, get_egypay, get_payments
from fastapi import Depends, FastAPI, Header, HTTPException, Response
from fastapi.testclient import TestClient
from pydantic import BaseModel

__all__ = [
    "SIGNATURE_HEADER",
    "TEST_SECRET",
    "Booted",
    "ThreadRecorder",
    "boot",
    "engine_params",
    "hand_written",
    "sign",
]


class ThreadRecorder:
    """Records every event (see egypay.testing.Recorder) and the threads they were dispatched on."""

    def __init__(self, recorder: Recorder) -> None:
        self.recorder = recorder
        self.threads: set[int] = set()

    def dispatch(self, event: EgypayEvent, ctx: Ctx) -> None:
        self.threads.add(threading.get_ident())
        self.recorder.dispatch(event, ctx)

    def succeeded(self, reference: str) -> list[PaymentSucceeded]:
        return [e for e in self.recorder.of(PaymentSucceeded) if e.payment.reference == reference]


@dataclass
class Booted:
    """A running application (its lifespan entered) and what the tests look at."""

    engine: str
    app: FastAPI
    client: TestClient
    egypay: Egypay
    events: ThreadRecorder
    database: testdb.FreshDatabase
    loop_threads: set[int] = field(default_factory=set)

    def checkout(self, minor: int) -> str:
        response = self.client.post("/shop/checkout", json={"minor": minor})
        assert response.status_code == 201, response.text
        started = response.json()
        assert started["status"] == "pending"
        assert "fake.egypay.test" in started["link"]
        reference: str = started["reference"]
        return reference

    def status(self, reference: str) -> str:
        response = self.client.get(f"/egypay/transactions/{reference}")
        assert response.status_code == 200, response.text
        status: str = response.json()["status"]
        return status

    def payments(self) -> Payments:
        return self.egypay.payments()

    def receipts(self) -> int:
        from egypay.store import store

        db = self.database.database
        return int(db.scalar(f"select count(*) as n from {db.quote(store.RECEIPTS)}") or 0)


def hand_written(reference: str, minor: int) -> bytes:
    """A fake webhook body as hand-written bytes: key order, spacing, escapes and ``1.0`` differ
    from any re-serialization, so only the exact bytes verify."""
    return (
        f'{{ "status" : "paid",\n  "reference":"{reference}", "currency": "EGP",\t"amount_minor": {minor},'
        f' "event_id": "evt\\u005f{reference}", "transaction_id":"txn_{reference}", "note": 1.0, "z": "\\u00e9" }}'
    ).encode()


def sign(body: bytes, secret: str = TEST_SECRET) -> str:
    return hmac_sha256_hex(secret, body)


class CheckoutBody(BaseModel):
    minor: int


def require_admin(x_admin: str | None = Header(default=None)) -> str | None:
    """The test application's admin dependency: no credentials 401, wrong ones 403 (None)."""
    if x_admin is None:
        raise HTTPException(
            status_code=401, detail="credentials required", headers={"WWW-Authenticate": "Admin"}
        )
    return "ops@shop.test" if x_admin == "yes" else None


def build_app(egypay: Egypay, *, interval: float = 0.2) -> tuple[FastAPI, set[int]]:
    loop_threads: set[int] = set()
    app = FastAPI(lifespan=egypay_lifespan(egypay, migrate=True, interval=interval, older_than=0))
    app.include_router(egypay_router(egypay, admin_dependency=require_admin))

    @app.post("/shop/checkout", status_code=201)
    def checkout(body: CheckoutBody, payments: Payments = Depends(get_payments)) -> Response:  # noqa: B008
        started = payments.checkout("", new_checkout_request(Money(body.minor, "EGP")))
        frontend: dict[str, Any] = started.frontend()
        payload = {"reference": started.payment.reference, "status": started.payment.status, **frontend}
        return Response(encode_json(payload), status_code=201, media_type="application/json")

    @app.get("/shop/loop")
    async def loop(egypay: Egypay = Depends(get_egypay)) -> dict[str, str]:  # noqa: B008
        loop_threads.add(threading.get_ident())
        return {"default": egypay.config().default}

    return app, loop_threads


def engine_params() -> list[Any]:
    import pytest

    return [
        pytest.param(
            engine,
            marks=pytest.mark.skipif(testdb.server(engine) is None, reason=f"{engine} is not configured"),
        )
        for engine in testdb.ENGINES
    ]


@contextmanager
def boot(
    engine: testdb.Engine, extra: dict[str, str] | None = None, interval: float = 0.2
) -> Iterator[Booted]:
    database = testdb.fresh_database(engine)
    try:
        events = ThreadRecorder(new_recorder())
        settings: dict[str, str | bool] = {**test_env(), "EGYPAY_ROUTING_ADMIN_ROUTES": True, **(extra or {})}
        egypay = create_egypay(
            settings, database=database.database, env=None, events=events, logger=NOOP_LOGGER
        )
        app, loop_threads = build_app(egypay, interval=interval)
        with TestClient(app) as client:
            yield Booted(engine, app, client, egypay, events, database, loop_threads)
    finally:
        database.cleanup()
