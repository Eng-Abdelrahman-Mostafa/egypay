"""Reading ``settings.EGYPAY``.

The dict holds two kinds of keys:

- egypay's own variables, the ``EGYPAY_*`` names every egypay port reads, written with or without
  the ``EGYPAY_`` prefix (``"DEFAULT"`` or ``"EGYPAY_DEFAULT"``, ``"PAYMOB_API_KEY"``) and the
  ``APP_*`` ones (``APP_URL``, ``APP_KEY``, ``APP_PREVIOUS_KEYS``, ``APP_CIPHER``). Values may be
  strings, booleans, integers or lists (joined with commas). An environment variable of the same
  name wins over the value here.
- the Django integration's own keys (:data:`DJANGO_KEYS`): the database alias, the admin
  permission, tenancy and other hooks. They never reach egypay's configuration.
"""

from __future__ import annotations

from collections.abc import Callable, Mapping
from dataclasses import dataclass
from typing import Any

from django.conf import settings
from django.core.exceptions import ImproperlyConfigured
from django.utils.module_loading import import_string
from egypay.config import Env, chain_env, map_env, os_env

__all__ = [
    "DJANGO_KEYS",
    "DjangoOptions",
    "env_entries",
    "options",
    "raw_settings",
    "settings_env",
]

DJANGO_KEYS = frozenset(
    {
        "DATABASE",
        "ADMIN_PERMISSION",
        "TENANCY",
        "TENANT_OF",
        "CREDENTIALS",
        "SETTINGS_PROVIDER",
        "QUEUE",
        "EVENTS",
        "CONFIGURE",
        "LOGGER",
        "SIGNALS",
        "MYSQL_UTC",
    }
)
"""The keys of ``settings.EGYPAY`` read by the Django integration itself."""

_IMPORTABLE = ("TENANCY", "TENANT_OF", "CREDENTIALS", "QUEUE", "EVENTS", "CONFIGURE", "LOGGER")


def raw_settings() -> Mapping[str, Any]:
    """``settings.EGYPAY`` (an empty dict when unset)."""
    value = getattr(settings, "EGYPAY", None)
    if value is None:
        return {}
    if not isinstance(value, Mapping):
        raise ImproperlyConfigured("settings.EGYPAY must be a dict")
    for key in value:
        if not isinstance(key, str):
            raise ImproperlyConfigured(f"settings.EGYPAY: the key {key!r} is not a string")
    return value


def _variable(key: str) -> str:
    name = key.strip().upper()
    if name.startswith(("EGYPAY_", "APP_")):
        return name
    return "EGYPAY_" + name


def _text(key: str, value: Any) -> str:
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, int | str):
        return str(value)
    if isinstance(value, list | tuple):
        return ",".join(_text(key, item) for item in value)
    raise ImproperlyConfigured(
        f"settings.EGYPAY[{key!r}]: expected a string, boolean, integer or list, got {type(value).__name__}"
    )


def env_entries(raw: Mapping[str, Any] | None = None) -> dict[str, str]:
    """The egypay variables ``settings.EGYPAY`` sets, by variable name (``EGYPAY_DEFAULT``…)."""
    source = raw_settings() if raw is None else raw
    out: dict[str, str] = {}
    for key, value in source.items():
        if key.strip().upper() in DJANGO_KEYS or value is None:
            continue
        out[_variable(key)] = _text(key, value)
    return out


def settings_env(raw: Mapping[str, Any] | None = None, environ: Env = os_env) -> Env:
    """egypay's variables: the process environment first, then ``settings.EGYPAY``."""
    return chain_env(environ, map_env(env_entries(raw)))


@dataclass
class DjangoOptions:
    """The Django integration's own settings (see the README for each)."""

    database: str = "default"
    """The database alias egypay's tables live in."""
    admin_permission: str | Callable[..., Any] | None = None
    """Who may use the routing admin routes: a permission name, a callable
    ``(request, admin_request) -> actor | True | None``, or None (active staff users with the
    ``egypay_django.manage_routing`` permission)."""
    tenancy: Any = None
    """An egypay ``TenantResolver`` (enables tenants)."""
    tenant_of: Callable[[Any], str | None] | None = None
    """``(request) -> tenant id``: the tenant :func:`egypay_django.context` runs a request as."""
    credentials: Any = None
    """An egypay ``CredentialsResolver``."""
    settings_provider: Any = False
    """Read per-owner settings from the spatie ``settings`` table: True, a table name, or a
    settings provider."""
    queue: Any = None
    """An egypay ``JobDispatcher`` for queued webhook processing."""
    events: Any = None
    """An egypay ``EventDispatcher`` (or ``(event, ctx)`` callable) receiving every event before the
    signals are sent."""
    configure: Callable[[Any], Any] | None = None
    """``(egypay) -> None``, called once the manager is built."""
    logger: Any = True
    """True: the ``egypay`` Python logger; False: none; or an egypay ``Logger``."""
    signals: bool = True
    """Send egypay's events as Django signals."""
    mysql_utc: bool = True
    """Set the MySQL session time zone of egypay's connection to UTC."""


def _resolve(key: str, value: Any) -> Any:
    if isinstance(value, str) and key in _IMPORTABLE:
        try:
            return import_string(value)
        except ImportError as error:
            raise ImproperlyConfigured(
                f"settings.EGYPAY[{key!r}]: cannot import {value!r}: {error}"
            ) from error
    return value


def options(raw: Mapping[str, Any] | None = None) -> DjangoOptions:
    """The Django integration's settings from ``settings.EGYPAY``."""
    source = raw_settings() if raw is None else raw
    found: dict[str, Any] = {}
    for key, value in source.items():
        name = key.strip().upper()
        if name in DJANGO_KEYS:
            found[name] = _resolve(name, value)
    out = DjangoOptions()
    if "DATABASE" in found:
        alias = found["DATABASE"]
        if not isinstance(alias, str) or alias == "":
            raise ImproperlyConfigured("settings.EGYPAY['DATABASE'] must be a database alias")
        out.database = alias
    if "ADMIN_PERMISSION" in found:
        permission = found["ADMIN_PERMISSION"]
        if permission is not None and not isinstance(permission, str) and not callable(permission):
            raise ImproperlyConfigured(
                "settings.EGYPAY['ADMIN_PERMISSION'] must be a permission name or a callable"
            )
        out.admin_permission = permission
    for name in ("TENANCY", "CREDENTIALS", "QUEUE", "EVENTS"):
        if name in found:
            setattr(out, name.lower(), found[name])
    for name in ("TENANT_OF", "CONFIGURE"):
        if name in found:
            value = found[name]
            if value is not None and not callable(value):
                raise ImproperlyConfigured(f"settings.EGYPAY[{name!r}] must be a callable")
            setattr(out, name.lower(), value)
    if "SETTINGS_PROVIDER" in found:
        out.settings_provider = found["SETTINGS_PROVIDER"]
    if "LOGGER" in found:
        out.logger = found["LOGGER"]
    for name in ("SIGNALS", "MYSQL_UTC"):
        if name in found:
            value = found[name]
            if not isinstance(value, bool):
                raise ImproperlyConfigured(f"settings.EGYPAY[{name!r}] must be True or False")
            setattr(out, name.lower(), value)
    return out
