"""Which owner's payments an API call acts on: the current one, central, or a tenant."""

from __future__ import annotations

from typing import ClassVar, Literal, TypeAlias

from egypay.gateway._strings import js_trim
from egypay.gateway.errors import err_config

ScopeKind: TypeAlias = Literal["current", "central", "tenant"]


class Scope:
    """Which owner's payments an API call acts on: the current one, central, or a tenant.

    ``Scope.current`` and ``Scope.central`` are the shared instances; ``Scope.tenant(id)`` builds a
    tenant scope (its id is ``tenant_id()``).
    """

    current: ClassVar[Scope]
    central: ClassVar[Scope]

    __slots__ = ("_tenant", "kind")

    def __init__(self, kind: ScopeKind, tenant: str = "") -> None:
        self.kind: ScopeKind = kind
        self._tenant = tenant

    @staticmethod
    def tenant(id: str) -> Scope:
        return Scope("tenant", id)

    @staticmethod
    def parse(value: str) -> Scope:
        """Parse `central`, `current` (or empty) or `tenant:<id>`."""
        v = js_trim(value)
        if v == "central":
            return Scope.central
        if v in ("current", ""):
            return Scope.current
        if v.startswith("tenant:") and js_trim(v[7:]) != "":
            return Scope.tenant(js_trim(v[7:]))
        raise err_config(f"unknown scope `{v}` (central, current or tenant:<id>)")

    def is_current(self) -> bool:
        return self.kind == "current"

    def is_central(self) -> bool:
        return self.kind == "central"

    def tenant_id(self) -> str | None:
        """The tenant id, when this is a tenant scope."""
        return self._tenant if self.kind == "tenant" else None

    def __str__(self) -> str:
        return "tenant:" + self._tenant if self.kind == "tenant" else self.kind

    def __repr__(self) -> str:
        return f"Scope({str(self)!r})"

    def __eq__(self, other: object) -> bool:
        return isinstance(other, Scope) and other.kind == self.kind and other._tenant == self._tenant

    def __hash__(self) -> int:
        return hash((self.kind, self._tenant))

    def to_json(self) -> dict[str, str]:
        return {"kind": self.kind, "tenant": self._tenant}


Scope.current = Scope("current")
Scope.central = Scope("central")

Owner: TypeAlias = str
"""The owner of a row, as stored in `tenant_id`: '' for central."""

CENTRAL_OWNER: Owner = ""
