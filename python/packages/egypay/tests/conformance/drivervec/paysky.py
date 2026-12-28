"""The paysky driver's signature functions for the vector runner."""

from __future__ import annotations

from egypay.drivers.paysky import secure_hash

from ..vectors import register_funcs, str_, string_map

register_funcs(
    "signature.paysky",
    {
        "secure_hash": lambda input: {
            "signature": secure_hash(str_(input, "secret_hex"), string_map(input, "fields"))
        },
    },
)
