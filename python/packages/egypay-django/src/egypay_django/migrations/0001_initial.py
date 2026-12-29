"""egypay's tables, created by the core's own migrations (see egypay_django.operations), and the
table-less model carrying the ``manage_routing`` permission."""

from django.db import migrations, models

from egypay_django.operations import RunEgypayMigrations

CORE_MIGRATIONS = [
    "2019_12_31_000001_create_settings_table",
    "2026_01_01_000001_create_payment_transactions_table",
    "2026_01_01_000002_create_payment_transaction_events_table",
    "2026_01_01_000003_create_payment_refunds_table",
    "2026_01_01_000004_create_payment_webhook_receipts_table",
    "2026_12_18_000001_rename_tenant_key_to_tenant_id",
    "2026_12_18_000002_add_routing_columns_to_payment_tables",
    "2026_12_18_000003_create_payment_intents_table",
    "2026_12_18_000004_create_payment_outbox_table",
    "2026_12_18_000005_create_payment_saved_cards_table",
    "2026_12_18_000006_create_payment_payouts_table",
    "2026_12_19_000001_add_multi_currency_columns",
    "2026_12_19_000002_create_payment_fx_quotes_table",
    "2026_12_19_000003_create_payment_provider_customers_table",
    "2026_12_19_000004_create_payment_routing_rules_table",
]


class Migration(migrations.Migration):
    initial = True

    dependencies: list[tuple[str, str]] = []

    operations = [
        RunEgypayMigrations(names=CORE_MIGRATIONS),
        migrations.CreateModel(
            name="EgypayPermissions",
            fields=[
                (
                    "id",
                    models.BigAutoField(
                        auto_created=True, primary_key=True, serialize=False, verbose_name="ID"
                    ),
                ),
            ],
            options={
                "verbose_name": "egypay permission",
                "managed": False,
                "default_permissions": (),
                "permissions": [("manage_routing", "Can use egypay's routing admin routes")],
            },
        ),
    ]
