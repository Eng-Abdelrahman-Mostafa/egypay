"""The money operations: currency conversion, fees and the circuit breaker."""

from __future__ import annotations

import re
from collections.abc import Callable
from datetime import UTC, datetime
from typing import Any

from egypay.circuit import Breaker
from egypay.fees import Rule, Schedule
from egypay.fx import FxError, convert, parse_rounding, rate_from_json, refund_share
from egypay.gateway import (
    Ctx,
    EgypayError,
    Json,
    JsonObject,
    Money,
    err_circuit_open,
    err_config,
    err_decode,
    err_framework,
    err_fx,
    err_http,
    err_idempotency_conflict,
    err_invalid_request,
    err_invalid_signature,
    err_invalid_state,
    err_missing_signature,
    err_no_gateway,
    err_not_allowed,
    err_not_configured,
    err_not_found,
    err_provider,
    err_refund_exceeds_paid,
    err_stale_callback,
    err_unavailable,
    err_unknown_driver,
    err_unsupported,
    with_time,
)

from ..vectors import Case, int_, money, money_json, str_, to_vector


def _fx_result(f: Callable[[], Money]) -> Json:
    try:
        return money_json(f())
    except FxError as error:
        return {"error": error.code.value}


def _uint(text: str, bits: int) -> int:
    """A decimal string as an unsigned integer below 2^bits."""
    if not re.fullmatch(r"[0-9]+", text):
        raise ValueError(f"`{text}` is not an unsigned integer")
    n = int(text)
    if n >= 2**bits:
        raise ValueError(f"`{text}` is out of range")
    return n


def fx_convert(ctx: Ctx, c: Case) -> Json:
    i = c.input
    rate = rate_from_json(i.get("rate"))
    rounding = parse_rounding(str_(i, "rounding"))
    markup = _uint(str_(i, "markup_bps"), 32)
    step = int_(i, "step")
    return _fx_result(lambda: convert(money(i.get("base")), rate, rounding, markup, step))


def fx_refund_share(ctx: Ctx, c: Case) -> Json:
    def m(key: str) -> Money:
        return money(c.input.get(key))

    return _fx_result(
        lambda: refund_share(
            m("base_total"),
            m("presentment_total"),
            m("base_refund"),
            m("base_refunded_before"),
            m("presentment_refunded_before"),
        )
    )


def _fee_rule(value: Any) -> Rule:
    """A rule whose numbers are decimal strings."""
    v: JsonObject = value if isinstance(value, dict) else {}

    def opt_int(key: str) -> int | None:
        return int_(v, key) if isinstance(v.get(key), str) else None

    def opt_str(key: str) -> str | None:
        x = v.get(key)
        return x if isinstance(x, str) else None

    return Rule(
        bps=_uint(v["bps"], 32) if isinstance(v.get("bps"), str) else 0,
        fixed_minor=int_(v, "fixed_minor") if isinstance(v.get("fixed_minor"), str) else 0,
        min_minor=opt_int("min_minor"),
        max_minor=opt_int("max_minor"),
        provider=opt_str("provider"),
        currency=opt_str("currency"),
        method=opt_str("method"),
        name=opt_str("name"),
    )


def _fee_rules(value: Any) -> list[Rule]:
    return [_fee_rule(v) for v in value] if isinstance(value, list) else []


def fees_fee(ctx: Ctx, c: Case) -> Json:
    return {"fee": money_json(_fee_rule(c.input.get("rule")).fee(money(c.input.get("amount"))))}


def fees_quote(ctx: Ctx, c: Case) -> Json:
    i = c.input
    schedule = Schedule()
    raw: JsonObject = i["schedule"] if isinstance(i.get("schedule"), dict) else {}
    for rule in _fee_rules(raw.get("gateway")):
        schedule.gateway(rule)
    for rule in _fee_rules(raw.get("commission")):
        schedule.commission(rule)
    for rule in _fee_rules(raw.get("surcharge")):
        schedule.surcharge(rule)
    amount = money(i.get("amount"))
    method = i["method"] if isinstance(i.get("method"), str) else ""
    provider = str_(i, "provider")
    quote = schedule.quote(provider, amount, method, i.get("paid_from_balance") is True)
    return {
        "quote": to_vector(quote),
        "surcharge": money_json(schedule.surcharge_for(provider, amount, method)),
    }


