"""Redaction of credentials from provider payloads and messages."""

from __future__ import annotations

from typing import Any

from egypay.gateway.config import REDACTED
from egypay.gateway.json import JsonNumber

SENSITIVE_KEYS: tuple[str, ...] = (
    "authorization",
    "apikey",
    "secretkey",
    "secret",
    "hmac",
    "hmacsecret",
    "password",
    "apipassword",
    "token",
    "authtoken",
    "paymenttoken",
    "clientsecret",
    "securekey",
    "serverkey",
    "privatekey",
    "publickey",
    "cvv",
    "cvc",
    "cardnumber",
    "pan",
    "cardtoken",
    "carddatatoken",
    "vendorkey",
    "providerkey",
    "signature",
    "securehash",
    "messagesignature",
    "hashkey",
    "hash",
    "sha512",
    "xkashiersignature",
    "myfatoorahsignature",
)


def _normalized_key(key: str) -> str:
    return "".join(ch.lower() for ch in key if ch not in "_-")


def is_sensitive_key(key: str) -> bool:
    """Whether a key's value is always redacted (compared lower case without `_` and `-`)."""
    return _normalized_key(key) in SENSITIVE_KEYS


def redacted_value(value: Any, secrets: list[str]) -> Any:
    """A JSON value with sensitive keys' values and every secret inside strings redacted."""
    if isinstance(value, list):
        return [redacted_value(item, secrets) for item in value]
    if isinstance(value, str):
        return redact_text(value, secrets)
    if isinstance(value, JsonNumber):
        return value
    if isinstance(value, dict):
        out: dict[str, Any] = {}
        for key, entry in value.items():
            out[key] = (
                REDACTED if is_sensitive_key(key) and entry is not None else redacted_value(entry, secrets)
            )
        return out
    return value


def redact_text(text: str, secrets: list[str]) -> str:
    """A text with every secret (four characters or more) replaced."""
    for secret in secrets:
        if len(secret.encode("utf-8", errors="surrogatepass")) >= 4 and secret in text:
            text = text.replace(secret, REDACTED)
    return text
