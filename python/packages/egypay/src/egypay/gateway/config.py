"""A gateway's resolved configuration: driver, mode, credentials (secrets) and options."""

from __future__ import annotations

import builtins
import re
from collections.abc import Callable
from dataclasses import dataclass, field
from typing import Any, Literal, TypeAlias

from egypay.gateway._strings import js_trim
from egypay.gateway.errors import EgypayError, err_config, err_not_configured

Mode: TypeAlias = Literal["sandbox", "live"]


def parse_mode(value: str) -> Mode:
    """Parse a mode: sandbox|test|staging or live|production|prod."""
    v = js_trim(value).lower()
    if v in ("sandbox", "test", "staging"):
        return "sandbox"
    if v in ("live", "production", "prod"):
        return "live"
    raise err_config(f"`{v}` is not a mode (sandbox or live)")


Storage: TypeAlias = Literal["central", "scoped"]


def parse_storage(value: str) -> Storage | None:
    """Parse a storage word: central, or scoped|tenant."""
    v = js_trim(value).lower()
    if v == "central":
        return "central"
    if v in ("scoped", "tenant"):
        return "scoped"
    return None


AmountPolicy: TypeAlias = Literal["exact", "at_least"]


def parse_amount_policy(value: str) -> AmountPolicy | None:
    """Parse an amount policy: exact, or at_least|at-least|covers."""
    v = js_trim(value).lower()
    if v == "exact":
        return "exact"
    if v in ("at_least", "at-least", "covers"):
        return "at_least"
    return None


COMMON_OPTIONS: tuple[str, ...] = (
    "enabled",
    "methods",
    "currencies",
    "min_minor",
    "max_minor",
    "amount_policy",
    "label",
    "logo",
)
"""Options every gateway reads besides its own."""

REDACTED = "[redacted]"


class Secret:
    """A credential value: never printed, logged or serialized."""

    __slots__ = ("_value",)

    def __init__(self, value: str) -> None:
        self._value = value

    def expose(self) -> str:
        return self._value

    def is_empty(self) -> bool:
        return js_trim(self._value) == ""

    def __str__(self) -> str:
        return REDACTED

    def __repr__(self) -> str:
        return REDACTED

    def to_json(self) -> str:
        return REDACTED


@dataclass
class ConfigKeys:
    """The keys a driver reads (EGYPAY_<GATEWAY>_<KEY>)."""

    secrets: builtins.list[str] = field(default_factory=builtins.list)
    options: builtins.list[str] = field(default_factory=builtins.list)
    required: builtins.list[str] = field(default_factory=builtins.list)


def missing_keys(keys: ConfigKeys, config: DriverConfig) -> builtins.list[str]:
    """The required keys a config lacks."""
    out: builtins.list[str] = []
    for key in keys.required:
        if key in keys.secrets:
            if config.secret_or_undefined(key) is None:
                out.append(key)
        elif config.get(key) is None:
            out.append(key)
    return out


_I64_MAX = 2**63 - 1
_I64_MIN = -(2**63)
_INT_OPTION = re.compile(r"[+-]?[0-9]+")


