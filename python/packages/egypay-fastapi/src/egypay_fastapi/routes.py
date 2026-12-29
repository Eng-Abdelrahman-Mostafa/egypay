"""The APIRouter of egypay's HTTP routes: webhooks, the single callback URL, returns, the status
lookup, the routing admin routes (behind the application's admin dependency) and a health route.

Each request is handed to egypay's framework-neutral router (:func:`egypay.routes.serve`) with
its raw, percent-encoded target and its exact body bytes, in FastAPI's threadpool: egypay's core
is synchronous and never runs on the event loop.
"""

from __future__ import annotations

from collections.abc import Awaitable, Callable, Sequence
from enum import Enum
from typing import TYPE_CHECKING, Any, TypeAlias
from urllib.parse import quote

from egypay.gateway.ctx import Ctx, background
from egypay.routes import MAX_BODY, HttpRequest, HttpResponse, json_error, respond_json, route_paths
from egypay.routing_state import with_admin_actor
from fastapi import APIRouter, Depends, Request, Response
from starlette.concurrency import run_in_threadpool

if TYPE_CHECKING:
    from egypay.manager import Egypay

__all__ = [
    "ANY_METHODS",
    "AdminDependency",
    "deny_admin",
    "egypay_router",
    "to_http_request",
    "to_response",
]

ANY_METHODS = ["GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS"]
"""The methods of the routes egypay answers whatever the method (webhooks, callback, return)."""

AdminDependency: TypeAlias = Callable[..., Any]
"""A FastAPI dependency admitting the routing admin routes: it returns the actor's name (a
non-empty ``str``), ``True`` (the actor ``admin``) or ``None``/``False`` (403), or raises an
``HTTPException`` itself (401 with a challenge, for instance). It may declare its own parameters
and sub-dependencies (``Request``, ``Security(...)``, headers…)."""


def deny_admin() -> None:
    """The default admin dependency: admits nobody (every routing admin request answers 403)."""
    return None


def _actor_of(verdict: object) -> str | None:
    if verdict is True:
        return "admin"
    if isinstance(verdict, str) and verdict != "":
        return verdict
    return None


async def _read_body(request: Request) -> bytes:
    """The raw body, at most MAX_BODY bytes: like every egypay port, egypay reads no more (a
    larger body is cut there, and its signature fails)."""
    chunks: list[bytes] = []
    size = 0
    async for chunk in request.stream():
        if size + len(chunk) >= MAX_BODY:
            chunks.append(chunk[: MAX_BODY - size])
            break
        chunks.append(chunk)
        size += len(chunk)
    return b"".join(chunks)


_SAFE = "/!$&'()*+,;=:@~"


def _raw_path(request: Request, local: str) -> str:
    """The request's path still percent-encoded as it came on the wire, from the router's own
    paths on: without the root path of a mounted application (or a proxy's), nor the prefix of
    include_router (``local`` is the route's path in the router)."""
    scope = request.scope
    decoded = str(scope.get("path", "/"))
    raw = scope.get("raw_path")
    if isinstance(raw, bytes | bytearray) and raw != b"":
        # The query is not part of raw_path (ASGI), but some servers and older test clients put
        # it there; it is taken from query_string.
        path = bytes(raw).decode("latin-1").split("?", 1)[0]
    else:
        path = quote(decoded.encode("utf-8"), safe=_SAFE)
    root = str(scope.get("root_path", "")).rstrip("/")
    if root != "":
        if decoded.startswith(root + "/"):
            decoded = decoded[len(root) :]
        encoded_root = quote(root, safe=_SAFE)
        if path.startswith(encoded_root + "/"):
            path = path[len(encoded_root) :]
    if local != "":
        # Every segment of the route's path matched one segment of the decoded path: those before
        # them belong to an include_router prefix. Drop as many raw segments.
        outer = len(decoded.split("/")) - len(local.split("/"))
        if outer > 0:
            path = "/" + "/".join(path.split("/")[1 + outer :])
    return path


def to_http_request(request: Request, body: bytes, local: str = "") -> HttpRequest:
    """egypay's view of a FastAPI request: the method, the raw target (ASGI ``raw_path`` plus the
    query string), every header and the body bytes. ``local`` is the route's path in the router
    (to strip an include_router prefix)."""
    url = _raw_path(request, local)
    query = request.scope.get("query_string", b"")
    if isinstance(query, bytes | bytearray) and query != b"":
        url += "?" + bytes(query).decode("latin-1")
    return HttpRequest(method=request.method, url=url, headers=list(request.headers.items()), body=body)


def to_response(response: HttpResponse) -> Response:
    """A FastAPI response from egypay's (status, headers and body as they are)."""
    return Response(content=response.body_bytes(), status_code=response.status, headers=response.headers)


_DOCUMENTED = {"webhooks": {"POST"}, "callback": {"POST"}, "return": {"GET", "POST"}}
"""The methods OpenAPI shows for the routes that take any method (the others are served too)."""


def _fastapi_paths(path: str) -> list[str]:
    """A route path of egypay's (``{tenant?}`` optional) as FastAPI paths."""
    if path.endswith("/{tenant?}"):
        base = path[: -len("/{tenant?}")]
        return [base, base + "/{tenant}"]
    return [path]


