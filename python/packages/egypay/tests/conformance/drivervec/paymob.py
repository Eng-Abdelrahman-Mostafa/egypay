"""The paymob driver's signature and status_map functions for the vector runner."""

from __future__ import annotations

from typing import Any

from egypay.drivers.paymob import return_hmac_string, transaction_hmac_string, transaction_status
from egypay.signature import hmac_sha512_hex

from ..vectors import register_funcs, signed, string_map


def _transaction_status(input: dict[str, Any]) -> Any:
    status, raw = transaction_status(input.get("obj"))
    return {"status": status, "raw": raw}


register_funcs(
    "signature.paymob",
    {
        "transaction_hmac_string": lambda input: signed(
            transaction_hmac_string(input.get("obj")), input, hmac_sha512_hex
        ),
        "return_hmac_string": lambda input: signed(
            return_hmac_string(string_map(input, "query")), input, hmac_sha512_hex
        ),
    },
)

register_funcs("status_map.paymob", {"transaction_status": _transaction_status})
