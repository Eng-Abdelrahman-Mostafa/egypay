#!/usr/bin/env python3
"""Writes the language-neutral conformance vectors under spec/vectors/egypay.

The expected values are written by hand from the specification (docs/ROUTING.md); the FX and
refund values are re-derived here with exact rational arithmetic as a cross-check. Re-run after
editing a case:

    python3 spec/tools/generate_vectors.py

Integers that are amounts are strings. Every case carries its own facts, rules and clock.
"""

import copy
import hashlib
import json
import os
from fractions import Fraction

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "vectors", "egypay")


def write(path, suite):
    full = os.path.join(ROOT, path)
    os.makedirs(os.path.dirname(full), exist_ok=True)
    with open(full, "w", encoding="utf-8") as handle:
        json.dump(suite, handle, indent=2, ensure_ascii=False)
        handle.write("\n")


def suite(name, operation, cases):
    return {"format": "1", "suite": name, "operation": operation, "profile": "extended", "cases": cases}


# ---------------------------------------------------------------------------------------------
# Shared fixture F0 (gateway facts)

F0 = {
    "gateways": {
        "paymob": {
            "driver": "paymob", "configured": True, "enabled": True, "circuit_open": False,
            "currencies": ["EGP"], "methods": ["card", "wallet", "apple_pay", "kiosk"],
            "limits": {"EGP": {"min_minor": "100"}},
        },
        "fawry": {
            "driver": "fawry", "configured": True, "enabled": True, "circuit_open": False,
            "currencies": ["EGP"], "methods": ["fawry_reference", "card", "wallet"],
            "limits": {"EGP": {"max_minor": "5000000"}},
        },
        "myfatoorah": {
            "driver": "myfatoorah", "configured": True, "enabled": True, "circuit_open": False,
            "currencies": ["SAR", "AED", "KWD", "EGP"], "methods": ["card", "apple_pay"],
        },
        "stripe": {
            "driver": "stripe", "configured": True, "enabled": True, "circuit_open": False,
            "currencies": ["USD", "EUR", "EGP", "SAR", "AED"],
            "methods": ["card", "apple_pay", "google_pay", "link"],
            "limits": {"USD": {"min_minor": "50"}, "EUR": {"min_minor": "50"}, "AED": {"min_minor": "200"}},
        },
        "paypal": {
            "driver": "paypal", "configured": True, "enabled": True, "circuit_open": False,
            "currencies": ["USD", "EUR", "GBP"], "methods": ["paypal", "card"],
        },
        "kashier": {
            "driver": "kashier", "configured": False, "enabled": True, "circuit_open": False,
            "currencies": ["EGP"], "methods": ["card", "wallet"],
        },
    },
    "rates": [
        {"from": "USD", "to": "EGP", "rate": "48.25", "per": "1", "provider": "static"},
        {"from": "SAR", "to": "EGP", "rate": "13.10", "per": "1", "provider": "static"},
    ],
    "fx": {"rounding": "half_up", "markup_bps": "0"},
    "settings_route": ["paymob", "kashier"],
}


def facts(**changes):
    out = copy.deepcopy(F0)
    for gateway, patch in changes.items():
        out["gateways"][gateway].update(patch)
    return out


R1 = {
    "version": "1",
    "rules": [
        {
            "id": "gulf-myfatoorah",
            "description": "GCC customers pay through MyFatoorah in their own currency",
            "kind": "route", "priority": "200", "enabled": True,
            "when": {"all": [{"attr": "customer.country", "op": "in",
                              "values": ["SA", "AE", "KW", "QA", "BH", "OM"]}]},
            "then": {"gateways": [{"gateway": "myfatoorah", "currency": "local"}], "fallback": "none"},
        },
        {
            "id": "egypt-local", "kind": "route", "priority": "100",
            "when": {"all": [{"attr": "customer.country", "op": "eq", "value": "EG"}]},
            "then": {
                "gateways": [
                    {"gateway": "paymob", "methods": ["card", "wallet", "apple_pay"]},
                    {"gateway": "fawry", "methods": ["fawry_reference", "card"]},
                ],
                "currency": "base",
            },
        },
        {
            "id": "rest-of-world", "kind": "route", "priority": "10",
            "when": {"all": [{"attr": "customer.country", "op": "exists"}]},
            "then": {"gateways": [
                {"gateway": "stripe", "currency": "USD"},
                {"gateway": "paypal", "currency": "USD", "methods": ["paypal"]},
            ]},
        },
        {
            "id": "topup-method-limits", "kind": "constrain",
            "when": {"all": [{"attr": "purpose", "op": "eq", "value": "top_up"}]},
            "then": {"deny_methods": ["bnpl", "bank_installments", "wallet"]},
        },
        {
            "id": "big-tickets-not-on-fawry", "kind": "constrain",
            "when": {"all": [{"attr": "amount", "op": "between",
                              "min": {"minor": "5000000", "currency": "EGP"}}]},
            "then": {"deny": ["fawry"]},
        },
    ],
    "default": {"use": "settings_route"},
}


