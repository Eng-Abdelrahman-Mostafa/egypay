"""Setting values from the environment, from each tenant's own data, and a cache over any
provider."""

from __future__ import annotations

import os
import time
from collections.abc import Mapping
from typing import TYPE_CHECKING, Any

from egypay.gateway.ctx import Ctx
from egypay.gateway.errors import err_framework
from egypay.gateway.json import decode_json
from egypay.gateway.scope import CENTRAL_OWNER, Owner
from egypay.settings.credentials import Provider, Value, Values

if TYPE_CHECKING:
    from egypay.manager import Egypay

_SETTINGS_GROUP = "egypay"


def _env_setting_value(raw: str) -> Any:
    try:
        return decode_json(raw)
    except Exception:
        return raw


class EnvSettings:
    """Setting values from environment variables: EGYPAY__CURRENCY=SAR for the central
    application, EGYPAY__TENANT_7__CURRENCY=SAR for tenant 7 (group uppercased, double
    underscores, the setting name lowercased). A value that parses as JSON is used as JSON,
    anything else as a string. EGYPAY__LOCKED__MODE sets a locked central value."""

    def __init__(self, vars: Mapping[str, str] | None = None) -> None:
        """vars instead of the process environment (tests, dotenv maps)."""
        self._vars: dict[str, str] | None = None if vars is None else dict(vars)

    def _environment(self) -> dict[str, str]:
        if self._vars is not None:
            return self._vars
        return dict(os.environ)

    def load(self, ctx: Ctx, owner: Owner, group: str) -> Values:
        prefix = group.upper() + "__"
        values: Values = {}
        for key, raw in self._environment().items():
            if not key.startswith(prefix):
                continue
            rest = key[len(prefix) :]
            if owner == CENTRAL_OWNER:
                if rest.startswith("LOCKED__"):
                    values[rest[8:].lower()] = Value(_env_setting_value(raw), True)
                elif not rest.startswith("TENANT_"):
                    name = rest.lower()
                    if name not in values:
                        values[name] = Value(_env_setting_value(raw), False)
                continue
            tenant_prefix = "TENANT_" + owner.upper() + "__"
            if rest.startswith(tenant_prefix):
                values[rest[len(tenant_prefix) :].lower()] = Value(_env_setting_value(raw), False)
        return values


def new_env_settings() -> EnvSettings:
    """Settings read from the process environment on every lookup."""
    return EnvSettings()


def env_settings_from(vars: Mapping[str, str]) -> EnvSettings:
    """Settings read from vars instead of the process environment (tests, dotenv maps)."""
    return EnvSettings(vars)


class TenantDataSettings:
    """A tenant's values from its own record: the egypay data the TenantResolver returns for it.
    Central lookups, and groups other than egypay's, get nothing. It is the provider an
    application gets when tenancy is on and it registers none."""

    def __init__(self, egypay: Egypay) -> None:
        self.egypay = egypay

    def load(self, ctx: Ctx, owner: Owner, group: str) -> Values:
        values: Values = {}
        if owner == CENTRAL_OWNER or group != _SETTINGS_GROUP:
            return values
        tenants = self.egypay.tenancy()
        if tenants is None:
            return values
        try:
            data = tenants.tenant(ctx, owner)
        except Exception as error:
            raise err_framework(str(error), error) from error
        if data is None:
            return values
        for name, value in data.items():
            values[name] = Value(value, False)
        return values


def new_tenant_data_settings(e: Egypay) -> TenantDataSettings:
    """Tenant data read through e's TenantResolver."""
    return TenantDataSettings(e)


class CachedSettings:
    """A provider's answers cached per owner and group for a TTL (60 seconds unless set)."""

    def __init__(self, inner: Provider) -> None:
        self.inner = inner
        self._ttl_ms = 60_000
        self._entries: dict[tuple[str, str], tuple[float, Values]] = {}

    def ttl(self, ms: int) -> CachedSettings:
        """How long an answer is reused, in milliseconds."""
        self._ttl_ms = ms
        return self

    def forget_all(self) -> None:
        """Drop every cached answer (call after changing stored values)."""
        self._entries = {}

    def forget(self, owner: Owner) -> None:
        """Drop the cached answers of owner."""
        for key in [k for k in self._entries if k[0] == owner]:
            del self._entries[key]

    def load(self, ctx: Ctx, owner: Owner, group: str) -> Values:
        key = (owner, group)
        entry = self._entries.get(key)
        at = time.monotonic() * 1000
        if entry is not None and at - entry[0] < self._ttl_ms:
            return dict(entry[1])
        values = self.inner.load(ctx, owner, group)
        self._entries[key] = (at, dict(values))
        return values


def new_cached_settings(inner: Provider) -> CachedSettings:
    """inner's answers cached for 60 seconds."""
    return CachedSettings(inner)


__all__ = [
    "CachedSettings",
    "EnvSettings",
    "TenantDataSettings",
    "env_settings_from",
    "new_cached_settings",
    "new_env_settings",
    "new_tenant_data_settings",
]
