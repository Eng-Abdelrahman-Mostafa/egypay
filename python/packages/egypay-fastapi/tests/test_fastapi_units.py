"""The adapter's pieces on SQLite: building the manager from settings and the environment, the
lifespan and its worker, tenants in encoded URLs, mounting under a prefix, the admin default and
the routes the configuration turns off."""

from __future__ import annotations

import time
import warnings
from collections.abc import AsyncIterator, Iterator
from contextlib import asynccontextmanager
from typing import Any

import egypay_fastapi
import pytest
from egypay import scope as egypay_scope
from egypay.config import map_env
from egypay.gateway.checkout import new_checkout_request
from egypay.gateway.money import Money
from egypay.manager import NOOP_LOGGER, Egypay
from egypay.scope import StaticTenants
from egypay.testing import env as egypay_env
from egypay.testing import testdb
from egypay_fastapi import (
    OutboxWorker,
    create_egypay,
    egypay_lifespan,
    egypay_router,
    get_egypay,
    owns_database,
    settings_env,
)
from egypay_fastapi_testapp import SIGNATURE_HEADER, hand_written, sign
from fastapi import FastAPI, Request
from fastapi.testclient import TestClient

TENANT = "acme co"
TENANT_SECRET = "acme-fake-secret"


@pytest.fixture
def fresh() -> Iterator[testdb.FreshDatabase]:
    database = testdb.fresh_database("sqlite")
    try:
        yield database
    finally:
        database.cleanup()


def manager(fresh: testdb.FreshDatabase, **settings: Any) -> Egypay:
    return create_egypay(
        {**egypay_env(), **settings}, database=fresh.database, env=None, logger=NOOP_LOGGER, migrate=True
    )


def test_version() -> None:
    assert egypay_fastapi.__version__ == "0.1.0"


def test_settings_under_the_environment_which_wins() -> None:
    env = settings_env(
        {
            "EGYPAY_DEFAULT": "paymob",
            "EGYPAY_STATUS_ROUTE": True,
            "EGYPAY_ROUTE": ["fake", "paymob"],
            "X": None,
        },
        map_env({"EGYPAY_DEFAULT": "fake"}),
    )
    assert env("EGYPAY_DEFAULT") == "fake"
    assert env("EGYPAY_STATUS_ROUTE") == "true"
    assert env("EGYPAY_ROUTE") == "fake,paymob"
    assert env("X") is None
    assert settings_env({"EGYPAY_HTTP_TIMEOUT": 7}, None)("EGYPAY_HTTP_TIMEOUT") == "7"

    e = create_egypay(
        {"EGYPAY_DEFAULT": "paymob", "EGYPAY_PREFIX": "/pay/", "EGYPAY_STATUS_ROUTE": False},
        env=map_env({"EGYPAY_DEFAULT": "fake", "EGYPAY_STATUS_ROUTE": "true"}),
    )
    assert e.config().default == "fake"
    assert e.config().prefix == "pay"
    assert e.config().status_route is True
    assert e.database() is None


def test_database_from_a_url_in_the_settings_or_the_environment(tmp_path: Any) -> None:
    settings_db = str(tmp_path / "settings.sqlite")
    env_db = str(tmp_path / "env.sqlite")
    e = create_egypay({"DATABASE_URL": "sqlite:" + settings_db}, env=None, migrate=True)
    database = e.database()
    assert database is not None and owns_database(database)
    assert int(database.scalar("select count(*) from migrations") or 0) > 0
    database.close()

    e = create_egypay(
        {"DATABASE_URL": "sqlite:" + settings_db}, env=map_env({"EGYPAY_DATABASE_URL": "sqlite:" + env_db})
    )
    database = e.database()
    assert database is not None
    database.scalar("select 1")
    database.close()
    assert (tmp_path / "env.sqlite").exists()

    e = create_egypay({"DATABASE_URL": "sqlite:" + settings_db}, database_url="sqlite:" + env_db, env=None)
    database = e.database()
    assert database is not None
    database.close()


def test_get_egypay_needs_the_manager_bound() -> None:
    app = FastAPI()

    @app.get("/x")
    def x(request: Request) -> dict[str, str]:
        with pytest.raises(RuntimeError, match="egypay_lifespan"):
            get_egypay(request)
        return {}

    with TestClient(app) as client:
        assert client.get("/x").status_code == 200


