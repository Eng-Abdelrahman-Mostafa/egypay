"""The rule model: a rule set of route and constrain rules, their conditions and actions, and a
builder for rules written in code.
"""

from __future__ import annotations

import re
from collections.abc import Callable
from dataclasses import dataclass, field, replace
from typing import Any, Literal, TypeAlias

from egypay.gateway.errors import EgypayError, err_config
from egypay.routing.ascii import ascii_upper, byte_length, trim_space

Json: TypeAlias = Any

RuleKind: TypeAlias = Literal["route", "constrain"]
"""Route or constrain."""

KIND_ROUTE: RuleKind = "route"
"""Decides the ordered candidates; the first matching route rule wins."""
KIND_CONSTRAIN: RuleKind = "constrain"
"""Narrows them; every matching constraint applies."""

ConditionKind: TypeAlias = Literal["leaf", "all", "any", "not"]
"""The kind of a condition node."""

COND_LEAF: ConditionKind = "leaf"
"""One comparison."""
COND_ALL: ConditionKind = "all"
"""Holds when every child holds (all: [] is true)."""
COND_ANY: ConditionKind = "any"
"""Holds when at least one child holds (any: [] is false)."""
COND_NOT: ConditionKind = "not"
"""Holds when its one child doesn't (after the missing-attribute rule applied to it)."""

Op: TypeAlias = str
"""A comparison operator (one of OPERATORS)."""

OP_EQ: Op = "eq"
"""Equal."""
OP_NE: Op = "ne"
"""Present and not equal."""
OP_IN: Op = "in"
"""The value is in values."""
OP_NOT_IN: Op = "not_in"
"""Present and not in values."""
OP_INTERSECTS: Op = "intersects"
"""The set shares an element with values."""
OP_DISJOINT: Op = "disjoint"
"""Present and shares none."""
OP_CONTAINS_ALL: Op = "contains_all"
"""The set holds every one of values."""
OP_BETWEEN: Op = "between"
"""min <= amount < max, same currency only."""
OP_EXISTS: Op = "exists"
"""The attribute has a value."""
OP_MISSING: Op = "missing"
"""The attribute has no value (the only operator true for a missing attribute)."""
OP_ANY: Op = "any"
"""Always true."""
OP_TIME: Op = "time"
"""Now in a weekly window."""

OPERATORS: tuple[Op, ...] = (
    OP_EQ,
    OP_NE,
    OP_IN,
    OP_NOT_IN,
    OP_INTERSECTS,
    OP_DISJOINT,
    OP_CONTAINS_ALL,
    OP_BETWEEN,
    OP_EXISTS,
    OP_MISSING,
    OP_ANY,
    OP_TIME,
)
"""The operator wire names."""

CurrencyChoice: TypeAlias = str
"""base, local or an ISO 4217 code (upper-cased)."""

CURRENCY_BASE: CurrencyChoice = "base"
"""The intent's currency: no conversion."""
CURRENCY_LOCAL: CurrencyChoice = "local"
"""The currency of the customer's country (falls back to currency_fallback)."""

Fallback: TypeAlias = Literal["none", "default"]
"""None or default."""

FALLBACK_NONE: Fallback = "none"
"""Fails with no_gateway."""
FALLBACK_DEFAULT: Fallback = "default"
"""Continues with the default route."""

Picker: TypeAlias = Literal["listed", "listed_then_configured"]
"""What the picker shows for a route."""

PICKER_LISTED: Picker = "listed"
"""Exactly the listed gateways."""
PICKER_LISTED_THEN_CONFIGURED: Picker = "listed_then_configured"
"""The listed gateways, then every other configured gateway in the base currency (0.2)."""

DefaultUse: TypeAlias = str
"""What the default route is: settings_route, gateways or none."""

USE_SETTINGS_ROUTE: DefaultUse = "settings_route"
"""The owner's egypay.route setting, else EGYPAY_ROUTE, else the default gateway (0.2)."""
USE_GATEWAYS: DefaultUse = "gateways"
"""An explicit list."""
USE_NONE: DefaultUse = "none"
"""No gateway: no_gateway."""


@dataclass
class MoneySpec:
    """An amount in a rule: minor units as a decimal string, and the currency."""

    minor: str
    currency: str


