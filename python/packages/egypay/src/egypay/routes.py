"""egypay's HTTP routes under /{prefix}: webhooks, the shared callback, the return page and (when
enabled) the status lookup and the routing admin routes.

This is the framework-neutral HTTP layer: an :class:`HttpRequest` in, an :class:`HttpResponse` out.
Framework adapters (Django, FastAPI, a WSGI server) build the request from their own and write the
response back. The routes take the raw body: webhooks need the exact bytes the provider signed.

The paths (``{tenant?}`` is an optional trailing tenant segment, see :func:`route_paths`):

- ``* /{prefix}/webhooks/{driver}/{tenant?}``: a provider's webhook.
- ``* /{prefix}/callback/{tenant?}``: the single webhook URL shared by every gateway that can
  claim its own callbacks.
- ``GET|POST /{prefix}/return/{driver}/{tenant?}``: the customer coming back from the provider's
  page; answers 303 to the success, failure or pending page.
- ``GET|HEAD /{prefix}/transactions/{reference}/{tenant?}``: the status lookup (EGYPAY_STATUS_ROUTE).
- ``/{prefix}/routing/...``: the routing admin routes (EGYPAY_ROUTING_ADMIN_ROUTES), served by
  :mod:`egypay.routing_admin`.
"""

from __future__ import annotations

import re
from collections.abc import Callable, Iterable, Mapping, Sequence
from dataclasses import dataclass, field
from typing import TYPE_CHECKING, TypeAlias
from urllib.parse import quote_plus, unquote_to_bytes

from egypay.gateway.ctx import Ctx, background
from egypay.gateway.errors import EgypayError
from egypay.gateway.form import parse_form
from egypay.gateway.gateway import IncomingRequest
from egypay.gateway.json import encode_json
from egypay.gateway.status import is_paid, is_unsuccessful

if TYPE_CHECKING:
    from egypay.manager import Egypay
    from egypay.payments import Payments

__all__ = [
    "MAX_BODY",
    "HeaderValues",
    "HttpRequest",
    "HttpResponse",
    "RoutePath",
    "RoutingAdminServer",
    "enter",
    "incoming",
    "json_error",
    "page_url",
    "register_routing_admin",
    "resolve_return",
    "respond_json",
    "route_paths",
    "serve",
]

MAX_BODY = 1 << 20
"""The largest webhook or return body egypay reads."""

HeaderValues: TypeAlias = Mapping[str, "str | Sequence[str] | None"] | Iterable[tuple[str, str]]
"""Request headers: a mapping of name (any case) to a value or a list of values (the first is
used), or (name, value) pairs (the first pair of a name wins)."""


@dataclass
class HttpRequest:
    """An HTTP request to egypay's routes."""

    method: str
    url: str
    """The raw request target: the path, still percent-encoded as it came on the wire, with its
    query (``/egypay/webhooks/fake/acme%20co?x=1``). The routes unescape each path segment
    themselves, so pass the undecoded path (Django: ``request.get_full_path()``; ASGI:
    ``scope["raw_path"]`` plus the query string)."""
    headers: HeaderValues | None = None
    """Header values by name (any case)."""
    body: bytes | bytearray | memoryview | str | None = None
    """The raw body (text is encoded as UTF-8)."""


@dataclass
class HttpResponse:
    """An HTTP response from egypay's routes."""

    status: int
    headers: dict[str, str] = field(default_factory=dict)
    """Header values by lower-cased name."""
    body: str = ""

    def body_bytes(self) -> bytes:
        """The body as UTF-8 bytes."""
        return self.body.encode("utf-8")


@dataclass(frozen=True)
class RoutePath:
    """One route: its method (``*`` for any) and its path (``{tenant?}`` is optional)."""

    method: str
    path: str


RoutingAdminServer: TypeAlias = Callable[["Egypay", HttpRequest, list[str], Ctx], HttpResponse]
"""Serves the routing admin routes (/{prefix}/routing/...): args are the path segments after
``routing``."""

_routing_admin: RoutingAdminServer | None = None


