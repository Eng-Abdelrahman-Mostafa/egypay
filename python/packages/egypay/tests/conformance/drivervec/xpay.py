"""The xpay driver's signature and status_map functions for the vector runner."""

from __future__ import annotations

import re
from typing import Any

from egypay.drivers.xpay import (
    parse_signature_header,
    session_status,
    signature_header_for,
    signed_payload,
)

from ..vectors import bytes_, register_funcs, str_


def _signature_header(input: dict[str, Any]) -> dict[str, Any]:
    t = str_(input, "timestamp")
    if not re.fullmatch(r"[+-]?[0-9]+", t):
        raise ValueError("`timestamp` must be an integer")
    return {"header": signature_header_for(str_(input, "secret"), int(t), bytes_(input.get("body")))}


def _signed_payload(input: dict[str, Any]) -> dict[str, Any]:
    payload = signed_payload(str_(input, "timestamp"), bytes_(input.get("body")))
    return {"payload": payload.decode("utf-8", errors="replace")}


def _parse_signature_header(input: dict[str, Any]) -> dict[str, Any]:
    parsed = parse_signature_header(str_(input, "header"))
    if parsed is None:
        return {"parsed": None}
    return {"parsed": {"timestamp": parsed.timestamp, "v1": parsed.signatures}}


register_funcs(
    "signature.xpay",
    {
        "signature_header": _signature_header,
        "signed_payload": _signed_payload,
        "parse_signature_header": _parse_signature_header,
    },
)

register_funcs(
    "status_map.xpay",
    {
        "session_status": lambda input: {
            "status": session_status(str_(input, "status"), str_(input, "payment_status"))
        },
    },
)
