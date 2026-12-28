"""The built-in drivers and the driver registry."""

from __future__ import annotations

import importlib
from collections.abc import Callable
from typing import TYPE_CHECKING

if TYPE_CHECKING:
    from egypay.gateway import ConfigKeys, Gateway

DRIVER_NAMES: list[str] = [
    "paymob",
    "paymob_legacy",
    "fawry",
    "kashier",
    "geidea",
    "paysky",
    "opay",
    "fawaterak",
    "paytabs",
    "xpay",
    "myfatoorah",
    "stripe",
    "paypal",
    "fake",
]
"""The built-in drivers, in the order they are listed."""

# Each driver module exports CONSTRUCTORS: {name: () -> Gateway}.
_MODULES = [
    "paymob",
    "fawry",
    "kashier",
    "geidea",
    "paysky",
    "opay",
    "fawaterak",
    "paytabs",
    "xpay",
    "myfatoorah",
    "stripe",
    "paypal",
    "fake",
]

_registry: dict[str, Callable[[], Gateway]] = {}
_loaded = False


def _load() -> None:
    global _loaded
    if _loaded:
        return
    _loaded = True
    for module in _MODULES:
        try:
            loaded = importlib.import_module(f"egypay.drivers.{module}")
        except ModuleNotFoundError as error:  # TEMP-PORTING: driver not written yet
            if error.name == f"egypay.drivers.{module}":
                _loaded = False
                continue
            raise
        for name, build in loaded.CONSTRUCTORS.items():
            _registry.setdefault(name, build)


def register_driver(name: str, build: Callable[[], Gateway]) -> None:
    """Register a custom driver (or replace a built-in one)."""
    _load()
    _registry[name] = build
    if name not in DRIVER_NAMES:
        DRIVER_NAMES.append(name)


def built_in_drivers() -> list[Gateway]:
    """Every registered driver, in order."""
    _load()
    return [_registry[name]() for name in DRIVER_NAMES if name in _registry]


def lookup_driver(name: str) -> Gateway | None:
    """A driver by name."""
    _load()
    build = _registry.get(name)
    return build() if build is not None else None


def driver_config_keys(name: str) -> ConfigKeys:
    """The config keys a driver reads."""
    from egypay.gateway import ConfigKeys

    driver = lookup_driver(name)
    if driver is None:
        return ConfigKeys(secrets=[], options=[], required=[])
    return driver.config_keys()