def rules(*items, default=None):
    out = {"version": "1", "rules": list(items)}
    if default is not None:
        out["default"] = default
    return out


def egp(minor):
    return {"minor": str(minor), "currency": "EGP"}


def ctx(amount=100000, currency="EGP", country=None, **extra):
    out = {"amount": {"minor": str(amount), "currency": currency}}
    if country is not None:
        out["country_signals"] = {"explicit": country}
    out.update(extra)
    return out


def c(gateway, currency, amount, role="route", methods=None):
    out = {"gateway": gateway, "role": role, "currency": currency, "amount": str(amount)}
    if methods is not None:
        out["methods"] = methods
    return out


def d(gateway, reason):
    return {"gateway": gateway, "reason": reason}


NOW = "2026-12-18T12:00:00Z"

# The default route with F0 and 1000.00 EGP: the settings route, then every other gateway.
DEFAULT_ROUTE = [
    c("paymob", "EGP", 100000),
    c("fawry", "EGP", 100000, "picker_only"),
    c("myfatoorah", "EGP", 100000, "picker_only"),
    c("stripe", "EGP", 100000, "picker_only"),
]
DEFAULT_DROPPED = [d("kashier", "not_configured"), d("paypal", "currency_unsupported:EGP")]


def case(id_, description, rules_or_layers, context, expected, facts_=None, now=NOW, **more):
    input_ = {"context": context, "facts": facts_ if facts_ is not None else copy.deepcopy(F0), "now": now}
    if isinstance(rules_or_layers, list):
        input_["layers"] = rules_or_layers
    else:
        input_["rules"] = rules_or_layers
    input_.update(more)
    return {"id": id_, "description": description, "input": input_, "expected": expected}


def expect(candidates, route_rule=None, dropped=None, error=None, constraints=None, **more):
    out = {"route_rule": route_rule, "error": error, "candidates": candidates, "dropped": dropped or []}
    if constraints is not None:
        out["constraints"] = constraints
    out.update(more)
    return out


P = "egypay.routing.eval."

route_any = lambda id_, gateways, **then: {"id": id_, "kind": "route", "then": {"gateways": gateways, **then}}

