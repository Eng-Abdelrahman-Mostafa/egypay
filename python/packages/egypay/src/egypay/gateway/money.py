"""Money in minor units of a currency: never a float."""

from __future__ import annotations

import re
from dataclasses import dataclass
from typing import Any, TypeAlias

from egypay.gateway._strings import js_trim
from egypay.gateway.errors import err_invalid_request
from egypay.gateway.json import JsonNumber, js_number_string, number_text

Currency: TypeAlias = str
"""An ISO 4217 code, upper case."""

_I64_MAX = 2**63 - 1
_I64_MIN = -(2**63)


@dataclass(frozen=True)
class Money:
    """Money in minor units of a currency. Never a float."""

    minor: int
    currency: Currency


def _to_int(value: int | float | str) -> int:
    if isinstance(value, bool):
        raise TypeError("money minor units must be an integer")
    if isinstance(value, int):
        return value
    if isinstance(value, float):
        if not value.is_integer():
            raise ValueError(f"{value} is not an integer")
        return int(value)
    text = js_trim(value)
    if text == "":
        return 0  # BigInt('') is 0
    if not _INTEGER.fullmatch(text):
        raise ValueError(f"cannot convert {value!r} to an integer")
    return int(text)


_INTEGER = re.compile(r"[+-]?[0-9]+")


def money(minor: int | str, currency: Currency) -> Money:
    """Money from minor units (int or decimal text)."""
    return Money(_to_int(minor), currency)


def egp(piasters: int) -> Money:
    """EGP money from piasters."""
    return money(piasters, "EGP")


_CURRENCY = re.compile(r"[A-Za-z]{3}")


def parse_currency(code: str) -> Currency:
    """A currency code, validated (three ASCII letters) and upper-cased."""
    trimmed = js_trim(code)
    if not _CURRENCY.fullmatch(trimmed):
        raise err_invalid_request(f"`{code}` is not an ISO 4217 currency code")
    return trimmed.upper()


def currency_exponent(currency: Currency) -> int:
    """The currency's minor-unit exponent."""
    if currency in ("BHD", "IQD", "JOD", "KWD", "LYD", "OMR", "TND"):
        return 3
    if currency in (
        "BIF",
        "CLP",
        "DJF",
        "GNF",
        "ISK",
        "JPY",
        "KMF",
        "KRW",
        "PYG",
        "RWF",
        "UGX",
        "VND",
        "VUV",
        "XAF",
        "XOF",
        "XPF",
    ):
        return 0
    return 2


_NUMERICS: dict[str, int] = {
    "EGP": 818,
    "USD": 840,
    "EUR": 978,
    "GBP": 826,
    "SAR": 682,
    "AED": 784,
    "KWD": 414,
    "QAR": 634,
    "OMR": 512,
    "BHD": 48,
    "JOD": 400,
}


def currency_numeric(currency: Currency) -> int | None:
    """The ISO 4217 numeric code, for the currencies providers ask it of."""
    return _NUMERICS.get(currency)


def currency_from_numeric(numeric: int) -> Currency | None:
    """The currency of a numeric code."""
    for code, n in _NUMERICS.items():
        if n == numeric:
            return code
    return None


def _digits(s: str) -> bool:
    return all("0" <= c <= "9" for c in s)


def money_from_decimal(amount: str, currency: Currency) -> Money:
    """A decimal major-unit amount in minor units. Never rounds: too many decimals is invalid."""

    def invalid() -> Exception:
        return err_invalid_request(f"`{amount}` is not a valid {currency} amount")

    text = js_trim(amount)
    negative = False
    if text.startswith("-"):
        negative = True
        text = text[1:]
    dot = text.find(".")
    whole = text if dot == -1 else text[:dot]
    fraction = "" if dot == -1 else text[dot + 1 :]
    if (whole == "" and fraction == "") or not _digits(whole) or not _digits(fraction):
        raise invalid()
    exponent = currency_exponent(currency)
    trimmed = fraction.rstrip("0")
    if len(trimmed) > exponent:
        raise invalid()
    padded = trimmed + "0" * (exponent - len(trimmed))
    w = 0 if whole == "" else int(whole)
    f = 0 if padded == "" else int(padded)
    minor = w * 10**exponent + f
    if w > _I64_MAX or f > _I64_MAX or minor > _I64_MAX:
        raise invalid()
    return Money(-minor if negative else minor, currency)


def money_from_json_major(value: Any, currency: Currency) -> Money:
    """A provider's major-unit JSON amount (string or number) in minor units."""
    if isinstance(value, str):
        return money_from_decimal(value, currency)
    if isinstance(value, JsonNumber):
        return money_from_decimal(value.text, currency)
    if isinstance(value, float):
        return money_from_decimal(float_text(value), currency)
    if isinstance(value, int) and not isinstance(value, bool):
        return money_from_decimal(str(value), currency)
    raise err_invalid_request(f"`{_js_string(value)}` is not an amount")


def _js_string(value: Any) -> str:
    if value is None:
        return "null"
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, dict):
        return "[object Object]"
    return str(value)


def float_text(value: float) -> str:
    """A float's shortest text in plain decimal notation (no exponent)."""
    s = number_text(JsonNumber(js_number_string(value)))
    if "e" in s:
        if abs(value) >= 1:
            return str(int(value))
        return format(value, ".20f").rstrip("0")
    return s[:-2] if s.endswith(".0") else s


def money_decimal(m: Money) -> str:
    """The decimal text of an amount (`100.50`)."""
    exponent = currency_exponent(m.currency)
    negative = m.minor < 0
    a = -m.minor if negative else m.minor
    sign = "-" if negative else ""
    if exponent == 0:
        return sign + str(a)
    scale = 10**exponent
    return f"{sign}{a // scale}.{str(a % scale).rjust(exponent, '0')}"


def money_string(m: Money) -> str:
    """`100.50 EGP`."""
    return f"{money_decimal(m)} {m.currency}"


def money_add(a: Money, b: Money) -> Money:
    """Add two amounts of one currency."""
    if a.currency != b.currency:
        raise err_invalid_request(f"cannot combine {a.currency} with {b.currency}")
    total = a.minor + b.minor
    if total > _I64_MAX or total < _I64_MIN:
        raise err_invalid_request("amount overflow")
    return Money(total, a.currency)


def money_sub(a: Money, b: Money) -> Money:
    """Subtract two amounts of one currency."""
    return money_add(a, Money(-b.minor, b.currency))


def money_from_json(value: Any) -> Money:
    """Money from its JSON form `{"minor": "100" | 100, "currency": "EGP"}`."""
    if not isinstance(value, dict):
        raise err_invalid_request("money must be an object")
    minor = value.get("minor")
    m: int
    if isinstance(minor, str):
        m = _to_int(minor)
    elif isinstance(minor, JsonNumber):
        b = minor.to_big_int()
        if b is None:
            raise err_invalid_request(f"money minor {minor.text} is not an integer")
        m = b
    elif isinstance(minor, int | float) and not isinstance(minor, bool):
        m = _to_int(minor)
    else:
        raise err_invalid_request("money needs minor")
    currency = value.get("currency")
    if not isinstance(currency, str):
        raise err_invalid_request("money needs currency")
    return Money(m, parse_currency(currency))


def is_money(value: Any) -> bool:
    """Whether a value looks like money."""
    return isinstance(value, Money)
