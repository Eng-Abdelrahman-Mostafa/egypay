"""Port of go/scenarios_rules_test.go (routing rules: S-RULE-001..012)."""

from __future__ import annotations

import json
from collections.abc import Callable
from dataclasses import replace
from typing import Any

import pytest
from egypay.config import Config, config_driver, from_env, map_env
from egypay.db.database import Database, to_big_int
from egypay.drivers.fake import TEST_SECRET, FakeGateway, paid_webhook
from egypay.fx import parse_static_rates
from egypay.gateway.checkout import CheckoutRequest, new_checkout_request
from egypay.gateway.errors import EgypayError
from egypay.gateway.gateway import new_refund_request
from egypay.gateway.money import Money, egp
from egypay.intents import GatewayOption, new_selection
from egypay.package import Package
from egypay.routes import HttpRequest, HttpResponse
from egypay.routing.context import new_context, with_country, with_group
from egypay.routing.evaluate import decision_candidate, decision_trace
from egypay.routing.rules import RuleSet
from egypay.routing.rules_json import parse_rule_set
from egypay.routing.validate import report_is_ok
from egypay.routing_state import AdminRequest, admin_header
from egypay.rules_sources import new_static_rules
from egypay.scope import credentials_func, tenant_scope
from egypay.store import store
from egypay.store.intents import QUOTES, ROUTING_RULES
from egypay.testing.egypaytest import Harness, engines, env, rejection

from scenarios.helpers import expect_code, expect_status, find, merge_env, usd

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
"""``fake`` takes Egyptian customers in EGP; ``intl`` (a fake that only takes USD) everyone else."""


def rules_env(extra: dict[str, str]) -> dict[str, str]:
    return merge_env(
        merge_env(
            env(),
            {
                "EGYPAY_DRIVERS": "intl",
                "EGYPAY_INTL_DRIVER": "fake",
                "EGYPAY_INTL_SECRET": TEST_SECRET,
                "EGYPAY_INTL_CURRENCIES": "USD",
                "EGYPAY_FX_RATES": "USD:EGP=48.25",
            },
        ),
        extra,
    )


def rules_area(extra: dict[str, str] | None) -> Callable[[], Config]:
    return lambda: from_env(map_env(rules_env(extra or {})))


WITH_TWO_RULES = rules_area({"EGYPAY_ROUTING_RULES": TWO_RULES})


def egp_order(minor: int) -> CheckoutRequest:
    return new_checkout_request(egp(minor))


def keyed(request: CheckoutRequest, key: str) -> CheckoutRequest:
    request.idempotency_key = key
    return request


def country_order(minor: int, country: str) -> CheckoutRequest:
    request = egp_order(minor)
    if country != "":
        request.customer = replace(request.customer, country=country)
    return request


def checkouts(g: FakeGateway, want: int, what: str) -> None:
    assert len(g.checkouts()) == want, f"{what}: checkout calls"


def rules_fakes(h: Harness) -> tuple[FakeGateway, FakeGateway]:
    h.fake = h.egypay.fake("fake")
    return h.fake, h.egypay.fake("intl")


def option_of(options: list[GatewayOption], gateway_name: str) -> GatewayOption | None:
    return next((o for o in options if o.gateway == gateway_name), None)


def same_money(got: Money | None, want: Money) -> bool:
    return got is not None and got.minor == want.minor and got.currency == want.currency


def must_rules(text: str) -> RuleSet:
    return parse_rule_set(text)


def admin_request(h: Harness, method: str, path: str, body: str, admin: bool) -> HttpResponse:
    """A request to the routing admin routes, with the x-admin header when admin."""
    headers = {"content-type": "application/json"}
    if admin:
        headers["x-admin"] = "yes"
    return h.egypay.serve(HttpRequest(method, path, headers, body), h.context)


def decode_body(response: HttpResponse) -> dict[str, Any]:
    decoded: dict[str, Any] = json.loads(response.body)
    return decoded


@pytest.mark.scenario("S-RULE-001")
def test_s_rule_001_an_egyptian_customer_pays_locally() -> None:
    def run(h: Harness) -> None:
        local, intl = rules_fakes(h)
        started = h.payments().checkout_routed(country_order(100000, "EG"), None, h.context)
        p = started.payment
        assert p.provider == "fake"
        assert same_money(p.amount, egp(100000))
        assert p.base_amount is None
        assert p.routing_rule == "egypt"
        assert started.intent is not None
        assert started.intent.country == "EG"
        assert started.intent.rules_hash is not None
        checkouts(local, 1, "fake")
        checkouts(intl, 0, "intl")

    engines(WITH_TWO_RULES, run)


