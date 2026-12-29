"""Smoke tests of the HTTP routes, the console commands, the installer (Package and its WSGI
handler), the console script and the test harness."""

from __future__ import annotations

import importlib
import io
from pathlib import Path
from typing import Any

import egypay
import pytest
from egypay.commands import FlagSpec, parse_flags
from egypay.config import map_env
from egypay.db.database import Database
from egypay.drivers.fake import SIGNATURE_HEADER, paid_webhook, webhook
from egypay.gateway.checkout import new_checkout_request
from egypay.gateway.ctx import background
from egypay.gateway.errors import EgypayError
from egypay.gateway.money import egp
from egypay.package import Package
from egypay.routes import HttpRequest, incoming, page_url, route_paths
from egypay.scope import StaticTenants, with_tenant
from egypay.testing import Harness, code, config_with, engines, env, test_config, test_env


def test_top_level_exports() -> None:
    assert egypay.SPEC_VERSION == "1.0.1"
    assert egypay.__version__ == "0.1.0"
    # Submodules stay modules (names they share with a function are reached through them).
    for name in ("commands", "routes", "storage", "rules_sources", "store", "routing"):
        assert type(getattr(egypay, name)).__name__ == "module", name
    assert egypay.Egypay is not None and egypay.Package is not None and egypay.serve is not None
    # Every public name of the re-exported modules is re-exported (but those naming a submodule).
    held_back = {"storage", "rules_sources", "commands", "SPEC_VERSION"}
    for module in (
        "gateway",
        "db",
        "manager",
        "payments",
        "webhook",
        "outbox",
        "events",
        "config",
        "scope",
        "storage",
        "settings_provider",
        "egypay_settings",
        "settings_sources",
        "rules_sources",
        "routing_state",
        "cards",
        "payouts",
        "routes",
        "routing_admin",
        "commands",
        "package",
    ):
        names = set(importlib.import_module("egypay." + module).__all__) - held_back
        missing = names - set(egypay.__all__)
        assert not missing, f"egypay.{module}: {sorted(missing)} not re-exported"


def test_parse_flags() -> None:
    specs = [FlagSpec("older-than", "uint", 1), FlagSpec("tenant", "list"), FlagSpec("central", "bool")]
    flags = parse_flags(specs, ["--older-than=5", "-tenant", "a", "--tenant", "b", "--central"])
    assert flags == {"older-than": 5, "tenant": ["a", "b"], "central": True}
    assert parse_flags(specs, ["--central=false"])["central"] is False
    for bad in (["x"], ["--nope"], ["--older-than"], ["--older-than", "-1"], ["--older-than", "1\n"]):
        with pytest.raises(EgypayError):
            parse_flags(specs, bad)


def test_page_url_and_incoming() -> None:
    assert page_url("/paid", "pay_1", "paid") == "/paid?reference=pay_1&status=paid"
    assert page_url("/p?x=1", "", "a b!~*") == "/p?x=1&status=a+b%21~%2A"
    r = incoming(HttpRequest("post", "/egypay/webhooks/fake?b=2&a=1", {"X-Sig": ["s", "t"]}, "{}"))
    assert r.method == "POST" and r.headers == {"x-sig": "s"} and r.body == b"{}"
    assert [(p.name, p.value) for p in r.query] == [("b", "2"), ("a", "1")]
    pairs = incoming(HttpRequest("GET", "/x", [("X-A", "1"), ("x-a", "2")]))
    assert pairs.headers == {"x-a": "1"}


def test_harness_routes_and_commands() -> None:
    def body(h: Harness) -> None:
        started = h.checkout(7000)
        reference = started.payment.reference
        assert h.post("/egypay/webhooks/fake", paid_webhook(reference, egp(7000))).status == 200
        status = h.get("/egypay/transactions/" + reference)
        assert status.status == 200 and '"paid"' in status.body
        assert h.get("/egypay/transactions/pay_nothing").status == 404
        assert h.get("/egypay/webhooks/fake/acme").status == 404  # no tenancy
        assert h.get("/egypay/elsewhere").status == 404
        other = h.checkout(900)
        h.fake.set_status(other.payment.reference, "paid")
        back = h.get("/egypay/return/fake?reference=" + other.payment.reference)
        assert back.status == 303
        assert back.headers["location"] == f"/paid?reference={other.payment.reference}&status=paid"
        assert len(h.receipts()) == 1 and h.count("payment_transactions") == 2
        assert len(h.outbox_rows()) >= 1
        for line, contains in [
            ("egypay:drivers", "default driver: fake"),
            ("egypay:reconcile --older-than 1", "central: 0 checked"),
            ("egypay:outbox", "central: 0 pending"),
            ("egypay:webhooks:retry", "central: 0 retried"),
            ("egypay:routing:validate", "central: ok"),
        ]:
            result = h.command(line)
            assert result.exit_code == 0, result.output
            assert contains in result.output
        assert code(lambda: h.command("egypay:nothing")) == "invalid_request"
        assert code(lambda: h.command("egypay:outbox --all-tenants")) == "config"

    engines(None, body)


