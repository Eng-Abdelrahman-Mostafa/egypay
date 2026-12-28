"""The myfatoorah driver's signature and status_map functions for the vector runner."""

from __future__ import annotations

from typing import Any

from egypay.drivers.myfatoorah import invoice_inquiry, webhook_signature, webhook_signature_string
from egypay.gateway import JsonNumber, JsonObject, PaymentRef

from ..vectors import money, register_funcs, str_

_I64_MAX = 2**63 - 1
_I64_MIN = -(2**63)


def _webhook_signature(input: JsonObject) -> Any:
    n = input.get("code")
    code = n.to_big_int() if isinstance(n, JsonNumber) else None
    if code is None or code > _I64_MAX or code < _I64_MIN:
        raise ValueError("`input.code` must be an integer")
    data = input.get("data")
    out: dict[str, str | None] = {"message": webhook_signature_string(code, data)}
    key = input.get("key")
    if isinstance(key, str):
        out["signature"] = webhook_signature(key, code, data)
    return out


def _invoice_inquiry(input: JsonObject) -> Any:
    provider_reference = input.get("provider_reference")
    payment = PaymentRef(
        reference=str_(input, "reference"),
        provider_reference=provider_reference if isinstance(provider_reference, str) else None,
        transaction_id=None,
        amount=money(input.get("amount")),
        save_card_for=None,
    )
    inquiry = invoice_inquiry("myfatoorah", input.get("invoice"), payment)
    return {"status": inquiry.status, "raw": inquiry.raw_status}


register_funcs("signature.myfatoorah", {"webhook_signature": _webhook_signature})
register_funcs("status_map.myfatoorah", {"invoice_inquiry": _invoice_inquiry})