def egypay_router(
    egypay: Egypay,
    *,
    admin_dependency: AdminDependency | None = None,
    health: bool = True,
    tags: Sequence[str | Enum] | None = ("egypay",),
    include_in_schema: bool = True,
    context: Callable[[Request], Ctx | Awaitable[Ctx]] | None = None,
) -> APIRouter:
    """An APIRouter serving egypay's routes under ``/{EGYPAY_PREFIX}`` (``/egypay``):

    - any method ``/egypay/webhooks/{driver}[/{tenant}]``: a provider's webhook, verified over the
      exact body bytes before anything is looked up (a forged one answers 401);
    - any method ``/egypay/callback[/{tenant}]``: the single webhook URL;
    - GET/POST ``/egypay/return/{driver}[/{tenant}]``: the customer's return (303 to the
      success, failure or pending page);
    - GET/HEAD ``/egypay/transactions/{reference}[/{tenant}]``: the status lookup
      (EGYPAY_STATUS_ROUTE);
    - ``/egypay/routing/...``: the routing admin routes (EGYPAY_ROUTING_ADMIN_ROUTES), each behind
      ``admin_dependency`` (default :func:`deny_admin`: every request answers 403);
    - GET ``/egypay/health``: the database and the outbox worker (200, or 503).

    The routes are those the configuration enables when the router is built: with
    ``EGYPAY_ROUTES=false`` only the health route is mounted, and the routing admin routes only
    with ``EGYPAY_ROUTING_ADMIN_ROUTES=true``. ``context`` gives the egypay context a request
    runs with (default: ``background``). Include it without a prefix
    (``app.include_router(egypay_router(egypay))``): the URLs egypay gives providers are
    ``APP_URL`` + ``/{prefix}/…``.
    """
    config = egypay.config()
    prefix = "/" + config.prefix.strip("/")
    router = APIRouter(tags=list(tags) if tags is not None else None)
    admit = admin_dependency if admin_dependency is not None else deny_admin

    async def request_context(request: Request) -> Ctx:
        if context is None:
            return background
        made = context(request)
        if isinstance(made, Ctx):
            return made
        return await made

    async def forward(request: Request, local: str, ctx: Ctx) -> Response:
        http_request = to_http_request(request, b"", local)
        if "%2f" in http_request.url.split("?", 1)[0].lower():
            # FastAPI matched the decoded path, where an encoded slash splits a segment in two;
            # egypay reads the raw one. Rather than act on a different driver, tenant or rule id
            # than the route (and the admin dependency) saw, such a path is not routable.
            return to_response(json_error(404, "not found"))
        http_request.body = await _read_body(request)
        try:
            response = await run_in_threadpool(egypay.serve, http_request, ctx)
        except Exception as error:
            egypay.log().error("egypay route failed", {"error": str(error)})
            response = json_error(500, "internal error")
        return to_response(response)

    if health:

        @router.get(prefix + "/health", include_in_schema=include_in_schema, name="egypay.health")
        async def egypay_health(request: Request) -> Response:
            database = await run_in_threadpool(_database_state, egypay)
            worker = getattr(request.app.state, "egypay_worker", None)
            running = getattr(worker, "is_running", None)
            worker_state = "off" if worker is None else ("running" if running else "stopped")
            healthy = database != "unavailable" and worker_state != "stopped"
            return to_response(
                respond_json(
                    200 if healthy else 503,
                    _json(
                        {
                            "status": "ok" if healthy else "unavailable",
                            "database": database,
                            "worker": worker_state,
                        }
                    ),
                )
            )

    if not config.routes:
        return router

    for route in route_paths(egypay):
        local_kind = route.path[len(prefix) + 1 :].split("/", 1)[0]
        is_admin = local_kind == "routing"
        if route.method != "*":
            methods = ["GET", "HEAD"] if route.method == "GET" else [route.method]
        else:
            methods = ANY_METHODS
        documented = _DOCUMENTED.get(local_kind, {route.method})
        for path in _fastapi_paths(route.path):
            name = "egypay." + path[len(prefix) + 1 :].replace("/", ".").replace("{", "").replace("}", "")
            endpoint = (
                _admin_endpoint(path, admit, request_context, forward)
                if is_admin
                else _endpoint(path, request_context, forward)
            )
            # One route per method: each gets its own OpenAPI operation id.
            for method in methods:
                router.add_api_route(
                    path,
                    endpoint,
                    methods=[method],
                    name=name,
                    include_in_schema=include_in_schema and method in documented,
                )
    return router


_Forward: TypeAlias = Callable[[Request, str, Ctx], Awaitable[Response]]
_Context: TypeAlias = Callable[[Request], Awaitable[Ctx]]


def _endpoint(local: str, request_context: _Context, forward: _Forward) -> Callable[..., Awaitable[Response]]:
    async def endpoint(request: Request) -> Response:
        return await forward(request, local, await request_context(request))

    return endpoint


def _admin_endpoint(
    local: str, admit: AdminDependency, request_context: _Context, forward: _Forward
) -> Callable[..., Awaitable[Response]]:
    async def endpoint(request: Request, verdict: Any = Depends(admit)) -> Response:  # noqa: B008
        actor = _actor_of(verdict)
        if actor is None:
            return to_response(respond_json(403, '{"error":"forbidden"}'))
        return await forward(request, local, with_admin_actor(await request_context(request), actor))

    return endpoint


def _database_state(egypay: Egypay) -> str:
    database = egypay.database()
    if database is None:
        return "none"
    try:
        database.scalar("select 1")
    except Exception as error:
        egypay.log().error("egypay health check: the database is unavailable", {"error": str(error)})
        return "unavailable"
    return "ok"


def _json(value: dict[str, str]) -> str:
    from egypay.gateway.json import encode_json

    return encode_json(value)
