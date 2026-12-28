"""Settings-backed driver credentials: spatie/laravel-settings rows mapped to a driver config."""

from __future__ import annotations

import json as _json
from collections.abc import Mapping
from dataclasses import dataclass
from typing import Any, Literal, Protocol, TypeAlias

from egypay.gateway.config import COMMON_OPTIONS, DriverConfig, Mode
from egypay.gateway.ctx import Ctx
from egypay.gateway.errors import as_error, err_config, err_not_configured
from egypay.gateway.json import encode_json
from egypay.gateway.scope import CENTRAL_OWNER, Owner
from egypay.settings.crypt import Crypt, _strict_base64, crypt_from_env
from egypay.settings.json import json_text, number_class_text, number_of, trim_space
from egypay.settings.php import unserialize


@dataclass
class Value:
    """One stored setting: its JSON value and, for a central value, whether tenants can't
    override it."""

    value: Any
    locked: bool = False


Values: TypeAlias = dict[str, Value]
"""A settings group's stored properties, by property name."""


class Provider(Protocol):
    """A source of per-owner setting values (normally the settings table)."""

    def load(self, ctx: Ctx, owner: Owner, group: str) -> Values:
        """The values of group stored for owner; properties it has nothing for are left out. A
        failed read is an error: a value that can't be read is never replaced by a default."""
        ...


class MemoryProvider:
    """Setting values held in memory (tests, or values built in code)."""

    def __init__(self) -> None:
        self._rows: dict[tuple[Owner, str], Values] = {}

    def set(self, owner: Owner, group: str, name: str, value: Value) -> MemoryProvider:
        """Store property name of group for owner."""
        self._rows.setdefault((owner, group), {})[name] = value
        return self

    def load(self, ctx: Ctx, owner: Owner, group: str) -> Values:
        """A copy of the values stored for owner and group."""
        return dict(self._rows.get((owner, group), {}))


def new_memory_provider() -> MemoryProvider:
    """An empty in-memory provider."""
    return MemoryProvider()


Kind: TypeAlias = Literal["option", "secret", "encrypted", "maybe_encrypted"]


@dataclass(frozen=True)
class Field:
    property: str
    key: str
    kind: Kind


class CredentialMap:
    """How one settings group maps to a driver's config: which property fills which credential
    or option, which are encrypted, and which properties hold the mode and whether the gateway is
    enabled. No group or property name is hard-coded."""

    def __init__(self, group: str) -> None:
        self._group = group
        self.fields: list[Field] = []
        """Internal."""
        self.mode_property = ""
        """Internal."""
        self.enabled_property = ""
        """Internal."""
        self.driver_name = ""
        """Internal."""

    def _push(self, key: str, property: str, kind: Kind) -> CredentialMap:
        self.fields.append(Field(property=property, key=key, kind=kind))
        return self

    def field(self, key: str, property: str) -> CredentialMap:
        """Read driver option key from property (plain text)."""
        return self._push(key, property, "option")

    def secret(self, key: str, property: str) -> CredentialMap:
        """Read driver secret key from property, stored in plain text."""
        return self._push(key, property, "secret")

    def encrypted(self, key: str, property: str) -> CredentialMap:
        """Read driver secret key from property, stored encrypted with Crypt::encrypt or
        Crypt::encryptString. A value that doesn't decrypt is an error, never used as is."""
        return self._push(key, property, "encrypted")

    def maybe_encrypted(self, key: str, property: str) -> CredentialMap:
        """Read driver secret key from property, decrypted when it is a Crypt envelope and used
        as is otherwise (while an application migrates its values to encryption)."""
        return self._push(key, property, "maybe_encrypted")

    def mode_field(self, property: str) -> CredentialMap:
        """Read the mode from property: live/production/prod is live,
        test/sandbox/staging/testing is sandbox; anything else is an error (never live by
        accident)."""
        self.mode_property = property
        return self

    def enabled_field(self, property: str) -> CredentialMap:
        """Read whether the gateway is enabled from property (a falsy value disables new
        checkouts; webhooks of earlier payments are still verified)."""
        self.enabled_property = property
        return self

    def driver(self, driver: str) -> CredentialMap:
        """Set the driver behind this config, when the config name isn't the driver's."""
        self.driver_name = driver
        return self

    def group(self) -> str:
        """The settings group."""
        return self._group


def new_credential_map(group: str) -> CredentialMap:
    """A map reading settings group group."""
    return CredentialMap(group)


class Base(Protocol):
    """Supplies the configured (environment) config of a gateway name: its driver, mode and the
    common options that stay for a settings-backed owner."""

    def driver(self, name: str) -> DriverConfig: ...


class BaseConfigs:
    """A Base from a fixed set of configs, by name; a name without one is a bare sandbox config
    using the driver of the same name."""

    def __init__(self, configs: Mapping[str, DriverConfig] | None = None) -> None:
        self._configs: dict[str, DriverConfig] = dict(configs or {})

    def driver(self, name: str) -> DriverConfig:
        """The name's config (a copy)."""
        c = self._configs.get(name)
        return c.clone() if c is not None else DriverConfig(name)


def _reject_constant(name: str) -> Any:
    raise ValueError(name)


def looks_encrypted(value: str) -> bool:
    """Whether value looks like a Laravel Crypt envelope: base64 of a JSON object with iv, value
    and mac."""
    data = _strict_base64(trim_space(value))
    if data is None:
        return False
    try:
        envelope = _json.loads(data.decode("utf-8", errors="replace"), parse_constant=_reject_constant)
    except (ValueError, RecursionError):
        return False
    if not isinstance(envelope, dict):
        return False
    return "iv" in envelope and "value" in envelope and "mac" in envelope


