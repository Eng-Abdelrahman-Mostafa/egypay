"""Layering merges central and tenant rules into one ordered list:

1. Central rules, every source: later sources replace earlier ones by id.
2. The tenant's rules: replace unlocked central rules of the same id, or switch them off with
   {"id": "x", "enabled": false}; a tenant rule naming a locked central rule is ignored
   (locked_override_ignored).
3. Order: (layer, -priority, source order, position), layer 0 = central locked, 1 = tenant,
   2 = central unlocked.

A central layer marked locked as a whole (a settings row's own lock) locks every rule in it and
keeps tenants from adding rules at all.
"""

from __future__ import annotations

import hashlib
import re
from collections.abc import Sequence
from dataclasses import dataclass, replace
from typing import Any, Literal, TypeAlias

from egypay.routing.rules import (
    USE_SETTINGS_ROUTE,
    DefaultRoute,
    Rule,
    RuleEntry,
    RuleSet,
    new_default_route,
    new_rule_set,
    rule_entry_id,
)
from egypay.routing.rules_json import as_object, canonical, decode_rule_set, enum_of, rule_set_json_value

LayerOwner: TypeAlias = Literal["central", "tenant"]
"""Whose rules a layer holds."""

OWNER_CENTRAL: LayerOwner = "central"
"""The platform's."""
OWNER_TENANT: LayerOwner = "tenant"
"""The tenant's (only inside a tenant scope)."""


@dataclass
class RuleLayer:
    """The rules one source holds for one owner."""

    owner: LayerOwner
    source: str
    """The source's name (code, config, settings, database)."""
    rules: RuleSet
    locked: bool = False
    """Every rule in it is locked, and tenants can't add rules (central layers only)."""


def central_layer(source: str, rules: RuleSet) -> RuleLayer:
    """A central layer."""
    return RuleLayer(owner=OWNER_CENTRAL, source=source, rules=rules, locked=False)


def tenant_layer(source: str, rules: RuleSet) -> RuleLayer:
    """A tenant layer."""
    return RuleLayer(owner=OWNER_TENANT, source=source, rules=rules, locked=False)


def layer_with_lock(layer: RuleLayer) -> RuleLayer:
    """The layer, locked as a whole."""
    return replace(layer, locked=True)


def rule_layer_from_value(value: Any) -> RuleLayer:
    """Reads a layer: owner, source and rules are required, locked defaults to false."""
    o = as_object(value, "layer")
    owner = enum_of(o, "owner", [OWNER_CENTRAL, OWNER_TENANT])
    source = o.str("source")
    if not o.has("rules"):
        raise ValueError("layer: missing field `rules`")
    rules = decode_rule_set(o.m["rules"])
    locked = o.bool_or("locked", False)
    return RuleLayer(owner=owner, source=source, rules=rules, locked=locked)


@dataclass
class MergedRule:
    """A rule in the merged order."""

    rule: Rule
    layer_rank: int
    """0 = central locked, 1 = tenant, 2 = central unlocked."""
    source_order: int
    """The source's index in the layer list."""
    position: int
    """The rule's index in its source."""
    source: str
    """The source's name."""


@dataclass
class MergedRules:
    """The merged, ordered rules and the default route."""

    rules: list[MergedRule]
    """In evaluation order."""
    default: DefaultRoute


@dataclass
class Diagnostic:
    """A note from merging or validation."""

    code: str
    """The code (locked_override_ignored, duplicate_id, ...)."""
    rule: str | None
    """The rule it concerns."""
    message: str
    """A message for people."""


def new_diagnostic(code: str, rule: str, message: str) -> Diagnostic:
    """A diagnostic ("" rule: none)."""
    return Diagnostic(code=code, rule=None if rule == "" else rule, message=message)


def merged_rules_is_legacy(m: MergedRules) -> bool:
    """No rules at all and the 0.2 default route."""
    return len(m.rules) == 0 and m.default.use == USE_SETTINGS_ROUTE and m.default.picker is None


