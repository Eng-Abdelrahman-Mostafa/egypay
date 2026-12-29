# egypay for Python

[![PyPI](https://img.shields.io/badge/PyPI-not_yet_published-lightgrey.svg)](https://github.com/Eng-Abdelrahman-Mostafa/egypay/tree/main/python)
[![Python](https://github.com/Eng-Abdelrahman-Mostafa/egypay/actions/workflows/python.yml/badge.svg)](https://github.com/Eng-Abdelrahman-Mostafa/egypay/actions/workflows/python.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/LICENSE)

The Python implementation of [egypay](https://github.com/Eng-Abdelrahman-Mostafa/egypay): Egyptian and
international payment gateways for Python 3.11+ (fully typed). One interface for Paymob, Fawry, Kashier,
Geidea, PaySky, OPay, Fawaterak, PayTabs, XPay, MyFatoorah, Stripe and PayPal; webhooks that fail closed and
settle exactly once; refunds, voids and captures; routing and failover, routing rules and multi-currency;
saved cards and payouts; multi-tenant scopes.

It implements the same [specification](https://github.com/Eng-Abdelrahman-Mostafa/egypay/tree/main/spec) as
the Rust, PHP, Go, Node.js, Java and .NET packages, passes the same conformance vectors and scenarios
([PARITY.md](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/spec/parity/PARITY.md)), and creates
the same [database tables](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/spec/schema.yaml) on
SQLite, MySQL and PostgreSQL, so a Django or FastAPI app, a Go or Rust worker and a Laravel app can share one
database.

```sh
pip install egypay                # SQLite through the standard library
pip install "egypay[mysql]"       # + PyMySQL
pip install "egypay[postgres]"    # + psycopg 3
```

The packages are not on PyPI yet; until then install from a checkout of this repository
(`pip install ./python/packages/egypay`).

| Package | For |
| --- | --- |
| `egypay` | the framework-free core: drivers, payments, webhooks, migrations, routes, commands, the `egypay` CLI |
| `egypay-django` | Django 5.2 LTS and 6.1: app, settings, migrations, raw-body webhook views, signals, management commands, system checks ([README](https://github.com/Eng-Abdelrahman-Mostafa/egypay/tree/main/python/packages/egypay-django)) |
| `egypay-fastapi` | FastAPI: router factory, `get_egypay` dependency, admin dependency, lifespan outbox worker ([README](https://github.com/Eng-Abdelrahman-Mostafa/egypay/tree/main/python/packages/egypay-fastapi)) |

## Support

egypay is free and MIT-licensed. If it saves you time, you can support its development:

<p>
  <a href="https://mostafawave675.gumroad.com/l/hodmrb"><img alt="One-time support on Gumroad" src="https://img.shields.io/badge/One--time_support-Pay_what_you_want-ff90e8?style=for-the-badge&logo=gumroad&logoColor=black"></a>
  <a href="https://mostafawave675.gumroad.com/l/avbnlr"><img alt="Monthly sponsorship on Gumroad" src="https://img.shields.io/badge/Monthly_sponsor-From_%245%2Fmonth-ff90e8?style=for-the-badge&logo=gumroad&logoColor=black"></a>
</p>

- [One-time contribution](https://mostafawave675.gumroad.com/l/hodmrb): pay what you want.
- [Monthly sponsorship](https://mostafawave675.gumroad.com/l/avbnlr): Supporter $5, Backer $15 or Sponsor $50 a month.

## Supported gateways

Gateways (each one is a driver):

<table>
  <tr>
    <td align="center"><a href="https://paymob.com"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/paymob.png" alt="Paymob" height="40"></a><br><sub><a href="https://paymob.com">Paymob</a></sub></td>
    <td align="center"><a href="https://www.fawry.com"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/fawry.png" alt="Fawry" height="40"></a><br><sub><a href="https://www.fawry.com">Fawry</a></sub></td>
    <td align="center"><a href="https://www.kashier.io"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/kashier.png" alt="Kashier" height="40"></a><br><sub><a href="https://www.kashier.io">Kashier</a></sub></td>
    <td align="center"><a href="https://geidea.net"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/geidea.png" alt="Geidea" height="40"></a><br><sub><a href="https://geidea.net">Geidea</a></sub></td>
  </tr>
  <tr>
    <td align="center"><a href="https://paysky.io"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/paysky.png" alt="PaySky" height="40"></a><br><sub><a href="https://paysky.io">PaySky</a></sub></td>
    <td align="center"><a href="https://opaycheckout.com"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/opay.png" alt="OPay" height="40"></a><br><sub><a href="https://opaycheckout.com">OPay</a></sub></td>
    <td align="center"><a href="https://fawaterak.com"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/fawaterak.png" alt="Fawaterak" height="40"></a><br><sub><a href="https://fawaterak.com">Fawaterak</a></sub></td>
    <td align="center"><a href="https://paytabs.com"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/paytabs.png" alt="PayTabs" height="40"></a><br><sub><a href="https://paytabs.com">PayTabs</a></sub></td>
  </tr>
  <tr>
    <td align="center"><a href="https://xpay.app"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/xpay.png" alt="XPay" height="40"></a><br><sub><a href="https://xpay.app">XPay</a></sub></td>
    <td align="center"><a href="https://www.myfatoorah.com"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/myfatoorah.png" alt="MyFatoorah" height="40"></a><br><sub><a href="https://www.myfatoorah.com">MyFatoorah</a></sub></td>
  </tr>
</table>

International gateways, for merchants whose account is with them (see
[Stripe and PayPal from Egypt](https://github.com/Eng-Abdelrahman-Mostafa/egypay/tree/main/rust#stripe-and-paypal-from-egypt)):

<table>
  <tr>
    <td align="center"><a href="https://stripe.com"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/stripe.png" alt="Stripe" height="40"></a><br><sub><a href="https://stripe.com">Stripe</a></sub></td>
    <td align="center"><a href="https://www.paypal.com"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/paypal.png" alt="PayPal" height="40"></a><br><sub><a href="https://www.paypal.com">PayPal</a></sub></td>
  </tr>
</table>

Payment methods reachable through those gateways:

<table>
  <tr>
    <td align="center"><a href="https://meeza-eg.com"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/meeza.png" alt="Meeza" height="40"></a><br><sub><a href="https://meeza-eg.com">Meeza</a></sub></td>
    <td align="center"><a href="https://valugroup.com"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/valu.png" alt="valU" height="40"></a><br><sub><a href="https://valugroup.com">valU</a></sub></td>
    <td align="center"><a href="https://www.aman.eg"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/aman.png" alt="Aman" height="40"></a><br><sub><a href="https://www.aman.eg">Aman</a></sub></td>
    <td align="center"><a href="https://e-masary.com"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/masary.png" alt="Masary" height="40"></a><br><sub><a href="https://e-masary.com">Masary</a></sub></td>
  </tr>
  <tr>
    <td align="center"><a href="https://www.instapay.eg"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/instapay.png" alt="InstaPay" height="40"></a><br><sub><a href="https://www.instapay.eg">InstaPay</a></sub></td>
    <td align="center"><a href="https://www.apple.com/apple-pay/"><img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/providers/apple-pay.png" alt="Apple Pay" height="40"></a><br><sub><a href="https://www.apple.com/apple-pay/">Apple Pay</a></sub></td>
  </tr>
</table>

Cards and mobile wallets are supported too, including [Vodafone Cash](https://web.vodafone.com.eg/en/vodafone-cash),
Orange Cash, e& money and WE Pay; see [Drivers](https://github.com/Eng-Abdelrahman-Mostafa/egypay/tree/main/rust#drivers) for which gateway offers which method.


## Quick start

Configure a gateway in the environment:

```sh
EGYPAY_DEFAULT=paymob
EGYPAY_MODE=sandbox
EGYPAY_PAYMOB_SECRET_KEY=egy_sk_test_...
EGYPAY_PAYMOB_PUBLIC_KEY=egy_pk_test_...
EGYPAY_PAYMOB_HMAC_SECRET=...
EGYPAY_PAYMOB_INTEGRATION_IDS=card=4512345,wallet=4512346
```

Install egypay on your database (SQLite through the standard library, MySQL through PyMySQL, PostgreSQL
through psycopg 3), run its migrations, mount its routes and start a payment:

```python
import os

from egypay import Package, PaymentSucceeded, dispatcher_func, egp, new_checkout_request
from egypay.db.database import Database


def on_event(event, ctx):
    if isinstance(event, PaymentSucceeded):
        orders.mark_paid(event.payment.metadata["order_id"])


egypay = Package(database=Database.from_url(os.environ["DATABASE_URL"]), events=dispatcher_func(on_event))
egypay.migrate()

# /egypay/* (webhooks, the single callback URL, returns) goes to egypay, the rest to your WSGI app.
application = egypay.handler(app)

request = new_checkout_request(egp(150_00), metadata={"order_id": "1042"})
started = egypay.egypay.payments().checkout("paymob", request)
payload = started.frontend()  # JSON for the frontend: a redirect URL, a form or a client secret
```

With Django or FastAPI, use [`egypay-django`](https://github.com/Eng-Abdelrahman-Mostafa/egypay/tree/main/python/packages/egypay-django)
or [`egypay-fastapi`](https://github.com/Eng-Abdelrahman-Mostafa/egypay/tree/main/python/packages/egypay-fastapi)
instead of `Package.handler`: they register the same routes, commands and events the framework's way.

The gateway reports the result to `/egypay/webhooks/paymob` (or the single callback URL
`/egypay/callback`, which finds the gateway by signature). The webhook is verified on the raw body before
anything is looked up, matched only from signed data, checked against the stored amount and currency, and
applied once under a row lock. Events are written to an outbox in the same transaction as the status
change and delivered after it commits, so a listener never sees a payment that was rolled back, and a
failed delivery is retried by `egypay:outbox`.

Amounts are `Money` values: integer minor units and an ISO currency (`egp(150_00)`,
`money(5_00, "USD")`); egypay never uses floating point for money (exact conversions use `Decimal`).

The core is synchronous (DB-API connections, `httpx` for provider calls). From async code, run it in a
thread (the FastAPI adapter does this for you).

## Payments

`payments()` (or `payments().scope(Scope.central)`) works on stored payments. Every method takes an
optional `ctx` as its last argument (a test clock, a tenant, an HTTP transport):

| Method | What it does |
| --- | --- |
| `checkout(gateway, request)` | starts a payment; replays the same checkout for a repeated idempotency key |
| `find`, `find_or_fail`, `history`, `refunds`, `outbox` | read a payment, its status history, refunds and outbox |
| `sync(reference)` | asks the gateway for the status (outside any transaction) and applies it |
| `refund`, `complete_refund`, `void`, `capture`, `cancel` | the gateway operations, with the same guarantees |
| `mark(reference, status, note)` | a manual, audited status change |
| `reconcile(older_than_ms, limit)` | inquires open payments older than `older_than_ms` (the `egypay:reconcile` command) |
| `refund_in_base(reference, base_amount, request)` | refunds a converted payment by an amount in the base currency |

Provider calls are never made inside a database transaction (they are refused with a `framework` error),
and a gateway that may already have acted (a timeout after connecting) is never failed over. To make
egypay's writes part of your own transaction, run them inside
`egypay.egypay.database().within_transaction(fn)`, or hand egypay a connection your framework owns with
`Database.external(...)`: egypay's writes join the application's transaction, and outbox deliveries wait
until it commits (they never happen if it rolls back).

## Routing, failover and the payment picker

`checkout_routed` tries gateways in order and fails over only when the previous one surely did nothing (a
refused connection, an open circuit, a gateway that can't take the amount or method); a gateway that may
have acted stops the route.

```python
from egypay import routing

route = routing.new_route("paymob", "kashier", "fawry")
started = payments.checkout_routed(request, route)
```

For a two-step checkout, `create_intent` stores the order, `options` lists the gateways and methods that
can take it (with totals, surcharges and converted amounts), and `execute(intent, new_selection("kashier"))`
starts the customer's choice. Several attempts of one intent never pay it twice: a second paid attempt is
flagged for review.

## Routing rules and multi-currency

Rules choose the gateways, currency and surcharges per payment, from conditions on the amount, currency,
country, method, customer and time. They come from `EGYPAY_ROUTING_RULES` (or `_PATH`), the
`payment_routing_rules` table (`EGYPAY_ROUTING_RULES_TABLE=true`) and each owner's settings, merged central
first. `egypay:routing:validate`, `egypay:routing:simulate` and `egypay:routing:export` work on them, and
`EGYPAY_ROUTING_ADMIN_ROUTES=true` adds JSON admin routes that are refused until you install a gate with
`set_routing_admin_gate`.

A payment in another currency is converted with a locked rate (`EGYPAY_FX_RATES=USD:EGP=48.25`, or your
own `fx.RateSource` through `set_rates`), stored with both amounts, and refunded proportionally.

## Saved cards and payouts

With `request.options["save_card"] = True`, a gateway that charges saved cards (Kashier, Stripe and PayPal)
keeps the card once the payment succeeds; the token is encrypted with `APP_KEY` (or `set_encrypter`).
`saved_cards(customer)`, `charge_saved_card(id, request)` and `delete_saved_card(id)` use them; a card is
only ever charged on its own gateway for its own customer.

`payments().payouts().send(gateway, new_payout_request(amount, method, destination, key))` sends money out,
idempotent by key, and never resends a payout whose outcome is unknown: `sync` asks the gateway instead.

## Configuration

Every setting has an environment variable (read from `os.environ`, or the `env` function you pass to
`Package`); a `Config` can also be built in code and passed as `Package(config=config)`.

| Variable | Meaning | Default |
| --- | --- | --- |
| `EGYPAY_DEFAULT` | default driver | `paymob` |
| `EGYPAY_MODE` | `sandbox` or `live` for every driver | `sandbox` |
| `EGYPAY_<DRIVER>_MODE` | per-driver mode | `EGYPAY_MODE` |
| `EGYPAY_<DRIVER>_<KEY>` | a credential or option the driver declares (see `egypay:drivers`) | — |
| `EGYPAY_DRIVERS` | extra config names, each with `EGYPAY_<NAME>_DRIVER` | — |
| `EGYPAY_PREFIX` | URL prefix of the routes | `egypay` |
| `EGYPAY_ROUTES` | register the routes | `true` |
| `EGYPAY_STATUS_ROUTE` | expose the polling route | `false` |
| `EGYPAY_WEBHOOK_QUEUE`, `EGYPAY_WEBHOOK_QUEUE_NAME` | process webhooks in a queued job, on that queue | `false`, `default` |
| `EGYPAY_WEBHOOK_TOLERANCE` | max age (seconds) of a signed callback timestamp, `0` = off | `0` |
| `EGYPAY_RETURN_SUCCESS_URL`, `_FAILURE_URL`, `_PENDING_URL` | where the return route sends the browser | `/` |
| `EGYPAY_HTTP_TIMEOUT` | seconds per provider call | `30` |
| `EGYPAY_RECONCILE_AFTER`, `EGYPAY_RECONCILE_MAX_AGE_DAYS` | reconcile window | `15` minutes, `14` days |
| `EGYPAY_CIRCUIT_THRESHOLD`, `EGYPAY_CIRCUIT_COOLDOWN` | consecutive outages that open a gateway's circuit, and for how long | `5`, `60` s |
| `EGYPAY_CALLBACK_GATEWAYS` | gateways the single callback URL tries | every configured one |
| `EGYPAY_<DRIVER>_AMOUNT_POLICY` | `exact`, or `at_least` to accept an overpayment (recorded) | `exact` |
| `EGYPAY_<DRIVER>_ENABLED` | take new checkouts (existing payments always settle) | `true` |
| `EGYPAY_<DRIVER>_METHODS`, `_CURRENCIES`, `_MIN_MINOR`, `_MAX_MINOR` | what the gateway is offered for | everything |
| `EGYPAY_STORAGE` | `central`: every owner's rows in the central database, scoped by `tenant_id`; `scoped`: each tenant's rows in its own database | `central` |
| `EGYPAY_ROUTE` | gateways tried in order by routed checkouts, primary first | the default driver |
| `EGYPAY_ROUTING_RULES`, `_PATH`, `_TABLE` | central routing rules (JSON or a file), and whether to read the rules table | none |
| `EGYPAY_ROUTING_ADMIN_ROUTES` | register the routing admin routes (refused until a gate is installed) | `false` |
| `EGYPAY_FX_RATES`, `EGYPAY_FX_ROUNDING`, `EGYPAY_FX_MARKUP_BPS`, `EGYPAY_FX_QUOTE_TTL` | static rates, rounding, spread and rate lock (seconds) | none, `half_up`, `0`, `1800` |

Secrets are redacted wherever they could be printed, and every raw payload is redacted before it is stored
or logged.

Database notes: egypay talks to DB-API 2.0 connections through its own small layer
(`egypay.db.database.Database`): `Database.from_url("sqlite:app.db" | "mysql://..." | "postgres://...")` (for SQLite, a file path, `sqlite:<path>` or `:memory:`)
opens one connection per thread, and `Database.external(engine, connect, on_commit=..., in_transaction=...)`
uses a connection your framework owns (the Django adapter does). Amounts are `BIGINT`s read as Python
`int`s, timestamps are stored as UTC text, and JSON columns are read back as text so number precision is
kept. On SQLite, egypay enables WAL and a busy timeout on the connections it opens.

## Tenancy and settings

egypay doesn't depend on a tenancy package. Give it a `TenantResolver` (a small protocol; `StaticTenants`
is an in-memory one) and it stores each tenant's payments with the tenant's id, builds tenant webhook URLs
(`/egypay/webhooks/paymob/{tenant}`) and reads each tenant's credentials from its own data:

```python
from egypay import Package, with_tenant
from egypay.gateway import background

egypay = Package(database=db, tenancy=my_tenants)
egypay.egypay.payments().checkout(
    "paymob", request, with_tenant(background, "acme")
)  # acme's account, acme's rows
```

With `EGYPAY_STORAGE=scoped`, a resolver that also implements `TenantDatabases` keeps each tenant's rows in
the tenant's own database. The central application can collect on behalf of a tenant
(`request.on_behalf_of`); the payment is mirrored into the tenant's scope and announced there.

Credentials (and the routing order) can also come from the `settings` table that
[spatie/laravel-settings](https://github.com/spatie/laravel-settings) writes, so a PHP admin panel and a
Python service share one configuration: `new_database_settings()` reads the rows, decrypting
Laravel-encrypted values with `APP_KEY` and PHP-serialized ones, and `new_settings_credentials(provider)`
turns them into each owner's gateway credentials. `new_env_settings()` reads `EGYPAY__<NAME>` (central),
`EGYPAY__LOCKED__<NAME>` and `EGYPAY__TENANT_<ID>__<NAME>` variables, `new_cached_settings(provider)` caches
any provider, and with tenancy and no provider registered each tenant's own egypay data is used. A central
value marked locked can't be overridden by a tenant.

## Testing

`egypay.testing` gives you a fresh migrated database per engine, the fake gateway and signed webhooks (the
same harness egypay's own scenarios run on); `package.egypay.fake("paymob")` swaps a configured gateway for the
fake. Provider HTTP goes through a `Transport` you can replace per call (`with_transport(ctx, transport)`),
so tests never reach the network.

## Commands

`egypay:drivers` (configured drivers and their keys), `egypay:reconcile`, `egypay:webhooks:retry`,
`egypay:outbox`, `egypay:routing:validate`, `egypay:routing:simulate` and `egypay:routing:export`. Run them
with `run_command(egypay.egypay, "egypay:outbox --limit 100")`, through the Django management commands,
or with the `egypay` console script (`egypay outbox --limit 100`; it reads `EGYPAY_*` and the database
from `EGYPAY_DATABASE_URL` or `DATABASE_URL`; `egypay migrate` runs the migrations).

## Versioning

Releases are tagged `python/vX.Y.Z` in the main repository and published to PyPI as `egypay`,
`egypay-django` and `egypay-fastapi` with the same version (see [RELEASING.md](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/python/RELEASING.md)).
`egypay.SPEC_VERSION` is the specification version the package implements and `egypay.__version__` the
package version. Python 3.11 or later (Django 6 needs Python 3.12 or later; on 3.11 use Django 5.2 LTS).

## License

MIT