class Credentials:
    """Reads driver configs from settings groups, central and per tenant.

    Every owner is read on its own: a tenant gets only the rows stored for it, never the central
    account's secrets, unless :meth:`inherit_central` says so (a platform whose tenants all sell
    through its account).
    """

    def __init__(self, provider: Provider) -> None:
        self._provider = provider
        self._maps: dict[str, CredentialMap] = {}
        self._crypt: Crypt | None = None
        self._inherit_central = False
        self._unmapped_from_config = True

    def map(self, name: str, m: CredentialMap) -> Credentials:
        """Read driver config name with m."""
        self._maps[name] = m
        return self

    def with_crypt(self, crypt: Crypt) -> Credentials:
        """Decrypt with crypt instead of the application key (APP_KEY; values written by another
        application)."""
        self._crypt = crypt
        return self

    def inherit_central(self, inherit: bool) -> Credentials:
        """Use the central rows for a tenant that has none for a driver. Off by default."""
        self._inherit_central = inherit
        return self

    def unmapped_from_config(self, fallback: bool) -> Credentials:
        """Whether drivers without a map fall back to the base config (default True); otherwise
        not configured."""
        self._unmapped_from_config = fallback
        return self

    def _decrypt(self, group: str, property: str, payload: str) -> str:
        crypt = self._crypt if self._crypt is not None else crypt_from_env()
        try:
            plain = crypt.decrypt_string(payload)
        except Exception as error:
            raise err_config(f"settings `{group}.{property}`: {as_error(error).detail}") from error
        # Crypt::encrypt serializes the value first; Crypt::encryptString doesn't.
        try:
            value = unserialize(plain)
        except Exception:
            return plain
        text = setting_text(value)
        if text is None:
            raise err_config(f"settings `{group}.{property}` decrypted to null")
        return text

    def _rows(self, ctx: Ctx, owner: Owner, m: CredentialMap) -> Values:
        rows = self._provider.load(ctx, owner, m.group())
        if len(rows) == 0 and self._inherit_central and owner != CENTRAL_OWNER:
            return self._provider.load(ctx, CENTRAL_OWNER, m.group())
        return rows

    def read(self, ctx: Ctx, owner: Owner, name: str, base: Base | None = None) -> DriverConfig:
        """The config for gateway name of owner, read from its settings group. base supplies the
        configured driver, mode and common options (None: a bare sandbox config named after the
        driver). A name without a map is base's config (or not_configured when
        unmapped_from_config is off).

        Provider errors, a value that doesn't decrypt and an unknown mode are errors.
        """
        if base is None:
            base = BaseConfigs()
        m = self._maps.get(name)
        if m is None:
            if self._unmapped_from_config:
                return base.driver(name)
            raise err_not_configured(name, "a settings map")
        rows = self._rows(ctx, owner, m)
        defaults = base.driver(name)
        driver = m.driver_name if m.driver_name != "" else defaults.driver
        config = DriverConfig(driver).named(name).with_mode(defaults.mode)
        # Availability and display options from the base config stay; credentials don't leak
        # from the environment into a settings-backed owner.
        for key, option in defaults.options.items():
            if key in COMMON_OPTIONS:
                config.options[key] = option
        for f in m.fields:
            row = rows.get(f.property)
            if row is None:
                continue
            value = setting_text(row.value)
            if value is None or value == "":
                continue
            if f.kind == "encrypted" or (f.kind == "maybe_encrypted" and looks_encrypted(value)):
                value = self._decrypt(m.group(), f.property, value)
            if f.kind == "option":
                config.option(f.key, value)
            else:
                config.credential(f.key, value)
        if m.mode_property != "":
            row = rows.get(m.mode_property)
            if row is not None:
                mode = setting_text(row.value)
                if mode is not None:
                    config.mode = _parse_settings_mode(mode, m.group())
        if m.enabled_property != "":
            row = rows.get(m.enabled_property)
            if row is not None:
                config.option("enabled", "true" if _truthy(row.value) else "false")
        return config


def new_credentials(provider: Provider) -> Credentials:
    """Credentials read through provider."""
    return Credentials(provider)


def setting_text(value: Any) -> str | None:
    """A stored value as text: None for null; strings as they are, numbers and booleans as JSON
    writes them, arrays and objects as compact JSON."""
    if value is None:
        return None
    if isinstance(value, str):
        return value
    if isinstance(value, bool):
        return "true" if value else "false"
    n = number_of(value)
    if n is not None and not n.invalid:
        return number_class_text(n)
    try:
        return json_text(value)
    except TypeError:
        return encode_json(value)


def _parse_settings_mode(value: str, group: str) -> Mode:
    v = _ascii_lower(trim_space(value))
    if v in ("live", "production", "prod"):
        return "live"
    if v in ("test", "sandbox", "staging", "testing"):
        return "sandbox"
    raise err_config(f"settings group `{group}`: unknown mode `{v}`")


def _truthy(value: Any) -> bool:
    if isinstance(value, bool):
        return value
    if isinstance(value, str):
        return _ascii_lower(trim_space(value)) not in ("", "0", "false", "no", "off")
    n = number_of(value)
    if n is not None:
        return n.is_int and n.int != 0
    return False


def _ascii_lower(s: str) -> str:
    """Lowercase ASCII letters only."""
    return "".join(chr(ord(c) + 32) if "A" <= c <= "Z" else c for c in s)
