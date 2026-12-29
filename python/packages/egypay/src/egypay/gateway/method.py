"""Payment methods: a tagged value (wallets and BNPL carry a provider, kiosks a network)."""

from __future__ import annotations

from dataclasses import dataclass
from enum import StrEnum
from typing import Any


class MethodKind(StrEnum):
    CARD = "card"
    WALLET = "wallet"
    FAWRY_REFERENCE = "fawry_reference"
    KIOSK = "kiosk"
    BNPL = "bnpl"
    BANK_INSTALLMENTS = "bank_installments"
    MEEZA = "meeza"
    APPLE_PAY = "apple_pay"
    INSTA_PAY = "instapay"
    PAY_PAL = "paypal"
    GOOGLE_PAY = "google_pay"
    LINK = "link"
    OTHER = "other"


METHOD_KINDS: tuple[str, ...] = tuple(k.value for k in MethodKind)
WALLET_PROVIDERS: tuple[str, ...] = ("vodafone_cash", "orange_cash", "etisalat_cash", "we_pay", "any")
KIOSK_NETWORKS: tuple[str, ...] = ("aman", "masary", "any")
BNPL_PROVIDERS: tuple[str, ...] = ("valu", "souhoola", "shahry", "sympl", "halan", "contact", "any")


@dataclass(frozen=True)
class Method:
    """A payment method: a tagged value. Wallets and BNPL carry a provider, kiosks a network,
    `other` a free value. Encodes as JSON with only the fields that are set."""

    type: str
    provider: str | None = None
    network: str | None = None
    value: str | None = None

    def to_json(self) -> dict[str, str]:
        out: dict[str, str] = {"type": self.type}
        if self.provider is not None:
            out["provider"] = self.provider
        if self.network is not None:
            out["network"] = self.network
        if self.value is not None:
            out["value"] = self.value
        return out


CARD = Method("card")
card = CARD


def wallet(provider: str) -> Method:
    return Method("wallet", provider=provider)


def kiosk(network: str) -> Method:
    return Method("kiosk", network=network)


def bnpl(provider: str) -> Method:
    return Method("bnpl", provider=provider)


def other_method(value: str) -> Method:
    return Method("other", value=value)


def simple_method(kind: str) -> Method:
    return Method(kind)


def is_reference_code(m: Method) -> bool:
    """A Fawry reference code or a kiosk: paid later at a counter."""
    return m.type in ("fawry_reference", "kiosk")


def method_string(m: Method) -> str:
    """`wallet:vodafone_cash`, `kiosk:aman`, `other:x`, `card`."""
    match m.type:
        case "other":
            return "other:" + (m.value or "")
        case "wallet" | "bnpl":
            return m.type + ":" + (m.provider or "")
        case "kiosk":
            return "kiosk:" + (m.network or "")
    return m.type


def method_json(m: Method) -> dict[str, str]:
    """The method's JSON form: only the fields its type carries."""
    out: dict[str, str] = {"type": m.type}
    match m.type:
        case "wallet" | "bnpl":
            out["provider"] = m.provider or ""
        case "kiosk":
            out["network"] = m.network or ""
        case "other":
            out["value"] = m.value or ""
    return out


def normalize_method(m: Method) -> Method:
    """Normalize a method to its canonical shape (only the fields its type carries)."""
    j = method_json(m)
    return Method(j["type"], provider=j.get("provider"), network=j.get("network"), value=j.get("value"))


def parse_method(value: Any) -> Method:
    """Parse a method's JSON form; raises ValueError on an unknown type, provider or network."""
    if not isinstance(value, dict):
        raise ValueError("a payment method must be an object")

    def s(key: str) -> str:
        v = value.get(key)
        return v if isinstance(v, str) else ""

    type_ = s("type")
    provider = s("provider")
    network = s("network")
    v = s("value")
    if type_ not in METHOD_KINDS:
        raise ValueError(f'unknown payment method type "{type_}"')
    match type_:
        case "wallet":
            if provider not in WALLET_PROVIDERS:
                raise ValueError(f'unknown wallet provider "{provider}"')
            return Method(type_, provider=provider)
        case "bnpl":
            if provider not in BNPL_PROVIDERS:
                raise ValueError(f'unknown bnpl provider "{provider}"')
            return Method(type_, provider=provider)
        case "kiosk":
            if network not in KIOSK_NETWORKS:
                raise ValueError(f'unknown kiosk network "{network}"')
            return Method(type_, network=network)
        case "other":
            return Method(type_, value=v)
    return Method(type_)


def parse_method_string(text: str) -> Method | None:
    """Parse `wallet:vodafone_cash`, `kiosk:aman`, `card`... (the stored string form)."""
    kind, _, rest = text.partition(":")
    try:
        match kind:
            case "wallet" | "bnpl":
                return parse_method({"type": kind, "provider": rest})
            case "kiosk":
                return parse_method({"type": kind, "network": rest})
            case "other":
                return parse_method({"type": kind, "value": rest})
        return parse_method({"type": kind})
    except ValueError:
        return None


def method_equals(a: Method, b: Method) -> bool:
    """Whether two methods are the same."""
    return method_string(a) == method_string(b)
