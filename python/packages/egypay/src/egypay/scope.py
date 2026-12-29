"""Owners and tenants: whose records a call works on, the tenant a call runs as, tenant data
resolvers and per-owner credentials."""

from __future__ import annotations

import dataclasses
from collections.abc import Callable, Mapping
from dataclasses import dataclass
from decimal import Decimal
from typing import TYPE_CHECKING, Any, Protocol, TypeAlias

from egypay.drivers import driver_config_keys
from egypay.gateway.config import DriverConfig, parse_mode
from egypay.gateway.ctx import Ctx
from egypay.gateway.errors import err_config, err_framework, err_not_found
from egypay.gateway.json import JsonNumber, js_number_string
from egypay.gateway.scope import CENTRAL_OWNER, Owner, Scope

if TYPE_CHECKING:
    from egypay.config import Config

# ---------------------------------------------------------------------------------------------
# Values a ctx carries beyond its fields (the tenant, the routing admin actor)


@dataclass(frozen=True)
class _ValuesCtx(Ctx):
    """A ctx carrying extra values (TS symbol keys, Go context values). ``dataclasses.replace``
    keeps the class, so ``with_database``, ``with_time`` … keep the values."""

    values: tuple[tuple[str, Any], ...] = ()


def with_ctx_value(ctx: Ctx, key: str, value: Any) -> Ctx:
    """ctx carrying value under key (replacing an earlier one)."""
    if isinstance(ctx, _ValuesCtx):
        kept = tuple((k, v) for k, v in ctx.values if k != key)
        return dataclasses.replace(ctx, values=(*kept, (key, value)))
    base = {f.name: getattr(ctx, f.name) for f in dataclasses.fields(ctx)}
    return _ValuesCtx(**base, values=((key, value),))


def ctx_value(ctx: Ctx, key: str) -> Any:
    """The value ctx carries under key (None when none)."""
    if isinstance(ctx, _ValuesCtx):
        for k, v in ctx.values:
            if k == key:
                return v
    return None


_TENANT_KEY = "egypay.tenant"

SCOPE_CURRENT = Scope.current
"""The scope of the owner the call runs as."""
SCOPE_CENTRAL = Scope.central
"""The central application's records."""


def tenant_scope(id: str) -> Scope:
    """Tenant id's records."""
    return Scope.tenant(id)


def with_tenant(ctx: Ctx, id: str) -> Ctx:
    """ctx running as tenant id ('' leaves every tenant: central)."""
    return with_ctx_value(ctx, _TENANT_KEY, id)


def current_tenant(ctx: Ctx) -> str | None:
    """The tenant ctx runs as (None outside a tenant)."""
    id = ctx_value(ctx, _TENANT_KEY)
    return id if isinstance(id, str) and id != "" else None


def current_owner(ctx: Ctx) -> Owner:
    """The owner ctx runs as."""
    tenant = current_tenant(ctx)
    return tenant if tenant is not None else CENTRAL_OWNER


def owner_of(ctx: Ctx, scope: Scope) -> Owner:
    """The owner a scope stands for in ctx."""
    if scope.is_central():
        return CENTRAL_OWNER
    if not scope.is_current():
        tenant = scope.tenant_id()
        return tenant if tenant is not None else CENTRAL_OWNER
    return current_owner(ctx)


TenantData: TypeAlias = dict[str, Any]
"""A tenant's egypay data: ``{"default": …, "drivers": {name: {…}}}`` and its settings."""


class TenantResolver(Protocol):
    """What egypay needs from a tenancy implementation: each tenant's egypay data and every
    tenant's id. egypay depends on no tenancy package."""

    def tenant(self, ctx: Ctx, id: str) -> TenantData | None:
        """Tenant id's egypay data: None when there is no such tenant, ``{}`` for a tenant without
        egypay data."""
        ...

    def tenants(self, ctx: Ctx) -> list[str]:
        """Every tenant's id (for commands that run per tenant)."""
        ...


class StaticTenants:
    """An in-memory TenantResolver: tenant id → its egypay data (None: a tenant without data)."""

    def __init__(self, data: Mapping[str, TenantData | None] | None = None) -> None:
        self.data: dict[str, TenantData | None] = dict(data or {})

    def tenant(self, ctx: Ctx, id: str) -> TenantData | None:
        if id not in self.data:
            return None
        found = self.data[id]
        return found if found is not None else {}

    def tenants(self, ctx: Ctx | None = None) -> list[str]:
        return list(self.data)


