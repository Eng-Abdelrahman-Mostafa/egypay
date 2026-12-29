"""Where routing rules come from: code, the configuration, settings, the payment_routing_rules
table."""

from __future__ import annotations

from typing import TYPE_CHECKING, Any, Protocol

from egypay.db.database import to_big_int, to_bool, to_text
from egypay.egypay_settings import SETTINGS_GROUP, setting_values
from egypay.gateway.ctx import Ctx
from egypay.gateway.errors import err_config, err_invalid_request
from egypay.gateway.json import decode_json, encode_json
from egypay.gateway.scope import CENTRAL_OWNER, Owner
from egypay.routing.merge import RuleLayer, central_layer, layer_with_lock, tenant_layer
from egypay.routing.rules import RuleEntry, RuleSet, new_rule_set, rule_check_shape, rule_entry_id
from egypay.routing.rules_json import parse_rule_set, rule_entry_json_value, rule_set_from_value
from egypay.settings.credentials import Provider as SettingsProvider
from egypay.store.intents import ROUTING_RULES
from egypay.store.store import db_of, now

if TYPE_CHECKING:
    from egypay.config import RoutingConfig


class RulesSource(Protocol):
    """Where routing rules come from. rules returns the layers it holds for owner (the central
    application, or one tenant's own)."""

    def rules(self, ctx: Ctx, owner: Owner) -> list[RuleLayer]: ...

    def name(self) -> str:
        """code, config, settings or database."""
        ...

    def uses_storage(self) -> bool:
        """rules reads egypay's own tables, so it runs with the owner's storage bound."""
        ...


def layer_for(owner: Owner, source: str, rules: RuleSet) -> RuleLayer:
    """The layer of rules for owner."""
    return central_layer(source, rules) if owner == CENTRAL_OWNER else tenant_layer(source, rules)


class StaticRules:
    """Rules set in code: central (optionally locked) and per tenant."""

    def __init__(self) -> None:
        self._central: RuleSet | None = None
        self._central_locked = False
        self._tenants: list[tuple[str, RuleSet]] = []

    def central(self, rules: RuleSet) -> StaticRules:
        """Set the central rules."""
        self._central = rules
        self._central_locked = False
        return self

    def central_locked(self, rules: RuleSet) -> StaticRules:
        """Set the central rules, every one locked."""
        self._central = rules
        self._central_locked = True
        return self

    def tenant(self, tenant: str, rules: RuleSet) -> StaticRules:
        """Add a tenant's rules."""
        self._tenants.append((tenant, rules))
        return self

    def rules(self, ctx: Ctx, owner: Owner) -> list[RuleLayer]:
        out: list[RuleLayer] = []
        if owner == CENTRAL_OWNER:
            if self._central is not None:
                layer = central_layer("code", self._central)
                out.append(layer_with_lock(layer) if self._central_locked else layer)
            return out
        for tenant, rules in self._tenants:
            if tenant == owner:
                out.append(tenant_layer("code", rules))
        return out

    def name(self) -> str:
        return "code"

    def uses_storage(self) -> bool:
        return False


def new_static_rules() -> StaticRules:
    """A source with no rules."""
    return StaticRules()


class ConfigRules:
    """The central rules of the configuration (EGYPAY_ROUTING_RULES or EGYPAY_ROUTING_RULES_PATH).
    Rules that could not be read fail every routing decision with `config` until fixed."""

    def __init__(self, rule_set: RuleSet | None, error: str = "") -> None:
        self.rule_set = rule_set
        self.error = error

    def rules(self, ctx: Ctx, owner: Owner) -> list[RuleLayer]:
        if self.error != "":
            raise err_config(f"routing rules: {self.error}")
        if self.rule_set is not None and owner == CENTRAL_OWNER:
            return [central_layer("config", self.rule_set)]
        return []

    def name(self) -> str:
        return "config"

    def uses_storage(self) -> bool:
        return False


def new_config_rules(rules: RuleSet | None) -> ConfigRules:
    """A source holding rules (None: none)."""
    return ConfigRules(rules)


def config_rules_from(config: RoutingConfig) -> ConfigRules:
    """The source of the routing configuration."""
    return ConfigRules(config.rules, config.rules_error)


class SettingsRulesHost(Protocol):
    """What SettingsRules reads of the manager: its settings providers and its database."""

    def settings_providers(self) -> list[SettingsProvider]: ...

    def bind(self, ctx: Ctx) -> Ctx: ...


class SettingsRules:
    """The rules in the egypay.routing_rules setting of every settings provider (a central value
    stored locked locks its rules)."""

    def __init__(self, egypay: SettingsRulesHost | None) -> None:
        self.egypay = egypay

    def rules(self, ctx: Ctx, owner: Owner) -> list[RuleLayer]:
        if self.egypay is None:
            return []
        providers = self.egypay.settings_providers()
        if len(providers) == 0:
            return []
        values = setting_values(self.egypay.bind(ctx), providers, owner, SETTINGS_GROUP, "routing_rules")
        out: list[RuleLayer] = []
        for value in values:
            rules = parse_rules_document(value.value)
            if rules is None:
                continue
            layer = layer_for(owner, "settings", rules)
            layer.locked = value.locked and owner == CENTRAL_OWNER
            out.append(layer)
        return out

    def name(self) -> str:
        return "settings"

    def uses_storage(self) -> bool:
        return False


