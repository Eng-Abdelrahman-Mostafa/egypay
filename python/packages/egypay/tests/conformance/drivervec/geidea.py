"""The geidea driver's signature and status_map functions for the vector runner."""

from __future__ import annotations

from egypay.drivers.geidea import callback_string, session_signature, status_of
from egypay.signature import hmac_sha256_base64

from ..vectors import register_funcs, signed, str_

register_funcs(
    "signature.geidea",
    {
        "session_signature": lambda input: {
            "signature": session_signature(
                str_(input, "api_password"),
                str_(input, "public_key"),
                str_(input, "amount"),
                str_(input, "currency"),
                str_(input, "reference"),
                str_(input, "timestamp"),
            )
        },
        "callback_string": lambda input: signed(
            callback_string(str_(input, "public_key"), input.get("order"), str_(input, "timestamp")),
            input,
            hmac_sha256_base64,
        ),
    },
)


def _status_of(input: dict[str, object]) -> dict[str, str]:
    status, raw = status_of(input.get("order"))
    return {"status": status, "raw": raw}


register_funcs("status_map.geidea", {"status_of": _status_of})
