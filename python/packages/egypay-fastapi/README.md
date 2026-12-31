# egypay-fastapi

[![PyPI](https://img.shields.io/pypi/v/egypay-fastapi.svg)](https://pypi.org/project/egypay-fastapi/)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/LICENSE)

FastAPI integration for [egypay](https://pypi.org/project/egypay/): Egyptian and international payment
gateways behind one interface. It gives you:

- `egypay_router(...)`: an `APIRouter` with egypay's webhook, callback, return and status routes (on the
  raw request body), the routing admin routes behind a dependency you supply, and a health route;
- `get_egypay` / `get_payments`: dependencies for the manager and the payment service;
- `egypay_lifespan(...)`: a lifespan that binds the manager to the app, can run the migrations, and runs
  the outbox worker in the background;
- `create_egypay(...)`: the manager built from your settings plus the `EGYPAY_*` environment and a
  database URL.

egypay's core is synchronous. The router runs every core call in FastAPI's threadpool, so a payment
call never blocks the event loop. Your own endpoints should do the same (see [Use](#use)).

Requires Python 3.11 or later and FastAPI 0.115 or later.

## Install

```sh
pip install egypay-fastapi                 # SQLite
pip install egypay-fastapi "egypay[postgres]"   # or "egypay[mysql]"
```

The packages are not on PyPI yet; until then install from a checkout of the repository
(`pip install ./python/packages/egypay ./python/packages/egypay-fastapi`).

## Wiring

```python
from fastapi import FastAPI
from egypay_fastapi import create_egypay, egypay_lifespan, egypay_router

egypay = create_egypay(
    {"EGYPAY_DEFAULT": "paymob", "APP_URL": "https://shop.example"},  # your settings
    database_url="postgres://shop:secret@db.internal/shop",
)

app = FastAPI(lifespan=egypay_lifespan(egypay, migrate=True))
app.include_router(egypay_router(egypay, admin_dependency=require_admin))
```

### Configuration

`create_egypay(settings, *, database_url=None, database=None, env=os_env, migrate=False, tenancy=None,
events=None, queue=None, logger=None, configure=None, without_migrations=False)`:

- **settings** is a mapping of the same `EGYPAY_*` keys every egypay port reads (`EGYPAY_DEFAULT`,
  `EGYPAY_MODE`, `EGYPAY_PAYMOB_API_KEY`, `APP_URL`, `EGYPAY_PREFIX`, `EGYPAY_STATUS_ROUTE`…). Values
  may be strings, numbers, booleans (`true`/`false`) or lists (comma-joined). A variable set in the
  process environment **wins** over the settings' value. Pass `env=None` to ignore the environment
  (tests), or another `Env` (`egypay.config.map_env({...})`) to read it from elsewhere.
- **database**: the first of `database` (a `egypay.db.database.Database` you own), `database_url`,
  `EGYPAY_DATABASE_URL` or `DATABASE_URL` (environment, then settings). URLs: `sqlite:path/to/db.sqlite`,
  `mysql://user:pass@host:3306/db` (the `mysql` extra of egypay) or `postgres://user:pass@host:5432/db`
  (the `postgres` extra). A database opened from a URL is closed by the lifespan on shutdown.
- **migrate=True** runs egypay's migrations right away (blocking). Prefer
  `egypay_lifespan(..., migrate=True)`, which runs them at startup in a worker thread.
- **tenancy**, **events**, **queue**, **logger**, **configure**, **without_migrations** are those of
  `egypay.package.PackageOptions`: a `TenantResolver`, an `EventDispatcher` receiving every event, a
  `JobDispatcher` for queued webhooks, a logger, a callback that adjusts the manager (extra drivers, fees,
  rules sources), and leaving the migrations to you.

`settings_env(settings, env)` returns the combined `Env` if you want to build the manager yourself
(`egypay.package.Package(env=settings_env(...), database=...)`).

## Router

`egypay_router(egypay, *, admin_dependency=None, health=True, tags=("egypay",), include_in_schema=True,
context=None)` serves, under the configuration's prefix (`/egypay` by default):

| Method | Path | |
| --- | --- | --- |
| any | `/egypay/webhooks/{driver}[/{tenant}]` | A provider's webhook. |
| any | `/egypay/callback[/{tenant}]` | The single webhook URL: the provider is found from the request. |
| GET, POST | `/egypay/return/{driver}[/{tenant}]` | The customer's return: 303 to the success, failure or pending page. |
| GET, HEAD | `/egypay/transactions/{reference}[/{tenant}]` | The status lookup (`EGYPAY_STATUS_ROUTE=true`). |
| POST | `/egypay/routing/simulate[/{tenant}]` | Routing admin (`EGYPAY_ROUTING_ADMIN_ROUTES=true`). |
| POST | `/egypay/routing/validate[/{tenant}]` | Routing admin. |
| GET | `/egypay/routing/rules[/{tenant}]` | Routing admin. |
| PUT | `/egypay/routing/rules/{id}[/{tenant}]` | Routing admin. |
| GET | `/egypay/health` | The database and the outbox worker. |

Each request goes to egypay's own framework-neutral router (`egypay.routes.serve`), so behaviour and
responses are those of every egypay port. The router passes it:

- the **exact body bytes**, read from the request stream (at most 1 MiB, like every egypay port: a
  larger body is cut there and fails verification).
  Signatures are verified over those bytes before anything is looked up: a forged or tampered webhook
  answers 401 and changes nothing, on the single callback URL too. A duplicate webhook is acknowledged
  and never settles twice;
- the **raw, percent-encoded target** (ASGI `raw_path` plus the query string), so a tenant id with
  reserved characters (`/egypay/webhooks/paymob/acme%20co`) reaches egypay as it was sent. FastAPI matches
  routes on the decoded path, where an encoded slash (`%2F`) would split a segment in two: such paths
  answer 404 rather than reach a different driver, tenant or rule than the route saw.

The routes are those the configuration enables when the router is built: with `EGYPAY_ROUTES=false` only
the health route is mounted, and the routing admin routes only with `EGYPAY_ROUTING_ADMIN_ROUTES=true`.

The URLs egypay gives providers are `APP_URL` + `/<prefix>/…`. Include the router without a prefix and,
when the application is served under a path (`root_path`, a mount, `include_router(prefix=...)`), put that
path in `APP_URL` (`https://shop.example/api`); the router strips it before handing the path to egypay.

`context` (`request -> Ctx`, sync or async) chooses the egypay context a request runs with (default
`egypay.background`).

### Health

`GET /egypay/health` answers `200 {"status": "ok", "database": "ok", "worker": "running"}`: `database` is
`ok`, `unavailable` (a `select 1` failed) or `none` (no database), `worker` is `running`, `stopped` or `off`
(no worker in the lifespan). An unavailable database or a stopped worker answers 503. Pass
`health=False` to leave it out.

## Admin routes

The routing admin routes are opt-in (`EGYPAY_ROUTING_ADMIN_ROUTES=true`) and **denied by default**: without
`admin_dependency` every request answers 403. Pass a FastAPI dependency that admits your administrators.
It returns the actor's name (a non-empty `str`, recorded with rule changes), `True` (the actor `admin`)
or `None`/`False` (403), or raises an `HTTPException` itself. It can use everything a dependency can:
`Request`, headers, `Security(...)`, sub-dependencies.

```python
from fastapi import Depends, HTTPException
from fastapi.security import HTTPAuthorizationCredentials, HTTPBearer

bearer = HTTPBearer(auto_error=False)


def require_admin(credentials: HTTPAuthorizationCredentials | None = Depends(bearer)) -> str | None:
    if credentials is None:
        raise HTTPException(401, "credentials required", headers={"WWW-Authenticate": "Bearer"})
    user = users.by_token(credentials.credentials)
    return user.email if user is not None and user.can("payments.routing") else None
```

The admitted actor is passed to egypay in the request's context; egypay's own gate stays closed, so a
request that did not go through your dependency is refused too.

## Use

```python
from fastapi import Depends
from starlette.concurrency import run_in_threadpool
from egypay import Money, Payments, new_checkout_request
from egypay_fastapi import get_payments


@app.post("/orders/{order_id}/pay")
def pay(order_id: str, payments: Payments = Depends(get_payments)) -> dict[str, object]:
    # A plain `def` endpoint: FastAPI runs it in its threadpool.
    started = payments.checkout(
        "", new_checkout_request(Money(15000, "EGP"), description=f"Order {order_id}")
    )
    return {"reference": started.payment.reference, **started.frontend()}


@app.get("/orders/{reference}")
async def order(reference: str, payments: Payments = Depends(get_payments)) -> dict[str, str]:
    # From an `async def` endpoint, hand egypay calls to the threadpool yourself.
    payment = await run_in_threadpool(payments.find_or_fail, reference)
    return {"status": payment.status}
```

`get_egypay` returns the manager (`app.state.egypay`, set by `egypay_lifespan`), `get_payments` its payment
service. Amounts are integers in minor units (`Money(15000, "EGP")` is 150.00 EGP).

## Lifespan and the outbox worker

egypay writes each payment event to an outbox in the transaction that changed the payment and delivers it
right after the commit. When a listener raises, the event stays in the outbox. The worker delivers those
again in the background.

```python
app = FastAPI(lifespan=egypay_lifespan(egypay, migrate=True, interval=60, older_than=60))
```

`egypay_lifespan(egypay, *, worker=True, interval=60.0, older_than=60.0, limit=500, migrate=False,
close_database=None, lifespan=None)`:

- on startup: runs the migrations (`migrate=True`, in a worker thread), stores the manager as
  `app.state.egypay` and starts an `OutboxWorker` (`app.state.egypay_worker`). Every `interval` seconds the
  worker delivers the events last tried more than `older_than` seconds ago (at most `limit` per scope), for
  the central application and, with tenancy, every tenant. Each pass runs in a worker thread;
- on shutdown: stops the worker (a pass in progress finishes first, no new pass starts) and closes the
  database when `create_egypay` opened it (`close_database` overrides).

Compose it with your own lifespan either way:

```python
app = FastAPI(lifespan=egypay_lifespan(egypay, lifespan=my_lifespan))  # yours runs inside egypay's


@asynccontextmanager
async def lifespan(app: FastAPI):
    async with egypay_lifespan(egypay)(app):  # egypay's inside yours
        yield
```

Run several application processes? Each runs a worker; outbox rows are claimed under a lock, so an event
is delivered once. Use `worker=False` and `OutboxWorker(egypay).run_once()` (or the `egypay egypay:outbox`
console command) from your own scheduler instead if you prefer. Schedule `egypay:reconcile` and
`egypay:webhooks:retry` too (see the egypay README).

## A full example

```python
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager

from fastapi import Depends, FastAPI, Header, HTTPException
from egypay import EgypayEvent, Money, Payments, PaymentSucceeded, new_checkout_request
from egypay.events import dispatcher_func
from egypay_fastapi import create_egypay, egypay_lifespan, egypay_router, get_payments


def on_event(event: EgypayEvent, ctx: object) -> None:
    if isinstance(event, PaymentSucceeded):
        orders.mark_paid(event.payment.reference)  # raise to have the worker deliver it again


egypay = create_egypay(
    {
        "APP_URL": "https://shop.example",
        "EGYPAY_DEFAULT": "paymob",
        "EGYPAY_MODE": "live",
        "EGYPAY_STATUS_ROUTE": True,
        "EGYPAY_ROUTING_ADMIN_ROUTES": True,
        "EGYPAY_RETURN_SUCCESS_URL": "https://shop.example/thanks",
        "EGYPAY_RETURN_FAILURE_URL": "https://shop.example/cart",
        # secrets come from the environment: EGYPAY_PAYMOB_API_KEY, EGYPAY_PAYMOB_HMAC_SECRET, ...
    },
    events=dispatcher_func(on_event),
)  # the database from EGYPAY_DATABASE_URL or DATABASE_URL


def require_admin(x_admin_token: str | None = Header(default=None)) -> str | None:
    if x_admin_token is None:
        raise HTTPException(401, "credentials required")
    return admins.get(x_admin_token)  # the admin's email, or None (403)


@asynccontextmanager
async def lifespan(app: FastAPI) -> AsyncIterator[None]:
    async with egypay_lifespan(egypay, migrate=True)(app):
        yield


app = FastAPI(lifespan=lifespan)
app.include_router(egypay_router(egypay, admin_dependency=require_admin))


@app.post("/checkout", status_code=201)
def checkout(minor: int, payments: Payments = Depends(get_payments)) -> dict[str, object]:
    started = payments.checkout("", new_checkout_request(Money(minor, "EGP")))
    return {"reference": started.payment.reference, **started.frontend()}
```

Point each provider's webhook at `https://shop.example/egypay/webhooks/<driver>` (or the single
`https://shop.example/egypay/callback`) and its return URL at `https://shop.example/egypay/return/<driver>`;
egypay sends those URLs itself where the provider takes them per payment.

## Tenancy

```python
from egypay import StaticTenants

egypay = create_egypay(settings, tenancy=StaticTenants({"acme": {"drivers": {"paymob": {...}}}}))
```

A tenant's webhooks and returns carry it in the URL (`/egypay/webhooks/paymob/acme`); payment URLs sent to
providers include it. Each tenant's credentials come from its egypay data. The worker delivers every
tenant's outbox.

## Testing

`egypay.testing` has the fake driver's configuration and throwaway databases:

```python
from fastapi import FastAPI
from fastapi.testclient import TestClient
from egypay.testing import env, testdb
from egypay_fastapi import create_egypay, egypay_lifespan, egypay_router


def test_checkout() -> None:
    db = testdb.fresh_database("sqlite")
    try:
        egypay = create_egypay(env(), database=db.database, env=None)
        app = FastAPI(lifespan=egypay_lifespan(egypay, migrate=True))
        app.include_router(egypay_router(egypay))
        with TestClient(app) as client:  # `with` runs the lifespan
            ...
    finally:
        db.cleanup()
```

`env()` makes the `fake` driver the default; its webhooks are signed with HMAC-SHA256 of the body
(`x-egypay-fake-signature`) using `egypay.drivers.fake.TEST_SECRET`.

## License

MIT
