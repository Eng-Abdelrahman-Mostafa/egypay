"""Provider HTTP: the transport, and the drivers' client that refuses calls inside a transaction."""

from __future__ import annotations

import time
from collections.abc import Callable
from dataclasses import dataclass, field
from typing import Any, Protocol, TypeAlias

import httpx

from egypay.db.context import in_transaction
from egypay.gateway.config import DriverConfig
from egypay.gateway.ctx import Ctx
from egypay.gateway.errors import EgypayError, err_framework, err_http, err_provider
from egypay.gateway.form import QueryPair, encode_form
from egypay.gateway.json import decode_json, encode_json
from egypay.gateway.redact import redact_text, redacted_value


@dataclass
class Header:
    """One request header."""

    name: str
    value: str


@dataclass
class OutgoingRequest:
    """A request egypay sends to a provider."""

    method: str
    url: str
    headers: list[Header] = field(default_factory=list)
    body: bytes | None = None
    content_type: str = ""
    timeout_ms: int = 30_000


@dataclass
class TransportResponse:
    """What the transport got back."""

    status: int
    body: bytes


class TransportError(Exception):
    """A request that got no answer: refused, DNS, timeout, reset."""

    def __init__(self, message: str, timeout: bool = False, connected: bool = False) -> None:
        super().__init__(message)
        self.message = message
        self.timeout = timeout
        """The request timed out."""
        self.connected = connected
        """The connection was established, so the provider may have acted."""


class Transport(Protocol):
    """Sends provider requests. Replace it in tests (see the fake transports)."""

    def send(self, ctx: Ctx, request: OutgoingRequest) -> TransportResponse: ...


class HttpxTransport:
    """The default transport: httpx (sync), with a timeout per request; redirects are followed."""

    def __init__(self, user_agent: str = "egypay-python/0.1", client: httpx.Client | None = None) -> None:
        self._user_agent = user_agent
        self._client = client

    def _http(self) -> httpx.Client:
        if self._client is None:
            self._client = httpx.Client(follow_redirects=True)
        return self._client

    def send(self, ctx: Ctx, request: OutgoingRequest) -> TransportResponse:
        headers: list[tuple[str, str]] = [("user-agent", self._user_agent)]
        for h in request.headers:
            headers.append((h.name, h.value))
        if request.content_type:
            headers = [(n, v) for n, v in headers if n.lower() != "content-type"]
            headers.append(("content-type", request.content_type))
        try:
            res = self._http().request(
                request.method,
                request.url,
                headers=headers,
                content=request.body,
                timeout=request.timeout_ms / 1000,
                follow_redirects=True,
            )
            return TransportResponse(res.status_code, res.content)
        except httpx.TimeoutException as error:
            raise TransportError("operation timed out: " + str(error), True, True) from error
        except httpx.ConnectError as error:
            # Refused, DNS, unreachable: no request reached the provider.
            raise TransportError(str(error) or type(error).__name__, False, False) from error
        except httpx.HTTPError as error:
            raise TransportError(str(error) or type(error).__name__, False, True) from error
        except OSError as error:
            raise TransportError(str(error), False, True) from error


FetchTransport = HttpxTransport
"""The Node name of the default transport."""

_default_transport: Transport = HttpxTransport()


def set_default_transport(transport: Transport) -> None:
    """Replace the transport used when a call's ctx names none."""
    global _default_transport
    _default_transport = transport


@dataclass
class ProviderResponse:
    """A provider's answer, decoded as JSON when it is JSON."""

    status: int
    body: Any
    """The JSON body, or the text when it isn't JSON."""
    text: str


def successful(response: ProviderResponse) -> bool:
    return 200 <= response.status < 300


Extract: TypeAlias = Callable[[Any], tuple[str, str]]
"""Pulls a provider's error code and message out of a refusal."""


