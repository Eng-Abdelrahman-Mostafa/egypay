"""egypay's configuration: :func:`default_config` holds the defaults and :func:`from_env` reads the
environment.

An application with its own settings (a Django settings dict, FastAPI settings) passes them as an
``Env`` over the same EGYPAY_* keys: ``from_env(chain_env(os_env, map_env(settings)))`` reads the
process environment first, so an environment variable wins over the application's value.
"""

from __future__ import annotations

import dataclasses
import os
import re
from collections.abc import Callable, Mapping
from dataclasses import dataclass, field
from typing import TypeAlias

from egypay.drivers import DRIVER_NAMES, driver_config_keys
from egypay.fx import Settings as FxSettings
from egypay.fx import default_settings as fx_default_settings
from egypay.gateway._strings import js_trim
from egypay.gateway.config import COMMON_OPTIONS, DriverConfig, Mode, Storage, parse_mode, parse_storage
from egypay.gateway.config import list as config_list
from egypay.routing.rules import RuleSet
from egypay.routing_state import read_routing_env

Env: TypeAlias = Callable[[str], str | None]
"""Reads an environment variable: None when unset (or empty)."""


@dataclass
class WebhookConfig:
    """How webhooks are processed."""

    queue: bool = False
    """Process verified webhooks on the queue instead of during the request."""
    queue_name: str = "default"
    """The queue webhook jobs run on."""
    tolerance: int = 0
    """The replay window in seconds for signed timestamps (0: each driver's own)."""


@dataclass
class ReturnConfig:
    """Where the return route sends the payer."""

    success_url: str = "/"
    failure_url: str = "/"
    pending_url: str = "/"


@dataclass
class RoutingConfig:
    """The routed checkout's settings that the core reads."""

    route: list[str] = field(default_factory=list)
    """The routed checkout's gateway order (primary first)."""
    circuit_threshold: int = 5
    """How many outages in a row open a gateway's circuit."""
    circuit_cooldown: int = 60
    """How long (seconds) an open circuit stays open."""
    rules: RuleSet | None = None
    """The central routing rules from the configuration; None without any."""
    rules_error: str = ""
    """Why the configured rules couldn't be read: routing fails closed until it is fixed."""
    rules_table: bool = False
    """Read rules from the payment_routing_rules table too (EGYPAY_ROUTING_RULES_TABLE)."""
    admin_routes: bool = False
    """Register the routing admin routes (EGYPAY_ROUTING_ADMIN_ROUTES)."""
    fx: FxSettings = field(default_factory=fx_default_settings)
    """The FX rounding, markup and quote lifetime."""
    rates: str = ""
    """Static exchange rates (EGYPAY_FX_RATES)."""


@dataclass
class Config:
    """egypay's configuration."""

    default: str = "paymob"
    """The gateway used when a call names none."""
    mode: Mode = "sandbox"
    """The default mode of every gateway."""
    prefix: str = "egypay"
    """Where the routes are mounted (without slashes)."""
    routes: bool = True
    """Mount the webhook, callback and return routes."""
    status_route: bool = False
    """Mount GET /{prefix}/transactions/{reference}."""
    app_url: str = "http://localhost"
    """The base of the webhook and return URLs sent to providers."""
    webhook: WebhookConfig = field(default_factory=WebhookConfig)
    returns: ReturnConfig = field(default_factory=ReturnConfig)
    http_timeout: int = 30
    """The provider call timeout in seconds."""
    reconcile_after: int = 15
    """How many minutes a payment stays open before reconciliation inquires it."""
    reconcile_max_age_days: int = 14
    """How old (days) a payment reconciliation still inquires."""
    storage: Storage = "central"
    """Where the tables live (central or scoped)."""
    routing: RoutingConfig = field(default_factory=RoutingConfig)
    callback_gateways: list[str] = field(default_factory=list)
    """The gateways the single callback URL tries (empty: every configured one)."""
    drivers: dict[str, DriverConfig] = field(default_factory=dict)
    """The gateways' configs by name."""


def default_config() -> Config:
    """The configuration without any environment."""
    return Config()


def os_env(key: str) -> str | None:
    """The process environment (unset and empty variables are absent)."""
    v = os.environ.get(key)
    return None if v is None or v == "" else v


def map_env(vars: Mapping[str, str | None]) -> Env:
    """Variables from a mapping (tests, embedding, an application's settings)."""

    def get(key: str) -> str | None:
        v = vars.get(key)
        return None if v is None or v == "" else v

    return get


def chain_env(*envs: Env) -> Env:
    """Variables from the first env that has each one (earlier envs win)."""

    def get(key: str) -> str | None:
        for env in envs:
            v = env(key)
            if v is not None:
                return v
        return None

    return get


def _env_bool(env: Env, key: str) -> bool | None:
    v = env(key)
    if v is None:
        return None
    t = js_trim(v).lower()
    if t in ("1", "true", "yes", "on"):
        return True
    if t in ("0", "false", "no", "off"):
        return False
    return None


