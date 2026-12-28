"""The per-(owner, gateway) circuit breaker.

threshold consecutive outages (transport failures and server errors,
:meth:`EgypayError.is_outage`) open the circuit for the cooldown; while open the gateway is skipped
without a request. After the cooldown one request is let through (half open); a success closes
the circuit, a failure opens it again. A refusal (bad request, declined) says nothing about the
gateway's health and resets the count.

The state lives in a :class:`CircuitStore`: this process by default, or a shared cache. The time
comes from ``now(ctx)``, so a test (or a conformance vector) can freeze or move it.
"""

from __future__ import annotations

import dataclasses
import logging
import threading
from dataclasses import dataclass
from datetime import UTC, datetime
from typing import Protocol

from egypay.gateway.ctx import Ctx, now
from egypay.gateway.errors import as_error

__all__ = ["Breaker", "CircuitState", "CircuitStore", "MemoryCircuitStore"]

_log = logging.getLogger("egypay")


@dataclass
class CircuitState:
    """The consecutive outages of one (owner, gateway) and, while open, when the circuit half-opens."""

    failures: int
    open_until: int | None
    """Epoch milliseconds; None while closed."""


class CircuitStore(Protocol):
    """Where a breaker keeps its state, per owner ('' central, a tenant id) and gateway."""

    def get(self, owner: str, gateway: str) -> CircuitState | None: ...
    def put(self, owner: str, gateway: str, state: CircuitState) -> None: ...
    def forget(self, owner: str, gateway: str) -> None: ...
    def clear(self) -> None: ...


class MemoryCircuitStore:
    """Circuit state in this process."""

    def __init__(self) -> None:
        self._states: dict[tuple[str, str], CircuitState] = {}
        self._lock = threading.Lock()

    def get(self, owner: str, gateway: str) -> CircuitState | None:
        with self._lock:
            s = self._states.get((owner, gateway))
            return dataclasses.replace(s) if s is not None else None

    def put(self, owner: str, gateway: str, state: CircuitState) -> None:
        with self._lock:
            self._states[(owner, gateway)] = dataclasses.replace(state)

    def forget(self, owner: str, gateway: str) -> None:
        with self._lock:
            self._states.pop((owner, gateway), None)

    def clear(self) -> None:
        with self._lock:
            self._states.clear()


_U32_MAX = 2**32 - 1
_EPOCH = datetime(1970, 1, 1, tzinfo=UTC)


def _epoch_ms(at: datetime) -> int:
    if at.tzinfo is None:
        at = at.replace(tzinfo=UTC)
    delta = at - _EPOCH
    return (delta.days * 86_400 + delta.seconds) * 1000 + delta.microseconds // 1000


class Breaker:
    """A circuit breaker; the zero threshold disables it."""

    def __init__(self, threshold: int, cooldown_ms: int, store: CircuitStore | None = None) -> None:
        """A breaker that opens after threshold consecutive outages for cooldown_ms milliseconds;
        threshold 0 disables it. The state lives in store (default: this process)."""
        self._threshold = threshold
        self._cooldown_ms = cooldown_ms
        self._store: CircuitStore = store if store is not None else MemoryCircuitStore()
        self._locks: dict[tuple[str, str], threading.Lock] = {}
        self._locks_lock = threading.Lock()

    def threshold(self) -> int:
        """The number of consecutive outages that opens a circuit."""
        return self._threshold

    def cooldown_ms(self) -> int:
        """How long a circuit stays open, in milliseconds."""
        return self._cooldown_ms

    def _serial(self, owner: str, gateway: str) -> threading.Lock:
        """The lock that makes each transition on (owner, gateway) atomic in this process."""
        with self._locks_lock:
            lock = self._locks.get((owner, gateway))
            if lock is None:
                lock = threading.Lock()
                self._locks[(owner, gateway)] = lock
            return lock

    def is_closed(self, ctx: Ctx, owner: str, gateway: str) -> bool:
        """Whether gateway of owner (a tenant id key, '' = central) may be called now. The first
        call after the cooldown half-opens the circuit: it is let through, and its recorded
        outcome decides."""
        if self._threshold == 0:
            return True
        with self._serial(owner, gateway):
            s = self._store.get(owner, gateway)
            if s is None or s.open_until is None:
                return True
            if _epoch_ms(now(ctx)) < s.open_until:
                return False
            # Half open: let one request through; its outcome decides.
            self._store.put(owner, gateway, CircuitState(self._threshold - 1, None))
            return True

    def record(self, ctx: Ctx, owner: str, gateway: str, outcome: object) -> None:
        """Record the outcome of a call: None is a success."""
        if self._threshold == 0:
            return
        with self._serial(owner, gateway):
            if outcome is None or not as_error(outcome).is_outage():
                # A success closes it; a refusal says nothing about the gateway's health.
                self._store.forget(owner, gateway)
                return
            s = self._store.get(owner, gateway)
            if s is None:
                s = CircuitState(0, None)
            failures = s.failures + 1 if s.failures < _U32_MAX else s.failures
            open_until = s.open_until
            if failures >= self._threshold:
                open_until = _epoch_ms(now(ctx)) + self._cooldown_ms
                _log.warning(
                    "egypay opened the gateway's circuit (gateway %s, owner %s)",
                    gateway,
                    "central" if owner == "" else owner,
                )
            self._store.put(owner, gateway, CircuitState(failures, open_until))

    def reset(self) -> None:
        """Close every circuit (tests, an operator override)."""
        self._store.clear()
