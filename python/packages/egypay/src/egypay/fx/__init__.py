"""Converts amounts between currencies: exact rates, one rounding, locked quotes and refund shares.

A payment is priced in its base currency (the intent's amount) and may be charged in another
presentment currency (the attempt's amount). The conversion is exact rational arithmetic with a
single rounding at the end:

    exact  = base_minor x (rate / per) x 10^(exponent(to) - exponent(from)) x (10000 + markup_bps) / 10000
    result = round(exact / step, rounding) x step

rate / per is the number of `to` units per `from` unit, kept as two decimal strings so a rate like
1 USD = 48.25 EGP (EGP -> USD: rate "1", per "48.25") stays exact. step is the gateway's
granularity for that currency (1 unless the gateway documents otherwise). The result must be at
least one minor unit: a positive amount that converts to nothing is an error (amount_too_small),
never a free payment.

The arithmetic is on Python integers with the reference's 128-bit range checks (``overflow``).
"""

from __future__ import annotations

import dataclasses
from dataclasses import dataclass
from enum import StrEnum
from typing import Any, NamedTuple, NoReturn, Protocol

from egypay.gateway._strings import go_trim_space
from egypay.gateway.ctx import Ctx
from egypay.gateway.errors import EgypayError, err_config, err_fx
from egypay.gateway.money import Currency, Money, currency_exponent, parse_currency

__all__ = [
    "FxCode",
    "FxError",
    "Rate",
    "RateSource",
    "RateTable",
    "Rates",
    "Rounding",
    "Settings",
    "StaticRates",
    "convert",
    "default_settings",
    "identity_rate",
    "is_rounding",
    "new_rate",
    "new_rate_table",
    "new_rates",
    "new_static_rates",
    "parse_rounding",
    "parse_static_rates",
    "rate_from_json",
    "rate_inverse",
    "rate_with_day",
    "rate_with_provider",
    "refund_share",
    "round_to_step",
    "rounding_from_json",
]


class Rounding(StrEnum):
    """How the one rounding of a conversion rounds."""

    HALF_UP = "half_up"
    """To the nearest; ties away from zero (the default; PHP's round())."""
    HALF_DOWN = "half_down"
    """To the nearest; ties toward zero."""
    HALF_EVEN = "half_even"
    """To the nearest; ties to the even neighbour (banker's rounding)."""
    UP = "up"
    """Away from zero."""
    DOWN = "down"
    """Toward zero."""
    CEILING = "ceiling"
    """Toward positive infinity."""
    FLOOR = "floor"
    """Toward negative infinity."""
    UNNECESSARY = "unnecessary"
    """No rounding allowed: an inexact result is an error (rounding_necessary)."""


_ROUNDINGS = tuple(r.value for r in Rounding)


def is_rounding(text: Any) -> bool:
    """Whether text is a rounding mode's exact wire name."""
    return isinstance(text, str) and text in _ROUNDINGS


def parse_rounding(text: str) -> Rounding:
    """Parse a wire name (surrounding whitespace ignored); an unknown name is a config error."""
    t = go_trim_space(text)
    if not is_rounding(t):
        raise err_config(f"unknown rounding mode `{t}`")
    return Rounding(t)


def rounding_from_json(value: Any) -> Rounding:
    """A rounding mode from a JSON value: the exact wire names only."""
    if not is_rounding(value):
        raise err_config(f"unknown rounding mode `{value}`")
    return Rounding(value)


class FxCode(StrEnum):
    """The FX error codes, shared with the other ports and the conformance vectors."""

    AMOUNT_TOO_SMALL = "amount_too_small"
    """A positive amount converted to less than one minor unit."""
    ROUNDING_NECESSARY = "rounding_necessary"
    """Unnecessary rounding and the result is inexact."""
    INVALID_RATE = "invalid_rate"
    """A rate or per that isn't a positive decimal."""
    CURRENCY_MISMATCH = "currency_mismatch"
    """The rate's currencies don't match the conversion."""
    REFUND_EXCEEDS_PAID = "refund_exceeds_paid"
    """The refund would exceed the base total."""
    RATE_NOT_FOUND = "rate_not_found"
    """No rate for the pair."""
    OVERFLOW = "overflow"
    """The numbers are too large to convert exactly."""