class CredentialsResolver(Protocol):
    """Resolves one owner's config of a gateway."""

    def resolve(self, ctx: Ctx, owner: Owner, name: str, base: Config) -> DriverConfig: ...


class _FuncCredentials:
    def __init__(self, fn: Callable[[Ctx, Owner, str, Config], DriverConfig]) -> None:
        self._fn = fn

    def resolve(self, ctx: Ctx, owner: Owner, name: str, base: Config) -> DriverConfig:
        return self._fn(ctx, owner, name, base)


def credentials_func(fn: Callable[[Ctx, Owner, str, Config], DriverConfig]) -> CredentialsResolver:
    """A function as a CredentialsResolver."""
    return _FuncCredentials(fn)


class ConfigCredentials:
    """Resolves every owner to the configured gateway (one merchant account)."""

    def resolve(self, ctx: Ctx, owner: Owner, name: str, base: Config) -> DriverConfig:
        from egypay.config import config_driver

        return config_driver(base, name)


class TenantCredentials:
    """Reads each tenant's own merchant accounts from its egypay data (the central config outside
    a tenant). A tenant without settings for a gateway has the gateway unconfigured: it never
    silently uses the central account, so a webhook signed with the central secret can't settle a
    tenant's payment. Set fallback when tenants share the central account."""

    def __init__(self, tenants: TenantResolver | None, fallback: bool = False) -> None:
        self.tenants = tenants
        self.fallback = fallback

    def resolve(self, ctx: Ctx, owner: Owner, name: str, base: Config) -> DriverConfig:
        from egypay.config import config_driver

        if owner == CENTRAL_OWNER or self.tenants is None:
            return config_driver(base, name)
        try:
            data = self.tenants.tenant(ctx, owner)
        except Exception as error:
            raise err_framework(str(error), error) from error
        if data is None:
            raise err_not_found(f"tenant `{owner}`")
        settings: dict[str, Any] | None = None
        drivers_data = data.get("drivers")
        if isinstance(drivers_data, dict):
            entry = drivers_data.get(name)
            if isinstance(entry, dict):
                settings = entry
        central = config_driver(base, name)
        if settings is None:
            if self.fallback:
                return central
            return DriverConfig(central.driver).named(name).with_mode(base.mode)
        config = central if self.fallback else DriverConfig(central.driver).named(name).with_mode(base.mode)
        return merge_tenant_settings(config, settings)


def merge_tenant_settings(base: DriverConfig, settings: Mapping[str, Any]) -> DriverConfig:
    """Merge a tenant's settings for one gateway onto base: "driver" and "mode" are recognised,
    the keys the driver declares as secrets become credentials, everything else an option."""
    driver = settings.get("driver")
    if isinstance(driver, str) and driver != "":
        base.driver = driver
    keys = driver_config_keys(base.driver)
    for key, value in settings.items():
        if value is None:
            continue
        if isinstance(value, str):
            text = value
        elif isinstance(value, bool):
            text = "true" if value else "false"
        elif isinstance(value, int):
            text = str(value)
        elif isinstance(value, float | Decimal):
            text = js_number_string(float(value))
        elif isinstance(value, JsonNumber):
            text = value.text
        else:
            raise err_config(f"tenant setting `{key}` must be a scalar")
        if key == "driver":
            continue
        if key == "mode":
            base.mode = parse_mode(text)
        elif key in keys.secrets:
            base.credential(key, text)
        else:
            base.option(key, text)
    return base


__all__ = [
    "CENTRAL_OWNER",
    "SCOPE_CENTRAL",
    "SCOPE_CURRENT",
    "ConfigCredentials",
    "CredentialsResolver",
    "Owner",
    "Scope",
    "StaticTenants",
    "TenantCredentials",
    "TenantData",
    "TenantResolver",
    "credentials_func",
    "ctx_value",
    "current_owner",
    "current_tenant",
    "merge_tenant_settings",
    "owner_of",
    "tenant_scope",
    "with_ctx_value",
    "with_tenant",
]
