"""The settings operations: Laravel Crypt, PHP serialization and settings-backed credentials."""

from __future__ import annotations

from typing import Any

from egypay.gateway import Ctx, DriverConfig, EgypayError, JsonObject
from egypay.settings import (
    CredentialMap,
    Credentials,
    MemoryProvider,
    Value,
    decode_ordered_json,
    looks_encrypted,
    new_crypt,
    serialize,
    unserialize,
)

from ..vectors import Case, error_json, obj, str_


def _config_json(config: DriverConfig) -> JsonObject:
    """A config with its secrets exposed (test values)."""
    return {
        "name": config.name,
        "driver": config.driver,
        "mode": config.mode,
        "credentials": {k: v.expose() for k, v in config.credentials.items()},
        "options": dict(config.options),
    }


def _crypt_decrypt(ctx: Ctx, c: Case) -> JsonObject:
    crypt = new_crypt(str_(c.input, "app_key"))
    payload = str_(c.input, "payload")
    try:
        if c.input.get("serialized") is True:
            return {"value": crypt.decrypt(payload)}
        return {"value": crypt.decrypt_string(payload)}
    except EgypayError as error:
        return error_json(error)


def _php_serialize(ctx: Ctx, c: Case) -> JsonObject:
    # The loaded input keeps the suite file's key order and number texts (json.loads keeps both).
    try:
        return {"serialized": serialize(c.input.get("value"))}
    except EgypayError as error:
        return error_json(error)


def _php_unserialize(ctx: Ctx, c: Case) -> JsonObject:
    try:
        return {"value": unserialize(str_(c.input, "serialized"))}
    except EgypayError as error:
        return error_json(error)


def _credential_map(value: JsonObject) -> CredentialMap:
    m = CredentialMap(str_(value, "group"))
    fields = value.get("fields")
    for f in fields if isinstance(fields, list) else []:
        field: JsonObject = f if isinstance(f, dict) else {}
        key = str_(field, "key")
        prop = str_(field, "property")
        kind = str_(field, "kind")
        if kind == "option":
            m.field(key, prop)
        elif kind == "secret":
            m.secret(key, prop)
        elif kind == "encrypted":
            m.encrypted(key, prop)
        elif kind == "maybe_encrypted":
            m.maybe_encrypted(key, prop)
        else:
            raise ValueError("unknown field kind " + kind)
    if isinstance(value.get("mode"), str):
        m.mode_field(value["mode"])
    if isinstance(value.get("enabled"), str):
        m.enabled_field(value["enabled"])
    if isinstance(value.get("driver"), str):
        m.driver(value["driver"])
    return m


def _credentials(ctx: Ctx, c: Case) -> JsonObject:
    provider = MemoryProvider()
    rows = c.input.get("rows")
    for r in rows if isinstance(rows, list) else []:
        row: JsonObject = r if isinstance(r, dict) else {}
        try:
            value: Any = decode_ordered_json(str_(row, "payload"))
        except ValueError as error:
            raise ValueError(f"payload is not JSON: {error}") from error
        owner = row["owner"] if isinstance(row.get("owner"), str) else ""
        provider.set(owner, str_(row, "group"), str_(row, "name"), Value(value, row.get("locked") is True))
    crypt = new_crypt(str_(c.input, "app_key"))
    name = str_(c.input, "name")
    reader = (
        Credentials(provider)
        .map(name, _credential_map(obj(c.input, "map")))
        .with_crypt(crypt)
        .inherit_central(c.input.get("inherit_central") is True)
    )
    owner = c.input["owner"] if isinstance(c.input.get("owner"), str) else ""
    try:
        return {"result": _config_json(reader.read(ctx, owner, name))}
    except EgypayError as error:
        return error_json(error)


HANDLERS = {
    "crypt.decrypt": _crypt_decrypt,
    "php.serialize": _php_serialize,
    "php.unserialize": _php_unserialize,
    "settings.looks_encrypted": lambda ctx, c: {"encrypted": looks_encrypted(str_(c.input, "value"))},
    "settings.credentials": _credentials,
}