class FxError(Exception):
    """Why a conversion or a refund share could not be computed."""

    def __init__(self, code: FxCode) -> None:
        super().__init__(code.value)
        self.code = code

    def gateway(self) -> EgypayError:
        """The error as egypay's fx error (code fx with this FX code)."""
        return err_fx(self.code.value)


def _fail(code: FxCode) -> NoReturn:
    raise FxError(code)


# ---- exact arithmetic ----------------------------------------------------------------------
# The arithmetic mirrors the reference's 128-bit checked integers: any intermediate value
# outside that range is an overflow.

_MAX_I128 = 2**127 - 1
_MIN_I128 = -(2**127)
_I64_MAX = 2**63 - 1
_I64_MIN = -(2**63)


def _in_i128(v: int) -> bool:
    return _MIN_I128 <= v <= _MAX_I128


def _checked_mul(a: int, b: int) -> int:
    out = a * b
    if not _in_i128(out):
        _fail(FxCode.OVERFLOW)
    return out


def _pow10(exponent: int) -> int:
    if exponent > 38:
        _fail(FxCode.OVERFLOW)
    out: int = 10**exponent
    return out


class _Decimal(NamedTuple):
    mantissa: int
    scale: int


def _parse_decimal(text_in: str) -> _Decimal | None:
    """-?digits[.digits] (either side may be empty, not both)."""
    text = go_trim_space(text_in)
    negative = False
    if text.startswith("-"):
        negative = True
        text = text[1:]
    whole, dot, fraction = text.partition(".")
    if not dot:
        fraction = ""
    if whole == "" and fraction == "":
        return None
    mantissa = 0
    for c in whole + fraction:
        if c < "0" or c > "9":
            return None
        mantissa = mantissa * 10 + (ord(c) - 48)
        if not _in_i128(mantissa):
            return None
    return _Decimal(-mantissa if negative else mantissa, len(fraction))


def _gcd(a: int, b: int) -> int:
    x, y = abs(a), abs(b)
    while y != 0:
        x, y = y, x % y
    return 1 if x == 0 else x


class _Frac(NamedTuple):
    n: int
    d: int


def _tdiv(a: int, b: int) -> int:
    q = abs(a) // abs(b)
    return q if (a >= 0) == (b >= 0) else -q


def _reduce(n: int, d: int) -> _Frac:
    g = _gcd(n, d)
    rn = _tdiv(n, g)
    rd = _tdiv(d, g)
    if rd < 0:
        rn, rd = -rn, -rd
    return _Frac(rn, rd)


def _mul_frac(a: _Frac, b: _Frac) -> _Frac:
    """Multiply two reduced fractions, reducing crosswise first to stay in range."""
    g1 = _gcd(a.n, b.d)
    g2 = _gcd(b.n, a.d)
    n = _checked_mul(_tdiv(a.n, g1), _tdiv(b.n, g2))
    d = _checked_mul(_tdiv(a.d, g2), _tdiv(b.d, g1))
    return _reduce(n, d)


def _round(numerator: int, denominator: int, mode: Rounding) -> int:
    """Round numerator / denominator (denominator > 0) to an integer."""
    quotient, remainder = divmod(numerator, denominator)  # floor division: remainder >= 0
    if remainder == 0:
        return quotient
    negative = numerator < 0
    ceiling = quotient + 1
    toward_zero = ceiling if negative else quotient
    away = quotient if negative else ceiling
    twice = remainder * 2
    half = -1 if twice < denominator else 1 if twice > denominator else 0
    match mode:
        case Rounding.FLOOR:
            return quotient
        case Rounding.CEILING:
            return ceiling
        case Rounding.DOWN:
            return toward_zero
        case Rounding.UP:
            return away
        case Rounding.UNNECESSARY:
            _fail(FxCode.ROUNDING_NECESSARY)
    if half < 0:
        return quotient
    if half > 0:
        return ceiling
    match mode:
        case Rounding.HALF_UP:
            return away
        case Rounding.HALF_DOWN:
            return toward_zero
    return quotient if quotient % 2 == 0 else ceiling


