"""The ``egypay_django`` application."""

from __future__ import annotations

from typing import Any

from django.apps import AppConfig


class EgypayConfig(AppConfig):
    """Registers the system checks, keeps egypay in step with ``settings.EGYPAY`` and sets the
    MySQL session time zone of egypay's connection to UTC (``MYSQL_UTC``)."""

    name = "egypay_django"
    label = "egypay_django"
    verbose_name = "egypay"
    default_auto_field = "django.db.models.BigAutoField"

    def ready(self) -> None:
        from django.core.signals import setting_changed
        from django.db.backends.signals import connection_created

        from egypay_django import checks  # noqa: F401  (registers the checks)

        setting_changed.connect(_setting_changed, dispatch_uid="egypay_django.setting_changed")
        connection_created.connect(_connection_created, dispatch_uid="egypay_django.connection_created")


def _setting_changed(setting: str = "", **kwargs: Any) -> None:
    if setting in ("EGYPAY", "DATABASES", "ROOT_URLCONF", "FORCE_SCRIPT_NAME"):
        from egypay_django import runtime

        runtime.reset()


def _connection_created(sender: Any = None, connection: Any = None, **kwargs: Any) -> None:
    """egypay stores UTC timestamps; on MySQL its session must use UTC like every other port's."""
    if connection is None or connection.vendor != "mysql":
        return
    from egypay_django import conf

    try:
        options = conf.options()
    except Exception:
        return  # the system checks report it
    if not options.mysql_utc or connection.alias != options.database:
        return
    with connection.cursor() as cursor:
        cursor.execute("SET time_zone = '+00:00'")
