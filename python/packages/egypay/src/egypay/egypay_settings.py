"""egypay's own settings group: the default gateway, the routing order, the mode and per-gateway
options."""

from __future__ import annotations

from collections.abc import Sequence
from decimal import Decimal
from typing import TYPE_CHECKING, Any

from egypay.gateway.config import COMMON_OPTIONS, DriverConfig, Mode, parse_mode
from egypay.gateway.config import list as config_list
from egypay.gateway.ctx import Ctx
from egypay.gateway.errors import err_config
from egypay.gateway.json import JsonNumber, is_object, js_number_string
from egypay.gateway.scope import CENTRAL_OWNER, Owner
from egypay.routing.routing import Route, new_route
from egypay.settings.credentials import Provider, Value
from egypay.settings_sources import TenantDataSettings

if TYPE_CHECKING:
    from egypay.config import Config
    from egypay.manager import Egypay

SETTINGS_GROUP = "egypay"
"""egypay's own settings group: default, route, mode and gateways."""


def settings_providers(e: Egypay) -> list[Provider]:
    """The registered settings providers; with tenancy and none registered, each tenant's own
    data."""
    providers: list[Provider] = [*e.routing.settings]
    if len(providers) == 0 and e.tenancy() is not None:
        return [TenantDataSettings(e)]
    return providers


def resolve_settings(ctx: Ctx, providers: Sequence[Provider], owner: Owner, group: str) -> dict[str, Any]:
    """The values of group for owner merged over every provider: central values first, then (for
    a tenant) the tenant's values except keys a central value locked."""
    merged: dict[str, Any] = {}
    locked: set[str] = set()
    for provider in providers:
        for name, value in provider.load(ctx, CENTRAL_OWNER, group).items():
            if value.locked:
                locked.add(name)
            merged[name] = value.value
    if owner != CENTRAL_OWNER:
        for provider in providers:
            for name, value in provider.load(ctx, owner, group).items():
                if name in locked:
                    continue
                merged[name] = value.value
    return merged


def setting_values(
    ctx: Ctx, providers: Sequence[Provider], owner: Owner, group: str, name: str
) -> list[Value]:
    """Every provider's own stored value of one setting for owner (not merged), in provider
    order."""
    out: list[Value] = []
    for provider in providers:
        value = provider.load(ctx, owner, group).get(name)
        if value is not None:
            out.append(value)
    return out


def _setting_scalar(value: Any) -> str | None:
    if isinstance(value, str):
        return value
    if isinstance(value, JsonNumber):
        return value.text
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, int):
        return str(value)
    if isinstance(value, float | Decimal):
        return js_number_string(float(value))
    if isinstance(value, list | tuple):
        parts: list[str] = []
        for item in value:
            text = _setting_scalar(item)
            if text is not None:
                parts.append(text)
        return ",".join(parts)
    return None


class Settings:
    """egypay's settings for one owner, layered over the configuration."""

    def __init__(
        self,
        owner: Owner,
        default_gateway: str,
        route: list[str],
        mode: Mode,
        gateways: dict[str, dict[str, str]],
    ) -> None:
        self.owner = owner
        self.default_gateway = default_gateway
        self.route = route
        self.mode: Mode = mode
        self.gateways = gateways
        """Per-gateway options (enabled, methods, …) as strings, merged over the
        configuration's."""

    def route_order(self) -> Route:
        """The routing order: route, else the default gateway alone."""
        return new_route(self.default_gateway) if len(self.route) == 0 else new_route(*self.route)

    def apply(self, config: DriverConfig) -> None:
        """Apply the owner's per-gateway options to a resolved driver config (availability and
        display only)."""
        for key, value in self.gateways.get(config.name, {}).items():
            if key in COMMON_OPTIONS:
                config.option(key, value)


def settings_from_map(owner: Owner, base: Config, merged: dict[str, Any]) -> Settings:
    """An owner's settings from merged values over base."""
    gateways: dict[str, dict[str, str]] = {
        name: dict(driver.options) for name, driver in base.drivers.items()
    }
    out = Settings(owner, base.default, [*base.routing.route], base.mode, gateways)
    name = merged.get("default")
    if isinstance(name, str):
        out.default_gateway = name
    route = merged.get("route")
    if route is None:
        pass  # the configuration's
    elif isinstance(route, list):
        out.route = [item for item in route if isinstance(item, str)]
    elif isinstance(route, str):
        out.route = config_list(route)
    else:
        raise err_config("setting `egypay.route` must be a list")
    mode = merged.get("mode")
    if isinstance(mode, str):
        out.mode = parse_mode(mode)
    configured = merged.get("gateways")
    if configured is None:
        pass  # the configuration's
    elif is_object(configured):
        for gateway_name, options in configured.items():
            if not is_object(options):
                raise err_config(f"setting `egypay.gateways.{gateway_name}` must be an object")
            entry = out.gateways.get(gateway_name)
            if entry is None:
                entry = {}
                out.gateways[gateway_name] = entry
            for key, value in options.items():
                text = _setting_scalar(value)
                if text is not None:
                    entry[key] = text
    else:
        raise err_config("setting `egypay.gateways` must be an object")
    return out


def owner_settings(e: Egypay, ctx: Ctx, owner: Owner) -> Settings | None:
    """Owner's egypay settings, None when no settings provider is registered."""
    providers = settings_providers(e)
    if len(providers) == 0:
        return None
    merged = resolve_settings(e.bind(ctx), providers, owner, SETTINGS_GROUP)
    return settings_from_map(owner, e.config(), merged)


__all__ = [
    "SETTINGS_GROUP",
    "Settings",
    "owner_settings",
    "resolve_settings",
    "setting_values",
    "settings_from_map",
    "settings_providers",
]
