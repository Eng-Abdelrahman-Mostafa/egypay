"""The ``egypay_django`` application."""

from __future__ import annotations

from typing import Any

from django.apps import AppConfig


class EgypayConfig(AppConfig):
    """Registers the system checks and keeps egypay in step with ``settings.EGYPAY``."""

    name = "egypay_django"
    label = "egypay_django"
    verbose_name = "egypay"
    default_auto_field = "django.db.models.BigAutoField"

    def ready(self) -> None:
        from django.core.signals import setting_changed

        from egypay_django import checks  # noqa: F401  (registers the checks)

        setting_changed.connect(_setting_changed, dispatch_uid="egypay_django.setting_changed")


def _setting_changed(setting: str = "", **kwargs: Any) -> None:
    if setting in ("EGYPAY", "DATABASES", "ROOT_URLCONF", "FORCE_SCRIPT_NAME"):
        from egypay_django import runtime

        runtime.reset()