# ---- rates ---------------------------------------------------------------------------------


@dataclass
class Rate:
    """An exchange rate: rate / per units of `to` per unit of `from`, as exact decimal strings.

    ``from`` is a Python keyword, so the field is ``from_`` (JSON: `from`).
    """

    from_: Currency
    """The currency converted from."""
    to: Currency
    """The currency converted to."""
    rate: str
    """The units of `to`..."""
    per: str
    """...per this many units of `from`."""
    provider: str = ""
    """Where it came from (static, a provider name)."""
    on: str | None = None
    """The day the rate applies to (YYYY-MM-DD), when the source says (omitted from JSON when unknown)."""

    def to_json(self) -> dict[str, str]:
        out = {
            "from": self.from_,
            "to": self.to,
            "rate": self.rate,
            "per": self.per,
            "provider": self.provider,
        }
        if self.on is not None:
            out["on"] = self.on
        return out


def _ratio(r: Rate) -> _Frac:
    """rate / per, reduced; invalid_rate when either isn't a positive decimal."""
    rate = _parse_decimal(r.rate)
    per = _parse_decimal(r.per)
    if rate is None or per is None or rate.mantissa <= 0 or per.mantissa <= 0:
        _fail(FxCode.INVALID_RATE)
    # rate.m / 10^rs / (per.m / 10^ps) = rate.m x 10^ps / (per.m x 10^rs)
    ps = _pow10(per.scale)
    rs = _pow10(rate.scale)
    return _reduce(_checked_mul(rate.mantissa, ps), _checked_mul(per.mantissa, rs))


def new_rate(from_: Currency, to: Currency, rate: str, per: str) -> Rate:
    """rate units of `to` per `per` units of `from` (provider "static"); invalid_rate when either
    isn't a positive decimal."""
    r = Rate(from_, to, rate, per, "static")
    _ratio(r)
    return r


def identity_rate(currency: Currency) -> Rate:
    """The identity rate of a currency."""
    return Rate(currency, currency, "1", "1", "identity")


def rate_inverse(r: Rate) -> Rate:
    """The same rate the other way round (exact: rate and per swap)."""
    return Rate(r.to, r.from_, r.per, r.rate, r.provider, r.on)


def rate_with_provider(r: Rate, provider: str) -> Rate:
    """The rate with a provider name."""
    return dataclasses.replace(r, provider=provider)


def rate_with_day(r: Rate, day: str) -> Rate:
    """The rate with the day it applies to."""
    return dataclasses.replace(r, on=day)


def rate_from_json(value: Any) -> Rate:
    """A rate from its JSON form (`on` and `provider` optional); currencies are validated."""
    v: dict[str, Any] = value if isinstance(value, dict) else {}

    def s(k: str) -> str:
        x = v.get(k)
        return x if isinstance(x, str) else ""

    from_ = v.get("from")
    to = v.get("to")
    on = v.get("on")
    return Rate(
        from_=parse_currency(from_) if isinstance(from_, str) else "",
        to=parse_currency(to) if isinstance(to, str) else "",
        rate=s("rate"),
        per=s("per"),
        provider=s("provider"),
        on=on if isinstance(on, str) else None,
    )


def _to_int64(v: int) -> int:
    if v > _I64_MAX or v < _I64_MIN:
        _fail(FxCode.OVERFLOW)
    return v


