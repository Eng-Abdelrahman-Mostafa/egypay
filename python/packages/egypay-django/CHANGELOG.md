# Changelog

All notable changes to the PyPI package `egypay-django`. Releases are tagged `python/vX.Y.Z` together with
`egypay` and `egypay-fastapi`; the packages follow Semantic Versioning.

## 0.1.0

The first release, for Django 5.2 LTS and 6.x (tested on 5.2 and 6.1) on SQLite, MySQL and PostgreSQL.

- The `egypay_django` application, configured from `settings.EGYPAY` and the `EGYPAY_*` environment
  variables (the environment wins), with `egypay_django.package()`, `egypay()`, `payments()`, `context()`,
  `within_transaction()`, `atomic()` and `settings_provider()`.
- egypay on Django's own database connection (`DATABASE`, default `"default"`): its writes join
  `transaction.atomic()` blocks and its after-commit work waits for `transaction.on_commit`.
- A migration that runs egypay's own migrations, so the tables are exactly the specification's on every
  vendor and are recorded in the shared `migrations` table: a database migrated by another egypay port is
  left as it is, and nothing runs twice. An existing spatie `settings` table is kept.
- `path("payments/", include("egypay_django.urls"))`: the webhook, single callback, return and status
  views on the raw body (CSRF-exempt, outside `ATOMIC_REQUESTS`), and the routing admin view behind
  `ADMIN_PERMISSION` (by default active staff with `egypay_django.manage_routing`). The prefix sent to
  providers follows the mount unless `EGYPAY_PREFIX` is set.
- Django signals for every egypay event, one per event type plus `egypay_event`; a receiver that raises
  leaves the event in the outbox.
- Management commands: `egypay_drivers`, `egypay_reconcile`, `egypay_webhooks_retry`, `egypay_outbox`
  (`--every` turns the scheduled ones into workers), `egypay_routing_simulate`, `egypay_routing_validate`,
  `egypay_routing_export`, `egypay_migrate`, and `egypay <command>` for any egypay command.
- System checks for the settings, the database alias and vendor, unknown gateways, unreadable routing
  rules, missing credentials, a mount that differs from `EGYPAY_PREFIX`, and (`--deploy`) `APP_URL` and the
  mode.
- The spatie `settings` table as egypay's settings provider (`SETTINGS_PROVIDER`), read on Django's
  connection.