eval_cases = [
    case(P + "empty_rules_reproduce_0_2",
         "No rules: the settings route, then every other configured gateway (0.2).",
         rules(), ctx(), expect(DEFAULT_ROUTE, dropped=DEFAULT_DROPPED, legacy=True)),
    case(P + "egypt_local", "An Egyptian customer: the local gateways in EGP.", R1, ctx(country="EG"),
         expect([c("paymob", "EGP", 100000), c("fawry", "EGP", 100000)], "egypt-local", constraints=[])),
    case(P + "gulf_local_currency", "A Saudi customer: MyFatoorah in SAR (100000 / 13.10, half up).",
         R1, ctx(country="SA"), expect([c("myfatoorah", "SAR", 7634)], "gulf-myfatoorah")),
    case(P + "rest_of_world_usd", "Any other known country: Stripe and PayPal in USD.", R1, ctx(country="DE"),
         expect([c("stripe", "USD", 2073), c("paypal", "USD", 2073, methods=["paypal"])], "rest-of-world")),
    case(P + "unknown_country_not_matched_by_not_in",
         "A missing attribute makes `not_in` false: the rule doesn't match.",
         rules({"id": "foreign", "kind": "route",
                "when": {"attr": "customer.country", "op": "not_in", "values": ["EG"]},
                "then": {"gateways": [{"gateway": "stripe", "currency": "USD"}]}}),
         ctx(), expect(DEFAULT_ROUTE, dropped=DEFAULT_DROPPED)),
    case(P + "not_wraps_missing_as_true", "`not` around a false leaf on a missing attribute is true.",
         rules({"id": "x", "kind": "route",
                "when": {"not": {"attr": "customer.country", "op": "in", "values": ["EG"]}},
                "then": {"gateways": [{"gateway": "stripe", "currency": "USD"}]}}),
         ctx(), expect([c("stripe", "USD", 2073)], "x")),
    case(P + "missing_routes_explicitly", "`missing` routes customers without a country.",
         {**R1, "rules": R1["rules"] + [{"id": "unknown", "kind": "route", "priority": "5",
                                          "when": {"attr": "customer.country", "op": "missing"},
                                          "then": {"gateways": [{"gateway": "paymob"}]}}]},
         ctx(), expect([c("paymob", "EGP", 100000)], "unknown")),
    case(P + "country_case_normalised", "Country codes are upper-cased.", R1, ctx(country="eg"),
         expect([c("paymob", "EGP", 100000), c("fawry", "EGP", 100000)], "egypt-local")),
    case(P + "malformed_country_is_missing", "A malformed country is missing.", R1, ctx(country="EGY"),
         expect(DEFAULT_ROUTE, dropped=DEFAULT_DROPPED)),
    case(P + "groups_case_sensitive", "Customer groups compare case-sensitively.",
         rules(route_any("vip", [{"gateway": "stripe"}]) | {
             "when": {"attr": "customer.groups", "op": "intersects", "values": ["vip"]}}),
         ctx(customer={"groups": ["VIP"]}), expect(DEFAULT_ROUTE, dropped=DEFAULT_DROPPED)),
    case(P + "between_min_inclusive", "`between` includes its minimum: a 50,000.00 EGP payment skips Fawry.",
         R1, ctx(amount=5000000, country="EG"),
         expect([c("paymob", "EGP", 5000000)], "egypt-local",
                dropped=[d("fawry", "denied_by:big-tickets-not-on-fawry")],
                constraints=["big-tickets-not-on-fawry"])),
    case(P + "between_max_exclusive", "`between` excludes its maximum.",
         rules(route_any("small-on-fawry", [{"gateway": "fawry"}]) | {
             "when": {"attr": "amount", "op": "between", "max": egp(100000)}}),
         ctx(), expect(DEFAULT_ROUTE, dropped=DEFAULT_DROPPED)),
    case(P + "between_other_currency_false", "`between` in another currency is false (no implicit FX).",
         rules({"id": "big", "kind": "constrain",
                "when": {"attr": "amount", "op": "between", "min": egp(5000000)},
                "then": {"deny": ["stripe"]}},
               route_any("usd", [{"gateway": "stripe"}]) | {
                   "when": {"attr": "currency", "op": "eq", "value": "USD"}}),
         ctx(amount=10000, currency="USD"), expect([c("stripe", "USD", 10000)], "usd", constraints=[])),
    case(P + "constraint_merges_across_route", "Constraints narrow the methods of every route entry.",
         R1, ctx(country="EG", purpose="top_up"),
         expect([c("paymob", "EGP", 100000, methods=["card", "apple_pay"]),
                 c("fawry", "EGP", 100000, methods=["fawry_reference", "card"])],
                "egypt-local", constraints=["topup-method-limits"])),
    case(P + "constraint_currency_forces", "A constraint's currency overrides the route's `base`.",
         rules({"id": "api-usd", "kind": "constrain",
                "when": {"attr": "channel", "op": "eq", "value": "api"}, "then": {"currency": "USD"}},
               route_any("stripe-only", [{"gateway": "stripe", "currency": "base"}]) | {
                   "when": {"attr": "customer.country", "op": "eq", "value": "EG"}}),
         ctx(country="EG", channel="api"), expect([c("stripe", "USD", 2073)], "stripe-only", constraints=["api-usd"])),
    case(P + "gulf_local_unsupported_qa", "QAR isn't taken and there's no fallback currency: no gateway.",
         R1, ctx(country="QA"),
         expect([], "gulf-myfatoorah", dropped=[d("myfatoorah", "currency_unsupported:QAR")], error="no_gateway")),
    case(P + "paypal_drops_egp", "PayPal doesn't take EGP.",
         rules(route_any("pp", [{"gateway": "paypal", "currency": "base"}])), ctx(),
         expect([], "pp", dropped=[d("paypal", "currency_unsupported:EGP")], error="no_gateway")),
    case(P + "fallback_default", "`fallback: default` continues with the default route.",
         rules(route_any("pp", [{"gateway": "paypal", "currency": "base"}], fallback="default")), ctx(),
         expect(DEFAULT_ROUTE, "pp", dropped=[d("paypal", "currency_unsupported:EGP")] + DEFAULT_DROPPED,
                fallback_used=True)),
    case(P + "below_minimum_after_fx", "20.00 EGP is 0.41 USD: under Stripe's 0.50 minimum.",
         R1, ctx(amount=2000, country="DE"),
         expect([c("paypal", "USD", 41, methods=["paypal"])], "rest-of-world", dropped=[d("stripe", "below_minimum")])),
    case(P + "circuit_open_dropped", "An open circuit drops the gateway.", R1, ctx(country="EG"),
         expect([c("fawry", "EGP", 100000)], "egypt-local", dropped=[d("paymob", "circuit_open")]),
         facts_=facts(paymob={"circuit_open": True})),
    case(P + "first_route_match_wins", "The higher priority route rule wins.",
         rules(route_any("low", [{"gateway": "paymob"}]) | {"priority": "10"},
               route_any("high", [{"gateway": "fawry"}]) | {"priority": "20"}),
         ctx(), expect([c("fawry", "EGP", 100000)], "high")),
    case(P + "priority_tie_keeps_position", "Equal priorities keep their order.",
         rules(route_any("first", [{"gateway": "paymob"}]), route_any("second", [{"gateway": "fawry"}])),
         ctx(), expect([c("paymob", "EGP", 100000)], "first")),
    case(P + "locked_central_deny_beats_tenant_route", "A locked central deny applies to a tenant's route.",
         [{"owner": "central", "source": "config",
           "rules": rules({"id": "no-stripe", "kind": "constrain", "locked": True, "then": {"deny": ["stripe"]}})},
          {"owner": "tenant", "source": "database",
           "rules": rules(route_any("t-route", [{"gateway": "stripe", "currency": "USD"},
                                                 {"gateway": "paypal", "currency": "USD"}]))}],
         ctx(country="DE"),
         expect([c("paypal", "USD", 2073)], "t-route", dropped=[d("stripe", "denied_by:no-stripe")],
                constraints=["no-stripe"])),
    case(P + "tenant_overrides_unlocked_central", "A tenant rule replaces an unlocked central rule.",
         [{"owner": "central", "source": "config",
           "rules": rules(route_any("egypt-local", [{"gateway": "paymob"}]))},
          {"owner": "tenant", "source": "database",
           "rules": rules(route_any("egypt-local", [{"gateway": "fawry"}]))}],
         ctx(country="EG"), expect([c("fawry", "EGP", 100000)], "egypt-local")),
    case(P + "tenant_override_of_locked_ignored", "A tenant can't replace a locked central rule.",
         [{"owner": "central", "source": "config",
           "rules": rules(route_any("egypt-local", [{"gateway": "paymob"}]) | {"locked": True})},
          {"owner": "tenant", "source": "database",
           "rules": rules(route_any("egypt-local", [{"gateway": "fawry"}]))}],
         ctx(country="EG"), expect([c("paymob", "EGP", 100000)], "egypt-local",
                                   diagnostics=["locked_override_ignored"])),
    case(P + "tenant_disables_central", "A tenant patch disables an unlocked central rule.",
         [{"owner": "central", "source": "config",
           "rules": rules(route_any("egypt-local", [{"gateway": "paymob"}, {"gateway": "fawry"}]) | {
               "when": {"attr": "customer.country", "op": "eq", "value": "EG"}})},
          {"owner": "tenant", "source": "database", "rules": rules({"id": "egypt-local", "enabled": False})}],
         ctx(country="EG"), expect(DEFAULT_ROUTE, dropped=DEFAULT_DROPPED)),
    case(P + "time_window_cairo", "Friday 11:30 in Cairo (09:30 UTC, UTC+2 in December) is inside 10:00–14:00.",
         rules(route_any("friday", [{"gateway": "fawry"}]) | {
             "when": {"attr": "now", "op": "time", "days": ["fri"], "from": "10:00", "to": "14:00",
                      "tz": "Africa/Cairo"}}),
         ctx(), expect([c("fawry", "EGP", 100000)], "friday"), now="2026-12-18T09:30:00Z",
         tags=["tzdata>=2023c"]),
    case(P + "time_window_spans_midnight", "A window from 22:00 to 06:00 includes 02:30.",
         rules(route_any("night", [{"gateway": "fawry"}]) | {
             "when": {"attr": "now", "op": "time", "from": "22:00", "to": "06:00", "tz": "UTC"}}),
         ctx(), expect([c("fawry", "EGP", 100000)], "night"), now="2026-12-18T02:30:00Z"),
    case(P + "unconfigured_gateway_in_rule", "A gateway without credentials is dropped.",
         rules(route_any("r", [{"gateway": "kashier"}, {"gateway": "paymob"}])), ctx(),
         expect([c("paymob", "EGP", 100000)], "r", dropped=[d("kashier", "not_configured")])),
    case(P + "local_currency_fallback", "JPY isn't taken: the entry's fallback currency is used.",
         rules(route_any("world", [{"gateway": "stripe", "currency": "local", "currency_fallback": "USD"}])),
         ctx(country="JP"), expect([c("stripe", "USD", 2073)], "world")),
    case(P + "method_filter_drops", "No route gateway offers the requested method.",
         R1, ctx(country="DE", methods=["fawry_reference"]),
         expect([], "rest-of-world", dropped=[d("stripe", "method_unavailable"), d("paypal", "method_unavailable")],
                error="no_gateway")),
]

