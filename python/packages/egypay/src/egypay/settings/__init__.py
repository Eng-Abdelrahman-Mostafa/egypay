"""Reads driver credentials the way a Laravel application stores them with
spatie/laravel-settings: one row per property of a settings group, some payloads encrypted with
Laravel's Crypt facade.

It holds the pure parts of the reader: Laravel encryption (:class:`Crypt`), PHP serialization
(:func:`serialize`, :func:`unserialize`) and the mapping of settings rows to a driver config
(:class:`Credentials`, :class:`CredentialMap`). The rows themselves come from a :class:`Provider`.
"""

from egypay.settings.credentials import (
    Base,
    BaseConfigs,
    CredentialMap,
    Credentials,
    MemoryProvider,
    Provider,
    Value,
    Values,
    looks_encrypted,
    new_credential_map,
    new_credentials,
    new_memory_provider,
    setting_text,
)
from egypay.settings.crypt import (
    Cipher,
    Crypt,
    cipher_key_size,
    crypt_from_env,
    generate_key,
    new_crypt,
    new_crypt_with_cipher,
    parse_cipher,
)
from egypay.settings.json import OrderedMap, decode_ordered_json, json_text
from egypay.settings.php import serialize, unserialize

__all__ = [
    "Base",
    "BaseConfigs",
    "Cipher",
    "CredentialMap",
    "Credentials",
    "Crypt",
    "MemoryProvider",
    "OrderedMap",
    "Provider",
    "Value",
    "Values",
    "cipher_key_size",
    "crypt_from_env",
    "decode_ordered_json",
    "generate_key",
    "json_text",
    "looks_encrypted",
    "new_credential_map",
    "new_credentials",
    "new_crypt",
    "new_crypt_with_cipher",
    "new_memory_provider",
    "parse_cipher",
    "serialize",
    "setting_text",
    "unserialize",
]
