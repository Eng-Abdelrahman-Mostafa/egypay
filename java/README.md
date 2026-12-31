# egypay for Java

[![Java](https://github.com/Eng-Abdelrahman-Mostafa/egypay/actions/workflows/java.yml/badge.svg)](https://github.com/Eng-Abdelrahman-Mostafa/egypay/actions/workflows/java.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/LICENSE)

The Java implementation of [egypay](https://github.com/Eng-Abdelrahman-Mostafa/egypay): Egyptian and
international payment gateways for Java 21+, with a Spring Boot starter. One interface for Paymob, Fawry,
Kashier, Geidea, PaySky, OPay, Fawaterak, PayTabs, XPay, MyFatoorah, Stripe and PayPal; webhooks that fail
closed and settle exactly once; refunds, voids and captures; routing and failover, routing rules and
multi-currency; saved cards and payouts; multi-tenant scopes.

It implements the same [specification](https://github.com/Eng-Abdelrahman-Mostafa/egypay/tree/main/spec) as
the Rust, PHP, Go and Node packages, passes the same conformance vectors and scenarios
([PARITY.md](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/spec/parity/PARITY.md)), and creates
the same [database tables](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/spec/schema.yaml) on
SQLite, MySQL and PostgreSQL, so a Spring service, a Go or Rust worker and a Laravel app can share one database.

```xml
<dependency>
  <groupId>io.github.eng-abdelrahman-mostafa</groupId>
  <artifactId>egypay-core</artifactId>                <!-- or egypay-spring-boot-starter -->
  <version>0.1.0</version>
</dependency>
<!-- and the JDBC driver of your database: org.xerial:sqlite-jdbc, com.mysql:mysql-connector-j or org.postgresql:postgresql -->
```

The artifacts are not on Maven Central yet; until the first release, install them into your local
repository from a checkout of the repository (`cd java && ./mvnw install -DskipTests`).

| Artifact (`io.github.eng-abdelrahman-mostafa`) | For |
| --- | --- |
| `egypay-core` | the framework-free core: drivers, payments, webhooks, migrations, routes, commands. Plain JDBC, `java.net.http`, Jackson's streaming parser; no Spring |
| `egypay-spring-boot-starter` | Spring Boot 4 (and 3.5, without the health indicator): auto-configured beans on your `DataSource`, raw-body webhook routes, Spring transactions, application events, a scheduled outbox, an Actuator health indicator, console commands ([README](https://github.com/Eng-Abdelrahman-Mostafa/egypay/tree/main/java/egypay-spring-boot-starter)) |
| `egypay-spring-boot-autoconfigure` | the starter's auto-configuration (pulled in by the starter) |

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

With Spring Boot, add `egypay-spring-boot-starter` and inject `Payments`; the routes, migrations, events and
outbox are set up for you (see its [README](https://github.com/Eng-Abdelrahman-Mostafa/egypay/tree/main/java/egypay-spring-boot-starter)).
Without a framework, install egypay on a `DataSource`, run its migrations, serve its routes and start a payment:

```java
import io.github.engabdelrahmanmostafa.egypay.EgypayEvent;
import io.github.engabdelrahmanmostafa.egypay.EgypayPackage;
import io.github.engabdelrahmanmostafa.egypay.Routes;
import io.github.engabdelrahmanmostafa.egypay.StartedPayment;
import io.github.engabdelrahmanmostafa.egypay.db.Database;
import io.github.engabdelrahmanmostafa.egypay.gateway.CheckoutRequest;
import io.github.engabdelrahmanmostafa.egypay.gateway.Money;
import io.github.engabdelrahmanmostafa.egypay.json.Json;

EgypayPackage egypay = EgypayPackage.builder()
    .env(System.getenv())
    .database(new Database(dataSource))
    .events((event, ctx) -> {
      if (event instanceof EgypayEvent.PaymentSucceeded paid) orders.markPaid(paid.payment().reference());
    })
    .build();
egypay.migrate();

// /egypay/* (webhooks, the single callback URL, returns): hand the raw request to egypay.
Routes.Response response = egypay.serve(Routes.Request.of(method, url, headers, rawBody));

CheckoutRequest request = new CheckoutRequest(Money.egp(150_00)).metadata(Json.obj("order_id", "1042"));
StartedPayment started = egypay.egypay().payments().checkout("paymob", request);
return started.frontend(); // a redirect URL, a form or a client secret
```

The gateway reports the result to `/egypay/webhooks/paymob` (or the single callback URL
`/egypay/callback`, which finds the gateway by signature). The webhook is verified on the raw body before
anything is looked up, matched only from signed data, checked against the stored amount and currency, and
applied once under a row lock. Events are written to an outbox in the same transaction as the status
change and delivered after it commits, so a listener never sees a payment that was rolled back, and a
failed delivery is retried by `egypay:outbox`.

Amounts are `Money` values: integer minor units as a `long` and an ISO currency (`Money.egp(150_00)`,
`Money.of(5_00, "USD")`); egypay never uses floating point for money.

## Payments

`payments()` (or `payments().scope(Scope.CENTRAL)`) works on stored payments. Every method takes an
optional `Ctx` as its last argument (a test clock, a tenant, an HTTP transport):

| Method | What it does |
| --- | --- |
| `checkout(gateway, request)` | starts a payment; replays the same checkout for a repeated idempotency key |
| `find`, `findOrFail`, `history`, `refunds`, `outbox` | read a payment, its status history, refunds and outbox |
| `sync(reference)` | asks the gateway for the status (outside any transaction) and applies it |
| `refund`, `completeRefund`, `voidPayment`, `capture`, `cancel` | the gateway operations, with the same guarantees |
| `mark(reference, status, note)` | a manual, audited status change |
| `reconcile(olderThanMs, limit)` | inquires open payments older than `olderThanMs` (the `egypay:reconcile` command) |
| `refundInBase(reference, baseAmount, request)` | refunds a converted payment by an amount in the base currency |

Provider calls are never made inside a database transaction (they are refused with a `framework` error),
and a gateway that may already have acted (a timeout after connecting) is never failed over. To make
egypay's writes part of your own JDBC transaction, run them inside
`database.withinTransaction(connection, () -> ...)`: they join it, and outbox deliveries wait until you
report the commit (they never happen if it rolls back). The Spring starter does this for `@Transactional`.

## Routing, failover and the payment picker

`checkoutRouted` tries gateways in order and fails over only when the previous one surely did nothing (a
refused connection, an open circuit, a gateway that can't take the amount or method); a gateway that may
have acted stops the route.

```java
StartedPayment started = payments.checkoutRouted(request, Route.newRoute("paymob", "kashier", "fawry"), ctx);
```

For a two-step checkout, `createIntent` stores the order, `options` lists the gateways and methods that
can take it (with totals, surcharges and converted amounts), and `execute(intent, selection)` starts the
customer's choice. Several attempts of one intent never pay it twice: a second paid attempt is flagged for
review.

## Routing rules and multi-currency

Rules choose the gateways, currency and surcharges per payment, from conditions on the amount, currency,
country, method, customer and time. They come from `EGYPAY_ROUTING_RULES` (or `_PATH`), the
`payment_routing_rules` table (`EGYPAY_ROUTING_RULES_TABLE=true`) and each owner's settings, merged central
first. `egypay:routing:validate`, `egypay:routing:simulate` and `egypay:routing:export` work on them, and
`EGYPAY_ROUTING_ADMIN_ROUTES=true` adds JSON admin routes that are refused until you install an `AdminGate`.

A payment in another currency is converted with a locked rate (`EGYPAY_FX_RATES=USD:EGP=48.25`, or your
own `fx.RateSource`), stored with both amounts, and refunded proportionally.

## Saved cards and payouts

With the checkout option `save_card` set to true, a gateway that charges saved cards (Kashier, Stripe and
PayPal) keeps the card once the payment succeeds; the token is encrypted with `APP_KEY` (or your own
`Crypt`). `savedCards(customer)`, `chargeSavedCard(id, request)` and `deleteSavedCard(id)` use them; a card
is only ever charged on its own gateway for its own customer.

`payments().payouts()` sends money out, idempotent by key, and never resends a payout whose outcome is
unknown: `sync` asks the gateway instead.

## Configuration

Every setting has an environment variable (`Config.fromEnv(System.getenv())`, or the map or function you
pass to `EgypayPackage.builder().env(...)`); with Spring Boot the same names are read from the environment
and from `egypay.*` properties (`egypay.paymob.secret-key` is `EGYPAY_PAYMOB_SECRET_KEY`).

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

Database notes: egypay uses plain JDBC on any `DataSource` (it ships no pool; use your own, such as HikariCP).
Timestamps are stored as UTC text and read back without any time zone shift, whatever the JVM's default
zone is. On SQLite, egypay sets a busy timeout and starts writing transactions immediately.

## Migrations

`EgypayPackage.migrate()` (or `Migrations.migrate(database, Migrations.allMigrations())`) creates and upgrades
egypay's tables with its own runner, which keeps Laravel's `migrations` bookkeeping, so a Laravel app or
another egypay implementation can share the database. The result matches the specification's
`schema.yaml` column for column on SQLite, MySQL and PostgreSQL. To manage the schema with Flyway or
Liquibase, call the runner from a Java migration (the starter's README has a Flyway example) instead of
copying the DDL.

## Tenancy and settings

egypay doesn't depend on a tenancy library. Give it a `TenantResolver` (a small interface; `StaticTenants`
is an in-memory one) and it stores each tenant's payments with the tenant's id, builds tenant webhook URLs
(`/egypay/webhooks/paymob/{tenant}`) and reads each tenant's credentials from its own data:

```java
payments.checkout("paymob", request, Tenancy.withTenant(Ctx.BACKGROUND, "acme")); // acme's account, acme's rows
```

With `EGYPAY_STORAGE=scoped`, a resolver that also implements `TenantDatabases` keeps each tenant's rows in
the tenant's own database. The central application can collect on behalf of a tenant
(`request.onBehalfOf`); the payment is mirrored into the tenant's scope and announced there.

Credentials (and the routing order) can also come from the `settings` table that
[spatie/laravel-settings](https://github.com/spatie/laravel-settings) writes, so a PHP admin panel and a Java
service share one configuration: `DatabaseSettings` reads the rows, decrypting Laravel-encrypted values with
`APP_KEY` and PHP-serialized ones, and `SettingsCredentials` turns them into each owner's gateway
credentials. Environment settings read `EGYPAY__<NAME>` (central), `EGYPAY__LOCKED__<NAME>` and
`EGYPAY__TENANT_<ID>__<NAME>` variables. A central value marked locked can't be overridden by a tenant.

## Testing

`io.github.engabdelrahmanmostafa.egypay.testing` gives you a fresh migrated database per engine
(`EgypayTest`, `TestDatabases`), the fake gateway, canned provider responses (`FakeProvider`) and signed
webhooks (`TestConfigs.signedWebhook`): the same harness egypay's own scenarios run on.
`egypay.fake("paymob")` swaps a configured gateway for the fake. Provider HTTP goes through a `Transport`
you can replace per call (`ctx.withTransport(transport)`).

## Commands

`egypay:drivers` (configured drivers and their keys), `egypay:reconcile`, `egypay:webhooks:retry`,
`egypay:outbox`, `egypay:routing:validate`, `egypay:routing:simulate` and `egypay:routing:export`. Run them
with `egypay.command("egypay:outbox --limit 100")`, or with the starter as
`java -jar app.jar --egypay.command=egypay:outbox`.

## Versioning

Releases are tagged `java/vX.Y.Z` in the main repository and published to Maven Central under
`io.github.eng-abdelrahman-mostafa` with the same version for every artifact (see
[RELEASING.md](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/java/RELEASING.md)).
`Egypay.SPEC_VERSION` is the specification version the package implements. Java 21 or later.

## License

MIT