@dataclass
class Leaf:
    """A comparison of one context attribute. Optional lists are None when absent (an empty list is
    present and empty)."""

    attr: str
    """The attribute (customer.country, amount, metadata.<key>, ...)."""
    op: Op
    value: Json = None
    """For eq / ne: a string or a boolean (None: absent)."""
    values: list[str] | None = None
    """For in, not_in, intersects, disjoint, contains_all."""
    min: MoneySpec | None = None
    """For between (inclusive)."""
    max: MoneySpec | None = None
    """For between (exclusive)."""
    days: list[str] | None = None
    """For time: mon ... sun."""
    from_: str | None = None
    """For time: HH:MM, inclusive (JSON `from`)."""
    to: str | None = None
    """For time: HH:MM, exclusive (before from: the window spans midnight)."""
    tz: str | None = None
    """For time: an IANA zone."""


@dataclass
class Condition:
    """A condition tree: all, any, not, or a leaf."""

    kind: ConditionKind
    children: list[Condition] = field(default_factory=list)
    """Children of all / any, or the one child of not."""
    leaf: Leaf | None = None
    """The comparison of a leaf node."""


@dataclass
class RouteEntry:
    """One gateway of a route."""

    gateway: str
    """The gateway (driver config name)."""
    methods: list[str] | None = None
    """The method kinds offered through it (None: the gateway's own)."""
    currency: CurrencyChoice | None = None
    """The presentment currency."""
    currency_fallback: str | None = None
    """With currency local: what to use when the gateway doesn't take the local currency."""
    label: str | None = None
    """The display name in the picker."""


@dataclass
class SurchargeSpec:
    """A surcharge rule inside a constraint (amounts name their currency)."""

    name: str | None = None
    bps: str | None = None
    """Basis points of the amount."""
    fixed: MoneySpec | None = None
    min: MoneySpec | None = None
    max: MoneySpec | None = None
    gateway: str | None = None
    """Restricts it to this gateway."""
    method: str | None = None
    """Restricts it to this method kind."""
    currency: str | None = None
    """Restricts it to this presentment currency."""


@dataclass
class Action:
    """What a rule does. Optional lists are None when absent."""

    gateways: list[RouteEntry] = field(default_factory=list)
    """Route: the ordered gateways."""
    fallback: Fallback | None = None
    """Route: when every listed gateway is unavailable, fail (none, default) or continue with the
    default route."""
    picker: Picker | None = None
    """Route: what the picker shows (listed, default for rules; listed_then_configured)."""
    currency: CurrencyChoice | None = None
    """Route (default for entries) or constrain (forces): base, local or an ISO code."""
    deny: list[str] = field(default_factory=list)
    """Constrain: gateways removed."""
    allow_only: list[str] = field(default_factory=list)
    """Constrain: only these gateways remain."""
    methods: list[str] | None = None
    """Constrain: method allow-list (intersected with the entries'); None: absent."""
    deny_methods: list[str] = field(default_factory=list)
    """Constrain: methods removed."""
    surcharge: list[SurchargeSpec] | None = None
    """Constrain: replaces the fee schedule's surcharge rules (empty: no surcharge; None: absent)."""
    country_sensitive: bool = False
    """Route: the routed country decides the price, so a payer from another country is flagged for
    review."""
    markup_bps: str | None = None
    """Route or constrain: an FX spread in basis points for conversions this rule causes."""
    tags: list[str] = field(default_factory=list)
    """Labels copied into the decision."""


@dataclass
class Rule:
    """One rule."""

    id: str
    """Matches [a-z0-9][a-z0-9._-]{0,63}."""
    kind: RuleKind
    description: str | None = None
    priority: int = 0
    """Higher runs first (an integer, written as a string in JSON)."""
    enabled: bool = True
    """Whether it applies (default true)."""
    locked: bool = False
    """On a central rule: tenants can't override or disable it, and it sorts before theirs."""
    when: Condition | None = None
    """When it matches (None: always)."""
    then: Action = field(default_factory=Action)
    """What it does."""


@dataclass
class RulePatch:
    """A tenant's switch for an inherited rule: {"id": "x", "enabled": false}."""

    id: str
    enabled: bool


@dataclass
class RuleEntry:
    """A rule, or a tenant's patch that only switches a rule of the same id on or off (exactly one is
    set)."""

    rule: Rule | None = None
    patch: RulePatch | None = None


@dataclass
class DefaultRoute:
    """The rule set's default route."""

    use: DefaultUse = USE_SETTINGS_ROUTE
    """settings_route (0.2), gateways or none."""
    gateways: list[RouteEntry] = field(default_factory=list)
    """With use gateways."""
    picker: Picker | None = None
    """What the picker shows (None: listed_then_configured)."""


