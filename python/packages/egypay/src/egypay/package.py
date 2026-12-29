"""Installing egypay in a Python application: the manager on a database, its migrations, a WSGI
handler for its routes and its console commands.

Framework adapters (Django, FastAPI) build on the same pieces: :class:`Package` builds the manager
from the EGYPAY_* environment, :meth:`Package.serve` answers one :class:`~egypay.routes.HttpRequest`
and :meth:`Package.command` runs a console command.
"""

from __future__ import annotations

from collections.abc import Callable, Iterable
from dataclasses import dataclass, fields
from typing import TYPE_CHECKING, Any
from urllib.parse import quote

from egypay import commands as _commands
from egypay import routes as _routes
from egypay.gateway.ctx import Ctx, background

if TYPE_CHECKING:
    from egypay.config import Config, Env
    from egypay.db.database import Database
    from egypay.events import EventDispatcher
    from egypay.manager import Egypay, Logger
    from egypay.scope import TenantResolver
    from egypay.webhook import JobDispatcher

__all__ = ["SPEC_VERSION", "Package", "PackageOptions", "WsgiApp"]

SPEC_VERSION = "1.0.1"
"""The version of the egypay specification this package implements."""

WsgiApp = Callable[[dict[str, Any], Callable[..., Any]], Iterable[bytes]]
"""A WSGI application: (environ, start_response) -> body chunks."""

_REASONS = {
    200: "OK",
    201: "Created",
    202: "Accepted",
    204: "No Content",
    303: "See Other",
    400: "Bad Request",
    401: "Unauthorized",
    403: "Forbidden",
    404: "Not Found",
    405: "Method Not Allowed",
    409: "Conflict",
    413: "Payload Too Large",
    422: "Unprocessable Entity",
    429: "Too Many Requests",
    500: "Internal Server Error",
    503: "Service Unavailable",
}


@dataclass
class PackageOptions:
    """How egypay is installed."""

    config: Config | None = None
    """The configuration (default: the EGYPAY_* variables of env)."""
    env: Env | None = None
    """Where the configuration is read from when config is not given (default: os.environ)."""
    database: Database | None = None
    """The application's database (egypay's tables live there)."""
    tenancy: TenantResolver | None = None
    """Enables tenants (see Egypay.set_tenancy)."""
    events: EventDispatcher | None = None
    """Where egypay's events go."""
    queue: JobDispatcher | None = None
    """How queued webhook processing is dispatched."""
    logger: Logger | None = None
    configure: Callable[[Egypay], None] | None = None
    """Adjusts the manager once it is built (extra drivers, a credentials resolver...)."""
    without_migrations: bool = False
    """Leave egypay's migrations out of migrate() (with a database per tenant, run
    tenant_migrations in every tenant database instead). Unless EGYPAY_STORAGE is set, it also
    selects storage ``scoped``."""