refilter_cases = [
    {"id": "egypay.routing.refilter.snapshot_then_circuit_closes",
     "description": "The snapshot is taken while Paymob's circuit is open; later facts close it.",
     "input": {"rules": R1, "context": ctx(country="EG"), "now": NOW,
               "facts_at_snapshot": facts(paymob={"circuit_open": True}), "facts": copy.deepcopy(F0)},
     "expected": {
         "at_snapshot": expect([c("fawry", "EGP", 100000)], "egypt-local", dropped=[d("paymob", "circuit_open")]),
         "after": expect([c("paymob", "EGP", 100000), c("fawry", "EGP", 100000)], "egypt-local"),
     }},
]

# ---------------------------------------------------------------------------------------------
# Merge

M = "egypay.routing.merge."


def sha256(text):
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def canonical(value):
    """Sorted keys, no whitespace, integers as strings (the rule model has no bare numbers)."""
    return json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=False)


def explicit(rule):
    """A rule with its defaults written out, as the canonical form carries them."""
    out = {"enabled": True, "locked": False, "priority": "0"}
    out.update(rule)
    return out


CANONICAL_R1 = canonical({"default": R1["default"], "rules": [explicit(r) for r in R1["rules"]], "version": "1"})
CANONICAL_EMPTY = canonical({"default": {"use": "settings_route"}, "rules": [], "version": "1"})
merge_cases = [
    {"id": M + "order_layer_priority_position",
     "description": "Central locked first, then the tenant's, then unlocked central; priority, then position.",
     "input": {"layers": [
         {"owner": "central", "source": "config", "rules": rules(
             route_any("a", [{"gateway": "paymob"}]),
             route_any("b", [{"gateway": "paymob"}]) | {"priority": "5"},
             route_any("lk", [{"gateway": "paymob"}]) | {"locked": True})},
         {"owner": "tenant", "source": "database", "rules": rules(
             route_any("t1", [{"gateway": "fawry"}]),
             route_any("t2", [{"gateway": "fawry"}]) | {"priority": "1"})},
     ]},
     "expected": {"order": ["lk", "t2", "t1", "b", "a"], "diagnostics": []}},
    {"id": M + "later_source_replaces_by_id",
     "description": "A later central source replaces an earlier one's rule with the same id.",
     "input": {"layers": [
         {"owner": "central", "source": "code", "rules": rules(route_any("x", [{"gateway": "paymob"}]),
                                                              route_any("y", [{"gateway": "paymob"}]))},
         {"owner": "central", "source": "config", "rules": rules(route_any("x", [{"gateway": "fawry"}]))},
     ]},
     # The replacement belongs to the later source, so it sorts with that source.
     "expected": {"order": ["y", "x"], "gateways": {"x": ["fawry"]}, "diagnostics": []}},
    {"id": M + "locked_layer_blocks_tenant_rules",
     "description": "A locked central layer: tenants can't add or replace rules.",
     "input": {"layers": [
         {"owner": "central", "source": "settings", "locked": True,
          "rules": rules(route_any("x", [{"gateway": "paymob"}]))},
         {"owner": "tenant", "source": "settings", "rules": rules(route_any("x", [{"gateway": "fawry"}]),
                                                                  route_any("t", [{"gateway": "fawry"}]))},
     ]},
     "expected": {"order": ["x"], "gateways": {"x": ["paymob"]},
                  "diagnostics": ["locked_override_ignored", "locked_override_ignored"]}},
    {"id": M + "canonical_hash",
     "description": "The canonical JSON of the merged rules (keys sorted, no whitespace, defaults written out) and its SHA-256.",
     "input": {"layers": [{"owner": "central", "source": "config", "rules": R1}]},
     "expected": {"canonical": CANONICAL_R1, "rules_hash": sha256(CANONICAL_R1)}},
    {"id": M + "empty_hash",
     "description": "The hash of no rules (the 0.2 behaviour).",
     "input": {"layers": []},
     "expected": {"canonical": CANONICAL_EMPTY, "rules_hash": sha256(CANONICAL_EMPTY)}},
]