_UINT = re.compile(r"[0-9]+")


def _env_uint(env: Env, key: str) -> int | None:
    v = env(key)
    if v is None:
        return None
    t = js_trim(v)
    if not _UINT.fullmatch(t):
        return None
    return int(t)


def from_env(env: Env = os_env) -> Config:
    """The configuration read from env. Every built-in driver plus those EGYPAY_DRIVERS lists gets
    a config read from EGYPAY_<NAME>_<KEY>."""
    c = default_config()
    if (v := env("EGYPAY_DEFAULT")) is not None:
        c.default = js_trim(v)
    if (v := env("EGYPAY_MODE")) is not None:
        try:
            c.mode = parse_mode(v)
        except Exception:
            pass  # an unknown mode keeps the default
    if (v := env("EGYPAY_PREFIX")) is not None:
        c.prefix = v.strip("/")
    if (b := _env_bool(env, "EGYPAY_ROUTES")) is not None:
        c.routes = b
    if (b := _env_bool(env, "EGYPAY_STATUS_ROUTE")) is not None:
        c.status_route = b
    if (v := env("APP_URL")) is not None:
        c.app_url = v.rstrip("/")
    if (b := _env_bool(env, "EGYPAY_WEBHOOK_QUEUE")) is not None:
        c.webhook.queue = b
    if (v := env("EGYPAY_WEBHOOK_QUEUE_NAME")) is not None:
        c.webhook.queue_name = v
    if (n := _env_uint(env, "EGYPAY_WEBHOOK_TOLERANCE")) is not None:
        c.webhook.tolerance = n
    if (v := env("EGYPAY_RETURN_SUCCESS_URL")) is not None:
        c.returns.success_url = v
    if (v := env("EGYPAY_RETURN_FAILURE_URL")) is not None:
        c.returns.failure_url = v
    if (v := env("EGYPAY_RETURN_PENDING_URL")) is not None:
        c.returns.pending_url = v
    if (n := _env_uint(env, "EGYPAY_HTTP_TIMEOUT")) is not None:
        c.http_timeout = n
    if (v := env("EGYPAY_STORAGE")) is not None:
        storage = parse_storage(v)
        if storage is not None:
            c.storage = storage
    if (v := env("EGYPAY_ROUTE")) is not None:
        c.routing.route = config_list(v)
    if (n := _env_uint(env, "EGYPAY_CIRCUIT_THRESHOLD")) is not None:
        c.routing.circuit_threshold = n % 2**32
    if (n := _env_uint(env, "EGYPAY_CIRCUIT_COOLDOWN")) is not None:
        c.routing.circuit_cooldown = n
    read_routing_env(env, c.routing)
    if (v := env("EGYPAY_CALLBACK_GATEWAYS")) is not None:
        c.callback_gateways = config_list(v)
    if (n := _env_uint(env, "EGYPAY_RECONCILE_AFTER")) is not None:
        c.reconcile_after = n
    if (n := _env_uint(env, "EGYPAY_RECONCILE_MAX_AGE_DAYS")) is not None:
        c.reconcile_max_age_days = n
    names = [*DRIVER_NAMES]
    if (v := env("EGYPAY_DRIVERS")) is not None:
        names.extend(config_list(v))
    for name in names:
        d = DriverConfig(name).with_mode(c.mode)
        d.read_env(env, [], [])
        keys = driver_config_keys(d.driver)
        d.read_env(env, [*keys.secrets], [*keys.options])
        d.read_env(env, [], [*COMMON_OPTIONS])
        c.drivers[name] = d
    return c


def clone_config(c: Config) -> Config:
    """A copy of the configuration (driver configs included)."""
    return dataclasses.replace(
        c,
        webhook=dataclasses.replace(c.webhook),
        returns=dataclasses.replace(c.returns),
        routing=dataclasses.replace(
            c.routing, route=[*c.routing.route], fx=dataclasses.replace(c.routing.fx)
        ),
        callback_gateways=[*c.callback_gateways],
        drivers={name: d.clone() for name, d in c.drivers.items()},
    )


def with_driver(c: Config, d: DriverConfig) -> Config:
    """Add or replace a gateway's config."""
    c.drivers[d.name] = d
    return c


def config_driver(c: Config, name: str) -> DriverConfig:
    """The config of gateway name, or a bare config using the driver of the same name."""
    d = c.drivers.get(name)
    if d is not None:
        return d.clone()
    return DriverConfig(name).with_mode(c.mode)


def config_driver_names(c: Config) -> list[str]:
    """The configured gateways' names, sorted."""
    return sorted(c.drivers)


__all__ = [
    "Config",
    "Env",
    "ReturnConfig",
    "RoutingConfig",
    "WebhookConfig",
    "chain_env",
    "clone_config",
    "config_driver",
    "config_driver_names",
    "default_config",
    "from_env",
    "map_env",
    "os_env",
    "with_driver",
]
