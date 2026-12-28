"""Lossless JSON.

Provider payloads are decoded with every number kept as its source text (:class:`JsonNumber`),
because signed strings are built from those texts (`100` and `100.0` sign differently), and
amounts can exceed 2^53. Objects are encoded with their keys sorted, like a map in the other
implementations, unless ``sort_keys=False``.

Decoded values are plain Python values: ``None``, ``bool``, ``str``, :class:`JsonNumber`,
``list`` and ``dict``.
"""

from __future__ import annotations

import base64
import dataclasses
import json as _json
import math
import re
from collections.abc import Mapping
from datetime import UTC, datetime
from decimal import Decimal
from enum import Enum
from typing import Any, NamedTuple, TypeAlias

from egypay.gateway._strings import is_ascii_integer

Json: TypeAlias = Any
"""A decoded JSON value: None, bool, str, JsonNumber, list or dict."""

JsonObject: TypeAlias = dict[str, Any]
"""A decoded JSON object."""


class JsonNumber:
    """A JSON number kept as its source text."""

    __slots__ = ("text",)

    def __init__(self, text: str) -> None:
        self.text = text

    def __str__(self) -> str:
        return self.text

    def __repr__(self) -> str:
        return f"JsonNumber({self.text!r})"

    def __eq__(self, other: object) -> bool:
        return isinstance(other, JsonNumber) and other.text == self.text

    def __hash__(self) -> int:
        return hash(("JsonNumber", self.text))

    def to_number(self) -> float:
        """The number as a float (may lose precision)."""
        return float(self.text)

    def to_big_int(self) -> int | None:
        """The number as an int, or None when it is not an integer."""
        if not is_ascii_integer(self.text):
            return None
        return int(self.text)


def _reject_constant(name: str) -> Any:
    raise ValueError(f"{name} is not valid JSON")


def decode_json(data: bytes | bytearray | memoryview | str) -> Json:
    """Decode JSON from bytes or text, keeping numbers as :class:`JsonNumber`. Raises on bad JSON."""
    if isinstance(data, str):
        text = data
    else:
        # Like TextDecoder: a leading BOM is dropped and bad sequences become U+FFFD.
        text = bytes(data).decode("utf-8-sig", errors="replace")
    return _json.loads(text, parse_int=JsonNumber, parse_float=JsonNumber, parse_constant=_reject_constant)


def try_decode_json(data: bytes | bytearray | memoryview | str) -> Json | None:
    """Decode JSON or return None when it isn't."""
    try:
        return decode_json(data)
    except (ValueError, RecursionError):
        return None


_SURROGATE = re.compile("[\ud800-\udfff]")


def _encode_string(value: str) -> str:
    out = _json.dumps(value, ensure_ascii=False)
    out = out.replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
    if _SURROGATE.search(out):
        out = _SURROGATE.sub(lambda m: f"\\u{ord(m.group(0)):04x}", out)
    return out


def _shortest(value: float) -> tuple[str, int]:
    """The shortest round-trip digits of a positive finite float and n, the decimal point's position."""
    _sign, digits, exponent = Decimal(repr(value)).normalize().as_tuple()
    text = "".join(str(d) for d in digits)
    assert isinstance(exponent, int)
    return text, exponent + len(text)


def js_number_string(value: float) -> str:
    """A float the way JavaScript's Number.prototype.toString() prints it."""
    if math.isnan(value):
        return "NaN"
    if math.isinf(value):
        return "Infinity" if value > 0 else "-Infinity"
    if value == 0:
        return "0"
    sign = "-" if value < 0 else ""
    digits, n = _shortest(abs(value))
    k = len(digits)
    if k <= n <= 21:
        return sign + digits + "0" * (n - k)
    if 0 < n <= 21:
        return sign + digits[:n] + "." + digits[n:]
    if -6 < n <= 0:
        return sign + "0." + "0" * (-n) + digits
    e = n - 1
    exp = ("+" if e >= 0 else "-") + str(abs(e))
    mantissa = digits if k == 1 else digits[0] + "." + digits[1:]
    return sign + mantissa + "e" + exp


