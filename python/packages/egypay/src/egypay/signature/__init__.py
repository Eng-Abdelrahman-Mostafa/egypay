"""The digests, encodings and constant-time comparisons drivers sign and verify with."""

from __future__ import annotations

import base64
import hashlib
import hmac as _hmac
from typing import TypeAlias

from egypay.gateway._strings import js_trim

Bytes: TypeAlias = bytes | bytearray | memoryview | str


def _b(v: Bytes) -> bytes:
    return v.encode("utf-8", errors="surrogatepass") if isinstance(v, str) else bytes(v)


def _mac(algorithm: str, key: Bytes, message: Bytes) -> bytes:
    return _hmac.new(_b(key), _b(message), algorithm).digest()


def hmac_sha256(key: Bytes, message: Bytes) -> bytes:
    return _mac("sha256", key, message)


def hmac_sha256_hex(key: Bytes, message: Bytes) -> str:
    return hmac_sha256(key, message).hex()


def hmac_sha256_base64(key: Bytes, message: Bytes) -> str:
    return base64.b64encode(hmac_sha256(key, message)).decode("ascii")


def hmac_sha512_hex(key: Bytes, message: Bytes) -> str:
    return _mac("sha512", key, message).hex()


def hmac_sha3512_hex(key: Bytes, message: Bytes) -> str:
    return _mac("sha3_512", key, message).hex()


def sha256_hex(message: Bytes) -> str:
    return hashlib.sha256(_b(message)).hexdigest()


def constant_time_eq(a: Bytes, c: Bytes) -> bool:
    """Byte-equal in constant time (for equal lengths)."""
    left = _b(a)
    right = _b(c)
    return len(left) == len(right) and _hmac.compare_digest(left, right)


def hex_eq(expected: str, received: str) -> bool:
    """Hex digests equal, case- and whitespace-insensitive; an empty received value never matches."""
    e = js_trim(expected).lower()
    r = js_trim(received).lower()
    return r != "" and constant_time_eq(e, r)


def exact_eq(expected: str, received: str) -> bool:
    """Exact equality (received trimmed); an empty received value never matches."""
    r = js_trim(received)
    return r != "" and constant_time_eq(expected, r)


def _is_alnum(c: int) -> bool:
    return 0x30 <= c <= 0x39 or 0x61 <= c <= 0x7A or 0x41 <= c <= 0x5A


def rfc3986(value: str) -> str:
    """RFC 3986 percent-encoding of the UTF-8 bytes (unreserved characters kept)."""
    out: list[str] = []
    for c in _b(value):
        out.append(chr(c) if _is_alnum(c) or c in (0x2D, 0x5F, 0x2E, 0x7E) else f"%{c:02X}")
    return "".join(out)


def php_url_encode(value: str) -> str:
    """PHP's urlencode(): spaces as '+', `-_.` and alphanumerics kept."""
    out: list[str] = []
    for c in _b(value):
        if _is_alnum(c) or c in (0x2D, 0x5F, 0x2E):
            out.append(chr(c))
        elif c == 0x20:
            out.append("+")
        else:
            out.append(f"%{c:02X}")
    return "".join(out)