def test_the_lifespan_starts_and_stops_the_worker_and_closes_an_owned_database(tmp_path: Any) -> None:
    e = create_egypay(
        {**egypay_env(), "EGYPAY_DATABASE_URL": "sqlite:" + str(tmp_path / "db.sqlite")},
        env=None,
        logger=NOOP_LOGGER,
    )
    app = FastAPI(lifespan=egypay_lifespan(e, migrate=True, interval=0.05, older_than=0))
    app.include_router(egypay_router(e))
    with TestClient(app) as client:
        worker = app.state.egypay_worker
        assert isinstance(worker, OutboxWorker)
        assert app.state.egypay is e
        assert worker.is_running
        deadline = time.monotonic() + 5
        while worker.runs < 2 and time.monotonic() < deadline:
            time.sleep(0.02)
        assert worker.runs >= 2
        assert worker.last_run is not None and worker.last_run.errors == 0
        assert client.get("/egypay/health").json() == {"status": "ok", "database": "ok", "worker": "running"}
    assert not worker.is_running
    runs = worker.runs
    time.sleep(0.2)
    assert worker.runs == runs
    database = e.database()
    assert database is not None
    with pytest.raises(Exception, match="closed"):
        database.scalar("select 1")


def test_the_lifespan_composes_with_the_applications_own(fresh: testdb.FreshDatabase) -> None:
    e = manager(fresh)
    seen: list[str] = []

    @asynccontextmanager
    async def own(app: FastAPI) -> AsyncIterator[dict[str, Any]]:
        seen.append("start:" + ("bound" if getattr(app.state, "egypay", None) is e else "unbound"))
        yield {"greeting": "hello"}
        seen.append("stop")

    app = FastAPI(lifespan=egypay_lifespan(e, worker=False, lifespan=own))

    @app.get("/state")
    def state(request: Request) -> dict[str, Any]:
        return {"greeting": request.state.greeting, "default": get_egypay(request).config().default}

    with TestClient(app) as client:
        assert client.get("/state").json() == {"greeting": "hello", "default": "fake"}
        assert client.get("/egypay/health").status_code == 404  # the router is not included
    assert seen == ["start:bound", "stop"]
    assert fresh.database.scalar("select 1") == 1  # not owned: left open

    # The other way round: egypay's lifespan entered from the application's own.
    worker_seen: list[bool] = []

    @asynccontextmanager
    async def outer(app: FastAPI) -> AsyncIterator[None]:
        async with egypay_lifespan(e, interval=0.05)(app):
            worker_seen.append(app.state.egypay_worker.is_running)
            yield
        worker_seen.append(app.state.egypay_worker.is_running)

    app2 = FastAPI(lifespan=outer)
    app2.include_router(egypay_router(e))
    with TestClient(app2) as client:
        assert client.get("/egypay/health").json()["worker"] == "running"
    assert worker_seen == [True, False]


def test_health_without_a_worker_and_with_a_broken_database(fresh: testdb.FreshDatabase) -> None:
    e = manager(fresh)
    app = FastAPI(lifespan=egypay_lifespan(e, worker=False))
    app.include_router(egypay_router(e))
    with TestClient(app) as client:
        assert client.get("/egypay/health").json() == {"status": "ok", "database": "ok", "worker": "off"}
        fresh.database.close()
        broken = client.get("/egypay/health")
        assert broken.status_code == 503
        assert broken.json() == {"status": "unavailable", "database": "unavailable", "worker": "off"}


def test_the_worker_runs_every_scope_and_reports(fresh: testdb.FreshDatabase) -> None:
    e = create_egypay(
        egypay_env(),
        database=fresh.database,
        env=None,
        logger=NOOP_LOGGER,
        migrate=True,
        tenancy=StaticTenants({TENANT: {}}),
    )
    run = OutboxWorker(e, older_than=0).run_once()
    assert (run.tried, run.delivered, run.errors) == (0, 0, 0)
    with pytest.raises(ValueError):
        OutboxWorker(e, interval=0)


