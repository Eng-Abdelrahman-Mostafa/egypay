"""The stripe driver's signature function for the vector runner."""

from __future__ import annotations

from typing import Any

from egypay.drivers.stripe import verify_signature
from egypay.gateway import Code, Ctx, EgypayError, Json, JsonObject, is_object

from ..vectors import Case, bytes_, register_handlers, str_


def _verification_result(error: BaseException | None) -> str:
    """A verification outcome named the way the signature suites do."""
    if error is None:
        return "verified"
    if isinstance(error, EgypayError):
        match error.code:
            case Code.MISSING_SIGNATURE:
                return "missing_signature"
            case Code.INVALID_SIGNATURE:
                return "invalid_signature"
            case Code.STALE_CALLBACK:
                return "stale"
    return "unexpected error: " + str(error)


def _expects(expected: Json, key: str) -> bool:
    return is_object(expected) and key in expected


def _stripe_signature(c: Case) -> JsonObject:
    """Verify a Stripe-Signature header: {result, signed_at?}."""
    input = c.input
    secrets = [s for s in input.get("secrets") or [] if isinstance(s, str)]
    header = input["header"] if isinstance(input.get("header"), str) else None
    now = int(str_(input, "now"))
    tolerance = int(str_(input, "tolerance"))
    signed_at = 0
    error: BaseException | None = None
    try:
        signed_at = verify_signature(
            "stripe", header, bytes_(input.get("payload_base64")), secrets, now, tolerance
        )
    except Exception as e:
        error = e
    out: JsonObject = {"result": _verification_result(error)}
    if error is None and _expects(c.expected, "signed_at"):
        out["signed_at"] = str(signed_at)
    return out


def _handler(ctx: Ctx, c: Case) -> Any:
    return _stripe_signature(c)


register_handlers({"signature.stripe": _handler})
