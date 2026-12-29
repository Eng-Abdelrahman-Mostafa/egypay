"""Port of go/scenarios_rules_zero_test.go (S-RULE-013: with no rules, routing is exactly 0.2's)."""

from __future__ import annotations

import json
from collections.abc import Callable
from pathlib import Path
from typing import Any

import pytest
from egypay.config import Config, from_env, map_env
from egypay.drivers.fake import TEST_SECRET
from egypay.fees import fixed, new_schedule, percent_bps
from egypay.gateway.checkout import new_checkout_request
from egypay.gateway.errors import err_connection_refused
from egypay.gateway.json import encode_json
from egypay.gateway.method import card, method_json
from egypay.gateway.money import Money, egp
from egypay.intents import GatewayOption, Selection, new_selection
from egypay.payments import StartedPayment
from egypay.testing.egypaytest import Harness, engines, env

from scenarios.helpers import merge_env, usd

ZERO_RULES_PIN = Path(__file__).resolve().parents[5] / "rust" / "tests" / "fixtures" / "zero_rules_0_2.json"
"""The record of the 0.2 routing code (before routing rules existed), shared with the Rust test that
wrote it."""


def zero_rules_area() -> Config:
    return from_env(
        map_env(
            merge_env(
                env(),
                {
                    "EGYPAY_DRIVERS": "backup,spare,extra",
                    "EGYPAY_BACKUP_DRIVER": "fake",
                    "EGYPAY_BACKUP_SECRET": TEST_SECRET,
                    "EGYPAY_BACKUP_LABEL": "Backup cards",
                    "EGYPAY_BACKUP_MAX_MINOR": "30000",
                    "EGYPAY_SPARE_DRIVER": "fake",
                    "EGYPAY_SPARE_SECRET": TEST_SECRET,
                    "EGYPAY_SPARE_ENABLED": "false",
                    "EGYPAY_EXTRA_DRIVER": "fake",
                    "EGYPAY_EXTRA_SECRET": TEST_SECRET,
                    "EGYPAY_EXTRA_METHODS": "card",
                    "EGYPAY_ROUTE": "fake,backup",
                },
            )
        )
    )


def option_record(o: GatewayOption) -> dict[str, Any]:
    return {
        "gateway": o.gateway,
        "driver": o.driver,
        "label": o.label,
        "logo": o.logo,
        "method": o.method,
        "total": o.total,
        "surcharge": o.surcharge,
        "fees": o.fees,
        "min": o.min,
        "max": o.max,
        "available": o.available,
        "reason": o.reason,
        "provider_method": None if o.provider_method is None else method_json(o.provider_method),
        "provider_charge": o.provider_charge,
        "provider_label": o.provider_label,
    }


def started_record(fn: Callable[[], StartedPayment]) -> dict[str, Any]:
    try:
        started = fn()
    except Exception as error:
        return {"error": str(error)}
    return {
        "provider": started.payment.provider,
        "amount": started.payment.amount,
        "method": None if started.payment.method is None else method_json(started.payment.method),
        "replayed": started.replayed,
        "skipped": [
            {"gateway": s.gateway, "reason": s.reason, "stored": s.reference is not None}
            for s in started.skipped
        ],
    }


def normalized(value: Any) -> Any:
    """A record by its JSON form."""
    return json.loads(encode_json(value))


@pytest.mark.scenario("S-RULE-013")
def test_s_rule_013_zero_rules_reproduce_0_2() -> None:
    expected: dict[str, Any] = json.loads(ZERO_RULES_PIN.read_text(encoding="utf-8"))

    def run(h: Harness) -> None:
        h.fake = h.egypay.fake("fake")
        primary = h.fake
        for name in ("backup", "spare", "extra"):
            h.egypay.fake(name)
        h.egypay.set_fees(
            new_schedule()
            .surcharge(fixed(500).for_provider("backup").for_method("card"))
            .gateway(percent_bps(200).named("card processing"))
        )
        payments = h.payments()
        record: dict[str, Any] = {}

        def picker(amount: Money) -> list[dict[str, Any]]:
            intent = payments.create_intent(new_checkout_request(amount), h.context)
            return [option_record(o) for o in payments.options(intent.reference, h.context)]

        record["picker_200"] = picker(egp(20000))
        record["picker_500"] = picker(egp(50000))
        record["picker_usd"] = picker(usd(1000))

        def routed(amount: Money) -> dict[str, Any]:
            return started_record(
                lambda: payments.checkout_routed(new_checkout_request(amount), None, h.context)
            )

        record["routed"] = routed(egp(10000))
        record["routed_usd"] = routed(usd(1000))
        primary.fail_checkouts(err_connection_refused("fake"))
        record["routed_failover"] = routed(egp(12000))
        record["routed_over_max"] = routed(egp(40000))

        choices: list[Selection] = [
            new_selection("backup").with_method(card),
            new_selection("extra"),
            new_selection("extra").with_method(card),
            new_selection("spare"),
            new_selection("paymob"),
            new_selection("nope"),
        ]
        executed: list[dict[str, Any]] = []
        for choice in choices:
            intent = payments.create_intent(new_checkout_request(egp(20000)), h.context)
            executed.append(started_record(lambda: payments.execute(intent.reference, choice, h.context)))  # noqa: B023
        record["execute"] = executed

        actual = normalized(record)
        for key in expected:
            assert actual.get(key) == expected[key], f"{key} differs from 0.2"
        assert actual == expected

    engines(zero_rules_area, run)