# ---------------------------------------------------------------------------------------------
# Validation: one case per code

V = "egypay.routing.validate."
ok_route = route_any("r", [{"gateway": "paymob"}])


def vcase(code, description, document, errors, warnings, fx_available=True, layers=None):
    input_ = {"facts": copy.deepcopy(F0), "fx_available": fx_available}
    if layers is not None:
        input_["layers"] = layers
    else:
        input_["document"] = document
    return {"id": V + code, "description": description, "input": input_,
            "expected": {"errors": sorted(errors), "warnings": sorted(warnings)}}


validate_cases = [
    vcase("valid", "R1 is valid.", R1, [], []),
    vcase("schema", "`rules` must be a list.", {"version": "1", "rules": "none"}, ["schema"], []),
    vcase("schema_version", "Only version 1.", rules(ok_route) | {"version": "2"}, ["schema"], []),
    vcase("duplicate_id", "Two rules with one id.", rules(ok_route, ok_route), ["duplicate_id"], []),
    vcase("unknown_attribute", "No such attribute.",
          rules(ok_route | {"when": {"attr": "customer.age", "op": "exists"}}), ["unknown_attribute"], []),
    vcase("unknown_operator", "No such operator.",
          rules(ok_route | {"when": {"attr": "customer.country", "op": "matches", "value": "E*"}}),
          ["unknown_operator"], []),
    vcase("bad_operand", "`eq` on a set attribute.",
          rules(ok_route | {"when": {"attr": "methods", "op": "eq", "value": "card"}}), ["bad_operand"], []),
    vcase("post_hoc_attribute", "The card's country is known only after the payment.",
          rules(ok_route | {"when": {"attr": "card.bin_country", "op": "eq", "value": "EG"}}),
          ["post_hoc_attribute"], []),
    vcase("invalid_country", "`EGY` isn't alpha-2.",
          rules(ok_route | {"when": {"attr": "customer.country", "op": "eq", "value": "EGY"}}),
          ["invalid_country"], []),
    vcase("invalid_currency", "`EGPP` isn't ISO 4217.",
          rules(ok_route | {"when": {"attr": "currency", "op": "eq", "value": "EGPP"}}), ["invalid_currency"], []),
    vcase("invalid_timezone", "No such time zone.",
          rules(ok_route | {"when": {"attr": "now", "op": "time", "from": "10:00", "to": "12:00",
                                     "tz": "Mars/Olympus"}}), ["invalid_timezone"], []),
    vcase("range_empty", "min ≥ max.",
          rules(ok_route | {"when": {"attr": "amount", "op": "between", "min": egp(500), "max": egp(100)}}),
          ["range_empty"], []),
    vcase("unknown_gateway", "No gateway `nope`.",
          rules({"id": "c", "kind": "constrain", "then": {"deny": ["nope"]}}), ["unknown_gateway"], []),
    vcase("gateway_not_configured", "Kashier has no credentials (a warning).",
          rules(route_any("r", [{"gateway": "kashier"}])), [], ["gateway_not_configured"]),
    vcase("currency_unsupported", "PayPal doesn't take EGP.",
          rules(route_any("r", [{"gateway": "paypal", "currency": "EGP"}])), ["currency_unsupported"], []),
    vcase("method_unsupported", "Paymob has no `paypal` method.",
          rules(route_any("r", [{"gateway": "paymob", "methods": ["paypal"]}])), ["method_unsupported"], []),
    vcase("fx_unavailable", "Presenting in USD needs a rate source.",
          rules(route_any("r", [{"gateway": "stripe", "currency": "USD"}])), ["fx_unavailable"], [],
          fx_available=False),
    vcase("fixed_fee_without_currency", "A fixed surcharge must name its currency.",
          rules(ok_route, {"id": "fee", "kind": "constrain",
                           "then": {"surcharge": [{"fixed": {"minor": "500", "currency": ""}}]}}),
          ["fixed_fee_without_currency"], []),
    vcase("empty_route", "A route rule without gateways.", rules(route_any("r", [])), ["empty_route"], []),
    vcase("unreachable_rule", "A route after a catch-all never runs.",
          rules(ok_route, route_any("later", [{"gateway": "fawry"}])), [], ["unreachable_rule"]),
    vcase("conflicting_currency", "Two constraints force different currencies.",
          rules({"id": "usd", "kind": "constrain", "then": {"currency": "USD"}},
                {"id": "eur", "kind": "constrain", "then": {"currency": "EUR"}}), [], ["conflicting_currency"]),
    vcase("locked_override_ignored", "A tenant rule with a locked central id.", None, [],
          ["locked_override_ignored"],
          layers=[{"owner": "central", "source": "config", "rules": rules(ok_route | {"locked": True})},
                  {"owner": "tenant", "source": "database", "rules": rules(route_any("r", [{"gateway": "fawry"}]))}]),
    vcase("not_operator_on_missing", "`not` is true when the attribute is missing.",
          rules(ok_route | {"when": {"not": {"attr": "customer.country", "op": "in", "values": ["EG"]}}}),
          [], ["not_operator_on_missing"]),
    vcase("no_catch_all", "Strict default and no catch-all route.",
          rules(ok_route | {"when": {"attr": "customer.country", "op": "eq", "value": "EG"}},
                default={"use": "none"}), [], ["no_catch_all"]),
]

