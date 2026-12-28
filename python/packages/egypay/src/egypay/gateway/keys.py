"""Verification keys (PayPal's signing certificate) fetched by URL."""

from __future__ import annotations

import threading
import time
from typing import Protocol

import httpx

from egypay.gateway.ctx import Ctx
from egypay.gateway.errors import err_http


class KeyStore(Protocol):
    """Fetches verification keys by URL."""

    def fetch(self, ctx: Ctx, driver: str, url: str) -> bytes: ...


class StaticKeyStore:
    """Keys known in advance (tests)."""

    def __init__(self, keys: dict[str, bytes] | None = None) -> None:
        self._keys: dict[str, bytes] = dict(keys) if keys else {}

    def set(self, url: str, data: bytes) -> StaticKeyStore:
        self._keys[url] = data
        return self

    def fetch(self, ctx: Ctx, driver: str, url: str) -> bytes:
        b = self._keys.get(url)
        if b is not None:
            return b
        raise err_http(driver, "no key for " + url, False, False)


class HttpKeyStore:
    """Fetches keys over HTTPS only, caches them (24 h), limits fetches (10 a minute) and sizes
    (64 KiB), and never follows redirects."""

    def __init__(
        self, ttl_ms: int = 24 * 3600 * 1000, per_minute: int = 10, timeout_ms: int = 10_000
    ) -> None:
        self.ttl_ms = ttl_ms
        self.per_minute = per_minute
        self.timeout_ms = timeout_ms
        self._cache: dict[str, tuple[float, bytes]] = {}
        self._fetches: list[float] = []
        self._lock = threading.Lock()

    def fetch(self, ctx: Ctx, driver: str, url: str) -> bytes:
        def unavailable(message: str) -> Exception:
            return err_http(driver, message, False, False)

        now_ms = time.time() * 1000
        with self._lock:
            cached = self._cache.get(url)
            if cached is not None and now_ms - cached[0] < self.ttl_ms:
                return cached[1]
            if not url.startswith("https://"):
                raise unavailable("key URLs must be https")
            recent = [at for at in self._fetches if now_ms - at < 60_000]
            if len(recent) >= self.per_minute:
                self._fetches = recent
                raise unavailable("too many key fetches; retry later")
            self._fetches = [*recent, now_ms]
        try:
            res = httpx.get(url, follow_redirects=False, timeout=self.timeout_ms / 1000)
        except (httpx.HTTPError, OSError) as error:
            raise unavailable("fetching the signing certificate failed: " + str(error)) from error
        if res.status_code < 200 or res.status_code >= 300:
            raise unavailable(f"fetching the signing certificate answered {res.status_code}")
        data = res.content
        if len(data) > 64 * 1024:
            raise unavailable("the signing certificate is too large")
        with self._lock:
            self._cache[url] = (time.time() * 1000, data)
        return data
