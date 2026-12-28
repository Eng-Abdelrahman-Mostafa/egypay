"""Routing decides which gateways may take a checkout, in which order, and when a failure may move
on to the next one.

A rule set (RuleSet) of route and constrain rules, layered from central and tenant sources (merge),
is evaluated against a checkout's RoutingContext: plan_for matches the rules (what is snapshotted
on an intent), and refilter turns the plan plus the facts of the moment (GatewayFacts: configured,
enabled, circuit state, methods, currencies, limits, rates) into a Decision: the ordered
candidates, what was dropped and why, and a trace. evaluate does both. validate and validate_json
report the error and warning codes shared with the other ports.

Failover: a routed checkout tries the candidates in order. After a failure it moves on only when
the failure proves the provider holds no payment: the gateway was unavailable, the request never
left (connection refused, DNS), or the provider explicitly refused it (4xx other than 408/409). A
timeout, a server error, an unreadable answer or a connection that broke after sending stops
routing: the attempt stays pending and reconciliation asks the provider later, because paying
twice is worse than not paying.
"""

from __future__ import annotations

from dataclasses import dataclass


class Route:
    """The gateways a routed checkout tries, primary first.

    route = new_route("paymob").then_try("kashier").then_try("fawry")
    route.gateways()  # ["paymob", "kashier", "fawry"]
    """

    __slots__ = ("_list",)

    def __init__(self, gateways: tuple[str, ...] = ()) -> None:
        self._list = gateways

    @staticmethod
    def empty() -> Route:
        """An empty route."""
        return Route(())

    def then_try(self, gateway_name: str) -> Route:
        """Adds a fallback (ignored when empty or already on the route)."""
        if gateway_name == "" or gateway_name in self._list:
            return self
        return Route((*self._list, gateway_name))

    def gateways(self) -> list[str]:
        """The gateways, primary first."""
        return list(self._list)

    def is_empty(self) -> bool:
        """Whether the route names no gateway."""
        return len(self._list) == 0


def new_route(*gateways: str) -> Route:
    """A route through gateways, in order (duplicates and empty names dropped)."""
    r = Route.empty()
    for g in gateways:
        r = r.then_try(g)
    return r


@dataclass
class SkippedGateway:
    """An attempt that failed without reaching the provider, so routing moved on."""

    gateway: str
    reason: str
    """Why it was skipped (unavailable, refused, unreachable)."""
    reference: str | None = None
    """The attempt's reference, when an attempt was stored."""
