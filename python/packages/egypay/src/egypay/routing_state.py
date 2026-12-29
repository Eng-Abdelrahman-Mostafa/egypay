"""The manager's routing state: fees, exchange rates, rule sources, settings providers and the admin
gate."""

from __future__ import annotations

import re
from collections.abc import Callable, Mapping, Sequence
from dataclasses import dataclass, field
from pathlib import Path
from typing import TYPE_CHECKING, Protocol, TypeAlias, cast

from egypay.fees import Schedule, new_schedule
from egypay.fx import Rates, Rounding, is_rounding, new_rates, parse_static_rates
from egypay.gateway._strings import js_trim
from egypay.gateway.ctx import Ctx
from egypay.routing.rules_json import parse_rule_set
from egypay.settings.credentials import Provider as SettingsProvider

if TYPE_CHECKING:
    from egypay.config import Config, Env, RoutingConfig
    from egypay.rules_sources import RulesSource


@dataclass
class AdminRequest:
    """What the routing admin gate sees of a request."""

    method: str
    """The HTTP method."""
    action: str
    """simulate, validate, rules.list or rules.put."""
    tenant: str
    """The tenant in the URL ('' for the central application)."""
    headers: dict[str, str] = field(default_factory=dict)
    """The request headers, names lower-cased."""


def admin_header(r: AdminRequest, name: str) -> str:
    """A header's value ('' when absent)."""
    return r.headers.get(name.lower(), "")


def header_map(
    headers: Mapping[str, str | Sequence[str] | None] | None,
) -> dict[str, str]:
    """Request headers by lower-cased name (the first value of each)."""
    out: dict[str, str] = {}
    if headers is None:
        return out
    for name, value in headers.items():
        first: str | None
        if isinstance(value, str) or value is None:
            first = value
        else:
            first = value[0] if len(value) > 0 else None
        if first is not None:
            out[name.lower()] = first
    return out


_ADMIN_ACTOR_KEY = "egypay.routing.adminActor"


def with_admin_actor(ctx: Ctx, actor: str) -> Ctx:
    """ctx carrying the routing admin actor a framework already authorized (its user's name): the
    admin routes admit a request whose ctx carries one without asking the gate."""
    from egypay.scope import with_ctx_value

    return with_ctx_value(ctx, _ADMIN_ACTOR_KEY, actor)


def admin_actor(ctx: Ctx) -> str | None:
    """The routing admin actor ctx carries (None when none)."""
    from egypay.scope import ctx_value

    actor = ctx_value(ctx, _ADMIN_ACTOR_KEY)
    return actor if isinstance(actor, str) and actor != "" else None


AdminGate: TypeAlias = Callable[[AdminRequest, Ctx], "str | None"]
"""Admits a routing admin request: the actor's name, or None to answer 403."""


class RoutingState:
    """The manager's routing state."""

    def __init__(self, config: Config) -> None:
        self.fees: Schedule = new_schedule()
        self.rates: Rates = new_rates(None)
        self.sources: list[RulesSource] = []
        self.explicit = False
        self.settings: list[SettingsProvider] = []
        self.gate: AdminGate | None = None
        if config.routing.rates != "":
            try:
                self.rates = new_rates(parse_static_rates(config.routing.rates))
            except Exception:
                pass  # unreadable rates: no rate source


class RulesSourcesHost(Protocol):
    """What rules_sources reads of the manager."""

    routing: RoutingState

    def config(self) -> Config: ...

    def settings_providers(self) -> list[SettingsProvider]: ...

    def bind(self, ctx: Ctx) -> Ctx: ...


def rules_sources(e: RulesSourcesHost) -> list[RulesSource]:
    """Where routing rules come from: the sources set with set_rules_sources, else the configured
    rules (EGYPAY_ROUTING_RULES), the egypay.routing_rules setting, and the payment_routing_rules
    table when EGYPAY_ROUTING_RULES_TABLE is on."""
    from egypay.rules_sources import DatabaseRules, SettingsRules, config_rules_from

    if e.routing.explicit:
        return [*e.routing.sources]
    out: list[RulesSource] = []
    config = e.config().routing
    if config.rules is not None or config.rules_error != "":
        out.append(config_rules_from(config))
    out.append(SettingsRules(e))
    if config.rules_table:
        out.append(DatabaseRules())
    return out


_UINT = re.compile(r"[0-9]+")


def _parse_uint(text: str) -> int | None:
    t = js_trim(text)
    if t == "" or not _UINT.fullmatch(t):
        return None
    return int(t)


def _truthy(v: str) -> bool:
    return js_trim(v).lower() in ("1", "true", "yes", "on")


def read_routing_env(env: Env, routing: RoutingConfig) -> None:
    """Read the routing rules and FX settings from the environment."""

    def read_rules(text: str) -> None:
        try:
            routing.rules = parse_rule_set(text)
            routing.rules_error = ""
        except Exception as error:
            routing.rules = None
            routing.rules_error = str(error)

    inline = env("EGYPAY_ROUTING_RULES")
    path = env("EGYPAY_ROUTING_RULES_PATH")
    if inline is not None and js_trim(inline) != "":
        read_rules(inline)
    elif path is not None and js_trim(path) != "":
        text = ""
        try:
            text = Path(js_trim(path)).read_text(encoding="utf-8")
        except Exception as error:
            routing.rules_error = f"cannot read {js_trim(path)}: {error}"
        if routing.rules_error == "":
            read_rules(text)
    if (v := env("EGYPAY_ROUTING_RULES_TABLE")) is not None:
        routing.rules_table = _truthy(v)
    if (v := env("EGYPAY_ROUTING_ADMIN_ROUTES")) is not None:
        routing.admin_routes = _truthy(v)
    if (v := env("EGYPAY_FX_RATES")) is not None:
        routing.rates = js_trim(v)
    if (v := env("EGYPAY_FX_ROUNDING")) is not None and js_trim(v) != "":
        # Unchecked, as in the other implementations: an unknown name is kept as given (the FX
        # conversion then has no rule for ties with it).
        name = js_trim(v).lower()
        routing.fx.rounding = Rounding(name) if is_rounding(name) else cast(Rounding, name)
    if (v := env("EGYPAY_FX_MARKUP_BPS")) is not None:
        n = _parse_uint(v)
        if n is not None and n <= 2**32 - 1:
            routing.fx.markup_bps = n
    if (v := env("EGYPAY_FX_QUOTE_TTL")) is not None:
        n = _parse_uint(v)
        if n is not None:
            routing.fx.quote_ttl_seconds = max(n, 60)


__all__ = [
    "AdminGate",
    "AdminRequest",
    "RoutingState",
    "RulesSourcesHost",
    "admin_actor",
    "admin_header",
    "header_map",
    "read_routing_env",
    "rules_sources",
    "with_admin_actor",
]
