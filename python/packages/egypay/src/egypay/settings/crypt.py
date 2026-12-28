"""Laravel's Crypt facade: AES-CBC with an HMAC-SHA256 MAC (or AES-GCM) in a base64 JSON envelope."""

from __future__ import annotations

import base64
import binascii
import hashlib
import hmac
import json as _json
import os
import re
import secrets
from collections.abc import Callable
from dataclasses import dataclass
from enum import StrEnum
from typing import Any

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives import padding
from cryptography.hazmat.primitives.ciphers import Cipher as _AesCipher
from cryptography.hazmat.primitives.ciphers import algorithms, modes
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from egypay.gateway.errors import err_config
from egypay.settings.json import trim_space
from egypay.settings.php import serialize, unserialize


class Cipher(StrEnum):
    """The ciphers Laravel's encrypter supports."""

    AES128CBC = "aes-128-cbc"
    AES256CBC = "aes-256-cbc"
    """Laravel's default cipher."""
    AES128GCM = "aes-128-gcm"
    AES256GCM = "aes-256-gcm"


def parse_cipher(name: str) -> Cipher:
    """Parse a cipher name (any case), as APP_CIPHER holds it."""
    c = name.lower()
    for cipher in Cipher:
        if cipher.value == c:
            return cipher
    raise err_config(
        f"the cipher `{name}` isn't supported; supported ciphers are: "
        "aes-128-cbc, aes-256-cbc, aes-128-gcm, aes-256-gcm"
    )


def cipher_key_size(c: Cipher) -> int:
    """The cipher's key length in bytes."""
    return 16 if c in (Cipher.AES128CBC, Cipher.AES128GCM) else 32


def _is_aead(c: Cipher) -> bool:
    return c in (Cipher.AES128GCM, Cipher.AES256GCM)


def _iv_size(c: Cipher) -> int:
    return 12 if _is_aead(c) else 16


_BASE64 = re.compile(r"[A-Za-z0-9+/]*={0,2}")


def _strict_base64(text: str) -> bytes | None:
    """Strict standard padded base64, refusing line breaks and non-canonical padding bits."""
    if not _BASE64.fullmatch(text) or len(text) % 4 != 0:
        return None
    try:
        out = base64.b64decode(text, validate=True)
    except (binascii.Error, ValueError):
        return None
    return out if base64.b64encode(out).decode("ascii") == text else None


class _KeyError(Exception):
    pass


def _parse_key(c: Cipher, key: str) -> bytes:
    raw = key.encode("utf-8", errors="surrogatepass")
    if key.startswith("base64:"):
        decoded = _strict_base64(key[7:])
        if decoded is None:
            raise _KeyError("the application encryption key isn't valid base64")
        raw = decoded
    if len(raw) != cipher_key_size(c):
        raise _KeyError(
            f"the application encryption key is {len(raw)} bytes, but {c.value.upper()} needs "
            f"{cipher_key_size(c)}"
        )
    return raw


# Laravel's own decrypt messages, kept word for word.
_INVALID_PAYLOAD = "The payload is invalid."
_INVALID_MAC = "The MAC is invalid."
_FAILED = "Could not decrypt the data."


class _DecryptError(Exception):
    pass


@dataclass(frozen=True)
class _Envelope:
    iv: str
    value: str
    mac: str
    tag: str


def _reject_constant(name: str) -> Any:
    raise ValueError(name)


def _decode_envelope(payload: str) -> _Envelope | None:
    """Read base64(json({"iv", "value", "mac", "tag"})): iv, value and mac required strings, tag
    optional."""
    data = _strict_base64(trim_space(payload))
    if data is None:
        return None
    try:
        fields = _json.loads(data.decode("utf-8", errors="replace"), parse_constant=_reject_constant)
    except (ValueError, RecursionError):
        return None
    if not isinstance(fields, dict):
        return None

    def string(name: str, required: bool) -> str | None:
        if name not in fields:
            return None if required else ""
        v = fields[name]
        return v if isinstance(v, str) else None

    iv = string("iv", True)
    value = string("value", True)
    mac = string("mac", True)
    tag = string("tag", False)
    if iv is None or value is None or mac is None or tag is None:
        return None
    return _Envelope(iv, value, mac, tag)


