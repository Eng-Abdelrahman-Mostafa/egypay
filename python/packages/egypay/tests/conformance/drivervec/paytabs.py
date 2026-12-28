"""The paytabs driver's signature and status_map functions for the vector runner."""

from __future__ import annotations

from egypay.drivers.paytabs import return_string, status_of
from egypay.signature import hmac_sha256_hex

from ..vectors import bytes_, register_funcs, signed, str_, string_map

register_funcs(
    "signature.paytabs",
    {
        "return_string": lambda input: signed(
            return_string(string_map(input, "fields")), input, hmac_sha256_hex
        ),
        "ipn": lambda input: {"signature": hmac_sha256_hex(str_(input, "key"), bytes_(input.get("body")))},
    },
)

register_funcs(
    "status_map.paytabs",
    {
        "status_of": lambda input: {
            "status": status_of(str_(input, "response_status"), str_(input, "tran_type"))
        },
    },
)
