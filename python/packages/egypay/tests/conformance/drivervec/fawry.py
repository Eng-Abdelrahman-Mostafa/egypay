"""The fawry driver's signature and status_map functions for the vector runner."""

from __future__ import annotations

from typing import Any

from egypay.drivers.fawry import checkout_string, notification_string, status_of
from egypay.gateway import Item

from ..vectors import int_, money, register_funcs, str_


def _checkout_string(input: dict[str, Any]) -> Any:
    raw_items = input.get("items")
    items: list[Item] = []
    for raw in raw_items if isinstance(raw_items, list) else []:
        item = raw if isinstance(raw, dict) else {}
        items.append(
            Item(
                id=str_(item, "id"),
                name=str_(item, "name"),
                description=None,
                unit_price=money(item.get("unit_price")),
                quantity=int_(item, "quantity") % 2**32,
            )
        )
    return {
        "message": checkout_string(
            str_(input, "merchant_code"),
            str_(input, "reference"),
            str_(input, "profile"),
            str_(input, "return_url"),
            items,
        )
    }


register_funcs(
    "signature.fawry",
    {
        "notification_string": lambda input: {"message": notification_string(input.get("payload"))},
        "checkout_string": _checkout_string,
    },
)

register_funcs("status_map.fawry", {"status_of": lambda input: {"status": status_of(str_(input, "raw"))}})