def convert(base: Money, rate: Rate, rounding: Rounding, markup_bps: int, step: int) -> Money:
    """Convert base with rate into rate.to, rounding once to a multiple of step (the gateway's
    granularity, at least 1), with an optional markup in basis points applied before the rounding.

    Raises :class:`FxError`: currency_mismatch (the rate isn't from the base currency),
    invalid_rate, rounding_necessary, amount_too_small (a positive amount that rounds to zero),
    overflow.
    """
    if rate.from_ != base.currency:
        _fail(FxCode.CURRENCY_MISMATCH)
    r = _Frac(1, 1) if rate.from_ == rate.to and rate.rate == rate.per else _ratio(rate)
    shift = currency_exponent(rate.to) - currency_exponent(base.currency)
    power = _pow10(abs(shift))
    scale = _Frac(1, power) if shift < 0 else _Frac(power, 1)
    markup = _reduce(10_000 + markup_bps, 10_000)
    s = 1 if step < 1 else step
    exact = _Frac(base.minor, 1)
    for factor in (r, scale, markup, _Frac(1, s)):
        exact = _mul_frac(exact, factor)
    units = _round(exact.n, exact.d, rounding)
    minor = _checked_mul(units, s)
    if base.minor > 0 and minor < 1:
        _fail(FxCode.AMOUNT_TOO_SMALL)
    return Money(_to_int64(minor), rate.to)


def round_to_step(amount: Money, step: int) -> Money:
    """Round an amount already in its currency to a multiple of step (half up). Used for
    surcharged totals in a currency whose gateway takes only multiples of a step."""
    s = 1 if step < 1 else step
    if _tdiv(amount.minor, s) * s == amount.minor:
        return amount
    minor = _round(amount.minor, s, Rounding.HALF_UP) * s
    return Money(amount.minor if minor > _I64_MAX or minor < _I64_MIN else minor, amount.currency)


def refund_share(
    base_total: Money,
    presentment_total: Money,
    base_refund: Money,
    base_refunded_before: Money,
    presentment_refunded_before: Money,
) -> Money:
    """The presentment share of a refund given in the base currency, rounded cumulatively so many
    small refunds never exceed the presentment total and the refund that completes the base total
    refunds exactly the remainder:

        cumulative_after   = round_half_up((base_refunded_before + base_refund) x presentment_total / base_total)
        presentment_refund = cumulative_after - presentment_refunded_before

    Raises :class:`FxError`: currency_mismatch, refund_exceeds_paid, overflow.
    """
    if (
        base_refund.currency != base_total.currency
        or base_refunded_before.currency != base_total.currency
        or presentment_refunded_before.currency != presentment_total.currency
    ):
        _fail(FxCode.CURRENCY_MISMATCH)
    after = base_refunded_before.minor + base_refund.minor
    if base_refund.minor <= 0 or after > base_total.minor or base_total.minor <= 0:
        _fail(FxCode.REFUND_EXCEEDS_PAID)
    product = _checked_mul(after, presentment_total.minor)
    cumulative = _round(product, base_total.minor, Rounding.HALF_UP)
    share = cumulative - presentment_refunded_before.minor
    if share < 0:
        _fail(FxCode.REFUND_EXCEEDS_PAID)
    return Money(_to_int64(share), presentment_total.currency)


# ---- rate sources --------------------------------------------------------------------------


class RateSource(Protocol):
    """Where exchange rates come from. `on` is the UTC day the quote is made (YYYY-MM-DD); a
    source returns its latest rate on or before it. None means it has no rate for the pair."""

    def rate(self, ctx: Ctx, from_: Currency, to: Currency, on: str) -> Rate | None: ...


class StaticRates:
    """Rates set in code or configuration. A pair is found directly or inverted exactly."""

    def __init__(self) -> None:
        self._rates: list[Rate] = []

    def with_(self, rate: Rate) -> StaticRates:
        """Add a rate (``with`` in the other ports; a Python keyword)."""
        self._rates.append(rate)
        return self

    def find(self, from_: Currency, to: Currency) -> Rate | None:
        """The rate for a pair, without I/O: the identity, the latest direct rate, else the latest
        reverse rate inverted."""
        if from_ == to:
            return identity_rate(from_)
        for r in reversed(self._rates):
            if r.from_ == from_ and r.to == to:
                return dataclasses.replace(r)
        for r in reversed(self._rates):
            if r.from_ == to and r.to == from_:
                return rate_inverse(r)
        return None

    def rates(self) -> list[Rate]:
        """Every rate."""
        return list(self._rates)

    def rate(self, ctx: Ctx, from_: Currency, to: Currency, on: str) -> Rate | None:
        return self.find(from_, to)