@pytest.mark.scenario("S-RULE-002")
def test_s_rule_002_a_foreign_customer_pays_in_usd() -> None:
    def run(h: Harness) -> None:
        local, _ = rules_fakes(h)
        payments = h.payments()
        p = payments.checkout_routed(country_order(100000, "de"), None, h.context).payment
        # 1000.00 EGP at 48.25 EGP per USD is 20.7253... USD: 20.73, half-up to the cent.
        assert p.provider == "intl"
        assert same_money(p.amount, usd(2073))
        assert same_money(p.base_amount, egp(100000))
        assert p.fx_quote_id is not None
        assert p.routing_rule == "world"
        checkouts(local, 0, "fake")
        expect_status(
            h.post("/egypay/webhooks/intl", paid_webhook(p.reference, p.amount)).status, 200, "paid webhook"
        )
        assert find(h, p.reference).status == "paid"

        # Another foreign order, answered with the intent's EGP amount: a mismatch.
        other = payments.checkout_routed(country_order(50000, "FR"), None, h.context).payment
        h.post("/egypay/webhooks/intl", paid_webhook(other.reference, egp(50000)))
        assert find(h, other.reference).status != "paid", (
            "a webhook in the wrong currency settled the payment"
        )

    engines(WITH_TWO_RULES, run)


@pytest.mark.scenario("S-RULE-003")
def test_s_rule_003_the_rate_stays_locked_on_the_intent() -> None:
    def run(h: Harness) -> None:
        rules_fakes(h)
        payments = h.payments()
        intent = payments.create_intent(keyed(country_order(100000, "US"), "order-7"), h.context)
        first = option_of(payments.options(intent.reference, h.context), "intl")
        assert first is not None
        assert first.total.minor == 2073
        assert same_money(first.base_amount, egp(100000))
        assert first.rate is not None

        # The rate source moves; the intent keeps its quote.
        h.egypay.set_rates(parse_static_rates("USD:EGP=50"))
        again = option_of(payments.options(intent.reference, h.context), "intl")
        assert again is not None
        assert again.total.minor == 2073
        decision = payments.decision(intent.reference, h.context)
        assert decision is not None
        assert decision.route_rule == "world"
        candidate = decision_candidate(decision, "intl")
        assert candidate is not None
        assert candidate.quote is not None

        # A fresh intent gets the new rate.
        other = payments.create_intent(country_order(100000, "US"), h.context)
        fresh = option_of(payments.options(other.reference, h.context), "intl")
        assert fresh is not None
        assert fresh.total.minor == 2000

    engines(WITH_TWO_RULES, run)


@pytest.mark.scenario("S-RULE-004")
def test_s_rule_004_an_unknown_country_takes_the_default_route() -> None:
    def run(h: Harness) -> None:
        local, intl = rules_fakes(h)
        payments = h.payments()
        started = payments.checkout_routed(country_order(100000, ""), None, h.context)
        assert started.payment.provider == "fake"
        assert started.payment.routing_rule is None
        checkouts(local, 1, "fake")
        checkouts(intl, 0, "intl")
        assert started.intent is not None
        decision = payments.decision(started.intent.reference, h.context)
        assert decision is not None
        assert decision.country.value is None
        for step in decision.steps:
            assert step.matched is False, f"matched step {step.rule}"

    engines(WITH_TWO_RULES, run)


@pytest.mark.scenario("S-RULE-005")
def test_s_rule_005_execute_refuses_a_gateway_the_decision_does_not_offer() -> None:
    rules = """{ "version": "1", "rules": [
        { "id": "no-intl-for-egypt", "kind": "constrain",
          "when": { "all": [ { "attr": "customer.country", "op": "eq", "value": "EG" } ] },
          "then": { "deny": ["intl"] } } ] }"""

    def run(h: Harness) -> None:
        _, intl = rules_fakes(h)
        payments = h.payments()
        intent = payments.create_intent(country_order(10000, "EG"), h.context)
        error = rejection(lambda: payments.execute(intent.reference, new_selection("intl"), h.context))
        assert isinstance(error, EgypayError)
        assert error.code == "not_allowed"
        assert error.webhook_status() == 403
        checkouts(intl, 0, "intl")
        denied = option_of(payments.options(intent.reference, h.context), "intl")
        assert denied is not None
        assert denied.available is False
        assert denied.reason == "denied_by:no-intl-for-egypt"
        started = payments.execute(intent.reference, new_selection("fake"), h.context)
        assert started.payment.provider == "fake"

    engines(rules_area({"EGYPAY_ROUTING_RULES": rules}), run)