# ---------------------------------------------------------------------------------------------
# FX


def exponent(code):
    return {"JPY": 0, "KWD": 3, "BHD": 3, "OMR": 3, "JOD": 3, "TND": 3, "LYD": 3, "IQD": 3}.get(code, 2)


def fx_reference(base_minor, base_cur, to, rate, per, mode, markup, step):
    """Exact conversion, as specified."""
    if Fraction(rate) <= 0 or Fraction(per) <= 0:
        return {"error": "invalid_rate"}
    exact = (Fraction(base_minor) * Fraction(rate) / Fraction(per)
             * Fraction(10) ** (exponent(to) - exponent(base_cur))
             * (1 + Fraction(markup, 10000)) / step)
    floor = exact.numerator // exact.denominator
    frac = exact - floor
    if mode == "unnecessary":
        if frac != 0:
            return {"error": "rounding_necessary"}
        units = floor
    elif mode == "floor" or mode == "down":
        units = floor
    elif mode == "ceiling" or mode == "up":
        units = floor + (1 if frac else 0)
    elif mode == "half_up":
        units = floor + (1 if frac >= Fraction(1, 2) else 0)
    elif mode == "half_down":
        units = floor + (1 if frac > Fraction(1, 2) else 0)
    elif mode == "half_even":
        units = floor + (1 if frac > Fraction(1, 2) or (frac == Fraction(1, 2) and floor % 2 == 1) else 0)
    result = units * step
    if base_minor > 0 and result < 1:
        return {"error": "amount_too_small"}
    return {"minor": str(result), "currency": to}


