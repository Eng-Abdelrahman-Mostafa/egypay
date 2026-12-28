"""Fee rules: the gateway's cost and the platform's commission per transaction, the surcharge a
customer pays for choosing a gateway or method, and the net settlement, grouped per currency
(amounts in different currencies are never added together).

    schedule = (
        Schedule()
        # Paymob cards: 2.75% + 3 EGP.
        .gateway(percent_bps(275).plus_fixed(300).for_provider("paymob").for_method("card"))
        # Fawry: 1.5%, at least 2.5 EGP, at most 15 EGP.
        .gateway(percent_bps(150).min(250).max(1500).for_provider("fawry"))
        # Platform commission: 5% of everything.
        .commission(percent_bps(500))
    )
    b = schedule.quote("paymob", egp(100_000), "card", False)
    # b.gateway_cost.minor == 3050, b.commission.minor == 5000, b.net.minor == 91950
"""

from __future__ import annotations

import dataclasses
from dataclasses import dataclass, field
from typing import Any

from egypay.gateway.money import Currency, Money

__all__ = [
    "Breakdown",
    "Rule",
    "Schedule",
    "Totals",
    "currencies",
    "fixed",
    "new_schedule",
    "percent_bps",
]

_I64_MAX = 2**63 - 1


def _ascii_equal_fold(a: str, b: str) -> bool:
    if len(a) != len(b):
        return False

    def lower(s: str) -> str:
        return "".join(chr(ord(c) + 32) if "A" <= c <= "Z" else c for c in s)

    return lower(a) == lower(b)


def _tdiv(a: int, b: int) -> int:
    """Integer division truncating toward zero (BigInt's `/`)."""
    q = abs(a) // abs(b)
    return q if (a >= 0) == (b >= 0) else -q


def _saturate(v: int) -> int:
    return _I64_MAX if v > _I64_MAX else v


@dataclass(frozen=True)
class Rule:
    """A fee: a percentage in basis points (1/100 of a percent) plus a fixed amount in minor units,
    clamped to a minimum and maximum, applying to the transactions its filters match. The builder
    methods return a new rule."""

    bps: int = 0
    """The percentage in basis points (275 = 2.75%)."""
    fixed_minor: int = 0
    """The fixed part in minor units of the transaction's currency."""
    min_minor: int | None = None
    """The minimum fee in minor units."""
    max_minor: int | None = None
    """The maximum fee in minor units."""
    provider: str | None = None
    """Restricts the rule to this provider (driver config name)."""
    currency: str | None = None
    """Restricts the rule to this currency (ISO code)."""
    method: str | None = None
    """Restricts the rule to this method kind (card, wallet, kiosk, ...)."""
    name: str | None = None
    """A name for reports ("card processing", "platform commission")."""

    def fields(self) -> dict[str, Any]:
        """The rule's fields."""
        return {f.name: getattr(self, f.name) for f in dataclasses.fields(self)}

    def plus_fixed(self, minor: int) -> Rule:
        """Set the fixed part."""
        return dataclasses.replace(self, fixed_minor=minor)

    def min(self, minor: int) -> Rule:
        """Clamp the fee to at least minor."""
        return dataclasses.replace(self, min_minor=minor)

    def max(self, minor: int) -> Rule:
        """Clamp the fee to at most minor."""
        return dataclasses.replace(self, max_minor=minor)

    def for_provider(self, provider: str) -> Rule:
        """Restrict the rule to provider."""
        return dataclasses.replace(self, provider=provider)

    def for_currency(self, currency: str) -> Rule:
        """Restrict the rule to currency (upper-cased)."""
        upper = "".join(chr(ord(c) - 32) if "a" <= c <= "z" else c for c in currency)
        return dataclasses.replace(self, currency=upper)

    def for_method(self, method: str) -> Rule:
        """Restrict the rule to a method kind."""
        return dataclasses.replace(self, method=method)

    def named(self, name: str) -> Rule:
        """Name the rule."""
        return dataclasses.replace(self, name=name)

    def matches(self, provider: str, currency: Currency, method: str) -> bool:
        """Whether the rule applies to provider, currency and method ('' = no method)."""
        return (
            (self.provider is None or self.provider == provider)
            and (self.currency is None or _ascii_equal_fold(self.currency, currency))
            and (self.method is None or (method != "" and self.method == method))
        )

    def specificity(self) -> int:
        """How specific the rule is (more filters win)."""
        return sum(1 for f in (self.provider, self.currency, self.method) if f is not None)

    def _raw(self, amount: Money) -> tuple[int, int]:
        """Percent (rounded half up) + fixed, clamped to min and max, on max(amount, 0)."""
        gross = amount.minor if amount.minor > 0 else 0
        fee = _tdiv(gross * self.bps + 5_000, 10_000) + self.fixed_minor
        if self.min_minor is not None and fee < self.min_minor:
            fee = self.min_minor
        if self.max_minor is not None and fee > self.max_minor:
            fee = self.max_minor
        return fee, gross

    def raw_fee(self, amount: Money) -> int:
        """The unclamped fee (surcharges)."""
        return self._raw(amount)[0]

    def fee(self, amount: Money) -> Money:
        """The fee on amount, rounded half up to the minor unit, never more than the amount."""
        fee, gross = self._raw(amount)
        if fee < 0:
            fee = 0
        if fee > gross:
            fee = gross
        return Money(_saturate(fee), amount.currency)

    def to_json(self) -> dict[str, Any]:
        return self.fields()


