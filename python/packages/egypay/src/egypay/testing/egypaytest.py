"""Test helpers for code that takes payments with egypay: a manager on a migrated database with
the fake driver as the default gateway, an event recorder, a controllable clock and helpers to
post webhooks and returns through the HTTP routes.

The core is synchronous, so :func:`code`, :func:`rejection` take a callable (``lambda: ...``)
where the other implementations take a promise or a future.
"""

from __future__ import annotations

import threading
from collections.abc import Callable, Mapping
from datetime import UTC, datetime, timedelta
from typing import TYPE_CHECKING, Any, TypeVar

from egypay.db.database import Database, to_big_int
from egypay.gateway.checkout import new_checkout_request
from egypay.gateway.ctx import Ctx, background, with_clock, with_database
from egypay.gateway.errors import EgypayError
from egypay.gateway.money import Money
from egypay.testing.testdb import ENGINES, Engine, fresh_database, server

if TYPE_CHECKING:
    from egypay.commands import CommandResult
    from egypay.config import Config
    from egypay.drivers.fake import FakeGateway
    from egypay.events import EgypayEvent
    from egypay.gateway.gateway import IncomingRequest
    from egypay.manager import Egypay
    from egypay.payments import Payments, StartedPayment
    from egypay.routes import HttpResponse
    from egypay.store.store import OutboxEntry, WebhookReceipt

__all__ = [
    "Clock",
    "Harness",
    "Recorder",
    "code",
    "code_of",
    "config",
    "config_with",
    "engines",
    "env",
    "fresh",
    "migrate",
    "new_clock",
    "new_harness",
    "new_recorder",
    "rejection",
]

E = TypeVar("E")


class Clock:
    """A test clock: it stands still until moved."""

    def __init__(self, start: datetime) -> None:
        self._now = start if start.tzinfo is not None else start.replace(tzinfo=UTC)
        self._lock = threading.Lock()

    def now(self) -> datetime:
        """The clock's time."""
        with self._lock:
            return self._now

    def advance(self, by: int | float | timedelta) -> None:
        """Move the clock on by ``by`` (milliseconds, or a timedelta)."""
        delta = by if isinstance(by, timedelta) else timedelta(milliseconds=by)
        with self._lock:
            self._now = self._now + delta

    def set(self, at: datetime) -> None:
        """Move the clock to at."""
        with self._lock:
            self._now = at if at.tzinfo is not None else at.replace(tzinfo=UTC)

    def context(self, ctx: Ctx = background) -> Ctx:
        """ctx reading time from the clock."""
        return with_clock(ctx, self.now)


def new_clock(start: datetime) -> Clock:
    """A clock at start."""
    return Clock(start)


def _event_name(event: object) -> str:
    return type(event).__name__


class Recorder:
    """Records the events egypay dispatches. It is an EventDispatcher; :meth:`fail_on` makes it
    fail events of a class, to test redelivery."""

    def __init__(self) -> None:
        self._events: list[EgypayEvent] = []
        self._fail: dict[str, BaseException] = {}
        self._lock = threading.Lock()

    def dispatch(self, event: EgypayEvent, ctx: Ctx | None = None) -> None:
        with self._lock:
            error = self._fail.get(_event_name(event))
            if error is None:
                self._events.append(event)
        if error is not None:
            raise error

    def fail_on(self, type_: type[Any] | str, error: BaseException | None) -> None:
        """Make events of type_ (a class or its name) fail with error (None stops failing them)."""
        name = type_ if isinstance(type_, str) else type_.__name__
        with self._lock:
            if error is None:
                self._fail.pop(name, None)
            else:
                self._fail[name] = error

    def all(self) -> list[EgypayEvent]:
        """Every recorded event, in order."""
        with self._lock:
            return list(self._events)

    def reset(self) -> None:
        """Forget the recorded events."""
        with self._lock:
            self._events = []

    def of(self, type_: type[E]) -> list[E]:
        """The recorded events of type_."""
        return [e for e in self.all() if isinstance(e, type_)]

    def count(self, type_: type[Any]) -> int:
        """How many events of type_ were recorded."""
        return len(self.of(type_))


def new_recorder() -> Recorder:
    """An empty recorder."""
    return Recorder()


def migrate(db: Database) -> None:
    """Run egypay's migrations on db."""
    from egypay.migrations import all_migrations
    from egypay.migrations import migrate as run_migrations

    run_migrations(db, all_migrations())


def env() -> dict[str, str]:
    """The test environment: the application at https://shop.test, the fake driver as the default
    gateway with its test secret, the status route on and the return pages /paid, /failed and
    /pending."""
    from egypay.drivers.fake import TEST_SECRET

    return {
        "APP_URL": "https://shop.test",
        "EGYPAY_DEFAULT": "fake",
        "EGYPAY_FAKE_SECRET": TEST_SECRET,
        "EGYPAY_STATUS_ROUTE": "true",
        "EGYPAY_RETURN_SUCCESS_URL": "/paid",
        "EGYPAY_RETURN_FAILURE_URL": "/failed",
        "EGYPAY_RETURN_PENDING_URL": "/pending",
    }


def config(*extra: Mapping[str, str]) -> Config:
    """The test configuration (env()) with extra variables on top."""
    from egypay.config import from_env, map_env

    variables = env()
    for more in extra:
        variables.update(more)
    return from_env(map_env(variables))


def config_with(extra: Mapping[str, str]) -> Callable[[], Config]:
    """A config function for engines() with extra variables."""
    return lambda: config(extra)


