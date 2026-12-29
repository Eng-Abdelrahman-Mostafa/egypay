"""The fawaterak driver's signature functions for the vector runner."""

from __future__ import annotations

from egypay.drivers.fawaterak import expiry_hash_string, paid_hash_string
from egypay.signature import hmac_sha256_hex

from ..vectors import register_funcs, signed, str_

register_funcs(
    "signature.fawaterak",
    {
        "paid_hash_string": lambda input: signed(
            paid_hash_string(
                str_(input, "invoice_id"), str_(input, "invoice_key"), str_(input, "payment_method")
            ),
            input,
            hmac_sha256_hex,
        ),
        "expiry_hash_string": lambda input: signed(
            expiry_hash_string(str_(input, "reference_id"), str_(input, "payment_method")),
            input,
            hmac_sha256_hex,
        ),
    },
)