def _sign(key: bytes, *parts: str) -> bytes:
    h = hmac.new(key, digestmod=hashlib.sha256)
    for p in parts:
        h.update(p.encode("utf-8", errors="surrogatepass"))
    return h.digest()


def _cbc_decrypt(key: bytes, iv: bytes, ciphertext: bytes) -> bytes | None:
    """Decrypt and remove PKCS#7 padding; None for a bad length or padding."""
    if len(ciphertext) == 0 or len(ciphertext) % 16 != 0:
        return None
    decryptor = _AesCipher(algorithms.AES(key), modes.CBC(iv)).decryptor()
    out = decryptor.update(ciphertext) + decryptor.finalize()
    pad = out[-1]
    if pad == 0 or pad > 16:
        return None
    if any(b != pad for b in out[len(out) - pad :]):
        return None
    return out[: len(out) - pad]


_HEX = re.compile(r"(?:[0-9a-fA-F]{2})*")


class Crypt:
    """Decrypts (and encrypts) values the way Laravel's Crypt facade does.

    Crypt::encrypt($value) serializes the value with PHP's serialize() and encrypts it with the
    application key: AES-256-CBC (or the configured cipher) with a random IV, a SHA-256 HMAC over
    base64(iv) . base64(ciphertext), and the envelope base64(json({"iv", "value", "mac", "tag"})).
    Crypt::encryptString($value) skips the serialization. spatie/laravel-settings stores encrypted
    properties with Crypt::encrypt.

    Decryption tries the current key first and then each previous key (key rotation); encryption
    always uses the current key.
    """

    __slots__ = ("_cipher", "_keys")

    def __init__(self, keys: list[bytes], cipher: Cipher) -> None:
        """Internal: use :func:`new_crypt` / :func:`new_crypt_with_cipher`."""
        self._keys = keys
        self._cipher = cipher

    @staticmethod
    def create(key: str, cipher: Cipher | str, previous: list[str]) -> Crypt:
        """Internal: use :func:`new_crypt` / :func:`new_crypt_with_cipher`."""
        c = parse_cipher(str(cipher))
        try:
            current = _parse_key(c, key)
        except _KeyError as error:
            raise err_config(f"invalid encryption key: {error}") from None
        keys = [current]
        for i, p in enumerate(previous):
            try:
                keys.append(_parse_key(c, p))
            except _KeyError:
                raise err_config(
                    f"invalid encryption key: key {i + 1} of `APP_PREVIOUS_KEYS` isn't a valid "
                    f"{c.value.upper()} key"
                ) from None
        return Crypt(keys, c)

    def cipher(self) -> Cipher:
        """The cipher in use."""
        return self._cipher

    def __str__(self) -> str:
        """Names the cipher, never the keys."""
        return f"Crypt({self._cipher.value.upper()})"

    def __repr__(self) -> str:
        return str(self)

    def to_json(self) -> str:
        return str(self)

    def decrypt(self, payload: str) -> Any:
        """Decrypt a Crypt::encrypt payload and unserialize the PHP value inside (see
        :func:`egypay.settings.php.unserialize` for the values it returns).

        An invalid payload, one tampered with (bad MAC) or encrypted with another key, or one
        holding a PHP value other than a scalar or an array of scalars and arrays, is a config
        error.
        """
        return unserialize(self.decrypt_string(payload))

    def decrypt_string(self, payload: str) -> str:
        """Decrypt a Crypt::encryptString payload. Errors as :meth:`decrypt`."""
        try:
            return self._decrypt(payload)
        except _DecryptError as error:
            raise err_config(f"cannot decrypt a value: {error}") from None

    def encrypt(self, value: Any) -> str:
        """Encrypt like Crypt::encrypt($value): see :func:`egypay.settings.php.serialize` for the
        values it takes."""
        return self.encrypt_string(serialize(value))

    def encrypt_string(self, value: str) -> str:
        """Encrypt like Crypt::encryptString($value)."""
        c = self._cipher
        iv = secrets.token_bytes(_iv_size(c))
        key = self._keys[0]
        data = value.encode("utf-8", errors="surrogatepass")
        tag = b""
        if _is_aead(c):
            sealed = AESGCM(key).encrypt(iv, data, None)
            ciphertext, tag = sealed[:-16], sealed[-16:]
        else:
            padder = padding.PKCS7(128).padder()
            padded = padder.update(data) + padder.finalize()
            encryptor = _AesCipher(algorithms.AES(key), modes.CBC(iv)).encryptor()
            ciphertext = encryptor.update(padded) + encryptor.finalize()
        iv_text = base64.b64encode(iv).decode("ascii")
        value_text = base64.b64encode(ciphertext).decode("ascii")
        mac = "" if _is_aead(c) else _sign(key, iv_text, value_text).hex()
        envelope = _json.dumps(
            {
                "iv": iv_text,
                "value": value_text,
                "mac": mac,
                "tag": base64.b64encode(tag).decode("ascii"),
            },
            separators=(",", ":"),
        )
        return base64.b64encode(envelope.encode("utf-8")).decode("ascii")

    def _decrypt(self, payload: str) -> str:
        c = self._cipher
        e = _decode_envelope(payload)
        if e is None:
            raise _DecryptError(_INVALID_PAYLOAD)
        iv = _strict_base64(e.iv)
        ciphertext = _strict_base64(e.value)
        tag = _strict_base64(e.tag)
        if iv is None or ciphertext is None or tag is None or len(iv) != _iv_size(c):
            raise _DecryptError(_INVALID_PAYLOAD)
        plain: bytes | None = None
        if _is_aead(c):
            if len(tag) != 16:
                raise _DecryptError(_FAILED)
            for key in self._keys:
                try:
                    plain = AESGCM(key).decrypt(iv, ciphertext + tag, None)
                    break
                except InvalidTag:
                    continue
            if plain is None:
                raise _DecryptError(_FAILED)
        else:
            if len(tag) != 0:
                raise _DecryptError(_FAILED)
            found: bytes | None = None
            if _HEX.fullmatch(e.mac):
                mac = bytes.fromhex(e.mac)
                for k in self._keys:
                    if hmac.compare_digest(_sign(k, e.iv, e.value), mac):
                        found = k
                        break
            if found is None:
                raise _DecryptError(_INVALID_MAC)
            plain = _cbc_decrypt(found, iv, ciphertext)
            if plain is None:
                raise _DecryptError(_FAILED)
        try:
            return plain.decode("utf-8")
        except UnicodeDecodeError:
            raise _DecryptError(_FAILED) from None