class Package:
    """An installed egypay: the manager, its migrations, routes and commands.

    ``Package(PackageOptions(...))`` or, the same, ``Package(database=..., tenancy=...)``.
    """

    def __init__(self, options: PackageOptions | None = None, **kwargs: Any) -> None:
        if options is None:
            known = {f.name for f in fields(PackageOptions)}
            unknown = sorted(set(kwargs) - known)
            if unknown:
                raise TypeError("unknown Package options: " + ", ".join(unknown))
            options = PackageOptions(**kwargs)
        elif kwargs:
            raise TypeError("pass either PackageOptions or keyword options, not both")
        from egypay import config as _config
        from egypay.manager import Egypay

        config = options.config
        if config is None:
            env = options.env if options.env is not None else _config.os_env
            config = _config.from_env(env)
            storage = env("EGYPAY_STORAGE")
            if options.without_migrations and (storage is None or storage == ""):
                config.storage = "scoped"
        e = Egypay(config)
        if options.database is not None:
            e.set_database(options.database)
        if options.events is not None:
            e.set_events(options.events)
        if options.queue is not None:
            e.set_queue(options.queue)
        if options.logger is not None:
            e.set_logger(options.logger)
        if options.tenancy is not None:
            e.set_tenancy(options.tenancy)
        if options.configure is not None:
            options.configure(e)
        self.egypay: Egypay = e
        self._database = options.database
        self._without_migrations = options.without_migrations

    def migrate(self) -> int:
        """Run egypay's migrations on the application's database (nothing with
        without_migrations); how many ran."""
        if self._without_migrations or self._database is None:
            return 0
        from egypay.migrations import all_migrations, migrate

        return migrate(self._database, all_migrations())

    def serve(self, request: _routes.HttpRequest, ctx: Ctx = background) -> _routes.HttpResponse:
        """Serve one request to egypay's routes (404 when EGYPAY_ROUTES=false)."""
        if not self.egypay.config().routes:
            return _routes.HttpResponse(404, {"content-type": "application/json"}, '{"error":"not found"}')
        return _routes.serve(self.egypay, request, self.egypay.bind(ctx))

    def prefix(self) -> str:
        """The path prefix of egypay's routes, with its slashes (``/egypay/``)."""
        return "/" + self.egypay.config().prefix.strip("/") + "/"

    def handler(self, next_app: WsgiApp | None = None) -> WsgiApp:
        """A WSGI application for egypay's routes; next_app (when given) takes paths outside
        /{prefix}/."""
        prefix = self.prefix()

        def app(environ: dict[str, Any], start_response: Callable[..., Any]) -> Iterable[bytes]:
            path = _wsgi_path(environ)
            if next_app is not None and not path.startswith(prefix):
                return next_app(environ, start_response)
            query = environ.get("QUERY_STRING", "")
            url = path + ("?" + query if query else "")
            try:
                response = self.serve(
                    _routes.HttpRequest(
                        method=str(environ.get("REQUEST_METHOD", "GET")),
                        url=url,
                        headers=_wsgi_headers(environ),
                        body=_wsgi_body(environ),
                    )
                )
            except Exception:
                response = _routes.HttpResponse(
                    500, {"content-type": "application/json"}, '{"error":"internal error"}'
                )
            body = response.body_bytes()
            headers = [*response.headers.items(), ("content-length", str(len(body)))]
            start_response(f"{response.status} {_REASONS.get(response.status, 'Unknown')}", headers)
            return [body]

        return app

    def command(self, line: str, ctx: Ctx = background) -> _commands.CommandResult:
        """Run one of egypay's console commands ("egypay:reconcile --older-than 1")."""
        return _commands.run_command(self.egypay, line, ctx)


def _wsgi_path(environ: dict[str, Any]) -> str:
    """The raw (percent-encoded) path: the server's undecoded request target when it gives one
    (RAW_URI, REQUEST_URI), else SCRIPT_NAME + PATH_INFO (already decoded, PEP 3333: latin-1
    characters for the bytes) encoded again, since egypay's routes unescape segments themselves."""
    for key in ("RAW_URI", "REQUEST_URI"):
        target = environ.get(key)
        if isinstance(target, str) and target.startswith("/"):
            return target.split("?", 1)[0]
    decoded = str(environ.get("SCRIPT_NAME", "")) + str(environ.get("PATH_INFO", ""))
    return quote(decoded.encode("latin-1", errors="replace"), safe="/!$&'()*+,;=:@~") or "/"


def _wsgi_headers(environ: dict[str, Any]) -> dict[str, str]:
    headers: dict[str, str] = {}
    for key, value in environ.items():
        if key.startswith("HTTP_"):
            headers[key[5:].replace("_", "-").lower()] = str(value)
    if environ.get("CONTENT_TYPE"):
        headers["content-type"] = str(environ["CONTENT_TYPE"])
    if environ.get("CONTENT_LENGTH"):
        headers["content-length"] = str(environ["CONTENT_LENGTH"])
    return headers


def _wsgi_body(environ: dict[str, Any]) -> bytes:
    stream = environ.get("wsgi.input")
    if stream is None:
        return b""
    try:
        length = int(environ.get("CONTENT_LENGTH") or 0)
    except ValueError:
        length = 0
    if length > 0:
        data: bytes = stream.read(min(length, _routes.MAX_BODY))
        return data
    if not environ.get("wsgi.input_terminated"):
        # PEP 3333: without a length (and no terminated input) there is no body to read.
        return b""
    # Chunked, the server ends the stream: read at most MAX_BODY.
    chunks: list[bytes] = []
    size = 0
    while size < _routes.MAX_BODY:
        chunk = stream.read(min(65536, _routes.MAX_BODY - size))
        if not chunk:
            break
        chunks.append(chunk)
        size += len(chunk)
    return b"".join(chunks)
