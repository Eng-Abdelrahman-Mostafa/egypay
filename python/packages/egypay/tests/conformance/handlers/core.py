"""The pure core operations: money, statuses, errors, scopes, secrets, config words, primitives."""

from __future__ import annotations

from collections.abc import Callable
from typing import Any, TypeVar

from egypay import signature
from egypay.gateway import (
    Ctx,
    EgypayError,
    JsonObject,
    Scope,
    can_transition,
    currency_exponent,
    currency_numeric,
    env_name,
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
    is_open,
    is_paid,
    is_sensitive_key,
    is_unsuccessful,
    money_decimal,
    money_from_decimal,
    parse_amount_policy,
    parse_currency,
    parse_mode,
    parse_status,
    parse_storage,
    redact_text,
    redacted_value,
)

from ..vectors import Case, bytes_, error_json, js_string, money, money_json, obj, str_

T = TypeVar("T")


def _test_error(v: JsonObject) -> EgypayError:
    driver = v["driver"] if isinstance(v.get("driver"), str) else "x"

    def flag(k: str) -> bool:
        return v.get(k) is True

    match str_(v, "code"):
        case "unknown_driver":
            return err_unknown_driver(driver)
        case "not_configured":
            return err_not_configured(driver, "key")
        case "invalid_request":
            return err_invalid_request("bad")
        case "unsupported":
            return err_unsupported(driver, "refund")
        case "provider":
            return err_provider(
                driver, int(v["status"]) if isinstance(v.get("status"), str) else 0, "", "refused"
            )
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
    raise ValueError("unknown error code " + str_(v, "code"))


def _attempt(f: Callable[[], T]) -> tuple[T | None, EgypayError | None]:
    try:
        return f(), None
    except EgypayError as error:
        return None, error


def money_currency(ctx: Ctx, c: Case) -> Any:
    code, err = _attempt(lambda: parse_currency(str_(c.input, "code")))
    if err is not None or code is None:
        return error_json(err)
    n = currency_numeric(code)
    return {
        "code": code,
        "exponent": str(currency_exponent(code)),
        "numeric": None if n is None else str(n).rjust(3, "0"),
    }


def money_from_decimal_(ctx: Ctx, c: Case) -> Any:
    currency = parse_currency(str_(c.input, "currency"))
    m, err = _attempt(lambda: money_from_decimal(str_(c.input, "amount"), currency))
    if err is not None or m is None:
        return error_json(err)
    return {"result": money_json(m)}


def money_to_decimal(ctx: Ctx, c: Case) -> Any:
    return {"decimal": money_decimal(money(c.input.get("money")))}


def status_transition(ctx: Ctx, c: Case) -> Any:
    return {"allowed": can_transition(parse_status(str_(c.input, "from")), parse_status(str_(c.input, "to")))}


def status_flags(ctx: Ctx, c: Case) -> Any:
    s = parse_status(str_(c.input, "status"))
    return {"is_paid": is_paid(s), "is_open": is_open(s), "is_unsuccessful": is_unsuccessful(s)}


def error_classify(ctx: Ctx, c: Case) -> Any:
    e = _test_error(obj(c.input, "error"))
    return {
        "allows_failover": e.allows_failover(),
        "is_ambiguous": e.is_ambiguous(),
        "is_outage": e.is_outage(),
        "is_signature_failure": e.is_signature_failure(),
        "webhook_status": str(e.webhook_status()),
    }


def scope_parse(ctx: Ctx, c: Case) -> Any:
    s, err = _attempt(lambda: Scope.parse(str_(c.input, "value")))
    if err is not None or s is None:
        return error_json(err)
    tenant = s.tenant_id()
    owner = tenant if tenant is not None else ("" if s.is_central() else None)
    return {"scope": str(s), "owner_key": owner}


def secret_redact(ctx: Ctx, c: Case) -> Any:
    secrets = [js_string(s) for s in c.input.get("secrets") or []]
    text = c.input.get("text")
    return {
        "value": redacted_value(c.input.get("value"), secrets),
        "text": redact_text(text, secrets) if isinstance(text, str) else None,
    }


def secret_is_sensitive_key(ctx: Ctx, c: Case) -> Any:
    return {"sensitive": is_sensitive_key(str_(c.input, "key"))}


def config_env_name(ctx: Ctx, c: Case) -> Any:
    return {"env": env_name(str_(c.input, "name"))}


def config_parse(ctx: Ctx, c: Case) -> Any:
    value = str_(c.input, "value")
    parsed: str | None
    match str_(c.input, "kind"):
        case "mode":
            try:
                parsed = parse_mode(value)
            except EgypayError:
                parsed = None
        case "amount_policy":
            parsed = parse_amount_policy(value)
        case "storage":
            parsed = parse_storage(value)
        case _:
            raise ValueError("unknown kind")
    return {"parsed": parsed}


def signature_primitives(ctx: Ctx, c: Case) -> Any:
    i = c.input

    def key() -> bytes:
        return bytes_(i.get("key"))

    def msg() -> bytes:
        return bytes_(i.get("message"))

    match str_(i, "function"):
        case "hmac_sha256_hex":
            return {"output": signature.hmac_sha256_hex(key(), msg())}
        case "hmac_sha256_base64":
            return {"output": signature.hmac_sha256_base64(key(), msg())}
        case "hmac_sha512_hex":
            return {"output": signature.hmac_sha512_hex(key(), msg())}
        case "hmac_sha3_512_hex":
            return {"output": signature.hmac_sha3512_hex(key(), msg())}
        case "sha256_hex":
            return {"output": signature.sha256_hex(msg())}
        case "hex_eq":
            return {"equal": signature.hex_eq(str_(i, "left"), str_(i, "right"))}
        case "exact_eq":
            return {"equal": signature.exact_eq(str_(i, "left"), str_(i, "right"))}
        case "constant_time_eq":
            return {"equal": signature.constant_time_eq(bytes_(i.get("left")), bytes_(i.get("right")))}
        case "rfc3986":
            return {"output": signature.rfc3986(str_(i, "text"))}
        case "php_urlencode":
            return {"output": signature.php_url_encode(str_(i, "text"))}
    raise ValueError("unknown primitive " + str_(i, "function"))


HANDLERS = {
    "money.currency": money_currency,
    "money.from_decimal": money_from_decimal_,
    "money.to_decimal": money_to_decimal,
    "status.transition": status_transition,
    "status.flags": status_flags,
    "error.classify": error_classify,
    "scope.parse": scope_parse,
    "secret.redact": secret_redact,
    "secret.is_sensitive_key": secret_is_sensitive_key,
    "config.env_name": config_env_name,
    "config.parse": config_parse,
    "signature.primitives": signature_primitives,
}