def percent_bps(bps: int) -> Rule:
    """A percentage fee in basis points."""
    return Rule(bps=bps)


def fixed(minor: int) -> Rule:
    """A fixed fee in minor units."""
    return Rule(fixed_minor=minor)


@dataclass
class Breakdown:
    """The fees on one transaction."""

    gross: Money
    """What the customer paid."""
    gateway_cost: Money
    """What the gateway keeps."""
    commission: Money
    """The platform's commission."""
    net: Money
    """What is left: gross - gateway cost - commission (never below zero)."""
    rules: list[str] = field(default_factory=list)
    """The names of the rules that applied (gateway cost first)."""


@dataclass
class Totals:
    """The totals for one currency."""

    count: int
    """The number of transactions counted."""
    gross: Money
    gateway_cost: Money
    commission: Money
    net: Money


def _best(rules: list[Rule], provider: str, currency: Currency, method: str) -> Rule | None:
    out: Rule | None = None
    for rule in rules:
        if not rule.matches(provider, currency, method):
            continue
        if out is None or rule.specificity() > out.specificity():
            out = rule
    return out


class Schedule:
    """Gateway-cost, commission and surcharge rules. For each, the most specific matching rule
    applies (ties: the first added)."""

    def __init__(self) -> None:
        self.gateway_rules: list[Rule] = []
        """The gateway cost rules."""
        self.commission_rules: list[Rule] = []
        """The commission rules."""
        self.surcharge_rules: list[Rule] = []
        """The customer surcharge rules: added to what the customer pays for a gateway or method."""

    def gateway(self, rule: Rule) -> Schedule:
        """Add a gateway-cost rule."""
        self.gateway_rules.append(rule)
        return self

    def commission(self, rule: Rule) -> Schedule:
        """Add a commission rule."""
        self.commission_rules.append(rule)
        return self

    def surcharge(self, rule: Rule) -> Schedule:
        """Add a customer surcharge rule."""
        self.surcharge_rules.append(rule)
        return self

    def surcharge_for(self, provider: str, amount: Money, method: str) -> Money:
        """The surcharge for paying amount through provider with method ('' = none); zero when no
        rule matches. A surcharge isn't capped by the amount: it is added to it."""
        rule = _best(self.surcharge_rules, provider, amount.currency, method)
        if rule is None:
            return Money(0, amount.currency)
        fee = rule.raw_fee(amount)
        return Money(_saturate(0 if fee < 0 else fee), amount.currency)

    def quote(self, provider: str, amount: Money, method: str, paid_from_balance: bool) -> Breakdown:
        """The fees on amount paid through provider with method ('' = none). A transaction paid
        from the customer's balance (no gateway involved) is free of both."""
        zero = Money(0, amount.currency)
        rules: list[str] = []
        gateway_cost = zero
        commission = zero
        if not paid_from_balance:
            gateway_rule = _best(self.gateway_rules, provider, amount.currency, method)
            commission_rule = _best(self.commission_rules, provider, amount.currency, method)
            for rule in (gateway_rule, commission_rule):
                if rule is not None and rule.name is not None:
                    rules.append(rule.name)
            if gateway_rule is not None:
                gateway_cost = gateway_rule.fee(amount)
            if commission_rule is not None:
                commission = commission_rule.fee(amount)
        net = amount.minor - gateway_cost.minor - commission.minor
        return Breakdown(
            gross=amount,
            gateway_cost=gateway_cost,
            commission=commission,
            net=Money(net if net > 0 else 0, amount.currency),
            rules=rules,
        )

    def summarize(self, breakdowns: list[Breakdown]) -> dict[str, Totals]:
        """Total breakdowns per currency code."""
        totals: dict[str, Totals] = {}
        for b in breakdowns:
            code = b.gross.currency
            entry = totals.get(code)
            if entry is None:
                entry = Totals(0, Money(0, code), Money(0, code), Money(0, code), Money(0, code))
                totals[code] = entry
            entry.count += 1
            entry.gross = Money(entry.gross.minor + b.gross.minor, code)
            entry.gateway_cost = Money(entry.gateway_cost.minor + b.gateway_cost.minor, code)
            entry.commission = Money(entry.commission.minor + b.commission.minor, code)
            entry.net = Money(entry.net.minor + b.net.minor, code)
        return totals

    def to_json(self) -> dict[str, list[Rule]]:
        return {
            "gateway": self.gateway_rules,
            "commission": self.commission_rules,
            "surcharge": self.surcharge_rules,
        }


def new_schedule() -> Schedule:
    """An empty schedule (no fees)."""
    return Schedule()


def currencies(totals: dict[str, Totals]) -> list[str]:
    """The currency codes of a summary, sorted."""
    return sorted(totals)
