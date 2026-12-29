"""Smoke tests of intents, rules routing, the routing admin, saved cards and payouts (a subset of the
rules and cards scenarios, run on every configured engine)."""

from __future__ import annotations

import json
from collections.abc import Callable
from dataclasses import replace
from types import SimpleNamespace
from typing import Any

from egypay.config import Config, from_env, map_env
from egypay.drivers.fake import TEST_SECRET, FakeGateway, paid_webhook, token_for, webhook
from egypay.fx import parse_static_rates
from egypay.gateway.checkout import CheckoutRequest, new_checkout_request
from egypay.gateway.errors import err_timed_out
from egypay.gateway.gateway import new_refund_request
from egypay.gateway.json import encode_json
from egypay.gateway.money import Money
from egypay.intents import GatewayOption, new_selection
from egypay.payouts import PAYOUT_PENDING, PAYOUT_SUCCEEDED, new_fake_payouts, new_payout_request
from egypay.routed import _wrap_div, rule_surcharge
from egypay.routes import HttpRequest, HttpResponse
from egypay.routing import decision_candidate, decision_trace, new_context, with_country, with_group
from egypay.routing.rules import MoneySpec, SurchargeSpec
from egypay.routing.validate import report_is_ok
from egypay.routing_admin import marshal_indent
from egypay.routing_state import AdminRequest, admin_header
from egypay.settings.crypt import Cipher, Crypt, generate_key, new_crypt
from egypay.store import store
from egypay.testing.egypaytest import Harness, code, engines, env

TWO_RULES = """{
  "version": "1",
  "rules": [
    { "id": "egypt", "kind": "route",
      "when": { "all": [ { "attr": "customer.country", "op": "eq", "value": "EG" } ] },
      "then": { "gateways": [ { "gateway": "fake" } ], "currency": "base" } },
    { "id": "world", "kind": "route", "priority": "-1",
      "when": { "all": [ { "attr": "customer.country", "op": "exists" } ] },
      "then": { "gateways": [ { "gateway": "intl", "currency": "USD" } ], "country_sensitive": true } }
  ],
  "default": { "use": "settings_route" }
}"""


def rules_area(extra: dict[str, str] | None) -> Callable[[], Config]:
    def make() -> Config:
        variables = {
            **env(),
            "EGYPAY_DRIVERS": "intl",
            "EGYPAY_INTL_DRIVER": "fake",
            "EGYPAY_INTL_SECRET": TEST_SECRET,
            "EGYPAY_INTL_CURRENCIES": "USD",
            "EGYPAY_FX_RATES": "USD:EGP=48.25",
            **(extra or {}),
        }
        return from_env(map_env(variables))

    return make


WITH_TWO_RULES = rules_area({"EGYPAY_ROUTING_RULES": TWO_RULES})


def egp(minor: int) -> Money:
    return Money(minor, "EGP")


def usd(minor: int) -> Money:
    return Money(minor, "USD")


def country_order(minor: int, country: str) -> CheckoutRequest:
    request = new_checkout_request(egp(minor))
    if country != "":
        request.customer = replace(request.customer, country=country)
    return request


def fakes(h: Harness) -> tuple[FakeGateway, FakeGateway]:
    h.fake = h.egypay.fake("fake")
    return h.fake, h.egypay.fake("intl")


def option_of(options: list[GatewayOption], gateway_name: str) -> GatewayOption | None:
    return next((o for o in options if o.gateway == gateway_name), None)


def find(h: Harness, reference: str) -> Any:
    payment = h.payments().find(reference, h.context)
    assert payment is not None
    return payment


