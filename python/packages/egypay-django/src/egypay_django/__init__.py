"""Django integration for egypay: an installable app configured from ``settings.EGYPAY``, egypay
on Django's own database connection and transactions, migrations creating egypay's shared tables,
the webhook, callback, return, status and routing admin views, signals, management commands and
system checks.

The functions here reach the installed egypay (built on first use from the settings)::

    import egypay_django
    from egypay import new_checkout_request

    started = egypay_django.payments().checkout(
        "", new_checkout_request(minor=15000, currency="EGP"), egypay_django.context(request)
    )
"""

from __future__ import annotations

from typing import TYPE_CHECKING, Any

__version__ = "0.1.0"

__all__ = [
    "__version__",
    "atomic",
    "context",
    "egypay",
    "package",
    "payments",
    "reset",
    "settings_provider",
    "within_transaction",
]

if TYPE_CHECKING:
    from collections.abc import Callable
    from typing import TypeVar

    from egypay.gateway.ctx import Ctx
    from egypay.manager import Egypay
    from egypay.package import Package
    from egypay.payments import Payments
    from egypay.settings_provider import DatabaseSettings

    T = TypeVar("T")


def package() -> Package:
    """The installed egypay (``egypay.Package``): routes, commands, migrations."""
    from egypay_django import runtime

    return runtime.package()


def egypay() -> Egypay:
    """The egypay manager."""
    from egypay_django import runtime

    return runtime.egypay()


def payments() -> Payments:
    """The payment service: ``payments().checkout(...)``, ``refund``, ``find``…"""
    from egypay_django import runtime

    result: Payments = runtime.payments()
    return result


def context(request: Any = None, tenant: str | None = None) -> Ctx:
    """The context egypay's calls take: on egypay's database, as the request's tenant
    (``TENANT_OF``) or tenant."""
    from egypay_django import runtime

    return runtime.context(request, tenant)


def within_transaction(fn: Callable[[], T]) -> T:
    """Run fn inside the open ``transaction.atomic()`` block: egypay's writes join it, provider
    calls are refused and egypay's after-commit work waits for the commit."""
    from egypay_django import runtime

    return runtime.within_transaction(fn)


def atomic(fn: Callable[[], T]) -> T:
    """``transaction.atomic()`` on egypay's alias with :func:`within_transaction` inside."""
    from egypay_django import runtime

    return runtime.atomic(fn)


def reset() -> None:
    """Forget the installed egypay (rebuilt from the settings on next use)."""
    from egypay_django import runtime

    runtime.reset()


def settings_provider(table: str = "settings") -> DatabaseSettings:
    """A reader of the spatie ``settings`` table on egypay's Django connection (for
    ``egypay.new_settings_credentials`` or ``Egypay.set_settings_providers``)."""
    from egypay.settings_provider import new_database_settings

    from egypay_django import conf
    from egypay_django.database import django_database

    return new_database_settings().table(table).connection(django_database(conf.options().database))
