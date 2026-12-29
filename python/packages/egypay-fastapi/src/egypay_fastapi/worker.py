"""The outbox worker: delivers, in the background, the payment events whose first delivery failed
(what ``egypay:outbox`` does), every few seconds, off the event loop."""

from __future__ import annotations

import asyncio
import time
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager
from dataclasses import dataclass
from typing import TYPE_CHECKING

import anyio
import anyio.to_thread
from egypay.commands import in_owner, scope_keys
from egypay.gateway.ctx import background
from egypay.gateway.errors import EgypayError

if TYPE_CHECKING:
    from egypay.manager import Egypay

__all__ = ["OutboxWorker", "WorkerRun"]


@dataclass(frozen=True)
class WorkerRun:
    """What one pass of the worker did, over every scope (the central application and, with
    tenancy, each tenant)."""

    tried: int = 0
    """Pending events it tried to deliver."""
    delivered: int = 0
    """Events it delivered."""
    errors: int = 0
    """Scopes it could not read (the error is logged)."""


def _message_of(error: BaseException) -> str:
    return error.message if isinstance(error, EgypayError) else str(error)


class OutboxWorker:
    """Delivers the payment events whose delivery failed, every ``interval`` seconds.

    An event is delivered right after the transaction that wrote it commits; when a listener
    raises, it stays in the outbox. The worker retries the events last tried more than
    ``older_than`` seconds ago (at most ``limit`` per scope and pass), for the central
    application and, when the manager has tenancy, every tenant. Each pass runs in a worker
    thread (egypay's core is synchronous), never on the event loop.

    Run it with :func:`egypay_fastapi.egypay_lifespan`, or ``async with worker.running():``.
    """

    def __init__(
        self,
        egypay: Egypay,
        *,
        interval: float = 60.0,
        older_than: float = 60.0,
        limit: int = 500,
    ) -> None:
        if interval <= 0:
            raise ValueError("the outbox worker's interval must be positive")
        self.egypay = egypay
        self.interval = interval
        self.older_than = older_than
        self.limit = limit
        self.runs = 0
        """How many passes finished."""
        self.last_run: WorkerRun | None = None
        """What the last pass did."""
        self.last_run_at: float | None = None
        """When the last pass finished (time.time())."""
        self._running = False

    @property
    def is_running(self) -> bool:
        """Whether the worker's loop is running."""
        return self._running

    def run_once(self) -> WorkerRun:
        """One pass, synchronously (it blocks: call it from a thread, or use running()). A scope
        that fails is logged and counted; the others still run."""
        e = self.egypay
        ctx = e.bind(background)
        tried = delivered = errors = 0
        try:
            keys = scope_keys(e, ctx, {"all-tenants": e.tenancy() is not None})
        except Exception as error:
            e.log().error("egypay outbox worker could not list the tenants", {"error": _message_of(error)})
            keys = [""]
            errors += 1
        for key in keys:
            octx, payments = in_owner(e, ctx, key)
            try:
                report = payments.deliver_outbox(max(0, int(self.older_than * 1000)), self.limit, octx)
            except Exception as error:
                e.log().error(
                    "egypay outbox worker failed",
                    {"scope": "central" if key == "" else key, "error": _message_of(error)},
                )
                errors += 1
                continue
            tried += report.tried
            delivered += report.delivered
        return WorkerRun(tried=tried, delivered=delivered, errors=errors)

    async def _loop(self, stop: anyio.Event) -> None:
        while not stop.is_set():
            try:
                run = await anyio.to_thread.run_sync(self.run_once)
            except Exception as error:  # run_once logs its own errors; this is a last resort
                self.egypay.log().error("egypay outbox worker failed", {"error": _message_of(error)})
                run = WorkerRun(errors=1)
            self.runs += 1
            self.last_run = run
            self.last_run_at = time.time()
            with anyio.move_on_after(self.interval):
                await stop.wait()

    @asynccontextmanager
    async def running(self) -> AsyncIterator[OutboxWorker]:
        """Run the worker in the background while the block runs. Leaving the block stops it: a
        pass in progress finishes first (its thread is never abandoned), no new pass starts."""
        if self._running:
            raise RuntimeError("the outbox worker is already running")
        stop = anyio.Event()
        self._running = True
        # A task of its own rather than a task group: an error raised in the block (the
        # application's startup or shutdown) propagates as it is, not wrapped in a group.
        task = asyncio.ensure_future(self._loop(stop))
        try:
            yield self
        finally:
            stop.set()
            try:
                await task
            finally:
                self._running = False
