"""Recorded provider fixtures, a transport that answers from them, and webhook signing for tests."""

from __future__ import annotations

import re
import threading
import time
from dataclasses import dataclass
from pathlib import Path
from typing import Any

from egypay.gateway.config import DriverConfig, env_name
from egypay.gateway.ctx import Ctx
from egypay.gateway.errors import err_config, err_invalid_request
from egypay.gateway.gateway import IncomingRequest
from egypay.gateway.http import OutgoingRequest, TransportError, TransportResponse
from egypay.gateway.json import (
    JsonNumber,
    decode_json,
    encode_json,
    first_text,
    is_object,
    pointer,
    to_value,
    value_text,
)
from egypay.signature import (
    hmac_sha256_base64,
    hmac_sha256_hex,
    hmac_sha512_hex,
    hmac_sha3512_hex,
    sha256_hex,
)

__all__ = [
    "FIXTURES",
    "FIXTURE_ROOT",
    "Provider",
    "fake_provider",
    "fixture",
    "raw_fixture",
    "signed_webhook",
    "test_config",
    "test_env",
]

FIXTURES: list[tuple[str, str]] = [
    ("paymob/auth_tokens.json", "*/api/auth/tokens"),
    ("paymob/intention.json", "*/v1/intention/"),
    ("paymob/transaction_inquiry.json", "*/api/ecommerce/orders/transaction_inquiry"),
    ("paymob/orders.json", "*/api/ecommerce/orders"),
    ("paymob/payment_keys.json", "*/api/acceptance/payment_keys"),
    ("paymob/pay.json", "*/api/acceptance/payments/pay"),
    ("paymob/refund.json", "*/api/acceptance/void_refund/refund"),
    ("paymob/void.json", "*/api/acceptance/void_refund/void"),
    ("paymob/webhook_paid.json", ""),
    ("fawry/charge.json", "*/ECommerceWeb/Fawry/payments/charge"),
    ("fawry/status.json", "*/ECommerceWeb/Fawry/payments/status/v2*"),
    ("fawry/refund.json", "*/ECommerceWeb/Fawry/payments/refund"),
    ("fawry/cancel.json", "*/ECommerceWeb/api/orders/cancel-unpaid-order"),
    ("fawry/init.json", "*/fawrypay-api/api/payments/init"),
    ("fawry/webhook_paid.json", ""),
    ("kashier/session_payment.json", "*/v3/payment/sessions/*/payment"),
    ("kashier/session.json", "*/v3/payment/sessions"),
    ("kashier/refund.json", "*/v3/orders/*"),
    ("kashier/pay_with_token.json", "*/v3/orders"),
    ("kashier/transactions.json", "*/v2/aggregator/transactions*"),
    ("kashier/cards_customer.json", "*/v3/cards/customer*"),
    ("kashier/webhook_paid.json", ""),
    ("geidea/session.json", "*/payment-intent/api/v2/direct/session"),
    ("geidea/order.json", "*/pgw/api/v1/direct/order/*"),
    ("geidea/refund.json", "*/pgw/api/v2/direct/refund"),
    ("geidea/void.json", "*/pgw/api/v3/direct/void"),
    ("geidea/cancel.json", "*/pgw/api/v1/direct/cancel"),
    ("geidea/webhook_paid.json", ""),
    ("paysky/filter_transactions.json", "*/FilterTransactions*"),
    ("paysky/webhook_paid.json", ""),
    ("opay/create.json", "*/api/v1/international/cashier/create"),
    ("opay/status.json", "*/api/v1/international/cashier/status"),
    ("opay/refund.json", "*/api/v1/international/payment/refund/create"),
    ("opay/webhook_paid.json", ""),
    ("fawaterak/invoice_init_pay.json", "*/api/v2/invoiceInitPay"),
    ("fawaterak/invoice_data.json", "*/api/v2/getInvoiceData/*"),
    ("fawaterak/webhook_paid.json", ""),
    ("paytabs/request.json", "*/payment/request"),
    ("paytabs/query.json", "*/payment/query"),
    ("paytabs/follow_up.json", ""),
    ("paytabs/webhook_paid.json", ""),
    ("xpay/checkout_session_paid.json", "*/checkout/sessions/*"),
    ("xpay/checkout_session.json", "*/checkout/sessions"),
    ("xpay/refund.json", "*/refunds"),
    ("xpay/cancel.json", "*/payment-intents/*/cancel"),
    ("xpay/webhook_paid.json", ""),
    ("myfatoorah/payment.json", "*/v3/payments"),
    ("myfatoorah/invoice.json", "*/v3/invoices/*"),
    ("myfatoorah/refund.json", "*/v3/refunds"),
    ("myfatoorah/initiate_payment.json", "*/v2/InitiatePayment"),
    ("myfatoorah/refund_status.json", "*/v2/GetRefundStatus"),
    ("myfatoorah/webhook_paid.json", ""),
    ("myfatoorah/webhook_refund.json", ""),
    ("stripe/payment_intent_cancel.json", "*/v1/payment_intents/*/cancel"),
    ("stripe/payment_intent.json", "*/v1/payment_intents"),
    ("stripe/checkout_session_paid.json", "*/v1/checkout/sessions/*"),
    ("stripe/checkout_session.json", "*/v1/checkout/sessions"),
    ("stripe/refund.json", "*/v1/refunds"),
    ("stripe/webhook_paid.json", ""),
    ("stripe/webhook_dispute.json", ""),
    ("paypal/oauth_token.json", "*/v1/oauth2/token"),
    ("paypal/order_capture.json", "*/v2/checkout/orders/*/capture"),
    ("paypal/order.json", "*/v2/checkout/orders/*"),
    ("paypal/order_create.json", "*/v2/checkout/orders"),
    ("paypal/refund.json", "*/v2/payments/captures/*/refund"),
]
"""Each recorded provider fixture and the URL pattern it answers in a :class:`Provider` (``*`` is
any run of characters); "" for fixtures answered by hand, such as webhook bodies. More specific
patterns come first: the first matching pattern answers."""

