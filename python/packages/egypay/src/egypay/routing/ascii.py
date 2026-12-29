"""Case handling is ASCII-only, like the reference: codes and method names are ASCII, and a
non-ASCII letter never folds into one. Also the small set helpers the routing files share.
"""

from __future__ import annotations

import re
from collections.abc import Iterable, Sequence
from typing import Any

from egypay.gateway._strings import js_trim

_UPPER = str.maketrans("abcdefghijklmnopqrstuvwxyz", "ABCDEFGHIJKLMNOPQRSTUVWXYZ")
_LOWER = str.maketrans("ABCDEFGHIJKLMNOPQRSTUVWXYZ", "abcdefghijklmnopqrstuvwxyz")


def ascii_upper(s: str) -> str:
    """ASCII upper case."""
    return s.translate(_UPPER)


def ascii_lower(s: str) -> str:
    """ASCII lower case."""
    return s.translate(_LOWER)


def ascii_equal_fold(a: str, b: str) -> bool:
    """ASCII case-insensitive equality."""
    return len(a) == len(b) and ascii_lower(a) == ascii_lower(b)


def trim_space(s: str) -> str:
    """White space trimmed from both ends."""
    return js_trim(s)


def utf8_key(s: str) -> bytes:
    """The sort key of a string: its UTF-8 bytes."""
    return s.encode("utf-8", errors="surrogatepass")


def sort_strings(items: list[str]) -> None:
    """Sorts strings in place by their UTF-8 bytes."""
    items.sort(key=utf8_key)


def sorted_set(items: Iterable[str]) -> list[str]:
    """Items sorted by their UTF-8 bytes and de-duplicated (a new list)."""
    out = list(items)
    sort_strings(out)
    return [item for i, item in enumerate(out) if i == 0 or item != out[i - 1]]


def contains(items: Sequence[str] | None, item: str) -> bool:
    """Whether items holds item."""
    return items is not None and item in items


def has_key(o: Any, key: str) -> bool:
    """Whether a JSON object has the key."""
    return isinstance(o, dict) and key in o


def byte_length(s: str) -> int:
    """The byte length of a string as UTF-8."""
    return len(s.encode("utf-8", errors="surrogatepass"))


_I64_MAX = 2**63 - 1
_I64_MIN = -(2**63)
_SIGNED = re.compile(r"[+-]?[0-9]+", re.ASCII)
_DIGITS = re.compile(r"[0-9]+", re.ASCII)


def parse_int64(text: str) -> int | None:
    """Go's strconv.ParseInt(text, 10, 64): an optional sign and ASCII digits, in range."""
    if not _SIGNED.fullmatch(text):
        return None
    v = int(text)
    return None if v > _I64_MAX or v < _I64_MIN else v


def parse_uint(text: str, bits: int) -> int | None:
    """Go's strconv.ParseUint(text, 10, bits)."""
    if not _DIGITS.fullmatch(text):
        return None
    v = int(text)
    return None if v >= 1 << bits else v
