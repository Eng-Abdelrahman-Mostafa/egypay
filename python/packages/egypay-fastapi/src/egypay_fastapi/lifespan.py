"""The lifespan helper: binds the manager to the application, optionally runs the migrations, runs
the outbox worker in the background and stops it cleanly on shutdown."""

from __future__ import annotations

from collections.abc import AsyncIterator, Callable, Mapping
from contextlib import AbstractAsyncContextManager, AsyncExitStack, asynccontextmanager
from typing import TYPE_CHECKING, Any, TypeAlias

from starlette.concurrency import run_in_threadpool

from egypay_fastapi.factory import owns_database
from egypay_fastapi.worker import OutboxWorker

if TYPE_CHECKING:
    from egypay.manager import Egypay
    from fastapi import FastAPI

__all__ = ["Lifespan", "egypay_lifespan", "migrate_egypay"]

Lifespan: TypeAlias = Callable[["FastAPI"], AbstractAsyncContextManager[Any]]
"""A FastAPI lifespan: called with the application, an async context manager around its life."""


def migrate_egypay(egypay: Egypay) -> int:
    """Run egypay's migrations on the manager's database (blocking); how many ran (0 without a
    database)."""
    from egypay.migrations import all_migrations, migrate

    database = egypay.database()
    if database is None:
        return 0
    return migrate(database, all_migrations())


def egypay_lifespan(
    egypay: Egypay,
    *,
    worker: bool = True,
    interval: float = 60.0,
    older_than: float = 60.0,
    limit: int = 500,
    migrate: bool = False,
    close_database: bool | None = None,
    lifespan: Lifespan | None = None,
) -> Lifespan:
    """A lifespan for ``FastAPI(lifespan=...)``.

    On startup it stores the manager as ``app.state.egypay`` (what :func:`get_egypay` reads), runs
    egypay's migrations when ``migrate`` (in a worker thread) and, unless ``worker=False``, starts
    an :class:`OutboxWorker` (``app.state.egypay_worker``) with ``interval``, ``older_than`` and
    ``limit``. On shutdown it stops the worker (a pass in progress finishes first) and closes the
    database when ``close_database`` (default: when :func:`create_egypay` opened it from a URL).

    ``lifespan`` is the application's own lifespan, run inside egypay's (its state, if it yields
    a mapping, becomes the lifespan state). To compose the other way round, enter egypay's from
    your own: ``async with egypay_lifespan(egypay)(app): yield``.
    """

    @asynccontextmanager
    async def run(app: FastAPI) -> AsyncIterator[Mapping[str, Any] | None]:
        async with AsyncExitStack() as stack:
            database = egypay.database()
            close = (
                close_database
                if close_database is not None
                else (database is not None and owns_database(database))
            )
            if close and database is not None:
                stack.push_async_callback(run_in_threadpool, database.close)
            if migrate:
                await run_in_threadpool(migrate_egypay, egypay)
            app.state.egypay = egypay
            if worker:
                outbox = OutboxWorker(egypay, interval=interval, older_than=older_than, limit=limit)
                app.state.egypay_worker = outbox
                await stack.enter_async_context(outbox.running())
            state: Mapping[str, Any] | None = None
            if lifespan is not None:
                state = await stack.enter_async_context(lifespan(app))
            yield state

    return run