def _test_error(v: JsonObject) -> EgypayError:
    """An error of a code from the closed vocabulary (errors.md)."""
    driver = v["driver"] if isinstance(v.get("driver"), str) else "x"

    def flag(k: str) -> bool:
        return v.get(k) is True

    code = str_(v, "code")
    match code:
        case "unknown_driver":
            return err_unknown_driver(driver)
        case "not_configured":
            return err_not_configured(driver, "key")
        case "invalid_request":
            return err_invalid_request("bad")
        case "unsupported":
            return err_unsupported(driver, "refund")
        case "provider":
            status = 0
            if isinstance(v.get("status"), str):
                if not re.fullmatch(r"[+-]?[0-9]+", v["status"]):
                    raise ValueError(f"bad status {v['status']}")
                status = int(v["status"])
            return err_provider(driver, status, "", "refused")
        case "http":
            return err_http(driver, "unreachable", flag("timeout"), flag("connected"))
        case "circuit_open":
            return err_circuit_open(driver)
        case "unavailable":
            return err_unavailable(driver, "off")
        case "decode":
            return err_decode(driver, "not JSON")
        case "missing_signature":
            return err_missing_signature(driver)
        case "invalid_signature":
            return err_invalid_signature(driver)
        case "stale_callback":
            return err_stale_callback(driver)
        case "not_found":
            return err_not_found("pay_x")
        case "idempotency_conflict":
            return err_idempotency_conflict("key")
        case "refund_exceeds_paid":
            return err_refund_exceeds_paid("2", "1")
        case "invalid_state":
            return err_invalid_state("pay_x", "paid", "voided")
        case "config":
            return err_config("bad")
        case "fx":
            return err_fx("no_rate")
        case "not_allowed":
            return err_not_allowed(driver, "")
        case "no_gateway":
            return err_no_gateway()
        case "framework":
            return err_framework("boom")
        case "database":
            return EgypayError("database", message="boom", retryable=flag("retryable"))
    raise ValueError("unknown error code " + code)


def circuit_sequence(ctx: Ctx, c: Case) -> Json:
    """Drive a breaker step by step. cooldown is zero (the half-open state comes at once) or long
    (it never comes during the case); the clock is frozen."""
    i = c.input
    match str_(i, "cooldown"):
        case "zero":
            cooldown_ms = 0
        case "long":
            cooldown_ms = 3_600_000
        case other:
            raise ValueError(f"unknown cooldown {other}")
    threshold = _uint(str_(i, "threshold"), 32)
    frozen = with_time(ctx, datetime(2026, 12, 18, 12, 0, 0, tzinfo=UTC))
    breaker = Breaker(threshold, cooldown_ms)
    closed: list[bool] = []
    for raw in i.get("steps") if isinstance(i.get("steps"), list) else []:
        step: JsonObject = raw if isinstance(raw, dict) else {}
        owner = step["owner"] if isinstance(step.get("owner"), str) else ""
        name = str_(step, "gateway")
        action = str_(step, "do")
        if action == "record":
            error = step.get("error")
            breaker.record(frozen, owner, name, _test_error(error) if isinstance(error, dict) else None)
        elif action == "check":
            closed.append(breaker.is_closed(frozen, owner, name))
        else:
            raise ValueError(f"unknown step {action}")
    return {"closed": closed}


HANDLERS = {
    "fx.convert": fx_convert,
    "fx.refund_share": fx_refund_share,
    "fees.fee": fees_fee,
    "fees.quote": fees_quote,
    "circuit.sequence": circuit_sequence,
}