def new_settings_rules(e: SettingsRulesHost) -> SettingsRules:
    """A source reading the settings providers registered on e."""
    return SettingsRules(e)


def parse_rules_document(value: Any) -> RuleSet | None:
    """A rules document from a setting: JSON text or an already decoded value (None: none)."""
    if value is None:
        return None
    if isinstance(value, str):
        if value.strip() == "":
            return None
        return parse_rule_set(value)
    try:
        return rule_set_from_value(value)
    except Exception as error:
        raise err_config(f"invalid routing rules: {error}") from error


def rule_entry_from(value: Any) -> RuleEntry:
    """One rule (or patch) from its JSON value (internal: the routing admin uses it)."""
    rule_set = rule_set_from_value({"version": "1", "rules": [value]})
    if len(rule_set.rules) != 1:
        raise err_invalid_request("a rule is required")
    return rule_set.rules[0]


class DatabaseRules:
    """The rules in the payment_routing_rules table, one row per rule (in the owner's storage)."""

    def rules(self, ctx: Ctx, owner: Owner) -> list[RuleLayer]:
        db = db_of(ctx)
        rows = db.query(
            f"SELECT * FROM {db.quote(ROUTING_RULES)} WHERE {db.quote('tenant_id')} = ?"
            f" ORDER BY {db.quote('position')}, {db.quote('id')}",
            [owner],
        )
        if len(rows) == 0:
            return []
        rule_set = new_rule_set()
        for row in rows:
            rule_id = to_text(row.get("rule_id")) or ""
            try:
                entry = rule_entry_from(decode_json(to_text(row.get("body")) or ""))
            except Exception as error:
                raise err_config(f"stored routing rule `{rule_id}`: {error}") from error
            if entry.rule is not None:
                entry.rule.id = rule_id
                entry.rule.priority = to_big_int(row.get("priority"))
                entry.rule.enabled = to_bool(row.get("enabled"))
                entry.rule.locked = to_bool(row.get("locked")) and owner == CENTRAL_OWNER
                rule_check_shape(entry.rule)
            elif entry.patch is not None:
                entry.patch.id = rule_id
                entry.patch.enabled = to_bool(row.get("enabled"))
            rule_set.rules.append(entry)
        return [layer_for(owner, "database", rule_set)]

    def name(self) -> str:
        return "database"

    def uses_storage(self) -> bool:
        return True

    def put(
        self,
        ctx: Ctx,
        owner: Owner,
        entry: RuleEntry,
        position: int | None,
        updated_by: str | None,
    ) -> None:
        """Store (or replace) a rule of owner, at position (None: its current place, or last),
        recording who changed it. Run it with the owner's storage bound."""
        if entry.rule is not None:
            rule_check_shape(entry.rule)
        id = rule_entry_id(entry)
        priority = 0
        enabled = True
        locked = False
        if entry.rule is not None:
            priority = entry.rule.priority
            enabled = entry.rule.enabled
            locked = entry.rule.locked and owner == CENTRAL_OWNER
        elif entry.patch is not None:
            enabled = entry.patch.enabled
        body = encode_json(rule_entry_json_value(entry))
        at = now(ctx)
        db = db_of(ctx)
        scoped = f"{db.quote('tenant_id')} = ? AND {db.quote('rule_id')} = ?"
        versions = db.query(
            f"SELECT {db.quote('version')}, {db.quote('position')} FROM {db.quote(ROUTING_RULES)} WHERE {scoped}",
            [owner, id],
        )
        place: int
        if position is not None:
            place = position
        elif len(versions) > 0:
            place = to_big_int(versions[0].get("position"))
        else:
            count = db.scalar(
                f"SELECT COUNT(*) AS n FROM {db.quote(ROUTING_RULES)} WHERE {db.quote('tenant_id')} = ?",
                [owner],
            )
            place = to_big_int(0 if count is None else count)
        values: dict[str, Any] = {
            "position": place,
            "priority": priority,
            "enabled": enabled,
            "locked": locked,
            "body": body,
            "updated_by": updated_by,
            "updated_at": at,
        }
        if len(versions) > 0:
            values["version"] = to_big_int(versions[0].get("version")) + 1
            db.update(ROUTING_RULES, values, scoped, [owner, id])
            return
        values["tenant_id"] = owner
        values["rule_id"] = id
        values["version"] = 1
        values["created_at"] = at
        db.insert(ROUTING_RULES, values)

    def delete(self, ctx: Ctx, owner: Owner, id: str) -> bool:
        """Remove a rule of owner; False when there was none."""
        db = db_of(ctx)
        n = db.delete(
            ROUTING_RULES, f"{db.quote('tenant_id')} = ? AND {db.quote('rule_id')} = ?", [owner, id]
        )
        return n > 0


__all__ = [
    "ConfigRules",
    "DatabaseRules",
    "RulesSource",
    "SettingsRules",
    "SettingsRulesHost",
    "StaticRules",
    "config_rules_from",
    "layer_for",
    "new_config_rules",
    "new_settings_rules",
    "new_static_rules",
    "parse_rules_document",
    "rule_entry_from",
]