@pytest.mark.scenario("S-RULE-006")
def test_s_rule_006_a_locked_central_rule_beats_the_tenants() -> None:
    def run(h: Harness) -> None:
        local, intl = rules_fakes(h)
        central = must_rules("""{ "version": "1", "rules": [
            { "id": "sanctions", "kind": "constrain", "locked": true,
              "when": { "all": [ { "attr": "customer.country", "op": "eq", "value": "US" } ] },
              "then": { "deny": ["intl"] } },
            { "id": "world", "kind": "route",
              "when": { "all": [ { "attr": "customer.country", "op": "exists" } ] },
              "then": { "gateways": [ { "gateway": "fake" } ] } } ] }""")
        # The tenant replaces both: the unlocked route is theirs, the locked rule stays.
        tenant = must_rules("""{ "version": "1", "rules": [
            { "id": "sanctions", "enabled": false },
            { "id": "world", "kind": "route",
              "when": { "all": [ { "attr": "customer.country", "op": "exists" } ] },
              "then": { "gateways": [ { "gateway": "intl", "currency": "USD" }, { "gateway": "fake" } ] } } ] }""")
        h.egypay.set_rules_sources(new_static_rules().central(central).tenant("7", tenant))
        # The tenant's own merchant accounts.
        h.egypay.resolve_credentials_with(
            credentials_func(
                lambda _ctx, _owner, name, base: config_driver(base, name).credential("secret", TEST_SECRET)
            )
        )
        payments = h.payments().scope(tenant_scope("7"))

        german = payments.checkout_routed(country_order(50000, "DE"), None, h.context)
        assert german.payment.provider == "intl"
        assert german.payment.amount.currency == "USD"
        american = payments.checkout_routed(country_order(50000, "US"), None, h.context)
        assert american.payment.provider == "fake"
        assert american.intent is not None
        decision = payments.decision(american.intent.reference, h.context)
        assert decision is not None
        assert decision.constraints == ["sanctions"]
        assert any(c.gateway == "intl" and c.reason == "denied_by:sanctions" for c in decision.dropped), repr(
            decision.dropped
        )
        checkouts(intl, 1, "intl")
        checkouts(local, 1, "fake")
        report = payments.validate_routing_rules(h.context)
        assert any(d.code == "locked_override_ignored" and d.rule == "sanctions" for d in report.warnings), (
            repr(report.warnings)
        )

    engines(rules_area(None), run)


@pytest.mark.scenario("S-RULE-007")
def test_s_rule_007_an_intent_opened_before_any_rule_is_decided_when_used() -> None:
    def run(h: Harness) -> None:
        rules_fakes(h)
        payments = h.payments()
        intent = payments.create_intent(country_order(100000, "FR"), h.context)
        assert intent.rules_hash is None, "an intent without rules has a rules hash"
        assert payments.decision(intent.reference, h.context) is None

        # Rules arrive; the open intent is decided the next time it is used.
        h.egypay.set_rules_sources(new_static_rules().central(must_rules(TWO_RULES)))
        option = option_of(payments.options(intent.reference, h.context), "intl")
        assert option is not None
        assert option.available is True
        stored = payments.intent(intent.reference, h.context)
        assert stored is not None
        assert stored.country == "FR"
        assert stored.rules_hash is not None
        started = payments.execute(intent.reference, new_selection("intl"), h.context)
        assert same_money(started.payment.amount, usd(2073))

    engines(rules_area(None), run)


@pytest.mark.scenario("S-RULE-008")
def test_s_rule_008_simulate_explains_without_storing() -> None:
    def run(h: Harness) -> None:
        rules_fakes(h)
        quotes = h.count(QUOTES)
        intents = h.count(store.INTENTS)
        decision = h.payments().simulate(with_country(new_context(egp(100000)), "SA"), h.context)
        assert decision.route_rule == "world"
        candidate = decision_candidate(decision, "intl")
        assert candidate is not None
        assert same_money(candidate.amount, usd(2073))
        assert candidate.quote is None
        route = decision_trace(decision)["route"]
        assert route["rule"] == "world"
        assert h.count(QUOTES) == quotes, "simulate stored a quote"
        assert h.count(store.INTENTS) == intents, "simulate stored an intent"

    engines(WITH_TWO_RULES, run)


