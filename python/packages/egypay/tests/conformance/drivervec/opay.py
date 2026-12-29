"""The opay driver's signature and status_map functions for the vector runner."""

from __future__ import annotations

from egypay.drivers.opay import callback_string, sorted_json, status_of
from egypay.signature import hmac_sha3512_hex

from ..vectors import register_funcs, signed, str_

register_funcs(
    "signature.opay",
    {
        "callback_string": lambda input: signed(
            callback_string(input.get("payload")), input, hmac_sha3512_hex
        ),
        "sorted": lambda input: {"json": sorted_json(input.get("value"))},
    },
)

register_funcs(
    "status_map.opay",
    {
        "status_of": lambda input: {"status": status_of(str_(input, "raw"))},
    },
)
