"""Port of node/packages/egypay/test/scenarios/settings_sources.test.ts (go/settings_sources_test.go)."""

from __future__ import annotations

import time

from egypay.config import default_config
from egypay.egypay_settings import SETTINGS_GROUP
from egypay.gateway.ctx import background
from egypay.gateway.json import value_text
from egypay.gateway.scope import CENTRAL_OWNER
from egypay.manager import Egypay
from egypay.scope import StaticTenants
from egypay.settings.credentials import MemoryProvider, Value, Values, new_memory_provider
from egypay.settings_sources import env_settings_from, new_cached_settings


def test_env_settings_read_central_locked_and_tenant_values() -> None:
    env = env_settings_from(
        {
            "EGYPAY__CURRENCY": "SAR",
            "EGYPAY__LOCKED__MODE": "live",
            "EGYPAY__MODE": "sandbox",
            "EGYPAY__ROUTE": '["paymob","kashier"]',
            "EGYPAY__TENANT_ACME__FEE": "15",
            "EGYPAY_DEFAULT": "paymob",
            "OTHER__CURRENCY": "USD",
        }
    )
    ctx = background
    central = env.load(ctx, CENTRAL_OWNER, "egypay")
    assert central.get("currency") == Value("SAR", False)
    assert central.get("mode") == Value("live", True), "a locked value wins over the plain one"
    route = central["route"].value
    assert isinstance(route, list) and len(route) == 2, "JSON values are parsed"
    assert "tenant_acme__fee" not in central, "tenant values stay out of central values"
    assert len(central) == 3, "configuration variables stay out of central values"
    acme = env.load(ctx, "acme", "egypay")
    assert len(acme) == 1
    assert value_text(acme["fee"].value) == "15"


def test_tenant_data_is_the_default_settings_provider_under_tenancy() -> None:
    e = Egypay(default_config())
    assert len(e.settings_providers()) == 0, "without tenancy there is no default provider"
    e.set_tenancy(StaticTenants({"acme": {"default": "kashier"}}))
    providers = e.settings_providers()
    assert len(providers) == 1
    ctx = background
    values = providers[0].load(ctx, "acme", SETTINGS_GROUP)
    assert values["default"].value == "kashier"
    assert len(providers[0].load(ctx, CENTRAL_OWNER, SETTINGS_GROUP)) == 0, "central lookups get nothing"
    assert len(providers[0].load(ctx, "nobody", SETTINGS_GROUP)) == 0, "an unknown tenant has nothing"
    assert len(providers[0].load(ctx, "acme", "shop")) == 0, "other groups get nothing"
    e.set_settings_providers(new_memory_provider())
    assert len(e.settings_providers()) == 1
    assert isinstance(e.settings_providers()[0], MemoryProvider), "registered providers replace the default"


def test_cached_settings_reuse_answers_until_forgotten() -> None:
    loads = 0

    class Inner:
        def load(self, ctx: object, owner: str, group: str) -> Values:
            nonlocal loads
            loads += 1
            return {"mode": Value("live", False)}

    cached = new_cached_settings(Inner())
    ctx = background
    for _ in range(3):
        v = cached.load(ctx, "acme", "egypay")
        assert v["mode"].value == "live"
    assert loads == 1
    cached.load(ctx, CENTRAL_OWNER, "egypay")
    cached.forget("acme")
    cached.load(ctx, "acme", "egypay")
    cached.load(ctx, CENTRAL_OWNER, "egypay")
    assert loads == 3, "forgetting one owner keeps the others"
    cached.ttl(1)
    time.sleep(0.005)
    cached.load(ctx, CENTRAL_OWNER, "egypay")
    assert loads == 4, "an expired answer is reloaded"
    cached.forget_all()
