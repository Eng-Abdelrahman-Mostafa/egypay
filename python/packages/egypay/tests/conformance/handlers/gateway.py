"""The `gateway.*` operations: drivers against canned provider answers.

The driver registry (``egypay.drivers.lookup_driver``) is imported lazily: while it, or a driver a
case names, is not ported, the case is skipped (NotPorted).
"""

from __future__ import annotations

from collections.abc import Callable
from datetime import UTC, datetime
from typing import Any

from egypay.gateway import (
    CardToken,
    Ctx,
    DriverConfig,
    Gateway,
    IncomingRequest,
    JsonObject,
    PaymentRef,
    RefundRequest,
    StaticKeyStore,
    is_object,
    new_card_token,
    parse_checkout_request,
    to_value,
    verify_webhook,
    with_time,
    with_transport,
    without_retry_waits,
)

from ..fake import FakeTransport, sent_json
from ..vectors import SPEC, Case, NotPorted, bytes_, money, obj, opt_str, register_handlers, result_json, str_

GATEWAY_OPERATIONS = [
    "gateway.capabilities",
    "gateway.checkout",
    "gateway.inquire",
    "gateway.refund",
    "gateway.void",
    "gateway.capture",
    "gateway.cancel",
    "gateway.complete",
    "gateway.charge_saved",
    "gateway.provider_methods",
    "gateway.parse_webhook",
    "gateway.verify_webhook",
    "gateway.claims_webhook",
    "gateway.verify_return",
]


def _lookup() -> Callable[[str], Gateway | None]:
    try:
        from egypay.drivers import lookup_driver
    except ImportError as error:
        raise NotPorted(f"egypay.drivers is not ported yet ({error})") from error
    return lookup_driver


def config_from_vector(value: JsonObject) -> DriverConfig:
    """A driver config from its vector form."""
    driver = str_(value, "driver")
    name = opt_str(value, "name")
    config = DriverConfig(driver, name if name is not None else driver)
    if value.get("mode") == "live":
        config.mode = "live"
    for k, v in obj(value, "credentials").items():
        config.credential(k, str(v))
    for k, v in obj(value, "options").items():
        config.option(k, str(v))
    return config


def incoming(value: JsonObject) -> IncomingRequest:
    """An incoming request from its vector form."""
    body = bytes_(value["body"]) if value.get("body") is not None else b""
    r = IncomingRequest.post(body)
    if isinstance(value.get("method"), str):
        r.method = value["method"]
    for k, v in obj(value, "headers").items():
        r.with_header(k, str(v))
    if isinstance(value.get("query"), list):
        for pair in value["query"]:
            r.with_query(str(pair[0]), str(pair[1]))
    return r


def payment_from_vector(value: Any) -> PaymentRef:
    """A payment reference from its vector form."""
    v: JsonObject = value if is_object(value) else {}

    def s(k: str) -> str | None:
        x = v.get(k)
        return x if isinstance(x, str) else None

    return PaymentRef(
        reference=s("reference") or "",
        provider_reference=s("provider_reference"),
        transaction_id=s("transaction_id"),
        amount=money(v.get("amount")),
        save_card_for=s("save_card_for"),
    )


def refund_from_vector(value: Any) -> RefundRequest:
    v: JsonObject = value if is_object(value) else {}
    reason = v.get("reason")
    ref = v.get("refund_reference")
    return RefundRequest(
        amount=money(v.get("amount")),
        reason=reason if isinstance(reason, str) else None,
        refund_reference=ref if isinstance(ref, str) else "",
    )


def card_from_vector(value: Any) -> CardToken:
    v: JsonObject = value if is_object(value) else {}

    def s(k: str) -> str | None:
        x = v.get(k)
        return x if isinstance(x, str) else None

    def n(k: str) -> int | None:
        x = v.get(k)
        return None if x is None else int(str(x))

    return new_card_token(
        s("token") or "",
        last_four=s("last_four"),
        brand=s("brand"),
        expiry_month=n("expiry_month"),
        expiry_year=n("expiry_year"),
        provider_customer=s("provider_customer"),
        kind=s("kind") or "card",
    )


