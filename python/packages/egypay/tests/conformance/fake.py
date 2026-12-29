"""The canned-provider transport the driver vectors run against."""

from __future__ import annotations

import re
from dataclasses import dataclass
from typing import Any

from egypay.gateway import (
    Ctx,
    JsonObject,
    OutgoingRequest,
    TransportError,
    TransportResponse,
    decode_json,
    encode_json,
    parse_form,
)

from .vectors import SPEC, bytes_json, str_


@dataclass
class FakeResponse:
    pattern: re.Pattern[str]
    status: int
    body: bytes
    fail: TransportError | None = None


def pattern(text: str) -> re.Pattern[str]:
    """`*` matches any run of characters; everything else literally."""
    return re.compile("^" + ".*".join(re.escape(p) for p in text.split("*")) + "$", re.S)


class FakeTransport:
    def __init__(self) -> None:
        self._responses: list[FakeResponse] = []
        self.sent: list[OutgoingRequest] = []

    @staticmethod
    def from_vector(responses: Any) -> FakeTransport:
        f = FakeTransport()
        for r in responses if isinstance(responses, list) else []:
            if isinstance(r.get("fixture"), str):
                body = encode_json(decode_json((SPEC / "fixtures" / r["fixture"]).read_bytes())).encode()
            else:
                body = encode_json(r.get("json")).encode()
            status = int(r["status"]) if isinstance(r.get("status"), str) else 200
            f.respond(str_(r, "pattern"), status, body)
        return f

    def respond(self, p: str, status: int, body: bytes | str) -> FakeTransport:
        self._responses.append(
            FakeResponse(pattern(p), status, body.encode() if isinstance(body, str) else body)
        )
        return self

    def fail(self, p: str, error: TransportError) -> FakeTransport:
        self._responses.append(FakeResponse(pattern(p), 0, b"", error))
        return self

    def send(self, ctx: Ctx, request: OutgoingRequest) -> TransportResponse:
        self.sent.append(request)
        for r in self._responses:
            if r.pattern.match(request.url):
                if r.fail is not None:
                    raise r.fail
                return TransportResponse(r.status, r.body)
        raise TransportError(f"stray request to {request.url} (no fake answers it)")


_CLIENT_HEADERS = ("user-agent", "content-length", "accept-encoding", "host")


def sent_json(r: OutgoingRequest) -> JsonObject:
    """A sent request in vector form."""
    headers: JsonObject = {}
    for h in r.headers:
        name = h.name.lower()
        if name not in _CLIENT_HEADERS:
            headers[name] = h.value
    if r.content_type:
        headers["content-type"] = r.content_type
    out: JsonObject = {"method": r.method, "url": r.url, "headers": headers}
    if r.body:
        ct = headers.get("content-type")
        ct = ct if isinstance(ct, str) else ""
        try:
            json = decode_json(r.body)
            is_json = True
        except (ValueError, RecursionError):
            is_json = False
        if is_json and "json" in ct:
            out["body"] = {"json": json}
        elif "x-www-form-urlencoded" in ct:
            out["body"] = {
                "form": [[p.name, p.value] for p in parse_form(r.body.decode("utf-8", errors="replace"))]
            }
        else:
            out["body"] = bytes_json(r.body)
    return out