def new_static_rates() -> StaticRates:
    """An empty set of rates."""
    return StaticRates()


def parse_static_rates(text: str) -> StaticRates:
    """Parse EGYPAY_FX_RATES-style text: `EGP:USD=1/48.25,EGP:SAR=1/13.10` (from:to=rate/per,
    /per optional)."""
    rates = StaticRates()
    for raw in text.split(","):
        entry = go_trim_space(raw)
        if entry == "":
            continue
        malformed = err_config(f"malformed exchange rate `{entry}`")
        pair, eq, value = entry.partition("=")
        if not eq:
            raise malformed
        from_text, colon, to_text = pair.partition(":")
        if not colon:
            raise malformed
        rate, slash, per = value.partition("/")
        if not slash:
            per = "1"
        from_ = parse_currency(go_trim_space(from_text))
        to = parse_currency(go_trim_space(to_text))
        try:
            rates.with_(new_rate(from_, to, go_trim_space(rate), go_trim_space(per)))
        except FxError as error:
            raise error.gateway() from error
    return rates


class Rates:
    """The registered rate source (none by default: only currency "base" routes work then)."""

    def __init__(self, source: RateSource | None = None) -> None:
        self.source = source

    def is_available(self) -> bool:
        """Whether a source is registered."""
        return self.source is not None

    def rate(self, ctx: Ctx, from_: Currency, to: Currency, on: str) -> Rate | None:
        """The rate for a pair (the identity without a source when the currencies are equal)."""
        if from_ == to:
            return identity_rate(from_)
        if self.source is None:
            return None
        return self.source.rate(ctx, from_, to, on)


def new_rates(source: RateSource | None) -> Rates:
    """Rates from source."""
    return Rates(source)


@dataclass
class Settings:
    """The FX settings: rounding, markup, quote lifetime."""

    rounding: Rounding = Rounding.HALF_UP
    """The one rounding (EGYPAY_FX_ROUNDING, default half_up)."""
    markup_bps: int = 0
    """A spread in basis points added before the rounding (EGYPAY_FX_MARKUP_BPS, default 0). A
    route rule's markup_bps replaces it for the candidates it routes."""
    quote_ttl_seconds: int = 30 * 60
    """How long a quote's rate is locked (EGYPAY_FX_QUOTE_TTL, default 1800)."""


def default_settings() -> Settings:
    """half_up, no markup and a 30-minute quote lifetime."""
    return Settings()


class RateTable:
    """A table of rates by (from, to), as used by an evaluation."""

    def __init__(self, *rates: Rate) -> None:
        """A table of rates; a later rate for the same pair replaces an earlier one."""
        self._rates: dict[tuple[str, str], Rate] = {}
        for r in rates:
            self.insert(r)

    def insert(self, rate: Rate) -> None:
        """Add a rate."""
        self._rates[(rate.from_, rate.to)] = rate

    def find(self, from_: Currency, to: Currency) -> Rate | None:
        """The rate for a pair: direct, inverted, or the identity."""
        if from_ == to:
            return identity_rate(from_)
        direct = self._rates.get((from_, to))
        if direct is not None:
            return dataclasses.replace(direct)
        reverse = self._rates.get((to, from_))
        if reverse is not None:
            return rate_inverse(reverse)
        return None

    def is_empty(self) -> bool:
        """Whether there are no rates."""
        return not self._rates


def new_rate_table(*rates: Rate) -> RateTable:
    """A table of rates."""
    return RateTable(*rates)