def _js_exponential(value: float) -> str:
    """JavaScript's Number.prototype.toExponential() without an argument."""
    sign = "-" if value < 0 else ""
    digits, n = _shortest(abs(value))
    e = n - 1
    mantissa = digits if len(digits) == 1 else digits[0] + "." + digits[1:]
    return sign + mantissa + "e" + ("+" if e >= 0 else "-") + str(abs(e))


def _js_fixed(value: float) -> str:
    """The shortest round-trip digits of a float in plain decimal notation."""
    if value == 0:
        return "0"
    sign = "-" if value < 0 else ""
    digits, n = _shortest(abs(value))
    if n <= 0:
        return sign + "0." + "0" * (-n) + digits
    if n >= len(digits):
        return sign + digits + "0" * (n - len(digits))
    return sign + digits[:n] + "." + digits[n:]


def _format_number(value: float) -> str:
    if not math.isfinite(value):
        raise TypeError(f"JSON cannot encode {js_number_string(value)}")
    return js_number_string(value)


def _iso_string(value: datetime) -> str:
    at = value.astimezone(UTC) if value.tzinfo is not None else value
    return at.strftime("%Y-%m-%dT%H:%M:%S.") + f"{at.microsecond // 1000:03d}Z"


def _sort_key(key: str) -> bytes:
    return key.encode("utf-8", errors="surrogatepass")


def compare_keys(a: str, b: str) -> int:
    """Compare keys by their UTF-8 bytes (the order the other implementations sort map keys in)."""
    left = _sort_key(a)
    right = _sort_key(b)
    return (left > right) - (left < right)


def _encode_object(items: list[tuple[str, Any]], sort_keys: bool, out: list[str]) -> None:
    if sort_keys:
        items = sorted(items, key=lambda item: _sort_key(item[0]))
    out.append("{")
    for index, (key, entry) in enumerate(items):
        if index > 0:
            out.append(",")
        out.append(_encode_string(key))
        out.append(":")
        _encode_into(entry, sort_keys, out)
    out.append("}")


def _encode_into(value: Any, sort_keys: bool, out: list[str]) -> None:
    if value is None:
        out.append("null")
        return
    if isinstance(value, str):
        out.append(_encode_string(value))
        return
    if isinstance(value, bool):
        out.append("true" if value else "false")
        return
    if isinstance(value, Enum):
        _encode_into(value.value, sort_keys, out)
        return
    if isinstance(value, int):
        out.append(str(value))
        return
    if isinstance(value, float):
        out.append(_format_number(value))
        return
    if isinstance(value, JsonNumber):
        out.append(value.text)
        return
    if isinstance(value, Decimal):
        if not value.is_finite():
            raise TypeError(f"JSON cannot encode {value}")
        out.append(str(value))
        return
    if isinstance(value, bytes | bytearray | memoryview):
        out.append(_encode_string(base64.b64encode(bytes(value)).decode("ascii")))
        return
    if isinstance(value, datetime):
        out.append(_encode_string(_iso_string(value)))
        return
    to_json = getattr(value, "to_json", None)
    if callable(to_json) and not isinstance(value, type):
        _encode_into(to_json(), sort_keys, out)
        return
    if isinstance(value, list | tuple):
        out.append("[")
        for index, item in enumerate(value):
            if index > 0:
                out.append(",")
            _encode_into(item, sort_keys, out)
        out.append("]")
        return
    if isinstance(value, Mapping):
        _encode_object([(str(k), v) for k, v in value.items()], sort_keys, out)
        return
    if dataclasses.is_dataclass(value) and not isinstance(value, type):
        items = [(f.name, getattr(value, f.name)) for f in dataclasses.fields(value)]
        _encode_object(items, sort_keys, out)
        return
    if callable(value):
        out.append("null")
        return
    attributes = getattr(value, "__dict__", None)
    if isinstance(attributes, dict):
        _encode_object([(k, v) for k, v in attributes.items() if not k.startswith("_")], sort_keys, out)
        return
    raise TypeError(f"JSON cannot encode {type(value).__name__}")