@dataclass
class RuleSet:
    """A rule set: rules plus what happens when no route rule matches. Its JSON form is
    spec/schemas/routing-rule-set.schema.json; parsing is strict (unknown fields, missing required
    fields and unknown enum values are errors)."""

    version: str = "1"
    """Always "1"."""
    rules: list[RuleEntry] = field(default_factory=list)
    """The rules (and tenant patches), in source order."""
    default: DefaultRoute | None = None
    """What happens when no route rule matches (None: the settings route)."""


def new_rule_set() -> RuleSet:
    """An empty rule set (0.2 behaviour)."""
    return RuleSet(version="1", rules=[], default=None)


def rule_set_full_rules(s: RuleSet) -> list[Rule]:
    """The full rules (patches excluded)."""
    return [entry.rule for entry in s.rules if entry.rule is not None]


def rule_set_check_shape(s: RuleSet) -> None:
    """Runs the structural checks JSON Schema expresses and a typed parse can't; raises a config
    error."""
    if s.version != "1":
        raise err_config(f'routing rules version `{s.version}` is not supported (expected "1")')
    for entry in s.rules:
        if entry.rule is not None:
            rule_check_shape(entry.rule)
    if s.default is not None and s.default.use == USE_GATEWAYS and len(s.default.gateways) == 0:
        raise err_config("a `default` with `use: gateways` needs `gateways`")


def rule_entry_id(e: RuleEntry) -> str:
    """The rule's (or patch's) id."""
    if e.rule is not None:
        return e.rule.id
    if e.patch is not None:
        return e.patch.id
    return ""


def new_rule(id: str, kind: RuleKind) -> Rule:
    """An enabled rule of kind with no condition and no action."""
    return Rule(
        id=id,
        kind=kind,
        description=None,
        priority=0,
        enabled=True,
        locked=False,
        when=None,
        then=new_action(),
    )


def rule_check_shape(r: Rule) -> None:
    """Runs the rule's structural checks; raises a config error."""
    if not is_rule_id(r.id):
        raise err_config(f"routing rule id `{r.id}` must match [a-z0-9][a-z0-9._-]{{0,63}}")
    then = r.then
    names = [e.gateway for e in then.gateways] + list(then.deny) + list(then.allow_only)
    for name in names:
        if not is_gateway_name(name):
            raise err_config(f"rule `{r.id}`: `{name}` is not a gateway name")
    if r.kind == KIND_ROUTE:
        if len(then.gateways) == 0:
            raise err_config(f"route rule `{r.id}` needs `then.gateways`")
        if (
            len(then.deny) > 0
            or len(then.allow_only) > 0
            or len(then.deny_methods) > 0
            or then.surcharge is not None
        ):
            raise err_config(
                f"route rule `{r.id}` can't use deny, allow_only, deny_methods or surcharge (use a constrain rule)"
            )
    elif r.kind == KIND_CONSTRAIN:
        if len(then.gateways) > 0 or then.fallback is not None or then.picker is not None:
            raise err_config(
                f"constrain rule `{r.id}` can't use gateways, fallback or picker (use a route rule)"
            )
    if r.when is not None:
        _condition_check_shape(r.when)


def _is_lower_digit(c: str) -> bool:
    return ("a" <= c <= "z") or ("0" <= c <= "9")


def is_rule_id(id: str) -> bool:
    """Whether id is a rule id."""
    if id == "" or byte_length(id) > 64 or not _is_lower_digit(id[0]):
        return False
    return all(_is_lower_digit(c) or c in "._-" for c in id[1:])


def is_gateway_name(name: str) -> bool:
    """Whether name is a gateway (config) name."""
    if name == "" or byte_length(name) > 64 or not _is_lower_digit(name[0]):
        return False
    return all(_is_lower_digit(c) or c in "_-" for c in name[1:])


def all_(*children: Condition) -> Condition:
    """A condition that holds when every child holds."""
    return Condition(kind=COND_ALL, children=list(children), leaf=None)


def any_of(*children: Condition) -> Condition:
    """A condition that holds when one child holds."""
    return Condition(kind=COND_ANY, children=list(children), leaf=None)


def not_(child: Condition) -> Condition:
    """A condition that holds when child doesn't."""
    return Condition(kind=COND_NOT, children=[child], leaf=None)


def _condition_check_shape(c: Condition) -> None:
    if c.kind == COND_LEAF:
        if c.leaf is not None:
            _leaf_check_shape(c.leaf)
        return
    for child in c.children:
        _condition_check_shape(child)


def is_op(text: str) -> bool:
    """Whether text is an operator."""
    return text in OPERATORS


def new_leaf(attr: str, op: Op) -> Leaf:
    """A leaf with only an attribute and an operator."""
    return Leaf(attr=attr, op=op)