F = "egypay.fx.convert."
fx_table = [
    ("egp_usd_half_up", 100000, "EGP", "USD", "1", "48.25", "half_up", 0, 1, "2073"),
    ("egp_usd_half_even", 100000, "EGP", "USD", "1", "48.25", "half_even", 0, 1, "2073"),
    ("egp_usd_floor", 100000, "EGP", "USD", "1", "48.25", "floor", 0, 1, "2072"),
    ("egp_usd_ceiling", 100000, "EGP", "USD", "1", "48.25", "ceiling", 0, 1, "2073"),
    ("tie_half_up", 25, "EGP", "USD", "1", "50", "half_up", 0, 1, "1"),
    ("tie_half_even_down", 25, "EGP", "USD", "1", "50", "half_even", 0, 1, "amount_too_small"),
    ("tie_half_down", 25, "EGP", "USD", "1", "50", "half_down", 0, 1, "amount_too_small"),
    ("tie_half_even_up", 75, "EGP", "USD", "1", "50", "half_even", 0, 1, "2"),
    ("egp_kwd_three_decimals", 500000, "EGP", "KWD", "1", "160.123", "half_up", 0, 1, "31226"),
    ("egp_kwd_step_10", 500000, "EGP", "KWD", "1", "160.123", "half_up", 0, 10, "31230"),
    ("egp_jpy_zero_decimals", 100000, "EGP", "JPY", "3.0987", "1", "half_up", 0, 1, "3099"),
    ("markup_inside_rounding", 100000, "EGP", "USD", "1", "48.25", "half_up", 250, 1, "2124"),
    ("per_100_quote", 100000, "JPY", "USD", "0.6612", "100", "half_up", 0, 1, "66120"),
    ("identity_no_rounding", 123456, "EGP", "EGP", "1", "1", "unnecessary", 0, 1, "123456"),
    ("unnecessary_fails", 100000, "EGP", "USD", "1", "48.25", "unnecessary", 0, 1, "rounding_necessary"),
    ("usd_eur", 1999, "USD", "EUR", "0.9231", "1", "half_up", 0, 1, "1845"),
    ("sar_usd_carry", 37500, "SAR", "USD", "0.26666", "1", "half_up", 0, 1, "10000"),
    ("non_positive_rate", 100, "EGP", "USD", "0", "1", "half_up", 0, 1, "invalid_rate"),
]
fx_cases = []
for name, base, cur, to, rate, per, mode, markup, step, want in fx_table:
    expected = {"error": want} if not want.isdigit() else {"minor": want, "currency": to}
    computed = fx_reference(base, cur, to, rate, per, mode, markup, step)
    assert computed == expected, (name, computed, expected)
    fx_cases.append({
        "id": F + name,
        "input": {"base": {"minor": str(base), "currency": cur},
                  "rate": {"from": cur, "to": to, "rate": rate, "per": per},
                  "rounding": mode, "markup_bps": str(markup), "step": str(step)},
        "expected": expected,
    })

