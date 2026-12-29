"""System checks (``manage.py check``) for egypay's configuration. None opens a database
connection.

- ``egypay_django.E001``: ``settings.EGYPAY`` is invalid (not a dict, a bad value or import).
- ``egypay_django.E002``: the database alias is not in ``DATABASES``.
- ``egypay_django.E003``: the database vendor is not SQLite, MySQL/MariaDB or PostgreSQL.
- ``egypay_django.E004``: the default gateway (``EGYPAY_DEFAULT``) is unknown.
- ``egypay_django.E005``: a gateway in ``EGYPAY_ROUTE`` or ``EGYPAY_CALLBACK_GATEWAYS`` is unknown.
- ``egypay_django.E006``: the routing rules (``EGYPAY_ROUTING_RULES``…) can't be read.
- ``egypay_django.W001``: a gateway in use lacks required credentials.
- ``egypay_django.W002``: the URLconf mounts egypay elsewhere than ``EGYPAY_PREFIX``.
- ``egypay_django.W003`` (``--deploy``): ``APP_URL`` is not set, so providers get localhost URLs.
- ``egypay_django.W004`` (``--deploy``): the mode is sandbox.
"""

from __future__ import annotations

from typing import Any

from django.conf import settings
from django.core.checks import CheckMessage, Error, Tags, Warning, register
from egypay.config import Config, config_driver, from_env
from egypay.drivers import lookup_driver
from egypay.gateway.config import missing_keys

from egypay_django import conf
from egypay_django.database import VENDORS

__all__ = ["check_deploy", "check_egypay"]

_ID = "egypay_django."


def _config() -> tuple[Config | None, conf.DjangoOptions | None, list[CheckMessage]]:
    try:
        raw = conf.raw_settings()
        options = conf.options(raw)
        env = conf.settings_env(raw)
        config = from_env(env)
    except Exception as error:
        return None, None, [Error(str(error), hint="Fix settings.EGYPAY.", id=_ID + "E001")]
    if env("EGYPAY_PREFIX") is None:
        from egypay_django.runtime import mount_prefix

        try:
            mounted = mount_prefix()
        except Exception:
            mounted = None
        if mounted:
            config.prefix = mounted
    return config, options, []


def _known(config: Config, name: str) -> bool:
    if name in config.drivers:
        return True
    return lookup_driver(name) is not None


def _in_use(config: Config) -> list[str]:
    names: list[str] = []

    def add(name: str) -> None:
        if name and name not in names:
            names.append(name)

    add(config.default)
    for name in config.routing.route:
        add(name)
    for name in config.callback_gateways:
        add(name)
    for name, driver in sorted(config.drivers.items()):
        if driver.credentials:
            add(name)
    return names


@register("egypay")
def check_egypay(app_configs: Any = None, **kwargs: Any) -> list[CheckMessage]:
    """egypay's configuration problems."""
    config, options, errors = _config()
    if config is None or options is None:
        return errors
    out: list[CheckMessage] = []
    databases = getattr(settings, "DATABASES", {}) or {}
    alias = options.database
    if alias not in databases:
        out.append(
            Error(
                f"egypay's database alias {alias!r} is not in DATABASES.",
                hint="Set settings.EGYPAY['DATABASE'] to one of: " + ", ".join(sorted(databases)),
                id=_ID + "E002",
            )
        )
    else:
        from django.db import connections

        try:
            vendor = connections[alias].vendor
        except Exception as error:
            vendor = f"unknown ({error})"
        if vendor not in VENDORS:
            out.append(
                Error(
                    f"egypay does not support the {vendor!r} database of alias {alias!r}.",
                    hint="Use SQLite, MySQL/MariaDB or PostgreSQL for egypay's alias.",
                    id=_ID + "E003",
                )
            )
    if not _known(config, config.default):
        out.append(
            Error(
                f"The default gateway {config.default!r} (EGYPAY_DEFAULT) is unknown.",
                hint="Use a built-in driver or list it in EGYPAY_DRIVERS with its EGYPAY_<NAME>_DRIVER.",
                id=_ID + "E004",
            )
        )
    for setting, names in (
        ("EGYPAY_ROUTE", config.routing.route),
        ("EGYPAY_CALLBACK_GATEWAYS", config.callback_gateways),
    ):
        for name in names:
            if not _known(config, name):
                out.append(Error(f"The gateway {name!r} in {setting} is unknown.", id=_ID + "E005"))
    if config.routing.rules_error:
        out.append(
            Error(
                "egypay's routing rules can't be read: " + config.routing.rules_error,
                hint="Routed checkouts fail until the rules are fixed.",
                id=_ID + "E006",
            )
        )
    for name in _in_use(config):
        if not _known(config, name):
            continue
        driver_config = config_driver(config, name)
        gateway = lookup_driver(driver_config.driver)
        if gateway is None:
            continue
        missing = missing_keys(gateway.config_keys(), driver_config)
        if missing:
            prefix = "EGYPAY_" + name.upper() + "_"
            out.append(
                Warning(
                    f"The gateway {name!r} lacks its required settings: "
                    + ", ".join(prefix + key.upper() for key in missing)
                    + ".",
                    hint="Set them in settings.EGYPAY or the environment.",
                    id=_ID + "W001",
                )
            )
    from egypay_django.runtime import mount_prefix

    try:
        mounted = mount_prefix()
    except Exception:
        mounted = None
    if mounted is not None and mounted != config.prefix.strip("/"):
        out.append(
            Warning(
                f"egypay_django.urls is mounted at {'/' + mounted!r} but EGYPAY_PREFIX is {config.prefix!r}: "
                "the webhook and return URLs sent to providers use EGYPAY_PREFIX.",
                hint="Mount the URLs at the prefix, or leave EGYPAY_PREFIX unset to use the mount.",
                id=_ID + "W002",
            )
        )
    return out


@register("egypay", Tags.security, deploy=True)
def check_deploy(app_configs: Any = None, **kwargs: Any) -> list[CheckMessage]:
    """Production settings (``manage.py check --deploy``)."""
    config, _options, errors = _config()
    if config is None:
        return errors
    out: list[CheckMessage] = []
    if config.app_url in ("", "http://localhost"):
        out.append(
            Warning(
                "APP_URL is not set: the webhook and return URLs sent to providers point at localhost.",
                hint="Set settings.EGYPAY['APP_URL'] (or APP_URL) to the public base URL.",
                id=_ID + "W003",
            )
        )
    if config.mode != "live":
        out.append(
            Warning(
                "egypay runs in sandbox mode.",
                hint="Set EGYPAY_MODE=live (or a gateway's EGYPAY_<NAME>_MODE) in production.",
                id=_ID + "W004",
            )
        )
    return out
