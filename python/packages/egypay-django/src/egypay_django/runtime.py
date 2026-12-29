"""The installed egypay: built once from the settings, on first use, and rebuilt when
``settings.EGYPAY`` changes (``override_settings`` in tests)."""

from __future__ import annotations

import threading
from collections.abc import Callable
from typing import Any, TypeVar

from django.core.exceptions import ImproperlyConfigured
from django.db import transaction
from django.urls import NoReverseMatch, get_script_prefix, reverse
from egypay import routing_admin as _routing_admin  # registers the routing routes and commands
from egypay.config import from_env
from egypay.db.database import Database
from egypay.gateway.ctx import Ctx, background
from egypay.manager import Egypay
from egypay.package import Package
from egypay.routing_state import admin_actor
from egypay.scope import with_tenant
from egypay.settings.crypt import crypt_from_env
from egypay.settings_provider import new_database_settings

from egypay_django import conf
from egypay_django.database import django_database
from egypay_django.log import PythonLogger
from egypay_django.signals import DjangoEventDispatcher

__all__ = [
    "atomic",
    "context",
    "egypay",
    "mount_prefix",
    "package",
    "payments",
    "reset",
    "within_transaction",
]

T = TypeVar("T")

_ = _routing_admin
_lock = threading.Lock()
_package: Package | None = None


def mount_prefix() -> str | None:
    """Where ``egypay_django.urls`` is included (``payments`` for ``path("payments/", …)``),
    without slashes; None when the URLconf does not include it."""
    try:
        url = reverse("egypay:callback")
    except NoReverseMatch:
        return None
    script = get_script_prefix()
    if url.startswith(script):
        url = url[len(script) :]
    url = url.strip("/")
    if not url.endswith("callback"):
        return None
    return url[: -len("callback")].strip("/")


def _settings_provider(value: Any, database: Database) -> Any:
    if value is None or value is False:
        return None
    if value is True:
        return new_database_settings().connection(database)
    if isinstance(value, str):
        try:
            return new_database_settings().table(value).connection(database)
        except ValueError as error:
            raise ImproperlyConfigured(f"settings.EGYPAY['SETTINGS_PROVIDER']: {error}") from error
    if hasattr(value, "load"):
        return value
    raise ImproperlyConfigured(
        "settings.EGYPAY['SETTINGS_PROVIDER'] must be True, a table name or a settings provider"
    )


def _logger(value: Any) -> Any:
    if value is True:
        return PythonLogger()
    if value is False or value is None:
        return None
    return value


def build() -> Package:
    """A new Package from the current settings (use :func:`package` for the shared one)."""
    raw = conf.raw_settings()
    options = conf.options(raw)
    env = conf.settings_env(raw)
    config = from_env(env)
    if env("EGYPAY_PREFIX") is None:
        mounted = mount_prefix()
        if mounted:
            config.prefix = mounted
    events = None
    if options.signals or options.events is not None:
        events = DjangoEventDispatcher(options.signals, options.events)
    database = django_database(options.database, mysql_utc=options.mysql_utc)
    built = Package(
        config=config,
        database=database,
        tenancy=options.tenancy,
        events=events,
        queue=options.queue,
        logger=_logger(options.logger),
    )
    e = built.egypay
    if env("APP_KEY") is not None:
        e.set_encrypter(crypt_from_env(env))
    if options.credentials is not None:
        e.resolve_credentials_with(options.credentials)
    provider = _settings_provider(options.settings_provider, database)
    if provider is not None:
        e.set_settings_providers(provider)
    # The routing admin routes admit only the actor the Django view authorized.
    e.set_routing_admin_gate(lambda _request, ctx: admin_actor(ctx))
    if options.configure is not None:
        options.configure(e)
    return built


def package() -> Package:
    """The installed egypay (built on first use)."""
    global _package
    current = _package
    if current is not None:
        return current
    with _lock:
        if _package is None:
            _package = build()
        return _package


def reset() -> None:
    """Forget the installed egypay; the next use builds it again from the settings."""
    global _package
    with _lock:
        _package = None


def egypay() -> Egypay:
    """The egypay manager."""
    return package().egypay


def payments() -> Any:
    """The payment service (``egypay.payments.Payments``) of the current owner."""
    return egypay().payments()


def context(request: Any = None, tenant: str | None = None, ctx: Ctx = background) -> Ctx:
    """The context egypay's calls take: bound to egypay's database and running as tenant (or the
    tenant ``TENANT_OF`` names for request; the central application without either)."""
    e = egypay()
    out = e.bind(ctx)
    if tenant is None and request is not None:
        tenant_of = conf.options().tenant_of
        if tenant_of is not None:
            tenant = tenant_of(request)
    if tenant:
        out = with_tenant(out, tenant)
    return out


def within_transaction(fn: Callable[[], T]) -> T:
    """Run fn as part of the Django transaction open on egypay's database alias: egypay's writes
    commit or roll back with it, its after-commit work waits for ``transaction.on_commit``, and
    provider calls (checkout, refund, inquire…) made inside fn are refused."""
    database = egypay().database()
    if database is None:
        raise ImproperlyConfigured("egypay has no database")
    return database.within_transaction(fn)


def atomic(fn: Callable[[], T]) -> T:
    """``transaction.atomic()`` on egypay's database alias around :func:`within_transaction`."""
    with transaction.atomic(using=conf.options().database):
        return within_transaction(fn)
