"""The paypal driver's signature functions for the vector runner."""

from __future__ import annotations

from typing import Any

from egypay.drivers.paypal import crc32_of, signed_message, verify_transmission
from egypay.gateway import Code, Ctx, DriverConfig, EgypayError, IncomingRequest, is_object

from ..vectors import REPO, Case, bytes_, register_handlers, str_, string_map


class _RecordingKeys:
    """Serves one certificate for any URL and records what was fetched."""

    def __init__(self, certificate: bytes) -> None:
        self.certificate = certificate
        self.fetched: list[str] = []

    def fetch(self, ctx: Ctx, driver: str, url: str) -> bytes:
        self.fetched.append(url)
        return self.certificate


def _result_name(error: BaseException | None) -> str:
    """Names a verification outcome the way the signature suites do."""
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


def _expects(c: Case, key: str) -> bool:
    return is_object(c.expected) and key in c.expected


def _paypal(ctx: Ctx, c: Case) -> Any:
    """Verifies a delivery's transmission: {result, fetched, message?}."""
    input = c.input
    keys = _RecordingKeys((REPO / str_(input, "certificate")).read_bytes())
    webhook_id = str_(input, "webhook_id")
    config = DriverConfig("paypal").option("webhook_id", webhook_id)
    if input.get("mode") == "live":
        config.mode = "live"
    if input.get("accept_simulator") is True:
        config.option("accept_simulator", "true")
    body = bytes_(input.get("body_base64"))
    request = IncomingRequest.post(body)
    headers = string_map(input, "headers")
    for name, value in headers.items():
        request.with_header(name, value)
    now = int(str_(input, "now"))
    error: BaseException | None = None
    try:
        verify_transmission(ctx, config, request, keys, now)
    except Exception as e:
        error = e
    out: dict[str, Any] = {"result": _result_name(error), "fetched": len(keys.fetched) > 0}
    if _expects(c, "message"):
        out["message"] = signed_message(
            headers.get("paypal-transmission-id", ""),
            headers.get("paypal-transmission-time", ""),
            webhook_id,
            body,
        )
    return out


def _crc32(ctx: Ctx, c: Case) -> Any:
    """The CRC-32 of a body: {crc32}."""
    return {"crc32": str(crc32_of(bytes_(c.input.get("body"))))}


register_handlers({"signature.paypal": _paypal, "signature.paypal_crc32": _crc32})