class Harness:
    """An egypay manager on a migrated database, with the fake driver as the default gateway, an
    event recorder and a test clock."""

    def __init__(self, db: Database, egypay: Egypay, events: Recorder, clock: Clock, context: Ctx) -> None:
        self.engine: Engine | str = ""
        self.db = db
        self.egypay = egypay
        self.events = events
        self.clock = clock
        self.context = context
        self.fake: FakeGateway = egypay.fake("fake")
        self._cleanup: list[Callable[[], None]] = []

    def payments(self) -> Payments:
        """The payment service."""
        return self.egypay.payments()

    def send(self, method: str, path: str, request: IncomingRequest | None = None) -> HttpResponse:
        """Send request (its method, headers and body) to egypay's routes at path with the
        harness's context."""
        from egypay.routes import HttpRequest

        headers = dict(request.headers) if request is not None else {}
        body = request.body if request is not None else None
        return self.egypay.serve(HttpRequest(method, path, headers, body), self.context)

    def post(self, path: str, request: IncomingRequest) -> HttpResponse:
        """Post a webhook to path."""
        return self.send("POST", path, request)

    def get(self, path: str) -> HttpResponse:
        """Request path."""
        return self.send("GET", path)

    def checkout(self, minor: int) -> StartedPayment:
        """Start a payment of minor EGP piastres on the default gateway."""
        return self.payments().checkout("", new_checkout_request(Money(minor, "EGP")), self.context)

    def db_context(self) -> Ctx:
        """The harness's context bound to its database."""
        return with_database(self.context, self.db)

    def count(self, table: str) -> int:
        """How many rows table holds."""
        return to_big_int(self.db.scalar(f"select count(*) as n from {self.db.quote(table)}") or 0)

    def receipts(self) -> list[WebhookReceipt]:
        """Every stored webhook receipt, oldest first."""
        from egypay.store import store as _store

        rows = self.db.query(f"select id from {self.db.quote(_store.RECEIPTS)} order by id")
        out: list[WebhookReceipt] = []
        for row in rows:
            receipt = _store.find_receipt_id(self.db_context(), to_big_int(row["id"]))
            if receipt is not None:
                out.append(receipt)
        return out

    def outbox_rows(self) -> list[OutboxEntry]:
        """Every outbox row, oldest first."""
        from egypay.store import store as _store

        rows = self.db.query(f"select id from {self.db.quote(_store.TRANSACTIONS)} order by id")
        out: list[OutboxEntry] = []
        for row in rows:
            out.extend(_store.outbox_for(self.db_context(), to_big_int(row["id"])))
        out.sort(key=lambda entry: entry.id)
        return out

    def command(self, line: str) -> CommandResult:
        """Run one of egypay's console commands with the harness's context (its clock and
        database)."""
        from egypay.commands import run_command

        return run_command(self.egypay, line, self.db_context())

    def on_close(self, fn: Callable[[], None]) -> None:
        """Run fn when the harness is closed."""
        self._cleanup.append(fn)

    def close(self) -> None:
        """Release the database."""
        cleanup = self._cleanup
        self._cleanup = []
        for fn in reversed(cleanup):
            fn()

    def __enter__(self) -> Harness:
        return self

    def __exit__(self, *exc: object) -> None:
        self.close()


def new_harness(db: Database, c: Config | None = None) -> Harness:
    """A harness on db (migrated here) with config c (config() when None)."""
    from egypay.manager import NOOP_LOGGER, Egypay

    migrate(db)
    clock = new_clock(datetime(2026, 1, 15, 10, 0, 0, tzinfo=UTC))
    events = new_recorder()
    e = Egypay(c if c is not None else config()).set_database(db).set_events(events).set_logger(NOOP_LOGGER)
    return Harness(db, e, events, clock, clock.context(background))


def fresh(engine: Engine, c: Callable[[], Config] | None = None) -> Harness | None:
    """A harness on a fresh database of engine (None when the engine is not configured); close it
    when done."""
    if server(engine) is None:
        return None
    database = fresh_database(engine)
    try:
        h = new_harness(database.database, None if c is None else c())
    except BaseException:
        database.cleanup()
        raise
    h.engine = engine
    h.on_close(database.cleanup)
    return h


def engines(c: Callable[[], Config] | None, fn: Callable[[Harness], None]) -> None:
    """Run fn once per configured engine (sqlite always; mysql and postgres when
    EGYPAY_TEST_MYSQL_URL / EGYPAY_TEST_POSTGRES_URL are set), each on a fresh migrated database.
    A failure names the engine (an ``[engine]`` note on the exception)."""
    for engine in ENGINES:
        h = fresh(engine, c)
        if h is None:
            continue
        try:
            fn(h)
        except BaseException as error:
            error.add_note(f"[{engine}]")
            raise
        finally:
            h.close()


def code(fn: Callable[[], object]) -> str:
    """The egypay error code of what fn raises ('' when it returns; ``foreign: ...`` for another
    error)."""
    try:
        fn()
    except Exception as error:
        return code_of(error)
    return ""


def code_of(error: BaseException | None) -> str:
    """error's egypay error code ('' for None; ``foreign: ...`` for another error)."""
    if isinstance(error, EgypayError):
        return error.code.value
    if error is None:
        return ""
    return f"foreign: {error}"


def rejection(fn: Callable[[], object]) -> Exception:
    """What fn raises (AssertionError when it returns)."""
    try:
        fn()
    except Exception as error:
        return error
    raise AssertionError("expected an error")
