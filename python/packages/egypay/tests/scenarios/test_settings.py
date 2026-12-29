"""Port of node/packages/egypay/test/scenarios/settings.test.ts (go/scenarios_settings_test.go)."""

from __future__ import annotations

import os
from collections.abc import Iterator, Mapping
from contextlib import contextmanager
from typing import Any

import pytest
from egypay.db.database import Database, to_big_int
from egypay.drivers.fake import TEST_SECRET, paid_webhook, webhook
from egypay.gateway.checkout import new_checkout_request
from egypay.gateway.ctx import Ctx
from egypay.gateway.json import encode_json
from egypay.gateway.money import egp
from egypay.gateway.scope import CENTRAL_OWNER, Owner
from egypay.migrations import migrate, settings_table_migrations, tenant_migrations
from egypay.scope import SCOPE_CENTRAL, StaticTenants, tenant_scope
from egypay.settings.credentials import new_credential_map
from egypay.settings.crypt import Crypt, new_crypt
from egypay.settings_provider import DatabaseSettings, new_database_settings, new_settings_credentials
from egypay.testing.egypaytest import Harness, engines, fresh
from egypay.testing.testdb import fresh_database

from scenarios.helpers import expect_code, expect_status

FAKE_SETTINGS_GROUP = "payment_gateway_fake"


def settings_area(h: Harness, provider: DatabaseSettings) -> None:
    """Migrate the settings table next to egypay's and make the fake gateway's credentials come
    from settings group payment_gateway_fake (decrypted with the application's APP_KEY): the
    webhook secret (encrypted), the label, the mode and whether it is enabled."""
    migrate(h.db, settings_table_migrations())
    credentials = new_settings_credentials(provider)
    credentials.map(
        "fake",
        new_credential_map(FAKE_SETTINGS_GROUP)
        .encrypted("secret", "webhook_secret")
        .field("label", "display_name")
        .mode_field("environment")
        .enabled_field("is_active"),
    )
    h.egypay.resolve_credentials_with(credentials)


def put_setting(
    ctx: Ctx, provider: DatabaseSettings, owner: Owner, group: str, name: str, value: Any
) -> None:
    provider.put(ctx, owner, group, name, value, False)


SETTINGS_APP_KEY = "base64:KioqKioqKioqKioqKioqKhcXFxcXFxcXFxcXFxcXFxc="
"""The application key of the Laravel encryption vectors (spec/fixtures/laravel-crypt.json), as
the settings area of the scenarios specifies."""


@contextmanager
def settings_crypt() -> Iterator[Crypt]:
    """Set the application key (APP_KEY) the settings reader decrypts with for the duration of the
    block, and give the block the same key for writing rows as Laravel would."""
    names = ("APP_KEY", "APP_PREVIOUS_KEYS", "APP_CIPHER")
    saved = {n: os.environ.get(n) for n in names}
    os.environ["APP_KEY"] = SETTINGS_APP_KEY
    os.environ["APP_PREVIOUS_KEYS"] = ""
    os.environ["APP_CIPHER"] = ""
    try:
        yield new_crypt(SETTINGS_APP_KEY)
    finally:
        for n, v in saved.items():
            if v is None:
                os.environ.pop(n, None)
            else:
                os.environ[n] = v


class OwnDatabaseTenants(StaticTenants):
    """Tenants each with a database of their own."""

    def __init__(self, data: Mapping[str, None], databases: dict[str, Database]) -> None:
        super().__init__(data)
        self.databases = databases

    def tenant_database(self, ctx: Ctx, id: str) -> Database | None:
        return self.databases.get(id)


def _fake_paid(secret: str, reference: str, minor: int) -> Any:
    return webhook(
        secret, {"reference": reference, "status": "paid", "amount_minor": minor, "currency": "EGP"}
    )