FIXTURE_ROOT = Path(__file__).resolve().parent.parent / "fixtures"
"""Where the recorded fixtures live (shipped in the package)."""


def raw_fixture(path: str) -> str:
    """A recorded fixture's text by path ("paymob/intention.json")."""
    return (FIXTURE_ROOT / path).read_text(encoding="utf-8")


def fixture(path: str) -> Any:
    """A recorded fixture by path ("paymob/intention.json"), parsed (None when missing)."""
    try:
        return decode_json((FIXTURE_ROOT / path).read_bytes())
    except (OSError, ValueError):
        return None


@dataclass
class _ProviderResponse:
    pattern: re.Pattern[str]
    status: int
    body: bytes


def _url_pattern(pattern: str) -> re.Pattern[str]:
    return re.compile("^" + ".*".join(re.escape(p) for p in pattern.split("*")) + r"\Z", re.S)


class Provider:
    """Answers provider requests from recorded fixtures; any other request fails. Use it as the
    transport of the context the payments run with (``with_transport``)."""

    def __init__(self) -> None:
        self._responses: list[_ProviderResponse] = []
        self._requests: list[OutgoingRequest] = []
        self._lock = threading.Lock()

    def respond(self, pattern: str, body: bytes | str) -> Provider:
        """Answer requests whose URL matches pattern with body (status 200)."""
        return self.respond_status(pattern, 200, body)

    def respond_status(self, pattern: str, status: int, body: bytes | str) -> Provider:
        """Answer requests whose URL matches pattern with status and body."""
        data = body.encode("utf-8") if isinstance(body, str) else bytes(body)
        with self._lock:
            self._responses.append(_ProviderResponse(_url_pattern(pattern), status, data))
        return self

    def send(self, ctx: Ctx, request: OutgoingRequest) -> TransportResponse:
        with self._lock:
            self._requests.append(request)
            responses = list(self._responses)
        for response in responses:
            if response.pattern.match(request.url):
                return TransportResponse(response.status, response.body)
        raise TransportError("stray request to " + request.url + " (no fixture answers it)")

    def sent(self) -> list[OutgoingRequest]:
        """Every request sent, in order."""
        with self._lock:
            return list(self._requests)


