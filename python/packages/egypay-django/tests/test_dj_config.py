"""settings.EGYPAY, the environment, the URL mount, the system checks and the settings provider."""

from __future__ import annotations

from typing import Any

import egypay_django
import pytest
from django.core.checks import run_checks
from django.core.exceptions import ImproperlyConfigured
from egypay.config import from_env, map_env
from egypay.settings_provider import DatabaseSettings
from egypay_django import conf, runtime


def _ids(**kwargs: Any) -> list[str]:
    return sorted(m.id or "" for m in run_checks(tags=["egypay"], **kwargs))


def test_version() -> None:
    assert egypay_django.__version__ == "0.1.0"


def test_settings_become_egypay_variables() -> None:
    raw = {
        "DEFAULT": "paymob",
        "EGYPAY_MODE": "live",
        "paymob_api_key": "k",
        "APP_URL": "https://shop.example",
        "STATUS_ROUTE": True,
        "WEBHOOK_TOLERANCE": 300,
        "ROUTE": ["paymob", "kashier"],
        "DATABASE": "payments",
        "ADMIN_PERMISSION": "shop.manage_payments",
        "FAWRY_MERCHANT_CODE": None,
    }
    assert conf.env_entries(raw) == {
        "EGYPAY_DEFAULT": "paymob",
        "EGYPAY_MODE": "live",
        "EGYPAY_PAYMOB_API_KEY": "k",
        "APP_URL": "https://shop.example",
        "EGYPAY_STATUS_ROUTE": "true",
        "EGYPAY_WEBHOOK_TOLERANCE": "300",
        "EGYPAY_ROUTE": "paymob,kashier",
    }
    options = conf.options(raw)
    assert options.database == "payments" and options.admin_permission == "shop.manage_payments"
    config = from_env(conf.settings_env(raw, map_env({})))
    assert config.default == "paymob" and config.mode == "live" and config.status_route
    assert config.routing.route == ["paymob", "kashier"]


def test_the_environment_wins() -> None:
    env = conf.settings_env({"DEFAULT": "paymob"}, map_env({"EGYPAY_DEFAULT": "kashier"}))
    assert env("EGYPAY_DEFAULT") == "kashier"
    assert conf.settings_env({"DEFAULT": "paymob"}, map_env({}))("EGYPAY_DEFAULT") == "paymob"


def test_invalid_settings() -> None:
    with pytest.raises(ImproperlyConfigured):
        conf.env_entries({"DEFAULT": {"nested": True}})
    with pytest.raises(ImproperlyConfigured):
        conf.options({"ADMIN_PERMISSION": 3})
    with pytest.raises(ImproperlyConfigured):
        conf.options({"TENANCY": "no.such.module.Resolver"})
    with pytest.raises(ImproperlyConfigured):
        conf.options({"SIGNALS": "yes"})


def test_the_prefix_follows_the_url_mount(settings: Any) -> None:
    assert runtime.mount_prefix() == "payments"
    egypay_django.reset()
    assert egypay_django.package().prefix() == "/payments/"
    callback_url = egypay_django.payments().webhook_url("fake")
    assert callback_url == "https://shop.test/payments/webhooks/fake"


def test_checks_pass_on_the_test_project() -> None:
    assert _ids() == []


def test_checks_report_problems(settings: Any) -> None:
    settings.EGYPAY = {**settings.EGYPAY, "DEFAULT": "nope", "DATABASE": "missing"}
    assert _ids() == ["egypay_django.E002", "egypay_django.E004"]
    settings.EGYPAY = {**settings.EGYPAY, "DEFAULT": "paymob", "DATABASE": "default", "PREFIX": "egypay"}
    assert _ids() == ["egypay_django.W001", "egypay_django.W002"]
    settings.EGYPAY = {**settings.EGYPAY, "PREFIX": None, "ROUTE": "fake,ghost"}
    assert "egypay_django.E005" in _ids()
    settings.EGYPAY = "not a dict"
    assert _ids() == ["egypay_django.E001"]


def test_deploy_checks(settings: Any) -> None:
    deploy = _ids(include_deployment_checks=True)
    assert "egypay_django.W004" in deploy and "egypay_django.W003" not in deploy
    settings.EGYPAY = {**settings.EGYPAY, "APP_URL": None, "MODE": "live"}
    deploy = _ids(include_deployment_checks=True)
    assert "egypay_django.W003" in deploy and "egypay_django.W004" not in deploy


@pytest.mark.django_db(transaction=True, databases="__all__")
def test_settings_provider_reads_the_settings_table_through_django(alias: str, settings: Any) -> None:
    settings.EGYPAY = {**settings.EGYPAY, "SETTINGS_PROVIDER": True}
    providers = egypay_django.egypay().settings_providers()
    assert len(providers) == 1 and isinstance(providers[0], DatabaseSettings)
    ctx = egypay_django.context()
    provider = egypay_django.settings_provider()
    provider.put(ctx, "", "payments", "default_gateway", "fake", False)
    provider.put(ctx, "acme", "payments", "default_gateway", "kashier", False)
    assert providers[0].load(ctx, "", "payments")["default_gateway"].value == "fake"
    assert provider.load(ctx, "acme", "payments")["default_gateway"].value == "kashier"
    database = egypay_django.egypay().database()
    assert database is not None
    assert int(database.scalar("select count(*) as n from settings") or 0) >= 2
