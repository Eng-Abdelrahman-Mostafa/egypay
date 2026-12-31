# egypay-django

[![PyPI](https://img.shields.io/pypi/v/egypay-django.svg)](https://pypi.org/project/egypay-django/)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/LICENSE)

Django integration for [egypay](https://pypi.org/project/egypay/): Egyptian and international payment
gateways behind one interface. It runs egypay on Django's own database connection and transactions,
creates egypay's shared tables with a Django migration, serves the webhook, callback, return, status
and routing admin routes, sends egypay's events as Django signals, and adds management commands and
system checks.

Supports Django 5.2 LTS and 6.x (tested on 5.2 and 6.1), Python 3.11+ (Django 6 needs 3.12+), on
SQLite, MySQL/MariaDB and PostgreSQL.

## Install

```sh
pip install egypay-django                  # SQLite
pip install egypay-django "egypay[postgres]"   # or: mysqlclient / egypay[mysql] for MySQL
```

The packages are not on PyPI yet; until then install from a checkout of the repository
(`pip install ./python/packages/egypay ./python/packages/egypay-django`).

```python
# settings.py
INSTALLED_APPS = [
    # ...
    "django.contrib.auth",
    "django.contrib.contenttypes",
    "egypay_django",
]

EGYPAY = {
    "DEFAULT": "paymob",
    "PAYMOB_API_KEY": "...",
    "PAYMOB_SECRET_KEY": "...",
    "PAYMOB_HMAC_SECRET": "...",
    "APP_URL": "https://shop.example",
}
```

```python
# urls.py
from django.urls import include, path

urlpatterns = [
    path("payments/", include("egypay_django.urls")),
]
```

```sh
python manage.py migrate
python manage.py check
```

## Settings

`settings.EGYPAY` is a dict with two kinds of keys.

**egypay's variables**, the `EGYPAY_*` names every egypay port reads, with or without the `EGYPAY_`
prefix (`"DEFAULT"` or `"EGYPAY_DEFAULT"`, `"PAYMOB_API_KEY"`, `"MODE"`, `"STATUS_ROUTE"`,
`"WEBHOOK_TOLERANCE"`, `"ROUTE"`, `"ROUTING_ADMIN_ROUTES"`...), and `APP_URL`, `APP_KEY`,
`APP_PREVIOUS_KEYS` and `APP_CIPHER`. Values can be strings, booleans, integers or lists (lists are
joined with commas). **An environment variable of the same name wins** over the value in settings,
as in the other ports. Keep secrets in the environment and the rest in settings.

**The integration's own keys:**

| Key | Default | |
| --- | --- | --- |
| `DATABASE` | `"default"` | The database alias egypay's tables live in. |
| `ADMIN_PERMISSION` | `None` | Who may use the routing admin routes (see [Admin routes](#admin-routes)). |
| `TENANCY` | `None` | An egypay `TenantResolver` (an object or a dotted path). Enables tenants. |
| `TENANT_OF` | `None` | `(request) -> tenant id`: the tenant `egypay_django.context(request)` runs as. |
| `CREDENTIALS` | `None` | An egypay `CredentialsResolver` for each owner's gateway configs. |
| `SETTINGS_PROVIDER` | `False` | Read per-owner settings from the spatie `settings` table: `True`, a table name, or a provider. |
| `QUEUE` | `None` | An egypay `JobDispatcher` for queued webhook processing (`EGYPAY_WEBHOOK_QUEUE`). |
| `EVENTS` | `None` | An egypay `EventDispatcher` or `(event, ctx)` callable, called before the signals. |
| `CONFIGURE` | `None` | `(egypay) -> None` after the manager is built: extra drivers, fees, rules sources. |
| `LOGGER` | `True` | `True`: Python's `egypay` logger. `False`: none. Or an egypay `Logger`. |
| `SIGNALS` | `True` | Send egypay's events as Django signals. |
| `MYSQL_UTC` | `True` | On MySQL, set the session time zone of egypay's connection to UTC. |

`TENANCY`, `TENANT_OF`, `CREDENTIALS`, `QUEUE`, `EVENTS`, `CONFIGURE` and `LOGGER` also take a dotted
import path. egypay is built on first use and rebuilt when `settings.EGYPAY` changes
(`override_settings`). `egypay_django.reset()` forces a rebuild.

## Using it

```python
import egypay_django
from egypay import Money, encode_json, new_checkout_request
from django.http import HttpResponse


def pay(request, order_id):
    order = Order.objects.get(pk=order_id)
    started = egypay_django.payments().checkout(
        "",  # the default gateway (EGYPAY_DEFAULT)
        new_checkout_request(Money(order.total_piastres, "EGP"), idempotency_key=f"order-{order.pk}"),
        egypay_django.context(request),
    )
    order.payment_reference = started.payment.reference
    order.save(update_fields=["payment_reference"])
    # What the browser needs (a redirect, an iframe, a reference code...). Amounts are ints, so use
    # egypay's encoder.
    return HttpResponse(encode_json(started.frontend()), content_type="application/json")
```

| Function | |
| --- | --- |
| `egypay_django.payments()` | The payment service: `checkout`, `find`, `refund`, `void`, `capture`, `mark`... |
| `egypay_django.egypay()` | The egypay manager (`Egypay`). |
| `egypay_django.package()` | The installed `egypay.Package`: `serve`, `command`, `prefix`. |
| `egypay_django.context(request=None, tenant=None)` | The context egypay's calls take: bound to egypay's database, as the request's tenant. |
| `egypay_django.within_transaction(fn)` / `atomic(fn)` | See [Transactions](#transactions). |
| `egypay_django.settings_provider(table="settings")` | The spatie settings table reader on egypay's connection. |
| `egypay_django.reset()` | Rebuild egypay from the settings on next use. |

## URLs

`include("egypay_django.urls")` (namespace `egypay`) mounts:

| Method | Path | Name |
| --- | --- | --- |
| any | `webhooks/<driver>[/<tenant>]` | `webhook`, `webhook_tenant` |
| any | `callback[/<tenant>]`, the single webhook URL | `callback`, `callback_tenant` |
| GET, POST | `return/<driver>[/<tenant>]`, the customer's return (303 to the success, failure or pending page) | `return`, `return_tenant` |
| GET, HEAD | `transactions/<reference>[/<tenant>]`, the status lookup (`EGYPAY_STATUS_ROUTE=true`) | `status`, `status_tenant` |
| POST, GET, PUT | `routing/simulate`, `routing/validate`, `routing/rules`, `routing/rules/<id>` (each `[/<tenant>]`, `EGYPAY_ROUTING_ADMIN_ROUTES=true`) | `routing` |

Every request goes through egypay's own router, so responses are the same as in every egypay port.
`EGYPAY_ROUTES=false` makes every route answer 404.

**The prefix.** egypay sends providers `APP_URL` + `/<prefix>/webhooks/<driver>` (and the return URL
the same way). When `EGYPAY_PREFIX` is not set, the prefix is where you included the URLs
(`payments` above). If you set `EGYPAY_PREFIX` to something else, the `egypay_django.W002` check warns
you.

**The provider routes** (webhook, callback, return, status) are CSRF-exempt and are never wrapped in
`ATOMIC_REQUESTS`, because egypay commits its own steps. They read the raw `request.body`. Signatures
are checked over the exact bytes the provider sent, before any payment is looked up. A forged or
unsigned webhook gets a 401 and is never stored. Django's `DATA_UPLOAD_MAX_MEMORY_SIZE` (2.5 MB by
default) applies; egypay reads at most 1 MiB. The routes take no trailing slash, since providers post
to exactly the URL egypay gave them. A trailing slash is accepted too.

## Admin routes

The routing admin routes are off unless `EGYPAY_ROUTING_ADMIN_ROUTES=true`, and answer 404 while
off. When on, a request is refused with 403 unless `ADMIN_PERMISSION` admits it:

- unset (the default): an authenticated, active **staff** user with the
  `egypay_django.manage_routing` permission (superusers have it);
- a permission name (`"payments.manage_routing"`): an authenticated user with that permission;
- a callable `(request, admin_request)`: returns the actor's name, `True` (the user's name is used),
  or a falsy value to refuse. `admin_request` has `method`, `action` (`simulate`, `validate`,
  `rules.list`, `rules.put`), `tenant` and `headers`.

```python
EGYPAY = {
    "ROUTING_ADMIN_ROUTES": True,
    "ADMIN_PERMISSION": lambda request, admin: request.user.is_superuser and request.user.email,
}
```

The admitted actor is recorded with each rule change. egypay's own gate admits only the actor the view
admitted. These views keep Django's CSRF protection, because they are used with a session. Send the
`X-CSRFToken` header from the browser. A caller that authenticates with a token instead of a session
(an API client, a deployment script) is refused by the CSRF check too. Mount your own
`csrf_exempt` view that authenticates it and calls `egypay_django.views.routing_admin(request, rest)`.

## Signals

Each egypay event is sent on its own signal and on the generic `egypay_event`. The sender is the
event's class, and receivers get `event` and `ctx`:

```python
from django.dispatch import receiver
from egypay_django.signals import egypay_event, payment_succeeded


@receiver(payment_succeeded)
def paid(sender, event, ctx, **kwargs):
    Order.objects.filter(payment_reference=event.payment.reference).update(paid=True)


@receiver(egypay_event)
def audit(sender, event, ctx, **kwargs):
    AuditLog.objects.create(kind=event.name)
```

| Signal | Event |
| --- | --- |
| `payment_succeeded` | `PaymentSucceeded`: a payment became paid. |
| `payment_authorized` | `PaymentAuthorized`: authorized, to capture later. |
| `payment_failed`, `payment_expired`, `payment_cancelled`, `payment_voided` | The matching status. |
| `payment_refunded` | `PaymentRefunded` (`event.amount`, `event.refund`). |
| `payment_status_changed` | `PaymentStatusChanged` (`event.from_`, `event.to`, `event.source`). |
| `amount_mismatch` | `AmountMismatch`: settlement of another amount; the payment was not settled. |
| `payment_needs_review` | `PaymentNeedsReview` (`event.reason`). |
| `payment_disputed` | `PaymentDisputed`: a chargeback. |
| `webhook_received`, `webhook_rejected` | A webhook was stored (`event.duplicate`) or refused (`event.reason`, `event.status`). |
| `egypay_event` | Every event. |

Signals are sent with `Signal.send` **after the transaction that produced the event committed**.
A receiver that raises makes the delivery fail. egypay keeps the event in its outbox, and
`egypay_outbox` delivers it again later, running every receiver of that event again. Make receivers
idempotent, for example by keying on `event.payment.reference`.

## Transactions

egypay runs its queries on the connection Django opened for `DATABASE`.

- **Outside `transaction.atomic()`**, egypay begins and commits its own short transactions on that
  connection, and delivers events right after.
- **Inside `transaction.atomic()`**, egypay's writes become savepoints of your transaction. They
  commit or roll back with it, and events are delivered from `transaction.on_commit`, so nothing is
  announced for a rolled-back change.

  ```python
  from egypay import Status

  with transaction.atomic():
      order.status = "paid"
      order.save()
      egypay_django.payments().mark(reference, Status.PAID, "paid at the counter", egypay_django.context())
  # payment_succeeded is sent here, after the commit
  ```

- **Provider calls** (checkout, refund, inquire...) should not run inside your transaction. A slow
  provider would hold your locks, and a rollback would forget what the provider did.
  `egypay_django.within_transaction(fn)`, inside an open atomic block, or `egypay_django.atomic(fn)`,
  which opens one, binds the block to egypay so that provider calls inside it are refused with an
  egypay `framework` error.

  A plain `transaction.atomic()` block, or a view under `ATOMIC_REQUESTS`, is **not** detected: egypay
  can't tell your block from its own short transactions there, so a checkout inside one goes ahead.
  With `ATOMIC_REQUESTS = True`, mark the views that call a provider with
  `@transaction.non_atomic_requests` (egypay's own views already are).

## Migrations

`manage.py migrate` (or `manage.py egypay_migrate`) creates egypay's tables. These tables are shared
by every egypay port (PHP, Node.js, Go, Java, .NET, Rust, Python), so their DDL is egypay's, not
Django's. The `egypay_django` migration runs **the core's own migrations with the core's runner**
on Django's connection. On every vendor that gives exactly the tables of the specification
(`spec/schema.yaml`), and the runner records each one in the Laravel-style `migrations` table that
every port reads. Together with Django's own `django_migrations` row, that gives:

- On a fresh database, `migrate` creates the payment tables, the spatie `settings` table and the
  `migrations` bookkeeping table.
- On a database that Laravel, another egypay port or `egypay migrate` already migrated, it creates
  nothing, and Django only records its migration as applied.
- Afterwards, `egypay migrate` and the other ports find nothing to run.

So **use one of the two, not both**: in a Django project, let `manage.py migrate` do it and don't
call `Package.migrate()` or the `egypay migrate` console script. If you run both anyway, nothing
runs twice: each side skips what the other recorded. An existing spatie `settings` table (from a
Laravel application) is kept as it is. Like `RunSQL`, the migration applies to every database you
migrate. Use a database router's `allow_migrate` to keep it to egypay's alias. `sqlmigrate
egypay_django 0001` prints the DDL for your vendor. Migrating back to `zero` drops egypay's tables.
New egypay releases that add tables ship a new Django migration.

The migration also adds a table-less model, `EgypayPermissions`, which carries the
`egypay_django.manage_routing` permission.

## Management commands

| Command | |
| --- | --- |
| `egypay_drivers` | The gateways, their configuration and capabilities. |
| `egypay_reconcile [--older-than M] [--limit N]` | Inquire open payments the provider never confirmed. |
| `egypay_webhooks_retry [--older-than M] [--limit N] [--max-attempts N]` | Process failed webhooks again. |
| `egypay_outbox [--older-than M] [--limit N]` | Deliver events whose delivery failed. |
| `egypay_routing_simulate --amount 150.00 [--currency EGP] [--country EG] ...` | Which gateways the routing rules pick, and why. |
| `egypay_routing_validate` | Validate the routing rules against the live gateways. |
| `egypay_routing_export [--tenant ID]` | Print the rule set equivalent to the current route. |
| `egypay_migrate [--database ALIAS]` | `migrate egypay_django` on egypay's alias. |
| `egypay [COMMAND [FLAGS...]]` | Any egypay command by name (`egypay outbox --limit 100`); without one, the list. |

The scoped commands take `--tenant ID` (repeatable), `--central` and `--all-tenants`. A failing run
exits with the command's exit code. `egypay_reconcile`, `egypay_webhooks_retry` and `egypay_outbox`
take `--every SECONDS` to run again and again as a worker:

```sh
python manage.py egypay_outbox --every 60            # a worker process
*/5 * * * * python manage.py egypay_reconcile        # or cron
*/5 * * * * python manage.py egypay_webhooks_retry
```

From code: `call_command("egypay_reconcile", older_than=30)`.

## System checks

`manage.py check` (and every `runserver`/`migrate`) reports:

| Id | |
| --- | --- |
| `egypay_django.E001` | `settings.EGYPAY` is invalid (not a dict, a bad value, an import that fails). |
| `egypay_django.E002` | The `DATABASE` alias is not in `DATABASES`. |
| `egypay_django.E003` | The alias's database is not SQLite, MySQL/MariaDB or PostgreSQL. |
| `egypay_django.E004` | The default gateway (`EGYPAY_DEFAULT`) is unknown. |
| `egypay_django.E005` | A gateway in `EGYPAY_ROUTE` or `EGYPAY_CALLBACK_GATEWAYS` is unknown. |
| `egypay_django.E006` | The routing rules can't be read (routed checkouts fail until fixed). |
| `egypay_django.W001` | A gateway in use (the default, the route, the callback gateways, any with a credential set) lacks required settings. |
| `egypay_django.W002` | The URLs are mounted elsewhere than `EGYPAY_PREFIX`. |
| `egypay_django.W003` (`--deploy`) | `APP_URL` is not set, so providers would get localhost URLs. |
| `egypay_django.W004` (`--deploy`) | egypay runs in sandbox mode. |

No check opens a database connection.

## Settings provider

Gateway credentials and per-owner settings can live in the `settings` table that
[spatie/laravel-settings](https://github.com/spatie/laravel-settings) writes, so a PHP admin panel
and a Django service can share one configuration. The migration creates the table, or keeps
Laravel's. egypay reads it on Django's connection:

```python
from egypay import new_settings_credentials
from egypay.settings import new_credential_map
import egypay_django


def configure(egypay):
    credentials = new_settings_credentials(egypay_django.settings_provider())
    credentials.map(
        "paymob", new_credential_map("paymob").encrypted("api_key", "api_key").secret("hmac_secret", "hmac")
    )
    egypay.resolve_credentials_with(credentials)


EGYPAY = {
    "SETTINGS_PROVIDER": True,  # per-owner egypay settings (routing order, availability) from `settings`
    "CONFIGURE": "shop.payments.configure",
    "APP_KEY": "base64:...",  # decrypts Laravel-encrypted values (better: the APP_KEY environment variable)
}
```

`SETTINGS_PROVIDER` takes `True`, another table name (`"app_settings"`), or any egypay settings
provider. Central values are the group's rows. A tenant's values are those of group
`tenant:<id>:<group>`, or of its own database with database-per-tenant storage. A central row marked
`locked` can't be overridden by a tenant.

## Tenancy

```python
class Tenants:
    def tenant(self, ctx, id):
        shop = Shop.objects.filter(slug=id).first()
        return None if shop is None else (shop.egypay or {})  # None: no such tenant

    def tenants(self, ctx):
        return list(Shop.objects.values_list("slug", flat=True))


EGYPAY = {
    "TENANCY": "shop.payments.tenants",  # an object, or a dotted path to one (here tenants = Tenants())
    "TENANT_OF": lambda request: getattr(request, "shop_slug", None),
}
```

A dotted path imports what it names: point it to an instance, not to the class. Tenant
URLs carry the tenant as their last segment (`/payments/webhooks/paymob/acme`), each tenant's
credentials come from its data, and the scoped commands take `--tenant`, `--central` and
`--all-tenants`.

## A full example

```python
# shop/settings.py
INSTALLED_APPS = [
    "django.contrib.admin",
    "django.contrib.auth",
    "django.contrib.contenttypes",
    "django.contrib.sessions",
    "django.contrib.messages",
    "shop",
    "egypay_django",
]
DATABASES = {"default": {"ENGINE": "django.db.backends.postgresql", "NAME": "shop"}}
USE_TZ = True
EGYPAY = {
    "DEFAULT": "paymob",
    "MODE": "live",
    "APP_URL": "https://shop.example",
    "STATUS_ROUTE": True,
    "RETURN_SUCCESS_URL": "/orders/paid",
    "RETURN_FAILURE_URL": "/orders/failed",
    "RETURN_PENDING_URL": "/orders/pending",
    "ROUTING_ADMIN_ROUTES": True,
    # PAYMOB_API_KEY, PAYMOB_SECRET_KEY, PAYMOB_HMAC_SECRET and APP_KEY come from the environment.
}

# shop/urls.py
from django.urls import include, path
from shop import views

urlpatterns = [
    path("orders/<int:order_id>/pay", views.pay),
    path("payments/", include("egypay_django.urls")),
]

# shop/views.py
import egypay_django
from django.http import HttpResponseRedirect
from egypay import Money, new_checkout_request
from shop.models import Order


def pay(request, order_id):
    order = Order.objects.get(pk=order_id, user=request.user)
    started = egypay_django.payments().checkout(
        "",
        new_checkout_request(Money(order.total_piastres, "EGP"), idempotency_key=f"order-{order.pk}"),
        egypay_django.context(request),
    )
    Order.objects.filter(pk=order.pk).update(payment_reference=started.payment.reference)
    return HttpResponseRedirect(started.frontend()["link"])


# shop/receivers.py (imported from ShopConfig.ready())
from django.dispatch import receiver
from egypay_django.signals import payment_failed, payment_succeeded
from shop.models import Order


@receiver(payment_succeeded)
def paid(sender, event, ctx, **kwargs):
    Order.objects.filter(payment_reference=event.payment.reference).update(status="paid")


@receiver(payment_failed)
def failed(sender, event, ctx, **kwargs):
    Order.objects.filter(payment_reference=event.payment.reference).update(status="failed")
```

```sh
python manage.py migrate
python manage.py check --deploy
python manage.py egypay_drivers
python manage.py egypay_outbox --every 60 &   # plus cron for egypay_reconcile and egypay_webhooks_retry
```

Paymob posts to `https://shop.example/payments/webhooks/paymob`. The customer comes back through
`/payments/return/paymob` to `/orders/paid?reference=...&status=paid`, and `payment_succeeded`
marks the order paid exactly once, however many times the provider repeats the webhook.

## MySQL

Django's MySQL backend needs `mysqlclient`. PyMySQL (egypay's `mysql` extra) works too after
`pymysql.install_as_MySQLdb()` in `settings.py`; this package's tests run MySQL through PyMySQL that
way, and PostgreSQL through psycopg 3, so `mysqlclient` and psycopg2 are not covered by them. egypay stores UTC timestamps, so with `MYSQL_UTC`
(the default) the session time zone of egypay's connection is set to UTC, as every egypay port does.
Django's own `DATETIME` columns are not affected.

## Testing

Use egypay's fake driver: `"DEFAULT": "fake"` and `"FAKE_SECRET": egypay.drivers.fake.TEST_SECRET`.
`egypay_django.egypay().fake("fake")` returns the scriptable fake, and
`egypay.drivers.fake.paid_webhook(reference, amount)` builds a signed webhook to post to
`/payments/webhooks/fake`. Use `@pytest.mark.django_db(transaction=True)` (or
`TransactionTestCase`) for tests that check events: in a `TestCase` the test's transaction never
commits, so `on_commit` work (and the signals) don't run unless you capture it with
`captureOnCommitCallbacks`. This package's own tests run a real Django project end to end on SQLite,
MySQL and PostgreSQL.

## License

MIT