def capabilities_json(g: Gateway) -> JsonObject:
    keys = g.config_keys()
    caps = to_value(g.capabilities())
    cur = caps.get("currencies")
    if is_object(cur):
        for key in ("minimums", "granularity"):
            m = cur.get(key)
            if is_object(m):
                for k in list(m):
                    m[k] = str(m[k])
    ack = g.webhook_ack()
    return {
        "name": g.name(),
        "config_keys": {"secrets": keys.secrets, "options": keys.options, "required": keys.required},
        "capabilities": caps,
        "webhook_tolerance": str(g.webhook_tolerance()),
        "webhook_ack": {"status": str(ack.status), "content_type": ack.content_type, "body": ack.body},
    }


def execute(ctx: Ctx, op: str, input: JsonObject) -> Any:
    lookup = _lookup()
    names: list[str] = []
    if isinstance(input.get("driver"), str):
        names.append(input["driver"])
    config_in = input.get("config")
    if is_object(config_in) and isinstance(config_in.get("driver"), str):
        names.append(config_in["driver"])
    if isinstance(input.get("drivers"), list):
        names.extend(str(d) for d in input["drivers"])
    found: dict[str, Gateway] = {}
    for name in names:
        g = lookup(name)
        if g is None:
            raise NotPorted(f"driver {name} is not ported yet")
        found[name] = g

    if op == "gateway.capabilities":
        return capabilities_json(found[str_(input, "driver")])
    if op == "gateway.claims_webhook":
        request = incoming(obj(input, "request"))
        return {"claimed_by": [d for d in input["drivers"] if found[str(d)].claims_webhook(request)]}
    if isinstance(input.get("now"), str):
        at = datetime.fromisoformat(input["now"])
        ctx = with_time(ctx, at if at.tzinfo is not None else at.replace(tzinfo=UTC))
    config = config_from_vector(obj(input, "config"))
    g = found[config.driver]
    if op == "gateway.parse_webhook":
        return result_json(lambda: g.parse_webhook(ctx, config, incoming(obj(input, "request"))))
    if op == "gateway.verify_webhook":
        keys = StaticKeyStore()
        for url, path in obj(input, "certificates").items():
            keys.set(url, (SPEC / "fixtures" / str(path)).read_bytes())
        return result_json(lambda: verify_webhook(ctx, g, config, incoming(obj(input, "request")), keys))
    if op == "gateway.verify_return":
        return result_json(lambda: g.verify_return(ctx, config, incoming(obj(input, "request"))))

    fake = FakeTransport.from_vector(input.get("responses"))
    call = without_retry_waits(with_transport(ctx, fake))

    def payment() -> PaymentRef:
        return payment_from_vector(input.get("payment"))

    runs: dict[str, Callable[[], Any]] = {
        "gateway.checkout": lambda: g.checkout(call, config, parse_checkout_request(input.get("request"))),
        "gateway.inquire": lambda: g.inquire(call, config, payment()),
        "gateway.refund": lambda: g.refund(call, config, payment(), refund_from_vector(input.get("refund"))),
        "gateway.void": lambda: g.void(call, config, payment()),
        "gateway.capture": lambda: g.capture(call, config, payment(), money(input.get("amount"))),
        "gateway.cancel": lambda: g.cancel(call, config, payment()),
        "gateway.complete": lambda: g.complete(call, config, payment()),
        "gateway.charge_saved": lambda: g.charge_saved(
            call, config, parse_checkout_request(input.get("request")), card_from_vector(input.get("card"))
        ),
        "gateway.provider_methods": lambda: g.provider_methods(call, config, money(input.get("amount"))),
    }
    run = runs.get(op)
    if run is None:
        raise ValueError("unknown operation " + op)
    out = result_json(run)
    out["requests"] = [
        j for j in (sent_json(r) for r in fake.sent) if not str(j["url"]).endswith("/v1/oauth2/token")
    ]
    return out


def _handler(op: str) -> Callable[[Ctx, Case], Any]:
    return lambda ctx, c: execute(ctx, op, c.input)


register_handlers({op: _handler(op) for op in GATEWAY_OPERATIONS})
