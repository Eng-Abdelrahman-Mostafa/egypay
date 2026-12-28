"""JSON helpers of the settings reader: order-keeping decoding, number classes and compact text.

Python dicts keep insertion order, so a dict stands for an ordered map (a PHP array that isn't a
list, or a JSON object whose key order matters): :func:`decode_ordered_json` returns dicts in
source order, and :func:`json_text` and :func:`egypay.settings.php.serialize` write a dict's keys
in its order.
"""

from __future__ import annotations

import builtins
import json as _json
import math
import re
from dataclasses import dataclass
from decimal import Decimal
from typing import Any

from egypay.gateway._strings import go_trim_space
from egypay.gateway.json import JsonNumber

OrderedMap = dict
"""An ordered string-keyed map: a dict (Python dicts keep insertion order)."""


def trim_space(s: str) -> str:
    """Go's strings.TrimSpace: trims Unicode white space."""
    return go_trim_space(s)


def _reject_constant(name: str) -> Any:
    raise ValueError(f"invalid JSON: `{name}` is not a JSON value")


def decode_ordered_json(data: bytes | bytearray | memoryview | str) -> Any:
    """Decode JSON text keeping object key order: objects become dicts (keys in source order),
    arrays lists, numbers :class:`JsonNumber`, plus strings, booleans and None. Trailing data is an
    error (ValueError)."""
    text = data if isinstance(data, str) else bytes(data).decode("utf-8", errors="replace")
    try:
        return _json.loads(
            text, parse_int=JsonNumber, parse_float=JsonNumber, parse_constant=_reject_constant
        )
    except RecursionError as error:
        raise ValueError("invalid JSON: nested too deeply") from error


@dataclass(frozen=True)
class NumberClass:
    """A JSON number classified as a JSON parser that keeps integers exact sees it: a signed or
    unsigned 64-bit integer, else a float."""

    is_int: bool = False
    is_uint: bool = False
    int: builtins.int = 0
    """The integer (signed or unsigned), when one."""
    float: builtins.float = 0.0
    """The float value (also set for an unsigned integer)."""
    invalid: bool = False


_I64_MIN = -(2**63)
_I64_MAX = 2**63 - 1
_U64_MAX = 2**64 - 1
_FLOAT = re.compile(r"[+-]?(?:[0-9]+\.?[0-9]*|\.[0-9]+)(?:[eE][+-]?[0-9]+)?")
_INTEGER = re.compile(r"[+-]?[0-9]+")
_DIGITS = re.compile(r"[0-9]+")


def _float_class(f: float) -> NumberClass:
    if math.isfinite(f):
        return NumberClass(float=f)
    return NumberClass(invalid=True)


def _int_class(i: int) -> NumberClass:
    return NumberClass(is_int=True, int=i)


def classify(text: str) -> NumberClass:
    """Classify a number's text."""
    if not re.search(r"[.eE]", text):
        if text == "-0":
            return _float_class(-0.0)
        # int() refuses very long texts; an i64 or u64 has at most 20 digits.
        if len(text) <= 100 and _INTEGER.fullmatch(text):
            n = int(text)
            if _I64_MIN <= n <= _I64_MAX:
                return _int_class(n)
            if _DIGITS.fullmatch(text) and n <= _U64_MAX:
                return NumberClass(is_uint=True, int=n, float=float(n))
    if not _FLOAT.fullmatch(text):
        return NumberClass(invalid=True)
    try:
        return _float_class(float(text))
    except OverflowError:
        return NumberClass(invalid=True)


def number_of(value: Any) -> NumberClass | None:
    """A Python number value as a number class: None for non-numbers (and booleans)."""
    if isinstance(value, JsonNumber):
        return classify(value.text)
    if isinstance(value, bool):
        return None
    if isinstance(value, int):
        if _I64_MIN <= value <= _I64_MAX:
            return _int_class(value)
        return classify(str(value))
    # A float is a float (integers are int or JsonNumber), as unserialize returns them.
    if isinstance(value, float):
        return _float_class(value)
    return None