class Http:
    """A driver's HTTP client: refuses calls inside a database transaction (R52), retries
    read-only calls on outages, redacts the driver's secrets from errors."""

    def __init__(self, config: DriverConfig) -> None:
        self._config = config
        self.driver = config.name

    def redact(self, value: Any) -> Any:
        return redacted_value(value, self._config.secret_values())

    def post_json(self, ctx: Ctx, url: str, headers: list[Header], body: Any) -> ProviderResponse:
        return self.send(ctx, "POST", url, headers, encode_json(body).encode(), "application/json", False)

    def post_json_read_only(self, ctx: Ctx, url: str, headers: list[Header], body: Any) -> ProviderResponse:
        return self.send(ctx, "POST", url, headers, encode_json(body).encode(), "application/json", True)

    def post_raw_json(
        self, ctx: Ctx, url: str, headers: list[Header], body: str, read_only: bool
    ) -> ProviderResponse:
        return self.send(ctx, "POST", url, headers, body.encode(), "application/json", read_only)

    def put_json(self, ctx: Ctx, url: str, headers: list[Header], body: Any) -> ProviderResponse:
        return self.send(ctx, "PUT", url, headers, encode_json(body).encode(), "application/json", False)

    def post_form(self, ctx: Ctx, url: str, headers: list[Header], form: list[QueryPair]) -> ProviderResponse:
        return self.send(
            ctx, "POST", url, headers, encode_form(form).encode(), "application/x-www-form-urlencoded", False
        )

    def get(
        self, ctx: Ctx, url: str, headers: list[Header], query: list[QueryPair] | None = None
    ) -> ProviderResponse:
        if query:
            url += ("&" if "?" in url else "?") + encode_form(query)
        return self.send(ctx, "GET", url, headers, None, "", True)

    def send(
        self,
        ctx: Ctx,
        method: str,
        url: str,
        headers: list[Header],
        body: bytes | None,
        content_type: str,
        read_only: bool,
    ) -> ProviderResponse:
        if in_transaction():
            raise err_framework(
                f"`{self.driver}`: a provider call was made inside a database transaction; "
                "call the provider outside it"
            )
        timeout_ms = ctx.http_timeout_ms if ctx.http_timeout_ms and ctx.http_timeout_ms > 0 else 30_000
        request = OutgoingRequest(
            method=method,
            url=url,
            headers=[Header("Accept", "application/json"), *headers],
            body=body,
            content_type=content_type,
            timeout_ms=timeout_ms,
        )
        transport = ctx.transport if ctx.transport is not None else _default_transport
        secrets = self._config.secret_values()
        attempts = 4 if read_only else 1
        wait = 0.2
        last_err: EgypayError | None = None
        for attempt in range(attempts):
            if attempt > 0 and not ctx.no_retry_waits:
                time.sleep(wait)
                wait *= 2
            try:
                res = transport.send(ctx, request)
            except TransportError as te:
                last_err = err_http(self.driver, redact_text(te.message, secrets), te.timeout, te.connected)
                continue
            except Exception as error:
                last_err = err_http(self.driver, redact_text(str(error), secrets), False, True)
                continue
            out = _convert(res)
            if read_only and out.status >= 500 and attempt + 1 < attempts:
                last_err = None
                continue
            return out
        raise last_err if last_err is not None else err_http(self.driver, "no answer", False, True)

    def ensure(self, response: ProviderResponse, extract: Extract | None = None) -> ProviderResponse:
        """The response when it is 2xx, else a provider error."""
        if successful(response):
            return response
        raise self.provider_error(response, extract)

    def provider_error(self, response: ProviderResponse, extract: Extract | None = None) -> EgypayError:
        """A provider error for a refusal."""
        code = ""
        message = ""
        if extract is not None:
            code, message = extract(response.body)
        if message == "":
            message = response.text[:300]
            if message == "":
                message = f"HTTP {response.status}"
        return err_provider(
            self.driver, response.status, code, redact_text(message, self._config.secret_values())
        )


def _convert(res: TransportResponse) -> ProviderResponse:
    text = res.body.decode("utf-8", errors="replace")
    body: Any
    try:
        body = decode_json(res.body)
    except (ValueError, RecursionError):
        body = text
    return ProviderResponse(res.status, body, text)