def new_crypt(key: str, *previous: str) -> Crypt:
    """A Crypt with key (base64:... as in APP_KEY, or the raw key) and AES-256-CBC, Laravel's
    default cipher. previous are older keys still accepted for decryption. A key of the wrong size
    or with bad base64 is a config error."""
    return Crypt.create(key, Cipher.AES256CBC, list(previous))


def new_crypt_with_cipher(key: str, cipher: Cipher | str, *previous: str) -> Crypt:
    """A Crypt with key, cipher and previous keys."""
    return Crypt.create(key, cipher, list(previous))


def crypt_from_env(env: Callable[[str], str | None] = os.environ.get) -> Crypt:
    """The application's Crypt: APP_KEY, APP_PREVIOUS_KEYS (comma-separated) and APP_CIPHER
    (default aes-256-cbc). No key is a config error."""
    key = env("APP_KEY") or ""
    if key == "":
        raise err_config(
            "the application key can't be used: no application encryption key has been specified"
        )
    c = Cipher.AES256CBC
    name = trim_space(env("APP_CIPHER") or "")
    if name != "":
        c = parse_cipher(name)
    previous: list[str] = []
    for p in (env("APP_PREVIOUS_KEYS") or "").split(","):
        t = trim_space(p)
        if t != "":
            previous.append(t)
    return Crypt.create(key, c, previous)


def generate_key(c: Cipher) -> str:
    """A new random key for the cipher, as base64:...."""
    return "base64:" + base64.b64encode(secrets.token_bytes(cipher_key_size(c))).decode("ascii")