def merged_rules_to_rule_set(m: MergedRules) -> RuleSet:
    """The merged rules as one rule set (for export and display)."""
    rule_set = new_rule_set()
    for r in m.rules:
        rule_set.rules.append(RuleEntry(rule=r.rule, patch=None))
    rule_set.default = m.default
    return rule_set


def merged_rules_canonical_json(m: MergedRules) -> str:
    """The rule set document with keys sorted, no white space, every integer as a string, defaults
    written out."""
    return canonical(rule_set_json_value(merged_rules_to_rule_set(m)))


_SURROGATE = re.compile("[\ud800-\udfff]")


def merged_rules_hash(m: MergedRules) -> str:
    """The SHA-256 of the canonical JSON, hex."""
    text = _SURROGATE.sub("\ufffd", merged_rules_canonical_json(m))
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


@dataclass
class _Slot:
    rule: Rule
    locked: bool
    source_order: int
    position: int
    source: str
    tenant: bool


def merge(layers: Sequence[RuleLayer]) -> tuple[MergedRules, list[Diagnostic]]:
    """Merges layers (in source order) into one ordered list, with diagnostics."""
    diagnostics: list[Diagnostic] = []
    slots: dict[str, _Slot] = {}
    order: list[str] = []
    central_default: DefaultRoute | None = None
    tenant_default: DefaultRoute | None = None
    central_locked = False
    for source_order, layer in enumerate(layers):
        if layer.owner != OWNER_CENTRAL:
            continue
        central_locked = central_locked or layer.locked
        if layer.rules.default is not None:
            central_default = layer.rules.default
        for position, entry in enumerate(layer.rules.rules):
            if entry.rule is not None:
                rule = replace(entry.rule)
                if rule.id not in slots:
                    order.append(rule.id)
                slots[rule.id] = _Slot(
                    rule=rule,
                    locked=rule.locked or layer.locked,
                    source_order=source_order,
                    position=position,
                    source=layer.source,
                    tenant=False,
                )
            elif entry.patch is not None:
                s = slots.get(entry.patch.id)
                if s is not None:
                    s.rule.enabled = entry.patch.enabled
    for source_order, layer in enumerate(layers):
        if layer.owner != OWNER_TENANT:
            continue
        if layer.rules.default is not None and not central_locked:
            tenant_default = layer.rules.default
        for position, entry in enumerate(layer.rules.rules):
            id = rule_entry_id(entry)
            existing = slots.get(id)
            if existing is not None and existing.locked and not existing.tenant:
                diagnostics.append(
                    new_diagnostic(
                        "locked_override_ignored",
                        id,
                        f"rule `{id}` is locked centrally; the tenant's version is ignored",
                    )
                )
                continue
            if central_locked:
                diagnostics.append(
                    new_diagnostic(
                        "locked_override_ignored", id, "the central rules are locked; tenants can't add rules"
                    )
                )
                continue
            if entry.patch is not None:
                if existing is not None:
                    existing.rule.enabled = entry.patch.enabled
            elif entry.rule is not None:
                if existing is None:
                    order.append(id)
                # locked means something on central rules only.
                slots[id] = _Slot(
                    rule=replace(entry.rule, locked=False),
                    locked=False,
                    source_order=source_order,
                    position=position,
                    source=layer.source,
                    tenant=True,
                )
    rules: list[MergedRule] = []
    for id in order:
        slot = slots.pop(id, None)
        if slot is None:
            continue
        rank = 0 if not slot.tenant and slot.locked else 1 if slot.tenant else 2
        rule = slot.rule if slot.tenant else replace(slot.rule, locked=slot.locked)
        rules.append(
            MergedRule(
                rule=rule,
                layer_rank=rank,
                source_order=slot.source_order,
                position=slot.position,
                source=slot.source,
            )
        )
    rules.sort(key=lambda r: (r.layer_rank, -r.rule.priority, r.source_order, r.position))
    default = tenant_default if tenant_default is not None else central_default
    if default is None:
        default = new_default_route()
    return MergedRules(rules=rules, default=default), diagnostics


def single(rules: RuleSet) -> MergedRules:
    """Merges a single rule set as the only (central) layer."""
    return merge([central_layer("code", rules)])[0]