def fake_provider(driver: str) -> Provider:
    """A Provider answering driver's API with its recorded fixtures (paymob_legacy answers from
    the paymob fixtures)."""
    folder = "paymob" if driver == "paymob_legacy" else driver
    p = Provider()
    for path, pattern in FIXTURES:
        if pattern == "" or not path.startswith(folder + "/"):
            continue
        p.respond(pattern, encode_json(fixture(path)))
    return p


def test_config(driver: str) -> DriverConfig:
    """A test config for a built-in driver with placeholder credentials."""
    from egypay.drivers import driver_config_keys
    from egypay.drivers.fake import TEST_SECRET

    config = DriverConfig(driver)
    keys = driver_config_keys(driver)
    for key in keys.secrets:
        value = "test-" + key
        if driver == "paysky":
            value = "74657374"
        elif driver == "fake" and key == "secret":
            value = TEST_SECRET
        elif driver == "stripe" and key == "secret_key":
            value = "sk_test_egypay"
        elif driver == "stripe" and key == "webhook_secret":
            value = "whsec_test_secret"
        config.credential(key, value)
    if driver == "paypal":
        config.option("webhook_id", "1JE4291016473214C")
    for key in keys.required:
        if config.get(key) is not None:
            continue
        if config.secret_or_undefined(key) is not None:
            continue
        config.option(key, "test-" + key)
    return config


# Not a test (pytest collects module-level test_* callables of test modules that import it).
test_config.__test__ = False  # type: ignore[attr-defined]


def test_env(driver: str, options: dict[str, str] | None = None) -> dict[str, str]:
    """The environment that configures driver like test_config(driver) plus options."""
    from egypay.drivers import driver_config_keys

    config = test_config(driver)
    keys = driver_config_keys(driver)
    prefix = "EGYPAY_" + env_name(driver) + "_"
    env: dict[str, str] = {}
    for key in [*keys.secrets, *keys.options]:
        secret = config.secret_or_undefined(key)
        if secret is not None:
            env[prefix + key.upper()] = secret
        else:
            value = config.get(key)
            if value is not None:
                env[prefix + key.upper()] = value
    for key, value in (options or {}).items():
        env[prefix + key.upper()] = value
    return env


test_env.__test__ = False  # type: ignore[attr-defined]


def _json_post(payload: Any) -> IncomingRequest:
    return IncomingRequest.post(encode_json(payload)).with_header("content-type", "application/json")


def _object_of(payload: Any) -> dict[str, Any] | None:
    value = to_value(payload)
    return value if is_object(value) else None


def _now_seconds() -> int:
    return int(time.time())


def signed_webhook(config: DriverConfig, payload: Any) -> IncomingRequest:
    """Sign payload (the provider's own webhook body, see the ``*/webhook_paid.json`` fixtures) the
    way the config's driver signs webhooks (every built-in driver but PayPal, which signs with its
    own private key). XPay and Stripe webhooks are signed at the current time."""
    match config.driver:
        case "fake":
            from egypay.drivers import fake

            return fake.webhook(config.secret("secret"), payload)
        case "paymob" | "paymob_legacy":
            from egypay.drivers import paymob

            obj = pointer(payload, "/obj")
            if not obj.found:
                raise err_invalid_request("a Paymob webhook needs `obj`")
            hmac = hmac_sha512_hex(config.secret("hmac_secret"), paymob.transaction_hmac_string(obj.value))
            return _json_post(payload).with_query("hmac", hmac)
        case "fawry":
            from egypay.drivers import fawry

            secret = config.secret("secure_key")
            body = _object_of(payload)
            if body is None:
                raise err_invalid_request("a Fawry notification is an object")
            body["messageSignature"] = sha256_hex(fawry.notification_string(body) + secret)
            return _json_post(body)
        case "kashier":
            from egypay.drivers import kashier

            data = pointer(payload, "/data")
            if not data.found:
                raise err_invalid_request("a Kashier webhook needs `data`")
            sig = hmac_sha256_hex(config.secret("api_key"), kashier.webhook_signature_string(data.value))
            return _json_post(payload).with_header(kashier.SIGNATURE_HEADER, sig)
    return _signed_webhook_more(config, payload)