@pytest.mark.scenario("S-RULE-009")
def test_s_rule_009_unreadable_configured_rules_fail_closed() -> None:
    def run(h: Harness) -> None:
        local, intl = rules_fakes(h)
        expect_code(
            lambda: h.payments().checkout_routed(country_order(10000, "EG"), None, h.context), "config"
        )
        checkouts(local, 0, "fake")
        checkouts(intl, 0, "intl")

    engines(rules_area({"EGYPAY_ROUTING_RULES": "{ not json"}), run)


@pytest.mark.scenario("S-RULE-010")
def test_s_rule_010_a_base_currency_refund_takes_the_proportional_share() -> None:
    def run(h: Harness) -> None:
        rules_fakes(h)
        payments = h.payments()
        p = payments.checkout_routed(country_order(100000, "GB"), None, h.context).payment
        expect_status(
            h.post("/egypay/webhooks/intl", paid_webhook(p.reference, p.amount)).status, 200, "paid webhook"
        )
        assert same_money(p.amount, usd(2073))
        # A third of the order (333.33 EGP) is 6.91 USD of 20.73; the rest takes 13.82.
        first = payments.refund_in_base(p.reference, egp(33333), new_refund_request(egp(0)), h.context)
        assert first.amount_minor == 691
        assert first.currency == "USD"
        assert first.base_amount_minor == 33333
        rest = payments.refund_in_base(p.reference, egp(66667), new_refund_request(egp(0)), h.context)
        assert rest.amount_minor == 1382
        rows = h.db.query(f"select * from {h.db.quote(store.REFUNDS)} order by id")
        assert len(rows) == 2
        assert to_big_int(rows[0]["amount_minor"]) + to_big_int(rows[1]["amount_minor"]) == 2073
        assert rows[0]["base_amount_minor"] is not None
        assert to_big_int(rows[0]["base_amount_minor"]) == 33333

    engines(WITH_TWO_RULES, run)


@pytest.mark.scenario("S-RULE-011")
def test_s_rule_011_the_routing_commands() -> None:
    def new_app(extra: dict[str, str]) -> tuple[Package, Database]:
        """An application on an in-memory SQLite database, migrated (Go's newApp)."""
        database = Database.from_url(":memory:")
        pkg = Package(env=map_env(rules_env(extra)), database=database)
        pkg.migrate()
        return pkg, database

    def succeeds(pkg: Package, line: str, *contains: str) -> None:
        result = pkg.command(line)
        assert result.exit_code == 0, result.output
        for text in contains:
            assert text in result.output

    pkg, database = new_app({"EGYPAY_ROUTING_RULES": TWO_RULES})
    try:
        pkg.egypay.fake("fake")
        pkg.egypay.fake("intl")
        succeeds(
            pkg, "egypay:routing:simulate --amount 1000.00 --country DE", "rule world", "intl", "20.73 USD"
        )
        succeeds(pkg, "egypay:routing:simulate --amount 1000.00 --country EG --json", '"route_rule": "egypt"')
        succeeds(pkg, "egypay:routing:validate", "central: ok")
        succeeds(pkg, "egypay:routing:export", "current-route", "listed_then_configured")
    finally:
        database.close()

    # A rule naming a gateway that doesn't exist fails validation.
    broken = """{"version": "1", "rules": [{"id": "x", "kind": "route",
        "then": {"gateways": [{"gateway": "nowhere"}]}}]}"""
    pkg, database = new_app({"EGYPAY_ROUTING_RULES": broken})
    try:
        pkg.egypay.fake("fake")
        result = pkg.command("egypay:routing:validate")
        assert result.exit_code != 0, result.output
        assert "unknown_gateway" in result.output
    finally:
        database.close()


