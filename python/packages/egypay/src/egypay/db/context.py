"""The database transaction a piece of code runs in.

egypay's own transactions enter it, and an application binds its transaction with
``Database.within_transaction``, so that a provider call made inside either is refused (R52) and
outbox deliveries wait for the commit. The frame lives in a :class:`contextvars.ContextVar`, so it
follows the code (threads start outside any transaction).
"""

from __future__ import annotations

from collections.abc import Callable
from contextvars import ContextVar
from dataclasses import dataclass, field
from typing import Any, TypeVar

T = TypeVar("T")


@dataclass(frozen=True, eq=False)
class TransactionFrame:
    """One transaction (or savepoint) a piece of code runs in."""

    trx: Any
    """The transaction's connection (a ``Session`` of ``egypay.db.database``)."""
    database: Any
    """The database the transaction belongs to."""
    foreign: bool
    """True when the application owns the outermost transaction (egypay never commits it)."""
    after_commit: list[Callable[[], None]] = field(default_factory=list)
    """Callbacks to run after the outermost transaction commits (shared by nested frames)."""
    parent: TransactionFrame | None = None
    """The enclosing frame."""
    depth: int = 0
    """How many savepoints deep this frame is (0: the transaction itself)."""


transaction_storage: ContextVar[TransactionFrame | None] = ContextVar("egypay_transaction", default=None)


def current_transaction() -> TransactionFrame | None:
    """The transaction the current code runs in, if any."""
    return transaction_storage.get()


def in_transaction() -> bool:
    """Whether the current code runs inside a database transaction (egypay's or a bound one)."""
    return transaction_storage.get() is not None


def run_in_frame(frame: TransactionFrame | None, fn: Callable[[], T]) -> T:
    """Run fn with frame as the current transaction (None: outside any)."""
    token = transaction_storage.set(frame)
    try:
        return fn()
    finally:
        transaction_storage.reset(token)


def outside_transaction(fn: Callable[[], T]) -> T:
    """Run code outside any transaction (event listeners, deliveries after a commit)."""
    return run_in_frame(None, fn)