def test_rules_route_by_country_and_lock_the_rate() -> None:
    def run(h: Harness) -> None:
        local, intl = fakes(h)
        payments = h.payments()
        started = payments.checkout_routed(country_order(100000, "EG"), None, h.context)
        assert started.payment.provider == "fake"
        assert started.payment.base_amount is None
        assert started.payment.routing_rule == "egypt"
        assert started.intent is not None and started.intent.country == "EG"

        p = payments.checkout_routed(country_order(100000, "de"), None, h.context).payment
        # 1000.00 EGP at 48.25 EGP per USD is 20.7253... USD: 20.73, half-up to the cent.
        assert p.provider == "intl"
        assert p.amount == usd(2073)
        assert p.base_amount == egp(100000)
        assert p.fx_quote_id is not None
        assert p.routing_rule == "world"
        assert len(local.checkouts()) == 1
        assert len(intl.checkouts()) == 1
        assert h.post("/egypay/webhooks/intl", paid_webhook(p.reference, p.amount)).status == 200
        assert find(h, p.reference).status == "paid"

        # The quote stays locked on the intent; a fresh intent gets the new rate.
        intent = payments.create_intent(country_order(100000, "US"), h.context)
        first = option_of(payments.options(intent.reference, h.context), "intl")
        assert first is not None and first.total.minor == 2073
        assert first.base_amount == egp(100000) and first.rate is not None
        assert '"base_amount"' in encode_json(first)
        h.egypay.set_rates(parse_static_rates("USD:EGP=50"))
        again = option_of(payments.options(intent.reference, h.context), "intl")
        assert again is not None and again.total.minor == 2073
        decision = payments.decision(intent.reference, h.context)
        assert decision is not None and decision.route_rule == "world"
        candidate = decision_candidate(decision, "intl")
        assert candidate is not None and candidate.quote is not None
        other = payments.create_intent(country_order(100000, "US"), h.context)
        fresh = option_of(payments.options(other.reference, h.context), "intl")
        assert fresh is not None and fresh.total.minor == 2000

    engines(WITH_TWO_RULES, run)


def test_execute_refuses_a_denied_gateway() -> None:
    rules = """{ "version": "1", "rules": [
        { "id": "no-intl-for-egypt", "kind": "constrain",
          "when": { "all": [ { "attr": "customer.country", "op": "eq", "value": "EG" } ] },
          "then": { "deny": ["intl"] } } ] }"""

    def run(h: Harness) -> None:
        _, intl = fakes(h)
        payments = h.payments()
        intent = payments.create_intent(country_order(10000, "EG"), h.context)
        assert (
            code(lambda: payments.execute(intent.reference, new_selection("intl"), h.context))
            == "not_allowed"
        )
        assert len(intl.checkouts()) == 0
        denied = option_of(payments.options(intent.reference, h.context), "intl")
        assert denied is not None and not denied.available
        assert denied.reason == "denied_by:no-intl-for-egypt"
        assert payments.execute(intent.reference, new_selection("fake"), h.context).payment.provider == "fake"

    engines(rules_area({"EGYPAY_ROUTING_RULES": rules}), run)


def test_simulate_and_refund_in_base() -> None:
    def run(h: Harness) -> None:
        fakes(h)
        payments = h.payments()
        quotes = h.count("payment_fx_quotes")
        decision = payments.simulate(with_country(new_context(egp(100000)), "SA"), h.context)
        assert decision.route_rule == "world"
        candidate = decision_candidate(decision, "intl")
        assert candidate is not None and candidate.amount == usd(2073) and candidate.quote is None
        assert decision_trace(decision)["route"]["rule"] == "world"
        assert h.count("payment_fx_quotes") == quotes

        p = payments.checkout_routed(country_order(100000, "GB"), None, h.context).payment
        assert h.post("/egypay/webhooks/intl", paid_webhook(p.reference, p.amount)).status == 200
        first = payments.refund_in_base(p.reference, egp(33333), new_refund_request(egp(0)), h.context)
        assert (first.amount_minor, first.currency, first.base_amount_minor) == (691, "USD", 33333)
        rest = payments.refund_in_base(p.reference, egp(66667), new_refund_request(egp(0)), h.context)
        assert rest.amount_minor == 1382

    engines(WITH_TWO_RULES, run)


def test_unreadable_rules_fail_closed() -> None:
    def run(h: Harness) -> None:
        local, intl = fakes(h)
        assert (
            code(lambda: h.payments().checkout_routed(country_order(10000, "EG"), None, h.context))
            == "config"
        )
        assert len(local.checkouts()) == 0 and len(intl.checkouts()) == 0

    engines(rules_area({"EGYPAY_ROUTING_RULES": "{ not json"}), run)


def test_routing_commands() -> None:
    def run(h: Harness) -> None:
        fakes(h)
        result = h.command("egypay:routing:simulate --amount 1000.00 --country DE")
        assert result.exit_code == 0, result.output
        for text in ("rule world", "intl", "20.73 USD"):
            assert text in result.output
        result = h.command("egypay:routing:simulate --amount 1000.00 --country EG --json")
        assert result.exit_code == 0 and '"route_rule": "egypt"' in result.output, result.output
        result = h.command("egypay:routing:validate")
        assert result.exit_code == 0 and "central: ok" in result.output, result.output
        result = h.command("egypay:routing:export")
        assert result.exit_code == 0, result.output
        assert "current-route" in result.output and "listed_then_configured" in result.output

    engines(WITH_TWO_RULES, run)