@pytest.mark.scenario("S-RULE-012")
def test_s_rule_012_the_routing_admin_routes_are_opt_in_and_gated() -> None:
    body = '{"amount": {"minor": "100000", "currency": "EGP"}, "country_signals": {"explicit": "DE"}}'

    def off(h: Harness) -> None:
        # Off by default.
        response = admin_request(
            h, "POST", "/egypay/routing/simulate", '{"amount": {"minor": "100000", "currency": "EGP"}}', True
        )
        expect_status(response.status, 404, "admin routes off")

    engines(WITH_TWO_RULES, off)

    on = rules_area(
        {
            "EGYPAY_ROUTING_RULES": TWO_RULES,
            "EGYPAY_ROUTING_ADMIN_ROUTES": "true",
            "EGYPAY_ROUTING_RULES_TABLE": "true",
        }
    )

    def run(h: Harness) -> None:
        rules_fakes(h)
        # On, but no gate: refused.
        expect_status(admin_request(h, "POST", "/egypay/routing/simulate", body, True).status, 403, "no gate")

        def gate(request: AdminRequest, _ctx: object) -> str | None:
            return "ops" if admin_header(request, "x-admin") == "yes" else None

        h.egypay.set_routing_admin_gate(gate)
        expect_status(
            admin_request(h, "POST", "/egypay/routing/simulate", body, False).status,
            403,
            "without the header",
        )
        response = admin_request(h, "POST", "/egypay/routing/simulate", body, True)
        expect_status(response.status, 200, "simulate")
        decision = decode_body(response)
        candidates = decision["candidates"]
        assert decision["route_rule"] == "world", response.body
        assert candidates[0]["gateway"] == "intl", response.body

        response = admin_request(h, "GET", "/egypay/routing/rules", "", True)
        expect_status(response.status, 200, "rules")
        assert len(decode_body(response)["rules"]) == 2

        # A rule with errors is refused and not stored.
        response = admin_request(
            h,
            "PUT",
            "/egypay/routing/rules/promo",
            '{"kind": "route", "then": {"gateways": [{"gateway": "nowhere"}]}}',
            True,
        )
        expect_status(response.status, 422, "a broken rule")
        errs = decode_body(response)["errors"]
        assert len(errs) > 0, response.body
        assert errs[0]["code"] == "unknown_gateway"
        assert h.count(ROUTING_RULES) == 0

        # A good one is stored, with the gate's actor, and routes from then on.
        vip = """{"kind": "route", "priority": "10",
            "when": {"all": [{"attr": "customer.groups", "op": "intersects", "values": ["vip"]}]},
            "then": {"gateways": [{"gateway": "fake"}]}}"""
        response = admin_request(h, "PUT", "/egypay/routing/rules/vip", vip, True)
        expect_status(response.status, 200, f"the vip rule: {response.body}")
        actors = h.db.query(f"select updated_by from {h.db.quote(ROUTING_RULES)} where rule_id = ?", ["vip"])
        assert len(actors) == 1
        assert actors[0]["updated_by"] == "ops"
        chosen = h.payments().simulate(
            with_group(with_country(new_context(egp(100000)), "DE"), "vip"), h.context
        )
        assert chosen.route_rule == "vip"
        expect_status(admin_request(h, "POST", "/egypay/routing/validate", "", True).status, 200, "validate")

    engines(on, run)


def test_routing_admin_stores_replaces_lists_validates_exports_and_deletes_rules() -> None:
    def run(h: Harness) -> None:
        rules_fakes(h)
        payments = h.payments()
        entry = parse_rule_set("""{"version": "1", "rules": [{"id": "vip", "kind": "route", "priority": "5",
          "then": {"gateways": [{"gateway": "fake"}]}}]}""").rules[0]
        assert report_is_ok(payments.put_routing_rule(entry, None, "ops", h.context))
        assert entry.rule is not None
        entry.rule.priority = 7
        assert report_is_ok(payments.put_routing_rule(entry, None, None, h.context))
        rows = h.db.query(f"select priority, version, updated_by from {h.db.quote(ROUTING_RULES)}")
        assert len(rows) == 1
        assert to_big_int(rows[0]["priority"]) == 7
        assert to_big_int(rows[0]["version"]) == 2
        assert rows[0]["updated_by"] is None
        merged = payments.routing_rules(h.context)
        assert [(r.rule.id, r.source, r.rule.priority) for r in merged.rules] == [("vip", "database", 7)]
        assert report_is_ok(payments.validate_routing_rules(h.context))
        exported = payments.export_routing_rules(h.context)
        first = exported.rules[0].rule
        assert first is not None
        assert first.id == "current-route"
        assert [g.gateway for g in first.then.gateways] == ["fake"]
        assert payments.delete_routing_rule("vip", h.context) is True
        assert payments.delete_routing_rule("vip", h.context) is False
        assert len(payments.routing_rules(h.context).rules) == 0

    engines(rules_area({"EGYPAY_ROUTING_RULES_TABLE": "true"}), run)
