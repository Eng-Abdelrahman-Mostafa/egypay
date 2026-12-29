"""egypay's routes as Django views.

Each view hands the request to egypay's own router (``egypay.routes``), so behaviour and responses
are those of every egypay port:

- the provider-facing views (webhook, callback, return, status) are CSRF-exempt, never wrapped in
  ``ATOMIC_REQUESTS`` and read the raw ``request.body``: signatures are checked over the exact bytes
  the provider sent, before any payment is looked up;
- the routing admin view answers 404 while ``EGYPAY_ROUTING_ADMIN_ROUTES`` is off and 403 unless
  the request is admitted (``settings.EGYPAY["ADMIN_PERMISSION"]``); it keeps Django's CSRF
  protection, since it is used with a session.
"""

from __future__ import annotations

from collections.abc import Callable
from typing import Any, TypeVar
from urllib.parse import quote

from django.conf import settings
from django.core.exceptions import RequestDataTooBig
from django.db import transaction
from django.http import HttpRequest, HttpResponse
from django.views.decorators.csrf import csrf_exempt
from egypay.gateway.ctx import background
from egypay.routes import HttpRequest as EgypayRequest
from egypay.routes import HttpResponse as EgypayResponse
from egypay.routing_state import AdminRequest, with_admin_actor

from egypay_django import conf, runtime

__all__ = [
    "DEFAULT_ADMIN_PERMISSION",
    "admin_actor_for",
    "callback",
    "return_view",
    "routing_admin",
    "status",
    "webhook",
]

DEFAULT_ADMIN_PERMISSION = "egypay_django.manage_routing"
"""The permission the routing admin routes need by default (with an active staff user)."""

V = TypeVar("V", bound=Callable[..., HttpResponse])


def _non_atomic(view: V) -> V:
    """Keep the view out of ``ATOMIC_REQUESTS`` on every database: egypay commits its own steps."""
    for alias in getattr(settings, "DATABASES", {}) or {"default": {}}:
        transaction.non_atomic_requests(using=alias)(view)
    return view


def _segments(*parts: str | None) -> str:
    return "/".join(quote(part, safe="") for part in parts if part is not None)


def _django_response(response: EgypayResponse) -> HttpResponse:
    headers = dict(response.headers)
    content_type = headers.pop("content-type", None)
    out = HttpResponse(response.body_bytes(), status=response.status, content_type=content_type)
    for name, value in headers.items():
        out[name] = value
    return out


def _json(status: int, body: str) -> HttpResponse:
    out = HttpResponse(body.encode("utf-8"), status=status, content_type="application/json")
    out["Cache-Control"] = "no-store"
    return out


def serve(request: HttpRequest, path: str, admin_actor: str | None = None) -> HttpResponse:
    """Serve ``/{prefix}/{path}`` (path percent-encoded, without the prefix) with egypay's router."""
    installed = runtime.package()
    url = installed.prefix() + path
    query = request.META.get("QUERY_STRING", "")
    if query:
        url += "?" + query
    try:
        body = request.body
    except RequestDataTooBig:
        return _json(413, '{"error":"request body too large"}')
    ctx = background if admin_actor is None else with_admin_actor(background, admin_actor)
    response = installed.serve(
        EgypayRequest(
            method=request.method or "GET",
            url=url,
            headers=dict(request.headers.items()),
            body=body,
        ),
        ctx,
    )
    return _django_response(response)


@csrf_exempt
@_non_atomic
def webhook(request: HttpRequest, driver: str, tenant: str | None = None) -> HttpResponse:
    """A provider's webhook: ``webhooks/<driver>[/<tenant>]``."""
    return serve(request, "webhooks/" + _segments(driver, tenant))


@csrf_exempt
@_non_atomic
def callback(request: HttpRequest, tenant: str | None = None) -> HttpResponse:
    """The single callback URL: ``callback[/<tenant>]``."""
    return serve(request, "callback" + ("/" + _segments(tenant) if tenant is not None else ""))


@csrf_exempt
@_non_atomic
def return_view(request: HttpRequest, driver: str, tenant: str | None = None) -> HttpResponse:
    """The customer coming back from the provider: ``return/<driver>[/<tenant>]`` (303)."""
    return serve(request, "return/" + _segments(driver, tenant))


@csrf_exempt
@_non_atomic
def status(request: HttpRequest, reference: str, tenant: str | None = None) -> HttpResponse:
    """The status lookup: ``transactions/<reference>[/<tenant>]`` (``EGYPAY_STATUS_ROUTE``)."""
    return serve(request, "transactions/" + _segments(reference, tenant))


def _admin_request(request: HttpRequest, segments: list[str]) -> AdminRequest:
    method = (request.method or "GET").upper()
    action = segments[0] if segments else ""
    args = segments[1:]
    if action == "rules":
        if method == "PUT":
            action = "rules.put"
            args = args[1:]
        else:
            action = "rules.list"
    tenant = args[0] if args else ""
    headers = {name.lower(): value for name, value in request.headers.items()}
    return AdminRequest(method=method, action=action, tenant=tenant, headers=headers)


def _username(request: HttpRequest) -> str:
    user = getattr(request, "user", None)
    name = user.get_username() if user is not None and hasattr(user, "get_username") else ""
    return name or "admin"


def admin_actor_for(request: HttpRequest, admin: AdminRequest) -> str | None:
    """The actor ``ADMIN_PERMISSION`` admits for request (None: refused).

    - unset: an authenticated, active staff user with ``egypay_django.manage_routing``;
    - a permission name: an authenticated user with that permission;
    - a callable ``(request, admin_request)``: its verdict (an actor name, True, or a falsy
      value to refuse).
    """
    permission = conf.options().admin_permission
    if callable(permission):
        verdict: Any = permission(request, admin)
        if verdict is True:
            return _username(request)
        if isinstance(verdict, str) and verdict != "":
            return verdict
        return None
    user = getattr(request, "user", None)
    if user is None or not getattr(user, "is_authenticated", False) or not getattr(user, "is_active", False):
        return None
    if permission is None:
        if not getattr(user, "is_staff", False) or not user.has_perm(DEFAULT_ADMIN_PERMISSION):
            return None
    elif not user.has_perm(permission):
        return None
    return _username(request)


@_non_atomic
def routing_admin(request: HttpRequest, rest: str = "") -> HttpResponse:
    """The routing admin routes: ``routing/simulate``, ``routing/validate``, ``routing/rules``
    and ``routing/rules/<id>`` (each with an optional ``/<tenant>``)."""
    config = runtime.egypay().config()
    if not config.routes or not config.routing.admin_routes:
        return _json(404, '{"error":"not found"}')
    segments = [s for s in rest.strip("/").split("/")] if rest.strip("/") else []
    actor = admin_actor_for(request, _admin_request(request, segments))
    if actor is None:
        return _json(403, '{"error":"forbidden"}')
    return serve(request, "routing/" + _segments(*segments), admin_actor=actor)

