# egypay for .NET

[![NuGet](https://img.shields.io/nuget/v/Egypay.svg)](https://www.nuget.org/packages/Egypay)
[![.NET](https://github.com/Eng-Abdelrahman-Mostafa/egypay/actions/workflows/dotnet.yml/badge.svg)](https://github.com/Eng-Abdelrahman-Mostafa/egypay/actions/workflows/dotnet.yml)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/LICENSE)

The .NET implementation of [egypay](https://github.com/Eng-Abdelrahman-Mostafa/egypay): Egyptian and
international payment gateways for .NET 10 (C#, async throughout, nullable enabled). One interface for Paymob,
Fawry, Kashier, Geidea, PaySky, OPay, Fawaterak, PayTabs, XPay, MyFatoorah, Stripe and PayPal; webhooks that
fail closed and settle exactly once; refunds, voids and captures; routing and failover, routing rules and
multi-currency; saved cards and payouts; multi-tenant scopes.

It implements the same [specification](https://github.com/Eng-Abdelrahman-Mostafa/egypay/tree/main/spec) as
the Rust, PHP, Go and Node.js packages, passes the same conformance vectors and scenarios
([PARITY.md](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/spec/parity/PARITY.md)), and creates
the same [database tables](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/spec/schema.yaml) on
SQLite, MySQL and PostgreSQL, so an ASP.NET Core service, a Go or Rust worker and a Laravel app can share one
database.

```sh
dotnet add package Egypay.AspNetCore   # ASP.NET Core apps (brings in Egypay)
dotnet add package Egypay              # the framework-free core only
```

The packages are not on NuGet yet; until the first release, reference the projects from a checkout of
the repository (`dotnet add reference path/to/egypay/dotnet/src/Egypay.AspNetCore/Egypay.AspNetCore.csproj`).

| Package | For |
| --- | --- |
| [`Egypay`](https://www.nuget.org/packages/Egypay) | the framework-free core: drivers, payments, webhooks, migrations, routes, commands; ADO.NET over Microsoft.Data.Sqlite, MySqlConnector and Npgsql (no Entity Framework) |
| [`Egypay.AspNetCore`](https://www.nuget.org/packages/Egypay.AspNetCore) | ASP.NET Core: `AddEgypay`, `MapEgypay` raw-body minimal-API routes, routing admin routes behind an authorization policy, DI event handlers, a hosted outbox worker, a health check, a tenant hook and a CLI helper |

Databases: SQLite, MySQL 8.4 and PostgreSQL 17 are supported and tested. **SQL Server is not supported yet.**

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

Configure a gateway in `appsettings.json` (section `Egypay`) or in the environment; environment variables
win:

```sh
EGYPAY_DEFAULT=paymob
EGYPAY_MODE=sandbox
EGYPAY_PAYMOB_SECRET_KEY=egy_sk_test_...
EGYPAY_PAYMOB_PUBLIC_KEY=egy_pk_test_...
EGYPAY_PAYMOB_HMAC_SECRET=...
EGYPAY_PAYMOB_INTEGRATION_IDS=card=4512345,wallet=4512346
```

```json
{
  "ConnectionStrings": { "Egypay": "postgres://app:secret@localhost:5432/shop" },
  "Egypay": { "Default": "paymob", "Mode": "sandbox", "Paymob": { "SecretKey": "egy_sk_test_..." } }
}
```

A key path under the section stands for the variable of the same name: `Egypay:Webhook:QueueName` is
`EGYPAY_WEBHOOK_QUEUE_NAME`, `Egypay:Paymob:ApiKey` is `EGYPAY_PAYMOB_API_KEY`, `Egypay:AppUrl` is `APP_URL`.
The connection string is a URL (`sqlite:app.db`, `mysql://…`, `postgres://…`) or, with `options.Engine`, an
ADO.NET connection string.

```csharp
using Egypay;
using Egypay.AspNetCore;
using Egypay.Events;
using Egypay.Gateway;

var builder = WebApplication.CreateBuilder(args);
builder.Services.AddEgypay(options => options.Migrate = true);
builder.Services.AddScoped<IEgypayEventHandler<PaymentSucceeded>, MarkOrderPaid>();
builder.Services.AddHealthChecks().AddEgypay();

var app = builder.Build();
if (EgypayCli.IsCommand(args)) return await EgypayCli.RunAsync(app.Services, args); // dotnet run -- egypay:outbox

app.MapEgypay(); // /egypay/webhooks/{driver}, /egypay/callback, /egypay/return/{driver}, /egypay/transactions/{reference}
app.MapPost("/orders/{id}/pay", async (string id, EgypayContext egypay) =>
{
    var request = new CheckoutRequest(new Money(150_00, "EGP")) { Metadata = new() { ["order_id"] = id } };
    var started = await egypay.Payments().CheckoutAsync("paymob", request, await egypay.CtxAsync());
    return Results.Json(started.Frontend()); // a redirect URL, a form or a client secret
});
app.Run();
return 0;

sealed class MarkOrderPaid(Orders orders) : IEgypayEventHandler<PaymentSucceeded>
{
    public Task HandleAsync(PaymentSucceeded e, Ctx ctx) => orders.MarkPaidAsync(e.Payment.Metadata["order_id"]!.ToString());
}
```

Without ASP.NET Core, build an `EgypayManager` yourself (`new EgypayManager(EgypayConfig.FromEnv())`,
`SetDatabase(Database.Open(url))`, `Migrator.MigrateAsync(db, EgypayMigrations.Central())`) and pass your
framework's requests to `manager.ServeAsync(new HttpRequest(method, pathAndQuery, rawBody))`.

The gateway reports the result to `/egypay/webhooks/paymob` (or the single callback URL `/egypay/callback`,
which finds the gateway by signature). The webhook is verified on the raw body before anything is looked
up, matched only from signed data, checked against the stored amount and currency, and applied once under
a row lock. Events are written to an outbox in the same transaction as the status change and delivered
after it commits, so a handler never sees a payment that was rolled back, and a failed delivery is retried
by the hosted outbox worker (or `egypay:outbox`).

Amounts are `Money` values: integer minor units as a `long` and an ISO currency
(`new Money(150_00, "EGP")`); egypay never uses floating point for money.

## ASP.NET Core

| Piece | What it does |
| --- | --- |
| `services.AddEgypay(o => …)` | the `EgypayManager` singleton, the scoped `EgypayContext`, options from the `Egypay` section plus `EGYPAY_*` variables; registers `ITenantResolver`, `IJobDispatcher`, `ICredentialsResolver` and `IOwnerSettings` found in DI |
| `app.MapEgypay()` | minimal-API routes under `/{EGYPAY_PREFIX}` reading the raw request body; returns the route group for further conventions |
| `IEgypayEventHandler<TEvent>` / `IEgypayEventHandler` | event handlers resolved from DI in a scope per event, after the transaction commits (no MediatR) |
| `EgypayOptions.TenantOf` | the tenant a request runs as (header, host, claim…); `EgypayContext.CtxAsync()` carries it |
| `EgypayOptions.AdminPolicy` | the authorization policy of the routing admin routes, mapped only with `EGYPAY_ROUTING_ADMIN_ROUTES=true` (`EgypayRoutingAdmin`, which denies everyone until you define it; the app needs authentication) |
| `EgypayOutboxWorker` | a hosted service that runs `egypay:outbox` and `egypay:webhooks:retry` every `OutboxInterval` (all tenants with tenancy) |
| `AddHealthChecks().AddEgypay()` | healthy when the database answers and no migration is pending |
| `EgypayCli.RunAsync(services, args)` | runs `egypay:*` commands, plus `egypay:migrate`, inside your app |

```csharp
builder.Services.AddAuthorization(o => o.AddPolicy(EgypayDefaults.AdminPolicy, p => p.RequireRole("payments-admin")));
```

## Payments

`manager.Payments()` (or `.Scope(Scope.Central)`) works on stored payments. Every method takes an optional
`Ctx` as its last argument (a test clock, a tenant, an HTTP transport, a cancellation token):

| Method | What it does |
| --- | --- |
| `CheckoutAsync(gateway, request)` | starts a payment; replays the same checkout for a repeated idempotency key |
| `FindAsync`, `FindOrFailAsync`, `HistoryAsync`, `RefundsAsync`, `OutboxAsync` | read a payment, its status history, refunds and outbox |
| `SyncAsync(reference)` | asks the gateway for the status (outside any transaction) and applies it |
| `RefundAsync`, `CompleteRefundAsync`, `VoidAsync`, `CaptureAsync`, `CancelAsync` | the gateway operations, with the same guarantees |
| `MarkAsync(reference, status, note)` | a manual, audited status change |
| `ReconcileAsync(olderThan, limit)` | inquires open payments older than `olderThan` (the `egypay:reconcile` command) |

Provider calls are never made inside a database transaction (they are refused with a `framework` error),
and a gateway that may already have acted (a timeout after connecting) is never failed over. To make
egypay's writes part of your own ADO.NET transaction, run them inside
`db.WithinTransactionAsync(transaction, async () => …)`: they join it, and outbox deliveries wait until it
commits (they never happen if it rolls back).

## Routing, failover and the payment picker

`CheckoutRoutedAsync` tries gateways in order and fails over only when the previous one surely did nothing
(a refused connection, an open circuit, a gateway that can't take the amount or method); a gateway that may
have acted stops the route.

```csharp
using Egypay.Routing;

var started = await payments.CheckoutRoutedAsync(request, Route.Of("paymob", "kashier", "fawry"));
```

Without a route, the scope's routing rules decide, then the owner's settings, `EGYPAY_ROUTE` and the
default gateway. For a two-step checkout, `CreateIntentAsync` stores the order, `OptionsAsync` lists the
gateways and methods that can take it (with totals, surcharges and converted amounts), and
`ExecuteAsync(intent, new Selection("kashier"))` starts the customer's choice. Several attempts of one
intent never pay it twice: a second paid attempt is flagged for review.

## Routing rules and multi-currency

Rules choose the gateways, currency and surcharges per payment, from conditions on the amount, currency,
country, method, customer and time. They come from `EGYPAY_ROUTING_RULES` (or `_PATH`), the
`payment_routing_rules` table (`EGYPAY_ROUTING_RULES_TABLE=true`) and each owner's settings, merged central
first. `egypay:routing:validate`, `egypay:routing:simulate` and `egypay:routing:export` work on them, and
`EGYPAY_ROUTING_ADMIN_ROUTES=true` turns on the JSON admin routes, which `MapEgypay` protects with the
admin authorization policy (without ASP.NET Core, install a gate with `manager.SetRoutingAdminGate`; with
none, every request is refused). Rules sources implement `IRulesSource` (`StaticRules`, `ConfigRules`,
`SettingsRules`, `DatabaseRules`) and are set with `manager.SetRulesSources`.

A payment in another currency is converted with a locked rate (`EGYPAY_FX_RATES=USD:EGP=48.25`, or your
own `IRateSource`), stored with both amounts, and refunded proportionally.

## Saved cards and payouts

With the `save_card` option, a gateway that charges saved cards (Kashier, Stripe and PayPal) keeps the card
once the payment succeeds; the token is encrypted with `APP_KEY` (or `manager.SetEncrypter`).
`SavedCardsAsync(customer)`, `ChargeSavedCardAsync(id, request)` and `DeleteSavedCardAsync(id)` use them; a
card is only ever charged on its own gateway for its own customer.

`payments.Payouts().SendAsync(gateway, new PayoutRequest(amount, method, destination, key))` sends money out, idempotent by key, and never
resends a payout whose outcome is unknown: `SyncAsync` asks the gateway instead.

## Configuration

Every setting has an environment variable (or the matching key under the `Egypay` configuration section);
an `EgypayConfig` can also be built in code and passed as `options.Config`.

| Variable | Meaning | Default |
| --- | --- | --- |
| `EGYPAY_DEFAULT` | default driver | `paymob` |
| `EGYPAY_MODE` | `sandbox` or `live` for every driver | `sandbox` |
| `EGYPAY_<DRIVER>_MODE` | per-driver mode | `EGYPAY_MODE` |
| `EGYPAY_<DRIVER>_<KEY>` | a credential or option the driver declares (see `egypay:drivers`) | — |
| `EGYPAY_DRIVERS` | extra config names, each with `EGYPAY_<NAME>_DRIVER` | — |
| `EGYPAY_PREFIX` | URL prefix of the routes | `egypay` |
| `EGYPAY_ROUTES` | serve the routes | `true` |
| `EGYPAY_STATUS_ROUTE` | expose the polling route | `false` |
| `EGYPAY_WEBHOOK_QUEUE`, `EGYPAY_WEBHOOK_QUEUE_NAME` | process webhooks in a queued job (`IJobDispatcher`), on that queue | `false`, `default` |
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
| `EGYPAY_ROUTING_ADMIN_ROUTES` | serve the routing admin routes | `false` |
| `EGYPAY_FX_RATES`, `EGYPAY_FX_ROUNDING`, `EGYPAY_FX_MARKUP_BPS`, `EGYPAY_FX_QUOTE_TTL` | static rates, rounding, spread and rate lock (seconds) | none, `half_up`, `0`, `1800` |

Secrets are redacted wherever they could be printed, and every raw payload is redacted before it is stored
or logged. egypay stores UTC timestamps as text-compatible values and reads `BIGINT` columns as `long`.

## Tenancy and settings

egypay doesn't depend on a tenancy package. Register an `ITenantResolver` (a small interface) and egypay
stores each tenant's payments with the tenant's id, builds tenant webhook URLs
(`/egypay/webhooks/paymob/{tenant}`) and reads each tenant's credentials from its own data. With
`EGYPAY_STORAGE=scoped`, a resolver that also implements `ITenantDatabases` keeps each tenant's rows in the
tenant's own database. The central application can collect on behalf of a tenant; the payment is mirrored
into the tenant's scope and announced there.

Credentials (and the routing order) can also come from the `settings` table that
[spatie/laravel-settings](https://github.com/spatie/laravel-settings) writes, so a PHP admin panel and a .NET
service share one configuration: `DatabaseSettings` reads the rows, decrypting Laravel-encrypted values
with `APP_KEY` and PHP-serialized ones, and `SettingsCredentials(provider)` turns them into each owner's
gateway credentials. `EnvSettings` reads `EGYPAY__<NAME>` (central), `EGYPAY__LOCKED__<NAME>` and
`EGYPAY__TENANT_<ID>__<NAME>` variables, `CachedSettings(provider)` caches any provider, and with tenancy and
no provider registered each tenant's own egypay data is used. Register providers with
`manager.SetSettingsProviders(...)` (or as `ISettingsProvider` services in DI). A central value marked
locked can't be overridden by a tenant.

## Testing

`Egypay.Testing` gives you a fresh migrated database per engine (`TestDatabases.FreshAsync`), the fake
gateway and signed webhooks (`FakeGateway.PaidWebhook`), the same harness egypay's own scenarios run on;
`manager.Fake("paymob")` swaps a configured gateway for the fake. Provider HTTP goes through an
`ITransport` you can replace per call (`ctx.WithTransport(transport)`).

## Commands

`egypay:drivers` (configured drivers and their keys), `egypay:reconcile`, `egypay:webhooks:retry`,
`egypay:outbox`, `egypay:routing:validate`, `egypay:routing:simulate` and `egypay:routing:export`. Run them
with `manager.RunCommandAsync("egypay:outbox --limit 100")`, or from your app's command line through
`EgypayCli.RunAsync(app.Services, args)` (which adds `egypay:migrate`).

## Versioning

Releases are tagged `dotnet/vX.Y.Z` in the main repository and published to NuGet as `Egypay` and
`Egypay.AspNetCore` with the same version (with SourceLink and symbol packages). `EgypayInfo.SpecVersion` is
the specification version the package implements. .NET 10 or later. See
[RELEASING.md](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/dotnet/RELEASING.md).

## License

MIT