def admin(h: Harness, method: str, path: str, body: str, is_admin: bool) -> HttpResponse:
    headers = {"content-type": "application/json"}
    if is_admin:
        headers["x-admin"] = "yes"
    return h.egypay.serve(HttpRequest(method, path, headers, body), h.context)


def test_routing_admin_routes() -> None:
    body = '{"amount": {"minor": "100000", "currency": "EGP"}, "country_signals": {"explicit": "DE"}}'

    def off(h: Harness) -> None:
        assert admin(h, "POST", "/egypay/routing/simulate", body, True).status == 404

    engines(WITH_TWO_RULES, off)

    def on(h: Harness) -> None:
        fakes(h)
        assert admin(h, "POST", "/egypay/routing/simulate", body, True).status == 403

        def gate(request: AdminRequest, ctx: object) -> str | None:
            return "ops" if admin_header(request, "x-admin") == "yes" else None

        h.egypay.set_routing_admin_gate(gate)
        assert admin(h, "POST", "/egypay/routing/simulate", body, False).status == 403
        response = admin(h, "POST", "/egypay/routing/simulate", body, True)
        assert response.status == 200, response.body
        decision = json.loads(response.body)
        assert decision["route_rule"] == "world" and decision["candidates"][0]["gateway"] == "intl"
        assert list(decision) == [
            "rules_hash",
            "route_rule",
            "constraints",
            "candidates",
            "dropped",
            "fallback_used",
            "error",
            "country_sensitive",
            "tags",
            "country",
            "context",
            "steps",
            "legacy",
        ]

        response = admin(h, "GET", "/egypay/routing/rules", "", True)
        assert response.status == 200 and len(json.loads(response.body)["rules"]) == 2

        broken = '{"kind": "route", "then": {"gateways": [{"gateway": "nowhere"}]}}'
        response = admin(h, "PUT", "/egypay/routing/rules/promo", broken, True)
        assert response.status == 422, response.body
        assert json.loads(response.body)["errors"][0]["code"] == "unknown_gateway"
        assert h.count("payment_routing_rules") == 0

        vip = """{"kind": "route", "priority": "10",
            "when": {"all": [{"attr": "customer.groups", "op": "intersects", "values": ["vip"]}]},
            "then": {"gateways": [{"gateway": "fake"}]}}"""
        response = admin(h, "PUT", "/egypay/routing/rules/vip", vip, True)
        assert response.status == 200, response.body
        row = h.db.first("select updated_by from payment_routing_rules where rule_id = ?", ["vip"])
        assert row is not None and row["updated_by"] == "ops"
        chosen = h.payments().simulate(
            with_group(with_country(new_context(egp(100000)), "DE"), "vip"), h.context
        )
        assert chosen.route_rule == "vip"
        assert admin(h, "POST", "/egypay/routing/validate", "", True).status == 200

        report = h.payments().validate_routing_rules(h.context)
        assert report_is_ok(report)
        assert h.payments().delete_routing_rule("vip", h.context) is True
        assert h.payments().delete_routing_rule("vip", h.context) is False

    engines(
        rules_area(
            {
                "EGYPAY_ROUTING_RULES": TWO_RULES,
                "EGYPAY_ROUTING_ADMIN_ROUTES": "true",
                "EGYPAY_ROUTING_RULES_TABLE": "true",
            }
        ),
        on,
    )


def test_marshal_indent_matches_go() -> None:
    assert marshal_indent({"a": [1, {}], "b": "<x>", "c": []}) == (
        '{\n  "a": [\n    1,\n    {}\n  ],\n  "b": "\\u003cx\\u003e",\n  "c": []\n}'
    )


def test_rule_surcharge_rounds_half_up_and_clamps() -> None:
    def plan_with(*specs: SurchargeSpec) -> Any:
        # rule_surcharge reads only the plan's surcharge list.
        return SimpleNamespace(surcharge=list(specs))

    plan = plan_with(SurchargeSpec(bps="150"), SurchargeSpec(fixed=MoneySpec("100", "egp"), gateway="fake"))
    # 1.5% of 10 001 is 150.015: 150; the fixed part applies to fake only (currency case-folded).
    assert rule_surcharge(plan, "fake", "", egp(10001)) == 250
    assert rule_surcharge(plan, "other", "", egp(10001)) == 150
    # 1.5% of 10 034 is 150.51: 151 (half-up).
    assert rule_surcharge(plan, "other", "", egp(10034)) == 151
    # A negative part is clamped to zero.
    assert rule_surcharge(plan_with(SurchargeSpec(bps="-150")), "fake", "", egp(10001)) == 0
    # A method-restricted surcharge needs a method.
    method_only = plan_with(SurchargeSpec(fixed=MoneySpec("7", "EGP"), method="card"))
    assert rule_surcharge(method_only, "fake", "", egp(100)) == 0
    assert rule_surcharge(method_only, "fake", "card", egp(100)) == 7
    assert _wrap_div(-15, 10) == -1 and _wrap_div(15, 10) == 1