def register_routing_admin(server: RoutingAdminServer | None) -> None:
    """Plug in the routing admin routes (internal: :mod:`egypay.routing_admin` does it)."""
    global _routing_admin
    _routing_admin = server


def respond_json(status: int, body: str) -> HttpResponse:
    """A JSON response."""
    return HttpResponse(status, {"content-type": "application/json", "cache-control": "no-store"}, body)


def json_error(status: int, message: str) -> HttpResponse:
    """A JSON error response: {"error": message}."""
    return respond_json(status, encode_json({"error": message}))


def _status_of(error: BaseException) -> int:
    return error.webhook_status() if isinstance(error, EgypayError) else 500


def _message_of(error: BaseException) -> str:
    return error.message if isinstance(error, EgypayError) else str(error)


_ESCAPES = re.compile(r"%[0-9A-Fa-f]{2}")


def _unescape_segment(s: str) -> str:
    """decodeURIComponent: the segment unescaped, or as it is when its escapes are malformed."""
    if "%" not in s:
        return s
    if s.count("%") != len(_ESCAPES.findall(s)):
        return s
    try:
        return unquote_to_bytes(s).decode("utf-8", errors="strict")
    except UnicodeDecodeError:
        return s


def _prefix(e: Egypay) -> str:
    return "/" + e.config().prefix.strip("/")


def route_paths(e: Egypay) -> list[RoutePath]:
    """The paths egypay's routes take, for frameworks that register each one (``{tenant?}``
    optional)."""
    prefix = _prefix(e)
    out = [
        RoutePath("*", prefix + "/webhooks/{driver}/{tenant?}"),
        RoutePath("*", prefix + "/callback/{tenant?}"),
        RoutePath("*", prefix + "/return/{driver}/{tenant?}"),
        RoutePath("GET", prefix + "/transactions/{reference}/{tenant?}"),
    ]
    if e.config().routing.admin_routes:
        out += [
            RoutePath("POST", prefix + "/routing/simulate/{tenant?}"),
            RoutePath("POST", prefix + "/routing/validate/{tenant?}"),
            RoutePath("GET", prefix + "/routing/rules/{tenant?}"),
            RoutePath("PUT", prefix + "/routing/rules/{id}/{tenant?}"),
        ]
    return out


def serve(e: Egypay, r: HttpRequest, ctx: Ctx = background) -> HttpResponse:
    """Serve egypay's routes (paths under /{prefix}/)."""
    prefix = _prefix(e) + "/"
    path, _ = _split_url(r.url)
    if not path.startswith(prefix):
        return json_error(404, "not found")
    rest = path[len(prefix) :]
    segments = [_unescape_segment(s) for s in rest.strip("/").split("/")]
    kind = segments[0]
    args = segments[1:]
    if kind == "routing":
        if _routing_admin is None:
            return json_error(404, "not found")
        return _routing_admin(e, r, args, ctx)
    need = 0 if kind == "callback" else 1
    if len(args) < need or len(args) > need + 1 or (need == 1 and args[0] == ""):
        return json_error(404, "not found")
    tenant = args[need] if len(args) == need + 1 else ""
    entered = enter(e, ctx, tenant)
    if isinstance(entered, HttpResponse):
        return entered
    tctx, payments = entered
    if kind in ("webhooks", "callback"):
        request = incoming(r)
        response = (
            payments.handle_any_webhook(request, tctx)
            if kind == "callback"
            else payments.handle_webhook(args[0], request, tctx)
        )
        return HttpResponse(
            response.status,
            {"content-type": response.content_type, "cache-control": "no-store"},
            response.body,
        )
    if kind == "return":
        method = r.method.upper()
        if method not in ("GET", "POST"):
            return json_error(405, "method not allowed")
        try:
            target = resolve_return(payments, args[0], incoming(r), tctx)
        except Exception as error:
            return json_error(_status_of(error), "return could not be handled")
        return HttpResponse(303, {"location": target, "cache-control": "no-store"}, "")
    if kind == "transactions":
        method = r.method.upper()
        if method not in ("GET", "HEAD"):
            return json_error(405, "method not allowed")
        if not e.config().status_route:
            return json_error(404, "not found")
        try:
            payment = payments.find(args[0], tctx)
        except Exception as error:
            e.log().error("egypay status lookup failed", {"error": _message_of(error)})
            return json_error(500, "status lookup failed")
        if payment is None:
            return json_error(404, "not found")
        from egypay.store import store as _store

        return respond_json(200, encode_json(_store.frontend(payment)))
    return json_error(404, "not found")


