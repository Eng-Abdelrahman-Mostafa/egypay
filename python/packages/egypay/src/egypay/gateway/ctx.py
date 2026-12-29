"""Per-call context: what the other implementations carry in their request context."""

from __future__ import annotations

import dataclasses
from collections.abc import Callable
from dataclasses import dataclass
from datetime import UTC, datetime, timedelta
from typing import TYPE_CHECKING

if TYPE_CHECKING:
    from egypay.db.database import Database
    from egypay.gateway.http import Transport


@dataclass(frozen=True)
class Ctx:
    """Per-call context. Every field is optional; ``Ctx()`` is the production default."""

    transport: Transport | None = None
    """The HTTP transport provider calls go through (default: httpx)."""
    clock: Callable[[], datetime] | None = None
    """The clock (default: the system clock, or the application clock)."""
    http_timeout_ms: int | None = None
    """The provider call timeout in milliseconds (default 30 000)."""
    no_retry_waits: bool = False
    """Skip the waits between retries of read-only calls (tests)."""
    db: Database | None = None
    """The database egypay's tables live in for this call (the owner's, under tenancy)."""


background = Ctx()

_app_clock: Callable[[], datetime | None] | None = None


def set_app_clock(read: Callable[[], datetime | None] | None) -> None:
    """Install an application clock (frozen time in tests) consulted when a ctx has none."""
    global _app_clock
    _app_clock = read


def with_transport(ctx: Ctx, transport: Transport) -> Ctx:
    return dataclasses.replace(ctx, transport=transport)


def with_clock(ctx: Ctx, clock: Callable[[], datetime]) -> Ctx:
    return dataclasses.replace(ctx, clock=clock)


def with_time(ctx: Ctx, at: datetime) -> Ctx:
    frozen = at if at.tzinfo is not None else at.replace(tzinfo=UTC)
    return with_clock(ctx, lambda: frozen)


def with_database(ctx: Ctx, db: Database | None) -> Ctx:
    """ctx with the database egypay's queries run on."""
    return dataclasses.replace(ctx, db=db)


def with_http_timeout(ctx: Ctx, ms: int) -> Ctx:
    return dataclasses.replace(ctx, http_timeout_ms=ms)


def without_retry_waits(ctx: Ctx) -> Ctx:
    return dataclasses.replace(ctx, no_retry_waits=True)


def now(ctx: Ctx = background) -> datetime:
    """The current time for this call (timezone-aware, UTC)."""
    if ctx.clock is not None:
        return ctx.clock()
    if _app_clock is not None:
        t = _app_clock()
        if t is not None:
            return t
    return datetime.now(UTC)


def unix_now(ctx: Ctx = background) -> int:
    """The current time in Unix seconds."""
    at = now(ctx)
    if at.tzinfo is None:
        at = at.replace(tzinfo=UTC)
    return (at - _EPOCH) // timedelta(seconds=1)


_EPOCH = datetime(1970, 1, 1, tzinfo=UTC)