class DriverConfig:
    """A gateway's resolved configuration: the driver, mode, credentials and options."""

    name: str
    driver: str
    mode: Mode
    credentials: dict[str, Secret]
    options: dict[str, str]

    def __init__(self, driver: str, name: str | None = None) -> None:
        self.name = driver if name is None else name
        self.driver = driver
        self.mode = "sandbox"
        self.credentials = {}
        self.options = {}

    def __repr__(self) -> str:
        return f"DriverConfig(name={self.name!r}, driver={self.driver!r}, mode={self.mode!r})"

    def clone(self) -> DriverConfig:
        out = DriverConfig(self.driver, self.name)
        out.mode = self.mode
        out.credentials = dict(self.credentials)
        out.options = dict(self.options)
        return out

    def using(self, driver: str) -> DriverConfig:
        self.driver = driver
        return self

    def named(self, name: str) -> DriverConfig:
        self.name = name
        return self

    def with_mode(self, mode: Mode) -> DriverConfig:
        self.mode = mode
        return self

    def credential(self, key: str, value: str) -> DriverConfig:
        self.credentials[key] = Secret(value)
        return self

    def option(self, key: str, value: str) -> DriverConfig:
        self.options[key] = value
        return self

    def secret(self, key: str) -> str:
        """A credential, or not_configured when missing or blank."""
        v = self.secret_or_undefined(key)
        if v is None:
            raise err_not_configured(self.name, key)
        return v

    def secret_or_undefined(self, key: str) -> str | None:
        s = self.credentials.get(key)
        return s.expose() if s is not None and not s.is_empty() else None

    def require(self, key: str) -> str:
        """An option, or not_configured."""
        v = self.get(key)
        if v is None:
            raise err_not_configured(self.name, key)
        return v

    def get(self, key: str) -> str | None:
        """An option, trimmed; None when missing or blank."""
        v = self.options.get(key)
        if v is None:
            return None
        t = js_trim(v)
        return None if t == "" else t

    def get_or(self, key: str, fallback: str) -> str:
        v = self.get(key)
        return fallback if v is None else v

    def base_url(self, sandbox: str, live: str) -> str:
        """The base URL: the `base_url` option, else the mode's, without a trailing slash."""
        base = self.get("base_url")
        if base is None:
            base = live if self.mode == "live" else sandbox
        return base.rstrip("/")

    def is_enabled(self) -> bool:
        v = self.get("enabled")
        if v is None:
            return True
        return v.lower() not in ("false", "0", "no", "off")

    def methods(self) -> builtins.list[str] | None:
        return _csv(self.get("methods"))

    def currencies(self) -> builtins.list[str] | None:
        out = _csv(self.get("currencies"))
        return None if out is None else [c.upper() for c in out]

    def _int_option(self, key: str) -> int | None:
        v = self.get(key)
        if v is None or not _INT_OPTION.fullmatch(v):
            return None
        n = int(v)
        if n > _I64_MAX or n < _I64_MIN:
            return None
        return n

    def min_minor(self) -> int | None:
        return self._int_option("min_minor")

    def max_minor(self) -> int | None:
        return self._int_option("max_minor")

    def amount_policy(self) -> AmountPolicy:
        v = self.get("amount_policy")
        parsed = parse_amount_policy(v) if v is not None else None
        return parsed if parsed is not None else "exact"

    def label(self) -> str:
        return self.get_or("label", self.name)

    def logo(self) -> str:
        return self.get_or("logo", self.driver)

    def secret_values(self) -> builtins.list[str]:
        """Every non-empty credential value (to redact)."""
        return [s.expose() for s in self.credentials.values() if s.expose() != ""]

    def read_env(
        self,
        env: Callable[[str], str | None],
        secrets: builtins.list[str],
        options: builtins.list[str],
    ) -> DriverConfig:
        """Read EGYPAY_<NAME>_<KEY> variables for these keys, the mode and the driver."""
        prefix = "EGYPAY_" + env_name(self.name) + "_"
        for key in secrets:
            v = env(prefix + key.upper())
            if v is not None:
                self.credential(key, v)
        for key in options:
            v = env(prefix + key.upper())
            if v is not None:
                self.option(key, v)
        mode = env(prefix + "MODE")
        if mode is not None:
            try:
                self.mode = parse_mode(mode)
            except EgypayError:
                pass  # an unknown mode keeps the current one
        driver = env(prefix + "DRIVER")
        if driver is not None:
            self.driver = driver
        return self

    def to_json(self) -> dict[str, Any]:
        """A JSON form with every secret redacted."""
        return {
            "name": self.name,
            "driver": self.driver,
            "mode": self.mode,
            "credentials": dict.fromkeys(self.credentials, REDACTED),
            "options": dict(self.options),
        }


def _csv(value: str | None) -> builtins.list[str] | None:
    if value is None:
        return None
    out: builtins.list[str] = []
    for part in value.split(","):
        p = js_trim(part).lower()
        if p != "":
            out.append(p)
    return out


def env_name(name: str) -> str:
    """A gateway name's environment segment: upper-case letters and digits, anything else `_`."""
    out: builtins.list[str] = []
    for ch in name:
        if "a" <= ch <= "z":
            out.append(ch.upper())
        elif "A" <= ch <= "Z" or "0" <= ch <= "9":
            out.append(ch)
        else:
            out.append("_")
    return "".join(out)


def list(value: str) -> builtins.list[str]:
    """A comma-separated list, trimmed, blanks dropped."""
    return [p for p in (js_trim(part) for part in value.split(",")) if p != ""]