def _leaf_check_shape(leaf: Leaf) -> None:
    def bad(what: str) -> EgypayError:
        return err_config(f"condition on `{leaf.attr}` with `{leaf.op}`: {what}")

    op = leaf.op
    if op in (OP_EQ, OP_NE):
        if not isinstance(leaf.value, str | bool):
            raise bad("needs a string or boolean `value`")
    elif op in (OP_IN, OP_NOT_IN, OP_INTERSECTS, OP_DISJOINT, OP_CONTAINS_ALL):
        if not leaf.values:
            raise bad("needs a non-empty `values`")
    elif op == OP_BETWEEN:
        if leaf.min is None and leaf.max is None:
            raise bad("needs `min` or `max`")
    elif op == OP_TIME:
        if leaf.tz is None:
            raise bad("needs `tz`")
        if leaf.attr != "now":
            raise bad("applies only to `now`")


def new_money_spec(minor: int, currency: str) -> MoneySpec:
    """Minor units of currency."""
    return MoneySpec(minor=str(int(minor)), currency=currency)


_I64_MAX = 2**63 - 1
_DIGITS = re.compile(r"[0-9]+", re.ASCII)


def money_spec_minor_units(m: MoneySpec) -> int | None:
    """The amount, when well-formed (digits only)."""
    text = trim_space(m.minor)
    if text == "" or not _DIGITS.fullmatch(text):
        return None
    v = int(text)
    return None if v > _I64_MAX else v


def new_action() -> Action:
    """An action that does nothing."""
    return Action()


def action_markup(a: Action) -> int | None:
    """The markup, when set and well-formed."""
    if a.markup_bps is None:
        return None
    return parse_u32(a.markup_bps)


def parse_u32(text: str) -> int | None:
    """Parses like Rust's u32 FromStr: an optional '+' and ASCII digits."""
    t = text[1:] if text.startswith("+") else text
    if t == "" or not _DIGITS.fullmatch(t):
        return None
    v = int(t)
    return None if v > 0xFFFFFFFF else v


def new_route_entry(gateway_name: str) -> RouteEntry:
    """A gateway with its defaults."""
    return RouteEntry(gateway=gateway_name)


def route_entry_with_methods(e: RouteEntry, *methods: str) -> RouteEntry:
    """Offers only these method kinds."""
    return replace(e, methods=list(methods))


def route_entry_with_currency(e: RouteEntry, currency: str) -> RouteEntry:
    """Presents in currency (base, local, or an ISO code)."""
    return replace(e, currency=parse_currency_choice(currency))


def route_entry_with_currency_fallback(e: RouteEntry, currency: str) -> RouteEntry:
    """With local: the currency used when the gateway doesn't take the local one."""
    return replace(e, currency_fallback=currency)


def route_entry_with_label(e: RouteEntry, label: str) -> RouteEntry:
    """Sets the picker label."""
    return replace(e, label=label)


def parse_currency_choice(text: str) -> CurrencyChoice:
    """Parses base, local or a code (trimmed and upper-cased)."""
    if text == "base":
        return CURRENCY_BASE
    if text == "local":
        return CURRENCY_LOCAL
    return ascii_upper(trim_space(text))


def currency_choice_code(c: CurrencyChoice) -> str | None:
    """The ISO code, when the choice is one."""
    return None if c in (CURRENCY_BASE, CURRENCY_LOCAL) else c


def new_surcharge_spec() -> SurchargeSpec:
    """An empty surcharge rule."""
    return SurchargeSpec()


def new_default_route() -> DefaultRoute:
    """The settings route."""
    return DefaultRoute(use=USE_SETTINGS_ROUTE, gateways=[], picker=None)


# ---- builder ----------------------------------------------------------------------------------


class AttrBuilder:
    """Builds a leaf condition on one attribute."""

    def __init__(self, attribute: str) -> None:
        self._attribute = attribute

    def _leaf(self, op: Op, **fields: Any) -> Condition:
        return Condition(kind=COND_LEAF, children=[], leaf=replace(new_leaf(self._attribute, op), **fields))

    def eq(self, value: str) -> Condition:
        """Equal to a string."""
        return self._leaf(OP_EQ, value=value)

    def is_(self, value: bool) -> Condition:
        """Equal to a boolean."""
        return self._leaf(OP_EQ, value=value)

    def ne(self, value: str) -> Condition:
        """Present and not equal."""
        return self._leaf(OP_NE, value=value)

    def one_of(self, *values: str) -> Condition:
        """One of values."""
        return self._leaf(OP_IN, values=list(values))

    def not_in(self, *values: str) -> Condition:
        """Present and none of values."""
        return self._leaf(OP_NOT_IN, values=list(values))

    def intersects(self, *values: str) -> Condition:
        """A set sharing an element with values."""
        return self._leaf(OP_INTERSECTS, values=list(values))

    def between(self, min: MoneySpec | None, max: MoneySpec | None) -> Condition:
        """min <= amount < max (either bound optional; same currency only)."""
        return self._leaf(OP_BETWEEN, min=min, max=max)

    def exists(self) -> Condition:
        """Has a value."""
        return self._leaf(OP_EXISTS)

    def missing(self) -> Condition:
        """Has no value."""
        return self._leaf(OP_MISSING)