def test_routing_admin_routes_are_served() -> None:
    def body(h: Harness) -> None:
        assert any(p.path.endswith("/routing/simulate/{tenant?}") for p in route_paths(h.egypay))
        # Reached (no gate installed: 403), not the unknown-route 404.
        assert h.send("POST", "/egypay/routing/validate").status == 403

    engines(config_with({"EGYPAY_ROUTING_ADMIN_ROUTES": "true"}), body)


def _wsgi(app: Any, method: str, path: str, body: bytes = b"", headers: dict[str, str] | None = None) -> Any:
    query = ""
    if "?" in path:
        path, query = path.split("?", 1)
    environ: dict[str, Any] = {
        "REQUEST_METHOD": method,
        "PATH_INFO": path,
        "QUERY_STRING": query,
        "CONTENT_LENGTH": str(len(body)) if body else "",
        "wsgi.input": io.BytesIO(body),
    }
    for name, value in (headers or {}).items():
        environ["HTTP_" + name.upper().replace("-", "_")] = value
    seen: dict[str, Any] = {}

    def start_response(status: str, response_headers: list[tuple[str, str]]) -> None:
        seen["status"] = int(status.split(" ", 1)[0])
        seen["headers"] = dict(response_headers)

    seen["body"] = b"".join(app(environ, start_response))
    return seen


def test_package_wsgi_handler_with_tenants() -> None:
    database = Database.from_url(":memory:")
    pkg = Package(
        env=map_env(env()),
        database=database,
        tenancy=StaticTenants({"acme": {"default": "fake", "drivers": {"fake": {"secret": "acme-secret"}}}}),
    )
    try:
        assert pkg.migrate() > 0
        e = pkg.egypay

        def fallback(environ: dict[str, Any], start_response: Any) -> list[bytes]:
            start_response("418 Teapot", [])
            return [b"app"]

        app = pkg.handler(fallback)
        assert _wsgi(app, "GET", "/home")["status"] == 418
        acme = with_tenant(background, "acme")
        started = e.payments().checkout("", new_checkout_request(egp(4100)), acme)
        reference = started.payment.reference
        request = webhook(
            "acme-secret",
            {
                "event_id": "evt_" + reference,
                "reference": reference,
                "status": "paid",
                "amount_minor": 4100,
                "currency": "EGP",
            },
        )
        sent = _wsgi(
            app,
            "POST",
            "/egypay/webhooks/fake/acme",
            request.body,
            {"content-type": "application/json", SIGNATURE_HEADER: request.header(SIGNATURE_HEADER) or ""},
        )
        assert sent["status"] == 200, sent
        assert e.payments().find_or_fail(reference, acme).status == "paid"
        assert _wsgi(app, "POST", "/egypay/webhooks/fake/nobody", b"{}")["status"] == 404
        result = pkg.command("egypay:reconcile --all-tenants")
        assert result.exit_code == 0 and "tenant acme: 0 checked" in result.output
        assert "central: 0 checked" in result.output
    finally:
        database.close()


def test_package_routes_off() -> None:
    pkg = Package(env=map_env({**env(), "EGYPAY_ROUTES": "false"}))
    response = pkg.serve(HttpRequest("GET", "/egypay/transactions/x"))
    assert response.status == 404 and response.body == '{"error":"not found"}'
    assert "cache-control" not in response.headers


def test_signed_webhooks_for_every_signing_driver() -> None:
    for driver in (
        "fake",
        "paymob",
        "fawry",
        "kashier",
        "geidea",
        "paysky",
        "opay",
        "fawaterak",
        "paytabs",
        "xpay",
        "stripe",
        "myfatoorah",
    ):
        from egypay.testing import fixture, signed_webhook

        request = signed_webhook(test_config(driver), fixture(f"{driver}/webhook_paid.json"))
        assert request.body, driver
        assert test_env(driver), driver


def test_cli(tmp_path: Path, monkeypatch: pytest.MonkeyPatch, capsys: pytest.CaptureFixture[str]) -> None:
    from egypay.cli import main

    for key, value in env().items():
        monkeypatch.setenv(key, value)
    monkeypatch.delenv("DATABASE_URL", raising=False)
    monkeypatch.setenv("EGYPAY_DATABASE_URL", "sqlite:" + str(tmp_path / "egypay.sqlite"))
    assert main(["--version"]) == 0
    assert main(["list"]) == 0
    assert "egypay:routing:simulate" in capsys.readouterr().out
    assert main(["migrate"]) == 0
    assert "migration(s) ran" in capsys.readouterr().out
    assert main(["drivers"]) == 0
    assert "default driver: fake" in capsys.readouterr().out
    assert main(["egypay:reconcile", "--older-than", "1"]) == 0
    assert "central: 0 checked" in capsys.readouterr().out
    assert main(["egypay:nothing"]) == 2
    assert main(["egypay:outbox", "--bogus"]) == 2
    assert main([]) == 2