S = "egypay.fx.refund_share."
QUOTE = {"base_total": {"minor": "100000", "currency": "EGP"}, "presentment_total": {"minor": "2073", "currency": "USD"}}


def share(base_refund, before, presentment_before, refund_currency="EGP"):
    after = before + base_refund
    if refund_currency != "EGP":
        return {"error": "currency_mismatch"}
    if after > 100000:
        return {"error": "refund_exceeds_paid"}
    cumulative = Fraction(after * 2073, 100000)
    floor = cumulative.numerator // cumulative.denominator
    rounded = floor + (1 if cumulative - floor >= Fraction(1, 2) else 0)
    return {"minor": str(rounded - presentment_before), "currency": "USD"}


refund_table = [
    ("half", 50000, 0, 0, "EGP", "1037"),
    ("second_half_takes_remainder", 50000, 50000, 1037, "EGP", "1036"),
    ("quarter", 25000, 0, 0, "EGP", "518"),
    ("full", 100000, 0, 0, "EGP", "2073"),
    ("exceeds_remaining", 60000, 50000, 1037, "EGP", "refund_exceeds_paid"),
    ("currency_mismatch", 100, 0, 0, "USD", "currency_mismatch"),
]
refund_cases = []
for name, refund, before, pbefore, rcur, want in refund_table:
    expected = {"error": want} if not want.isdigit() else {"minor": want, "currency": "USD"}
    assert share(refund, before, pbefore, rcur) == expected, name
    refund_cases.append({
        "id": S + name,
        "input": dict(QUOTE, base_refund={"minor": str(refund), "currency": rcur},
                      base_refunded_before={"minor": str(before), "currency": "EGP"},
                      presentment_refunded_before={"minor": str(pbefore), "currency": "USD"}),
        "expected": expected,
    })

# ---------------------------------------------------------------------------------------------
# Country resolution

C = "egypay.routing.resolve_country."


def rc(name, signals, precedence, value, source, anonymous=False):
    input_ = {"signals": signals}
    if precedence is not None:
        input_["precedence"] = precedence
    return {"id": C + name, "input": input_,
            "expected": {"value": value, "source": source, "ip_anonymous": anonymous}}


country_cases = [
    rc("explicit_wins", {"explicit": "EG", "billing": "SA", "ip": "DE"}, None, "EG", "explicit"),
    rc("billing_over_ip", {"billing": "sa", "ip": "EG"}, None, "SA", "billing"),
    rc("ip_unknown_xx", {"ip": "XX"}, None, None, None),
    rc("ip_tor_t1", {"ip": "T1"}, None, None, None, anonymous=True),
    rc("phone_derivation", {"phone": "+201001234567"}, ["phone"], "EG", "phone"),
    rc("custom_precedence", {"billing": "SA", "ip": "EG"}, ["ip", "billing"], "EG", "ip"),
    rc("malformed_skipped", {"explicit": "EGY", "billing": "SA"}, None, "SA", "billing"),
    rc("phone_nanp_not_derived", {"phone": "+12025550123"}, ["phone"], None, None),
]

write("routing/evaluate.json", suite("egypay.routing.eval", "routing.evaluate", eval_cases))
write("routing/refilter.json", suite("egypay.routing.refilter", "routing.refilter", refilter_cases))
write("routing/merge.json", suite("egypay.routing.merge", "routing.merge", merge_cases))
write("routing/validate.json", suite("egypay.routing.validate", "routing.validate", validate_cases))
write("routing/resolve_country.json", suite("egypay.routing.resolve_country", "routing.resolve_country", country_cases))
write("fx/convert.json", suite("egypay.fx.convert", "fx.convert", fx_cases))
write("fx/refund_share.json", suite("egypay.fx.refund_share", "fx.refund_share", refund_cases))
print("ok")
