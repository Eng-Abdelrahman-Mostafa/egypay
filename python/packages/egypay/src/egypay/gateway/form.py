"""application/x-www-form-urlencoded pairs, in order."""

from __future__ import annotations

from dataclasses import dataclass


@dataclass
class QueryPair:
    """One query or form parameter."""

    name: str
    value: str


def pair(name: str, value: str) -> QueryPair:
    return QueryPair(name, value)


def _is_hex(c: int) -> bool:
    return 0x30 <= c <= 0x39 or 0x61 <= c <= 0x66 or 0x41 <= c <= 0x46


def form_decode(s: str) -> str:
    """Decode one form component: '+' is a space; bad escapes are kept as is (WHATWG)."""
    data = s.replace("+", " ").encode("utf-8", errors="surrogatepass")
    out = bytearray()
    i = 0
    while i < len(data):
        c = data[i]
        if c == 0x25 and i + 2 < len(data) and _is_hex(data[i + 1]) and _is_hex(data[i + 2]):
            out.append(int(data[i + 1 : i + 3].decode("ascii"), 16))
            i += 3
            continue
        out.append(c)
        i += 1
    return out.decode("utf-8", errors="replace")


def parse_form(text: str) -> list[QueryPair]:
    """application/x-www-form-urlencoded pairs, in order."""
    out: list[QueryPair] = []
    for part in text.split("&"):
        if part == "":
            continue
        name, eq, value = part.partition("=")
        out.append(QueryPair(form_decode(name), form_decode(value if eq else "")))
    return out


def _form_encode(s: str) -> str:
    out: list[str] = []
    for c in s.encode("utf-8", errors="surrogatepass"):
        if 0x61 <= c <= 0x7A or 0x41 <= c <= 0x5A or 0x30 <= c <= 0x39 or c in (0x2D, 0x2E, 0x5F, 0x2A):
            out.append(chr(c))
        elif c == 0x20:
            out.append("+")
        else:
            out.append(f"%{c:02X}")
    return "".join(out)


def encode_form(pairs: list[QueryPair]) -> str:
    """Encode ordered pairs as application/x-www-form-urlencoded (spaces as '+')."""
    return "&".join(_form_encode(p.name) + "=" + _form_encode(p.value) for p in pairs)