def with_app_key(h: Harness) -> Crypt:
    crypt = new_crypt(generate_key(Cipher.AES256CBC))
    h.egypay.set_encrypter(crypt)
    return crypt


def card_checkout(minor: int, customer: str, save: bool) -> CheckoutRequest:
    request = new_checkout_request(egp(minor))
    request.customer = replace(request.customer, id=customer, first_name="Mona", last_name="Adel")
    if save:
        request.options = {**request.options, "save_card": True}
    return request


def test_saved_cards() -> None:
    def run(h: Harness) -> None:
        with_app_key(h)
        payments = h.payments()
        reference = payments.checkout(
            "fake", card_checkout(1000, "cust-1", True), h.context
        ).payment.reference
        hook = webhook(
            TEST_SECRET,
            {
                "reference": reference,
                "status": "paid",
                "amount_minor": 1000,
                "currency": "EGP",
                "card_token": token_for(reference),
                "card_last_four": "4242",
                "card_brand": "visa",
            },
        )
        assert h.post("/egypay/webhooks/fake", hook).status == 200
        cards = payments.saved_cards("cust-1", h.context)
        assert len(cards) == 1
        card = cards[0]
        assert card.last_four == "4242" and card.provider == "fake" and card.reference == reference
        assert card.token is not None and token_for(reference) not in card.token
        assert "token" not in json.loads(encode_json(card))
        assert token_for(reference) not in repr(card)

        charged = payments.charge_saved_card(card.id, card_checkout(7500, "cust-1", False), h.context)
        assert charged.payment.status == "paid"
        assert h.fake.saved_card_charges()[0].token == token_for(reference)
        assert code(
            lambda: payments.charge_saved_card(card.id, card_checkout(7500, "cust-2", False), h.context)
        ) == ("invalid_request")
        payments.delete_saved_card(card.id, h.context)
        assert payments.saved_cards("cust-1", h.context) == []
        assert code(
            lambda: payments.charge_saved_card(card.id, card_checkout(7500, "cust-1", False), h.context)
        ) == ("not_found")

    engines(None, run)


def test_payouts() -> None:
    def run(h: Harness) -> None:
        crypt = with_app_key(h)
        payouts = new_fake_payouts()
        h.egypay.extend_payouts(payouts)
        service = h.payments().payouts()

        def request() -> Any:
            return new_payout_request(egp(25000), "wallet", "01012345678", "payout-1").with_recipient_name(
                "Mona"
            )

        sent = service.send("fake", request(), h.context)
        assert sent.destination_hint == "…5678"
        assert "5678" not in sent.destination
        assert crypt.decrypt_string(sent.destination) == "01012345678"
        assert "destination" not in json.loads(encode_json(sent))
        assert "01012345678" not in str(request()) and "01012345678" not in repr(sent)
        assert service.send("fake", request(), h.context).reference == sent.reference
        assert len(payouts.sent()) == 1
        conflicting = new_payout_request(egp(25000), "wallet", "01099999999", "payout-1")
        assert code(lambda: service.send("fake", conflicting, h.context)) == "idempotency_conflict"

        payouts.fail_next(err_timed_out("fake"))

        def second() -> Any:
            return new_payout_request(egp(1000), "wallet", "01011111111", "payout-2")

        assert code(lambda: service.send("fake", second(), h.context)) != ""
        pending = service.send("fake", second(), h.context)
        assert pending.payout_status() == PAYOUT_PENDING and pending.last_error is not None
        assert len(payouts.sent()) == 1

        payouts.set_status(pending.reference, PAYOUT_SUCCEEDED)
        done = service.sync(pending.reference, h.context)
        assert done.payout_status() == PAYOUT_SUCCEEDED and done.completed_at is not None

        # Provider calls are refused inside a database transaction, and nothing is stored.
        refused: list[str] = []
        third = new_payout_request(egp(5000), "wallet", "01012345678", "payout-tx")
        store.transaction(
            h.egypay.bind(h.context),
            lambda: refused.append(code(lambda: service.send("fake", third, h.context))),
        )
        assert refused == ["framework"]
        assert h.count("payment_payouts") == 2

    engines(None, run)