def test_a_tenant_in_an_encoded_url_settles_with_its_own_secret(fresh: testdb.FreshDatabase) -> None:
    tenants = StaticTenants({TENANT: {"drivers": {"fake": {"secret": TENANT_SECRET}}}})
    e = create_egypay(
        egypay_env(), database=fresh.database, env=None, logger=NOOP_LOGGER, migrate=True, tenancy=tenants
    )
    tctx = egypay_scope.with_tenant(e.bind(), TENANT)
    started = (
        e.payments()
        .scope(egypay_scope.tenant_scope(TENANT))
        .checkout("", new_checkout_request(Money(2500, "EGP")), tctx)
    )
    reference = started.payment.reference
    app = FastAPI(lifespan=egypay_lifespan(e, worker=False))
    app.include_router(egypay_router(e))
    body = hand_written(reference, 2500)
    with TestClient(app) as client:
        # The central secret does not verify a tenant's webhook.
        refused = client.post(
            "/egypay/webhooks/fake/acme%20co", content=body, headers={SIGNATURE_HEADER: sign(body)}
        )
        assert refused.status_code == 401
        settled = client.post(
            "/egypay/webhooks/fake/acme%20co",
            content=body,
            headers={SIGNATURE_HEADER: sign(body, TENANT_SECRET)},
        )
        assert settled.status_code == 200
        status = client.get(f"/egypay/transactions/{reference}/acme%20co")
        assert status.status_code == 200 and status.json()["status"] == "paid"
        assert client.get(f"/egypay/transactions/{reference}").json() == {"error": "not found"}
        assert client.get(f"/egypay/transactions/{reference}/nobody").json() == {"error": "unknown tenant"}


def test_mounted_under_an_include_prefix_or_a_sub_application(fresh: testdb.FreshDatabase) -> None:
    e = manager(fresh)
    reference = e.payments().checkout("", new_checkout_request(Money(800, "EGP")), e.bind()).payment.reference

    prefixed = FastAPI()
    prefixed.include_router(egypay_router(e), prefix="/api")
    outer = FastAPI()
    inner = FastAPI()
    inner.include_router(egypay_router(e))
    outer.mount("/shop", inner)
    for app, base in ((prefixed, "/api"), (outer, "/shop")):
        with TestClient(app) as client:
            response = client.get(f"{base}/egypay/transactions/{reference}")
            assert response.status_code == 200, (base, response.text)
            assert response.json()["reference"] == reference
            back = client.get(f"{base}/egypay/return/fake?reference={reference}", follow_redirects=False)
            assert back.status_code == 303


def test_admin_routes_default_deny_true_admits_and_off_means_404(fresh: testdb.FreshDatabase) -> None:
    e = manager(fresh, EGYPAY_ROUTING_ADMIN_ROUTES="true")
    denied = FastAPI()
    denied.include_router(egypay_router(e))
    with TestClient(denied) as client:
        response = client.get("/egypay/routing/rules")
        assert response.status_code == 403
        assert response.json() == {"error": "forbidden"}

    def everyone() -> bool:
        return True

    admitted = FastAPI()
    admitted.include_router(egypay_router(e, admin_dependency=everyone))
    with TestClient(admitted) as client:
        assert client.get("/egypay/routing/rules").status_code == 200
        assert client.put("/egypay/routing/rules/r1", content=b"[]").status_code == 422

    off = manager(fresh)
    app = FastAPI()
    app.include_router(egypay_router(off, admin_dependency=everyone))
    with TestClient(app) as client:
        assert client.get("/egypay/routing/rules").status_code == 404


def test_routes_off_leaves_only_the_health_route(fresh: testdb.FreshDatabase) -> None:
    e = manager(fresh, EGYPAY_ROUTES="false")
    app = FastAPI()
    app.include_router(egypay_router(e))
    with TestClient(app) as client:
        assert client.post("/egypay/webhooks/fake", content=b"{}").status_code == 404
        assert client.get("/egypay/health").status_code == 200
    no_health = FastAPI()
    no_health.include_router(egypay_router(e, health=False))
    with TestClient(no_health) as client:
        assert client.get("/egypay/health").status_code == 404


def test_openapi_documents_the_routes_without_warnings(fresh: testdb.FreshDatabase) -> None:
    e = manager(fresh, EGYPAY_ROUTING_ADMIN_ROUTES="true")
    app = FastAPI()
    app.include_router(egypay_router(e))
    with warnings.catch_warnings():
        warnings.simplefilter("error")
        schema = app.openapi()
    paths = schema["paths"]
    assert "/egypay/webhooks/{driver}" in paths
    assert "/egypay/webhooks/{driver}/{tenant}" in paths
    assert "/egypay/routing/rules/{id}" in paths
    assert "/egypay/health" in paths


def test_an_error_in_the_applications_lifespan_propagates_as_it_is_and_stops_the_worker(
    fresh: testdb.FreshDatabase,
) -> None:
    e = manager(fresh)

    @asynccontextmanager
    async def own(app: FastAPI) -> AsyncIterator[None]:
        raise KeyError("startup failed")
        yield

    app = FastAPI(lifespan=egypay_lifespan(e, interval=0.05, lifespan=own))
    with pytest.raises(KeyError, match="startup failed"), TestClient(app):
        pass
    assert not app.state.egypay_worker.is_running