def encode_json(value: Any, *, sort_keys: bool = True) -> str:
    """Encode a value as compact JSON (keys sorted unless ``sort_keys=False``).

    Dataclasses encode as objects of their fields, objects with a ``to_json()`` method as what it
    returns, bytes as base64 text and datetimes as ISO text (`2026-01-02T03:04:05.000Z`).
    """
    out: list[str] = []
    _encode_into(value, sort_keys, out)
    return "".join(out)


def encode_json_bytes(value: Any, *, sort_keys: bool = True) -> bytes:
    """Encode a value as JSON bytes."""
    return encode_json(value, sort_keys=sort_keys).encode("utf-8", errors="surrogatepass")


def to_value(value: Any) -> Json:
    """The JSON value of anything encodable (encode, then decode)."""
    return decode_json(encode_json(value))


def is_object(value: Any) -> bool:
    """Whether a value is a JSON object (a dict)."""
    return isinstance(value, dict)


class Pointer(NamedTuple):
    """What :func:`pointer` found."""

    found: bool
    value: Any


def pointer(value: Any, path: str) -> Pointer:
    """Resolve a JSON pointer (RFC 6901)."""
    if path == "":
        return Pointer(True, value)
    if not path.startswith("/"):
        return Pointer(False, None)
    current = value
    for raw in path[1:].split("/"):
        token = raw.replace("~1", "/").replace("~0", "~")
        if isinstance(current, list):
            if not token or not all("0" <= c <= "9" for c in token) or (len(token) > 1 and token[0] == "0"):
                return Pointer(False, None)
            index = int(token)
            if index >= len(current):
                return Pointer(False, None)
            current = current[index]
        elif isinstance(current, dict):
            if token not in current:
                return Pointer(False, None)
            current = current[token]
        else:
            return Pointer(False, None)
    return Pointer(True, current)


def text(value: Any, path: str) -> str | None:
    """A scalar at a pointer as text: strings (non-empty), numbers (their text, see
    :func:`number_text`) and booleans. None when missing, null, an object or an empty string."""
    found = pointer(value, path)
    if not found.found:
        return None
    v = found.value
    if isinstance(v, str):
        return None if v == "" else v
    if isinstance(v, JsonNumber):
        return number_text(v)
    if isinstance(v, bool):
        return "true" if v else "false"
    if isinstance(v, int):
        return str(v)
    if isinstance(v, float):
        return number_text(JsonNumber(js_number_string(v)))
    return None


def first_text(value: Any, *paths: str) -> str | None:
    """The first pointer that has text."""
    for path in paths:
        t = text(value, path)
        if t is not None:
            return t
    return None


def value_text(value: Any) -> str:
    """Any value as text: strings as is, null as "", numbers as their text, the rest as JSON."""
    if isinstance(value, str):
        return value
    if value is None:
        return ""
    if isinstance(value, JsonNumber):
        return number_text(value)
    return encode_json(value)


_I64_MIN = -(2**63)
_U64_LIMIT = 2**64


def number_text(n: JsonNumber) -> str:
    """A number's text the way the reference implementation prints it: integers as is, other
    numbers as the shortest float text with at least one decimal (`1.0`, `100.5`), in exponent
    form below 1e-5 or from 1e16 (`1e16`, `1.5e-7`)."""
    t = n.text
    if is_ascii_integer(t):
        # Within i64 or u64, integers print as is.
        big = int(t)
        if _I64_MIN <= big < _U64_LIMIT:
            return t
    try:
        f = float(t)
    except ValueError:
        return t
    if not math.isfinite(f):
        return t
    a = abs(f)
    if a != 0 and (a < 1e-5 or a >= 1e16):
        return _js_exponential(f).replace("e+", "e")
    out = _js_fixed(f)
    if "." not in out:
        out += ".0"
    return out


def to_big_int_value(value: Any) -> int | None:
    """Parse a decimal integer (JSON number, string or int) as int."""
    if isinstance(value, bool):
        return None
    if isinstance(value, int):
        return value
    if isinstance(value, JsonNumber):
        return value.to_big_int()
    if isinstance(value, float) and value.is_integer():
        return int(value)
    if isinstance(value, str) and is_ascii_integer(value.strip()):
        return int(value.strip())
    return None