def attr(attribute: str) -> AttrBuilder:
    """Starts a leaf condition on attribute."""
    return AttrBuilder(attribute)


class RuleBuilder:
    """Builds one rule."""

    def __init__(self, target: Rule) -> None:
        self._target = target

    def priority(self, priority: int) -> RuleBuilder:
        """Sets the priority (higher runs first)."""
        self._target.priority = int(priority)
        return self

    def when(self, condition: Condition) -> RuleBuilder:
        """Sets the condition."""
        self._target.when = condition
        return self

    def description(self, text: str) -> RuleBuilder:
        """Sets the description."""
        self._target.description = text
        return self

    def locked(self) -> RuleBuilder:
        """Locks the rule (central rules only)."""
        self._target.locked = True
        return self

    def gateway(self, entry: RouteEntry) -> RuleBuilder:
        """Adds a gateway to a route."""
        self._target.then.gateways.append(entry)
        return self

    def fallback(self, fallback: Fallback) -> RuleBuilder:
        """Sets the fallback of a route."""
        self._target.then.fallback = fallback
        return self

    def picker(self, picker: Picker) -> RuleBuilder:
        """Sets the picker of a route."""
        self._target.then.picker = picker
        return self

    def currency(self, currency: str) -> RuleBuilder:
        """Sets the currency (route default, or forced by a constraint)."""
        self._target.then.currency = parse_currency_choice(currency)
        return self

    def deny(self, *gateways: str) -> RuleBuilder:
        """Removes gateways."""
        self._target.then.deny = list(gateways)
        return self

    def allow_only(self, *gateways: str) -> RuleBuilder:
        """Keeps only these gateways."""
        self._target.then.allow_only = list(gateways)
        return self

    def deny_methods(self, *methods: str) -> RuleBuilder:
        """Removes methods."""
        self._target.then.deny_methods = list(methods)
        return self

    def methods(self, *methods: str) -> RuleBuilder:
        """Allows only these methods."""
        self._target.then.methods = list(methods)
        return self

    def markup_bps(self, bps: int) -> RuleBuilder:
        """Sets an FX spread for this rule's conversions."""
        self._target.then.markup_bps = str(bps)
        return self

    def country_sensitive(self) -> RuleBuilder:
        """Flags a payer from another country for review."""
        self._target.then.country_sensitive = True
        return self

    def tags(self, *tags: str) -> RuleBuilder:
        """Adds tags."""
        self._target.then.tags = list(tags)
        return self


class RuleSetBuilder:
    """Builds a RuleSet in code."""

    def __init__(self) -> None:
        self._rules: list[RuleEntry] = []
        self._default: DefaultRoute | None = None

    def route(self, id: str, build: Callable[[RuleBuilder], object] | None = None) -> RuleSetBuilder:
        """Adds a route rule."""
        return self._add(id, KIND_ROUTE, build)

    def constrain(self, id: str, build: Callable[[RuleBuilder], object] | None = None) -> RuleSetBuilder:
        """Adds a constrain rule."""
        return self._add(id, KIND_CONSTRAIN, build)

    def _add(self, id: str, kind: RuleKind, build: Callable[[RuleBuilder], object] | None) -> RuleSetBuilder:
        rule = new_rule(id, kind)
        if build is not None:
            build(RuleBuilder(rule))
        self._rules.append(RuleEntry(rule=rule, patch=None))
        return self

    def rule(self, rule: Rule) -> RuleSetBuilder:
        """Adds a rule as it is."""
        self._rules.append(RuleEntry(rule=rule, patch=None))
        return self

    def default_route(self, default: DefaultRoute) -> RuleSetBuilder:
        """Sets the default route."""
        self._default = default
        return self

    def build(self) -> RuleSet:
        """The rule set; raises a config error when a rule is malformed."""
        rule_set = RuleSet(version="1", rules=list(self._rules), default=self._default)
        rule_set_check_shape(rule_set)
        return rule_set


def new_rule_set_builder() -> RuleSetBuilder:
    """Starts building a rule set."""
    return RuleSetBuilder()