@pytest.mark.scenario("S-SET-001")
def test_s_set_001_central_and_tenant_accounts_come_from_their_own_rows() -> None:
    def body(h: Harness) -> None:
        h.egypay.set_tenancy(StaticTenants({"acme": None}))
        with settings_crypt() as crypt:
            provider = new_database_settings()
            settings_area(h, provider)
            ctx = h.db_context()
            acme = "acme"

            # The admin screens wrote these (secrets encrypted with the application key).
            put_setting(
                ctx,
                provider,
                CENTRAL_OWNER,
                FAKE_SETTINGS_GROUP,
                "webhook_secret",
                crypt.encrypt(TEST_SECRET),
            )
            put_setting(ctx, provider, CENTRAL_OWNER, FAKE_SETTINGS_GROUP, "environment", "sandbox")
            put_setting(ctx, provider, CENTRAL_OWNER, FAKE_SETTINGS_GROUP, "is_active", True)
            # Written with Crypt::encryptString (no PHP serialization): read as is.
            put_setting(
                ctx,
                provider,
                acme,
                FAKE_SETTINGS_GROUP,
                "webhook_secret",
                crypt.encrypt_string("acme-secret"),
            )
            put_setting(ctx, provider, acme, FAKE_SETTINGS_GROUP, "environment", "production")
            put_setting(ctx, provider, acme, FAKE_SETTINGS_GROUP, "is_active", "1")
            put_setting(ctx, provider, acme, FAKE_SETTINGS_GROUP, "display_name", "Acme cards")

            central = h.payments().scope(SCOPE_CENTRAL)
            theirs = h.payments().scope(tenant_scope("acme"))
            driver = theirs.driver_for(acme, "fake", h.context)
            assert driver.config().mode == "live", "acme's driver mode"
            assert driver.config().label() == "Acme cards"
            central_driver = central.driver_for(CENTRAL_OWNER, "fake", h.context)
            assert central_driver.config().mode != "live", "the central driver is live"

            mine = central.checkout("fake", new_checkout_request(egp(1000)), h.context).payment.reference
            their_payment = theirs.checkout("fake", new_checkout_request(egp(2000)), h.context).payment
            assert their_payment.tenant_id == "acme"
            reference = their_payment.reference

            # Each webhook verifies with its owner's secret only.
            expect_status(
                h.post("/egypay/webhooks/fake/acme", paid_webhook(reference, egp(2000))).status,
                401,
                "central secret to acme",
            )
            signed = _fake_paid("acme-secret", reference, 2000)
            expect_status(h.post("/egypay/webhooks/fake/acme", signed).status, 200, "acme's secret")
            assert theirs.find_or_fail(reference, h.context).status == "paid"
            expect_status(
                h.post("/egypay/webhooks/fake", paid_webhook(mine, egp(1000))).status, 200, "central"
            )
            assert central.find_or_fail(mine, h.context).status == "paid"

            # Switched off in the admin: no new checkouts.
            put_setting(ctx, provider, acme, FAKE_SETTINGS_GROUP, "is_active", False)
            expect_code(
                lambda: theirs.checkout("fake", new_checkout_request(egp(3000)), h.context), "unavailable"
            )

            # A plaintext value where a ciphertext belongs is a configuration error, not a key.
            put_setting(ctx, provider, acme, FAKE_SETTINGS_GROUP, "webhook_secret", "not-encrypted")
            expect_code(lambda: theirs.driver_for(acme, "fake", h.context), "config")

    engines(None, body)


