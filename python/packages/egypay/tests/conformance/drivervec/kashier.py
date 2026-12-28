"""The kashier driver's signature and status_map functions for the vector runner."""

from __future__ import annotations

from egypay.drivers.kashier import (
    operation_status,
    order_hash,
    status_of,
    tokenization_hash,
    webhook_signature_string,
)
from egypay.signature import hmac_sha256_hex

from ..vectors import opt_str, register_funcs, signed, str_

register_funcs(
    "signature.kashier",
    {
        "order_hash": lambda input: {
            "signature": order_hash(
                str_(input, "api_key"),
                str_(input, "merchant_id"),
                str_(input, "order"),
                str_(input, "amount"),
                str_(input, "currency"),
                opt_str(input, "customer_reference"),
            )
        },
        "tokenization_hash": lambda input: {
            "signature": tokenization_hash(
                str_(input, "api_key"), str_(input, "merchant_id"), str_(input, "customer_reference")
            )
        },
        "webhook_signature_string": lambda input: signed(
            webhook_signature_string(input.get("data")), input, hmac_sha256_hex
        ),
    },
)

register_funcs(
    "status_map.kashier",
    {
        "status_of": lambda input: {"status": status_of(str_(input, "raw"))},
        "operation_status": lambda input: {"operation_status": operation_status(input.get("body"))},
    },
)