def _signed_webhook_more(config: DriverConfig, payload: Any) -> IncomingRequest:
    """Sign the webhooks of the drivers signed_webhook does not sign itself."""
    match config.driver:
        case "geidea":
            from egypay.drivers import geidea

            body = _object_of(payload)
            if body is None or body.get("order") is None:
                raise err_invalid_request("a Geidea callback needs `order`")
            timestamp = first_text(body, "/timeStamp", "/timestamp") or ""
            public_key = config.require("public_key")
            key = config.secret("api_password")
            body["signature"] = hmac_sha256_base64(
                key, geidea.callback_string(public_key, body["order"], timestamp)
            )
            return _json_post(body)
        case "paysky":
            from egypay.drivers import paysky

            fields = [(k, value_text(v)) for k, v in (_object_of(payload) or {}).items() if k != "SecureHash"]
            return _json_post(paysky.signed_notification(config.secret("secret_key"), fields))
        case "opay":
            from egypay.drivers import opay

            body = _object_of(payload)
            if body is None or body.get("payload") is None:
                raise err_invalid_request("an OPay callback needs `payload`")
            body["sha512"] = hmac_sha3512_hex(
                config.secret("secret_key"), opay.callback_string(body["payload"])
            )
            return _json_post(body)
        case "fawaterak":
            from egypay.drivers import fawaterak

            body = _object_of(payload) or {}

            def field(key: str) -> str:
                return value_text(body[key]) if key in body else ""

            if "invoice_id" in body:
                message = fawaterak.paid_hash_string(
                    field("invoice_id"), field("invoice_key"), field("payment_method")
                )
            else:
                method = field("paymentMethod") if "paymentMethod" in body else field("payment_method")
                message = fawaterak.expiry_hash_string(field("referenceId"), method)
            body["hashKey"] = hmac_sha256_hex(config.secret("api_key"), message)
            return _json_post(body)
        case "paytabs":
            from egypay.drivers import paytabs

            key = config.secret("server_key")
            raw = encode_json(payload).encode("utf-8")
            return (
                IncomingRequest.post(raw)
                .with_header("content-type", "application/json")
                .with_header(paytabs.SIGNATURE_HEADER, hmac_sha256_hex(key, raw))
            )
        case "xpay":
            from egypay.drivers import xpay

            # Signed now, so the driver's replay window accepts it.
            key = config.secret("webhook_secret")
            raw = encode_json(payload).encode("utf-8")
            return (
                IncomingRequest.post(raw)
                .with_header("content-type", "application/json")
                .with_header(xpay.SIGNATURE_HEADER, xpay.signature_header_for(key, _now_seconds(), raw))
            )
        case "stripe":
            from egypay.drivers import stripe

            # Signed now, so the driver's replay window accepts it.
            key = config.secret("webhook_secret").split(",")[0].strip()
            raw = encode_json(payload).encode("utf-8")
            return (
                IncomingRequest.post(raw)
                .with_header("content-type", "application/json")
                .with_header(stripe.SIGNATURE_HEADER, stripe.signature_header_value(key, _now_seconds(), raw))
            )
        case "myfatoorah":
            from egypay.drivers import myfatoorah

            code_value = pointer(payload, "/Event/Code")
            code: int | None = None
            if code_value.found:
                v = code_value.value
                if isinstance(v, JsonNumber):
                    code = v.to_big_int()
                elif isinstance(v, int) and not isinstance(v, bool):
                    code = v
            if code is None:
                raise err_invalid_request("a MyFatoorah webhook needs `Event.Code`")
            data = pointer(payload, "/Data")
            if not data.found:
                raise err_invalid_request("a MyFatoorah webhook needs `Data`")
            sig = myfatoorah.webhook_signature(config.secret("webhook_secret"), code, data.value)
            if sig is None:
                raise err_invalid_request(f"no MyFatoorah event code {code}")
            return (
                _json_post(payload)
                .with_header(myfatoorah.SIGNATURE_HEADER, sig)
                .with_header(myfatoorah.VERSION_HEADER, "v2")
            )
    raise err_config(f"no webhook signing helper for driver `{config.driver}`")
