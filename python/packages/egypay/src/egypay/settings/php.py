"""PHP serialize() and a safe unserialize() for scalars and arrays."""

from __future__ import annotations

import math
import re
from typing import Any

from egypay.gateway.errors import EgypayError, err_config
from egypay.settings.json import format_float, number_of, plain_float


def serialize(value: Any) -> str:
    """Serialize a value as PHP's serialize() would: strings (`s:<bytes>:"...";`), integers,
    floats, booleans, null and arrays.

    It takes None, bool, str, JsonNumber, int, float, lists (and tuples) and dicts (keys in the
    dict's order). A JSON number is an integer when it is a whole number in the signed 64-bit
    range, a float otherwise; an int is an integer and a float a float. Any other value, NaN or an
    infinity is a config error.
    """
    out: list[str] = []
    _serialize_into(out, value)
    return "".join(out)


def _serialize_into(out: list[str], value: Any) -> None:
    if value is None:
        out.append("N;")
        return
    if isinstance(value, bool):
        out.append("b:1;" if value else "b:0;")
        return
    if isinstance(value, str):
        _serialize_string(out, value)
        return
    if isinstance(value, (list, tuple)):
        out.append(f"a:{len(value)}:{{")
        for i, item in enumerate(value):
            out.append(f"i:{i};")
            _serialize_into(out, item)
        out.append("}")
        return
    if isinstance(value, dict):
        out.append(f"a:{len(value)}:{{")
        for key, item in value.items():
            if not isinstance(key, str):
                raise err_config(f"a {type(key).__name__} array key can't be serialized")
            _serialize_string(out, key)
            _serialize_into(out, item)
        out.append("}")
        return
    n = number_of(value)
    if n is not None:
        if n.invalid:
            raise err_config(f"{value} can't be serialized")
        if n.is_int:
            out.append(f"i:{n.int};")
        else:
            out.append(f"d:{plain_float(n.float)};")
        return
    raise err_config(f"a {type(value).__name__} can't be serialized")


def _serialize_string(out: list[str], s: str) -> None:
    out.append(f's:{len(s.encode("utf-8", errors="surrogatepass"))}:"{s}";')


def unserialize(input: str) -> Any:
    """Unserialize a PHP serialize() string holding a scalar or an array of scalars and arrays.

    It returns None, bool, int (integers), float (floats), str, a list for an array whose keys are
    0..n-1 in order, and a dict for any other array (keys as text, in order).

    Objects (O:, C:) and references are refused: unserializing them is how PHP object injection
    works, and a settings value never needs one. Malformed input, trailing bytes, invalid UTF-8 or
    arrays nested deeper than 32 are config errors as well. Lengths and offsets are in bytes.
    """
    p = _PhpParser(input.encode("utf-8", errors="surrogatepass"))
    value = p.value()
    if p.at != len(p.data):
        raise p.error("trailing data")
    return value


_I64_MIN = -(2**63)
_I64_MAX = 2**63 - 1
_INTEGER = re.compile(r"[+-]?[0-9]+")
_FLOAT = re.compile(r"[+-]?(?:[0-9]+\.?[0-9]*|\.[0-9]+)(?:[eE][+-]?[0-9]+)?")
_SPECIAL = re.compile(r"[+-]?(?:inf|infinity|nan)", re.IGNORECASE)


def _parse_float(text: str) -> float | None:
    """A decimal float parser's view of text (digits, a point, an exponent, inf, nan)."""
    if re.search(r"[_xXpP]", text):
        return None
    if _FLOAT.fullmatch(text):
        return float(text)
    if _SPECIAL.fullmatch(text):
        if "nan" in text.lower():
            return math.nan
        return -math.inf if text.startswith("-") else math.inf
    return None


def _utf8(data: bytes) -> str | None:
    try:
        return data.decode("utf-8")
    except UnicodeDecodeError:
        return None


class _PhpParser:
    def __init__(self, data: bytes) -> None:
        self.data = data
        self.at = 0
        self.depth = 0

    def error(self, what: str) -> EgypayError:
        return err_config(f"invalid PHP serialized value at byte {self.at}: {what}")

    def expect(self, c: str) -> None:
        if self.at < len(self.data) and self.data[self.at] == ord(c):
            self.at += 1
            return
        raise self.error(f"expected `{c}`")

    def until(self, end: str) -> str:
        start = self.at
        i = self.data.find(end.encode("ascii"), start)
        if i < 0:
            raise self.error(f"missing `{end}`")
        self.at = i + 1
        text = _utf8(self.data[start:i])
        if text is None:
            raise self.error("not UTF-8")
        return text

    def integer(self, end: str) -> int:
        text = self.until(end)
        if len(text) <= 100 and _INTEGER.fullmatch(text):
            n = int(text)
            if _I64_MIN <= n <= _I64_MAX:
                return n
        raise self.error(f"`{text}` is not an integer")

    def value(self) -> Any:
        if self.at >= len(self.data):
            raise self.error("unexpected end")
        tag = chr(self.data[self.at])
        self.at += 1
        match tag:
            case "N":
                self.expect(";")
                return None
            case "b":
                self.expect(":")
                n = self.integer(";")
                if n == 0:
                    return False
                if n == 1:
                    return True
                raise self.error("a boolean is 0 or 1")
            case "i":
                self.expect(":")
                return self.integer(";")
            case "d":
                self.expect(":")
                text = self.until(";")
                f = _parse_float(text)
                if f is None:
                    raise self.error(f"`{text}` is not a float")
                if not math.isfinite(f):
                    raise self.error("a float that JSON can't hold")
                return f
            case "s":
                self.expect(":")
                length = self.integer(":")
                if length < 0:
                    raise self.error("negative string length")
                self.expect('"')
                if length > len(self.data) - self.at:
                    raise self.error("string longer than the input")
                end = self.at + length
                string = _utf8(self.data[self.at : end])
                if string is None:
                    raise self.error("string is not UTF-8")
                self.at = end
                self.expect('"')
                self.expect(";")
                return string
            case "a":
                self.depth += 1
                if self.depth > 32:
                    raise self.error("nested too deeply")
                self.expect(":")
                count = self.integer(":")
                if count < 0:
                    raise self.error("negative array length")
                self.expect("{")
                entries: list[tuple[str, Any]] = []
                for _ in range(count):
                    k = self.value()
                    if isinstance(k, bool) or k is None:
                        raise self.error("array keys are integers or strings")
                    if isinstance(k, int):
                        key = str(k)
                    elif isinstance(k, float):
                        key = format_float(k)
                    elif isinstance(k, str):
                        key = k
                    else:
                        raise self.error("array keys are integers or strings")
                    entries.append((key, self.value()))
                self.expect("}")
                self.depth -= 1
                if all(key == str(i) for i, (key, _v) in enumerate(entries)):
                    return [v for _k, v in entries]
                # A repeated key keeps its first position and its last value.
                m: dict[str, Any] = {}
                for key, v in entries:
                    m[key] = v
                return m
            case "O" | "C" | "r" | "R" | "E":
                raise self.error("objects and references are refused")
        raise self.error(f"unknown type `{tag}`")