def enter(e: Egypay, ctx: Ctx, tenant: str) -> tuple[Ctx, Payments] | HttpResponse:
    """Resolve the URL's tenant segment (internal): none is the central application; a tenant
    needs tenancy and a known tenant (404 otherwise)."""
    from egypay import scope as _scope

    if tenant == "":
        return _scope.with_tenant(ctx, ""), e.payments().scope(_scope.SCOPE_CENTRAL)
    tenants = e.tenancy()
    if tenants is None:
        return json_error(404, "unknown tenant")
    try:
        found = tenants.tenant(ctx, tenant)
    except Exception as error:
        e.log().error("egypay could not enter the tenant", {"tenant": tenant, "error": _message_of(error)})
        return json_error(500, "tenant could not be entered")
    if found is None:
        return json_error(404, "unknown tenant")
    return _scope.with_tenant(ctx, tenant), e.payments().scope(_scope.tenant_scope(tenant))


def _split_url(url: str) -> tuple[str, str]:
    at = url.find("?")
    return (url, "") if at < 0 else (url[:at], url[at + 1 :])


def incoming(r: HttpRequest) -> IncomingRequest:
    """The provider-facing view of an HTTP request: method, lower-cased headers, the query in
    order and the raw body (at most MAX_BODY bytes)."""
    body = r.body
    raw = b"" if body is None else body.encode("utf-8") if isinstance(body, str) else bytes(body)
    request = IncomingRequest(r.method.upper(), raw[:MAX_BODY])
    headers = r.headers
    if isinstance(headers, Mapping):
        for name, value in headers.items():
            first = (
                value if isinstance(value, str) or value is None else (value[0] if len(value) > 0 else None)
            )
            if first is not None:
                request.headers[name.lower()] = first
    elif headers is not None:
        # (name, value) pairs, duplicates allowed (ASGI, Starlette): the first of a name wins.
        for name, value in headers:
            request.headers.setdefault(name.lower(), value)
    request.query = parse_form(_split_url(r.url)[1])
    return request


def page_url(base: str, reference: str, status: str) -> str:
    """A return page with the payment's reference (when known) and status."""
    parts: list[str] = []
    if reference != "":
        parts.append("reference=" + quote_plus(reference, safe=""))
    parts.append("status=" + quote_plus(status, safe=""))
    return base + ("&" if "?" in base else "?") + "&".join(parts)


def resolve_return(p: Payments, provider: str, request: IncomingRequest, ctx: Ctx = background) -> str:
    """Handle a customer coming back from the provider's page: verify the return, inquire the
    payment (the query is never trusted to settle it) and pick the success, failure or pending
    page."""
    from egypay.store import store as _store

    owner = p.owner(ctx)
    e = p.egypay()
    pages = e.config().returns
    driver = p.driver_for(owner, provider, ctx)
    try:
        outcome = driver.verify_return(request, ctx)
    except Exception as error:
        e.log().warn("egypay return failed verification", {"provider": provider, "error": _message_of(error)})
        return page_url(pages.pending_url, "", "unverified")
    payment = _store.find_for_provider(
        p.in_(ctx, owner), owner, provider, outcome.reference, outcome.provider_reference, None
    )
    if payment is None:
        return page_url(pages.pending_url, "", "unknown")
    status = payment.status
    try:
        result = p.sync_payment(ctx, payment)
        if result.payment is not None:
            status = result.payment.status
    except Exception as error:
        e.log().warn(
            "egypay return inquiry failed",
            {"provider": provider, "reference": payment.reference, "error": _message_of(error)},
        )
    page = pages.pending_url
    if is_paid(status) or status == "authorized":
        page = pages.success_url
    elif is_unsuccessful(status):
        page = pages.failure_url
    return page_url(page, payment.reference, status)