@pytest.mark.scenario("S-SET-003")
def test_s_set_003_a_tenant_account_in_its_own_database_settings_table() -> None:
    # Database-per-tenant isolation with SQLite files, as the scenario states.
    h = fresh("sqlite", None)
    assert h is not None
    own = fresh_database("sqlite")
    try:
        # egypay's tenant migrations plus the settings table, in the tenant's database.
        migrate(own.database, [*tenant_migrations(), *settings_table_migrations()], tenant="acme")
        tenants = OwnDatabaseTenants({"acme": None}, {"acme": own.database})
        h.egypay.set_tenancy(tenants)
        with settings_crypt() as crypt:
            provider = new_database_settings().tenant_databases(tenants)
            settings_area(h, provider)
            acme = "acme"
            put_setting(
                h.db_context(),
                provider,
                acme,
                FAKE_SETTINGS_GROUP,
                "webhook_secret",
                crypt.encrypt("acme-own-db"),
            )
            put_setting(h.db_context(), provider, acme, FAKE_SETTINGS_GROUP, "environment", "test")
            put_setting(h.db_context(), provider, acme, FAKE_SETTINGS_GROUP, "is_active", True)

            # The rows are in the tenant's database.
            n = to_big_int(own.database.scalar("select count(*) as n from settings"))
            assert n == 3, "settings rows in acme's database"
            assert h.count("settings") == 0, "settings rows in the central database"

            theirs = h.payments().scope(tenant_scope("acme"))
            reference = theirs.checkout("fake", new_checkout_request(egp(2500)), h.context).payment.reference
            expect_status(
                h.post("/egypay/webhooks/fake/acme", paid_webhook(reference, egp(2500))).status,
                401,
                "the test secret",
            )
            signed = _fake_paid("acme-own-db", reference, 2500)
            expect_status(h.post("/egypay/webhooks/fake/acme", signed).status, 200, "acme's own secret")
            assert theirs.find_or_fail(reference, h.context).status == "paid"
    finally:
        own.cleanup()
        h.close()


@pytest.mark.scenario("S-SET-004")
def test_s_set_004_myfatoorah_credentials_come_from_the_settings_table() -> None:
    def body(h: Harness) -> None:
        group = "payment_gateway_myfatoorah"
        with settings_crypt() as crypt:
            provider = new_database_settings()
            migrate(h.db, settings_table_migrations())
            credentials = new_settings_credentials(provider)
            credentials.map(
                "myfatoorah",
                new_credential_map(group)
                .encrypted("api_key", "token")
                .encrypted("webhook_secret", "webhook_secret")
                .field("country", "country")
                .mode_field("environment")
                .enabled_field("is_active"),
            )
            h.egypay.resolve_credentials_with(credentials)
            ctx = h.db_context()
            rows: list[tuple[str, Any]] = [
                ("token", crypt.encrypt("mf-token")),
                ("webhook_secret", crypt.encrypt("mf-secret")),
                ("country", "SAU"),
                ("environment", "production"),
                ("is_active", True),
            ]
            for name, value in rows:
                put_setting(ctx, provider, CENTRAL_OWNER, group, name, value)
            payments = h.payments().scope(SCOPE_CENTRAL)
            config = payments.driver_for(CENTRAL_OWNER, "myfatoorah", h.context).config()
            assert config.mode == "live"
            assert config.is_enabled() is True
            assert config.get("country") == "SAU"
            assert config.secret("api_key") == "mf-token"
            assert config.secret("webhook_secret") == "mf-secret"

    engines(None, body)


def test_database_settings_keep_locks_and_tenant_rows_apart() -> None:
    def body(h: Harness) -> None:
        migrate(h.db, settings_table_migrations())
        provider = new_database_settings().connection(h.db)
        ctx = h.context
        provider.put(ctx, CENTRAL_OWNER, "egypay", "gateways", {"fake": {"max_minor": 5000}}, True)
        put_setting(ctx, provider, "acme", "egypay", "route", ["backup", "fake"])
        put_setting(ctx, provider, "acme", "egypay", "route", ["fake"])
        put_setting(ctx, provider, "acme", "egypay", "route", ["fake"])
        central = provider.load(ctx, CENTRAL_OWNER, "egypay")
        gateways = central.get("gateways")
        assert gateways is not None
        assert gateways.locked is True
        assert encode_json(gateways.value) == '{"fake":{"max_minor":5000}}'
        assert len(central) == 1
        acme = provider.load(ctx, "acme", "egypay")
        route = acme.get("route")
        assert route is not None
        assert route.locked is False
        assert encode_json(route.value) == '["fake"]'
        assert len(acme) == 1
        n = to_big_int(
            h.db.scalar(
                f"select count(*) as n from settings where {h.db.quote('group')} = ?", ["tenant:acme:egypay"]
            )
        )
        assert n == 1, "acme's rows in the central table"
        provider.forget(ctx, "acme", "egypay", "route")
        assert len(provider.load(ctx, "acme", "egypay")) == 0, "after forgetting"

    engines(None, body)