def number_class_text(n: NumberClass) -> str:
    """The number as JSON writes it: integers as they are, floats via :func:`format_float`."""
    if n.is_int or n.is_uint:
        return str(n.int)
    return format_float(n.float)


def _shortest(f: float) -> tuple[str, int]:
    """The shortest digits and decimal exponent of a finite non-zero float (`d.ddd x 10^exp`)."""
    _sign, digits, exponent = Decimal(repr(abs(f))).normalize().as_tuple()
    text = "".join(str(d) for d in digits)
    assert isinstance(exponent, int)
    return text, exponent + len(text) - 1


def format_float(f: float) -> str:
    """Format a finite float the way the reference JSON encoder does: shortest digits, plain
    notation with ".0" for whole values below 1e16, a decimal fraction down to 1e-5, and scientific
    notation such as 1e16 or 1.5e-7 otherwise."""
    if f == 0:
        return "-0.0" if math.copysign(1.0, f) < 0 else "0.0"
    sign = "-" if f < 0 else ""
    digits, exp = _shortest(f)
    length = len(digits)
    kk = exp + 1
    k = kk - length
    if k >= 0 and kk <= 16:
        out = digits + "0" * k + ".0"
    elif 0 < kk <= 16:
        out = digits[:kk] + "." + digits[kk:]
    elif -5 < kk <= 0:
        out = "0." + "0" * -kk + digits
    elif length == 1:
        out = digits + "e" + str(kk - 1)
    else:
        out = digits[:1] + "." + digits[1:] + "e" + str(kk - 1)
    return sign + out


def plain_float(f: float) -> str:
    """A finite float in shortest plain decimal notation, never an exponent (Go's 'f', -1)."""
    if f == 0:
        return "-0" if math.copysign(1.0, f) < 0 else "0"
    sign = "-" if f < 0 else ""
    digits, exp = _shortest(f)
    point = exp + 1
    if point <= 0:
        out = "0." + "0" * -point + digits
    elif point >= len(digits):
        out = digits + "0" * (point - len(digits))
    else:
        out = digits[:point] + "." + digits[point:]
    return sign + out


def json_text(value: Any) -> str:
    """A value as compact JSON: object keys in the dict's order, only quotes, backslashes and
    control characters escaped. Raises TypeError for a value JSON can't hold."""
    out: list[str] = []
    _write_json(out, value)
    return "".join(out)


def _write_json(out: list[str], value: Any) -> None:
    if value is None:
        out.append("null")
        return
    if isinstance(value, bool):
        out.append("true" if value else "false")
        return
    if isinstance(value, str):
        out.append(_json_string(value))
        return
    if isinstance(value, (list, tuple)):
        out.append("[")
        for i, item in enumerate(value):
            if i > 0:
                out.append(",")
            _write_json(out, item)
        out.append("]")
        return
    if isinstance(value, dict):
        out.append("{")
        first = True
        for key, item in value.items():
            if not isinstance(key, str):
                raise TypeError(f"a {type(key).__name__} key can't be written as JSON")
            if not first:
                out.append(",")
            first = False
            out.append(_json_string(key))
            out.append(":")
            _write_json(out, item)
        out.append("}")
        return
    n = number_of(value)
    if n is not None:
        if n.invalid:
            raise TypeError(f"{value} isn't a JSON number")
        out.append(number_class_text(n))
        return
    raise TypeError(f"a {type(value).__name__} can't be written as JSON")


_ESCAPES = {
    '"': '\\"',
    "\\": "\\\\",
    "\n": "\\n",
    "\r": "\\r",
    "\t": "\\t",
    "\b": "\\b",
    "\f": "\\f",
}


def _json_string(s: str) -> str:
    out = ['"']
    for ch in s:
        escaped = _ESCAPES.get(ch)
        if escaped is not None:
            out.append(escaped)
        elif ord(ch) < 0x20:
            out.append(f"\\u{ord(ch):04x}")
        else:
            out.append(ch)
    out.append('"')
    return "".join(out)
