# egypay-nestjs

[![npm](https://img.shields.io/npm/v/@eng-abdelrahman-mostafa/egypay-nestjs.svg)](https://www.npmjs.com/package/@eng-abdelrahman-mostafa/egypay-nestjs)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/LICENSE)

NestJS module for [egypay](https://www.npmjs.com/package/@eng-abdelrahman-mostafa/egypay): Egyptian and international payment
gateways behind one interface. It provides the manager and the payment service through DI, mounts
egypay's webhook, callback, return and status routes on the raw request body, guards the opt-in
routing admin routes, re-emits egypay's events through `@nestjs/event-emitter`, and runs the console
commands.

Requires Node 22.12 or later and NestJS 11 or 12 with `@nestjs/platform-express` (ESM and CommonJS
applications).

## Install

```sh
npm install @eng-abdelrahman-mostafa/egypay @eng-abdelrahman-mostafa/egypay-nestjs knex better-sqlite3   # or pg / mysql2
npm install @nestjs/event-emitter                       # optional: events as Nest events
```

## Configure

```ts
import { Module } from '@nestjs/common';
import { NestFactory } from '@nestjs/core';
import knex from 'knex';
import { EgypayModule } from '@eng-abdelrahman-mostafa/egypay-nestjs';

@Module({
  imports: [
    EgypayModule.forRoot({
      knex: knex({ client: 'pg', connection: process.env.DATABASE_URL }),
      migrate: true, // run egypay's migrations at startup
    }),
  ],
})
export class AppModule {}

const app = await NestFactory.create(AppModule, { rawBody: true });
```

Without `config`, the configuration comes from the `EGYPAY_*` environment variables, the same ones
every egypay port reads (`EGYPAY_DEFAULT`, `EGYPAY_PAYMOB_API_KEY`, `APP_URL`, `EGYPAY_PREFIX`…). Pass
`config` (from `fromEnv`/`defaultConfig` in `egypay`) or `env` to read them elsewhere.

`forRootAsync` builds the options from other providers:

```ts
EgypayModule.forRootAsync({
  imports: [DatabaseModule],
  inject: [KNEX],
  useFactory: (db: Knex) => ({ knex: db, adminPermission: (req, ctx) => ctx.switchToHttp().getRequest().user?.email ?? null }),
  prefix: 'payments', // the mount path; must equal the configuration's EGYPAY_PREFIX (default egypay)
  global: true,
})
```

| Option | |
| --- | --- |
| `config` / `env` | The configuration, or where it is read from (default `process.env`). |
| `knex` | A Knex instance, or a function returning one. egypay never destroys it. |
| `migrate` | Run egypay's migrations when the module starts. |
| `tenancy` | A `TenantResolver` (see Tenancy). |
| `tenantOf` | `(request) => tenantId`: the tenant `EgypayService.context(request)` runs as. |
| `credentials` | A `CredentialsResolver` for each owner's gateway configs. |
| `events` | An `EventDispatcher` or `(event, ctx) => …` receiving every event. |
| `eventEmitter` | Re-emit events through `EventEmitter2` (default `true`, when installed). |
| `queue` | A `JobDispatcher` for queued webhook processing (`EGYPAY_WEBHOOK_QUEUE`). |
| `logger` | An egypay `Logger`; default Nest's `Logger('Egypay')`; `false` for none. |
| `adminPermission` | Admits the routing admin routes (see Admin routes). |
| `configure` | `(egypay) => …` after the manager is built: extra drivers, fees, rules sources. |
| `global`, `routes`, `prefix` | Module-level: register globally, mount the controllers (default `true`), the mount path. |

## Use

```ts
import { Inject, Injectable } from '@nestjs/common';
import { type Payments, newCheckoutRequest } from '@eng-abdelrahman-mostafa/egypay';
import { EgypayService, InjectPayments } from '@eng-abdelrahman-mostafa/egypay-nestjs';

@Injectable()
export class CheckoutService {
  constructor(
    @InjectPayments() private readonly payments: Payments,
    @Inject(EgypayService) private readonly egypay: EgypayService,
  ) {}

  async start(request: unknown, minor: bigint) {
    const ctx = await this.egypay.context(request); // the request's tenant, egypay's database
    const started = await this.payments.checkout('', newCheckoutRequest({ minor, currency: 'EGP' }), ctx);
    return { reference: started.payment.reference, link: started.frontend().link };
  }
}
```

Injectable: `Egypay` (also `@InjectEgypay()` / the `EGYPAY` token), `Payments` (`@InjectPayments()`),
`EgypayService` (`payments()`, `context(request)`, `serve()`, `command()`, `migrate()`). Amounts are
`bigint`: serialize `frontend()` with egypay's `encodeJson`, not `JSON.stringify`.

## Routes

Mounted under the configuration's prefix (`/egypay` by default):

| Method | Path | |
| --- | --- | --- |
| any | `/egypay/webhooks/:driver[/:tenant]` | A provider's webhook. |
| any | `/egypay/callback[/:tenant]` | The single callback URL: the provider is found from the request. |
| GET, POST | `/egypay/return/:driver[/:tenant]` | The customer's return; redirects to the success, failure or pending page. |
| GET | `/egypay/transactions/:reference[/:tenant]` | The status lookup (`EGYPAY_STATUS_ROUTE=true`). |

The webhook and return URLs egypay sends to providers are `APP_URL` + `/<prefix>/…`. With
`app.setGlobalPrefix('api')`, either put the global prefix in `APP_URL` (`https://shop.example/api`)
or exclude egypay's routes from it with `setGlobalPrefix`'s `exclude` option.

Each request goes to egypay's own router (`Egypay.serve`), so behaviour and responses are those of
every egypay port. `EGYPAY_ROUTES=false` makes every route answer 404; `routes: false` does not mount
the controllers at all.

### Raw body

Signatures are checked over the exact bytes the provider sent. Create the application with
`rawBody: true`:

```ts
const app = await NestFactory.create(AppModule, { rawBody: true });
```

The controllers read Nest's `req.rawBody`. A body no parser read (a content type other than JSON or
form data, or `bodyParser: false`) is read from the request stream. When a body parser consumed the
body without keeping its bytes, the request is refused with a 500 and
`{"error": "egypay needs the raw request body: …"}` — the parsed body is never re-serialized, so a
missing `rawBody: true` fails closed instead of accepting or rejecting signatures at random.
Express's JSON parser limits bodies to 100 kB by default (`app.useBodyParser('json', { limit })` to
raise it); egypay reads at most 1 MiB.

## Admin routes

The routing admin routes (`EGYPAY_ROUTING_ADMIN_ROUTES=true`) are opt-in:

| Method | Path | Action |
| --- | --- | --- |
| POST | `/egypay/routing/simulate[/:tenant]` | `simulate` |
| POST | `/egypay/routing/validate[/:tenant]` | `validate` |
| GET | `/egypay/routing/rules[/:tenant]` | `rules.list` |
| PUT | `/egypay/routing/rules/:id[/:tenant]` | `rules.put` |

`EgypayAdminGuard` answers 404 while they are off and 403 unless `adminPermission` admits the request:

```ts
adminPermission: (request, context) => {
  const user = context.switchToHttp().getRequest().user;
  return user?.can('payments.routing') ? user.email : null; // the actor's name, true, or null/false
},
```

The admitted actor is passed on to egypay's own routing admin gate (set for you), so the routes
refuse anything the guard did not admit.

## Events

Every egypay event is sent to the `events` callback and, when `@nestjs/event-emitter` is installed and
`EventEmitterModule.forRoot()` imported, emitted as `egypay.<EventName>` with `(event, ctx)`:

```ts
@OnEvent('egypay.PaymentSucceeded', { suppressErrors: false })
async paid(event: PaymentSucceeded) {
  await this.orders.markPaid(event.payment.reference);
}
```

Events: `PaymentSucceeded`, `PaymentAuthorized`, `PaymentFailed`, `PaymentExpired`, `PaymentCancelled`,
`PaymentVoided`, `PaymentRefunded`, `PaymentStatusChanged`, `AmountMismatch`, `PaymentNeedsReview`,
`PaymentDisputed`, `WebhookReceived`, `WebhookRejected`. They are dispatched with `emitAsync` after the
transaction committed; a listener that throws leaves the event in the outbox for `egypay:outbox` to
deliver again. `@OnEvent` swallows listener errors unless `suppressErrors: false` is set.

## Commands

```sh
npx egypay-nestjs --module ./dist/app.module.js egypay:reconcile --older-than 30
npx egypay-nestjs --module ./dist/app.module.js#AppModule egypay:outbox --all-tenants
npx egypay-nestjs --module ./dist/app.module.js            # lists the commands
```

The module can also come from `EGYPAY_NEST_MODULE`. It boots an application context (no HTTP server),
runs the command and exits with its code. Commands: `egypay:drivers`, `egypay:reconcile`,
`egypay:webhooks:retry`, `egypay:outbox` (with `--tenant ID`, `--central`, `--all-tenants`) and
`egypay:migrate`. From your own entry point (or nest-commander):

```ts
import { runEgypayCommand } from '@eng-abdelrahman-mostafa/egypay-nestjs';

const app = await NestFactory.createApplicationContext(AppModule);
process.exitCode = await runEgypayCommand(app, process.argv.slice(2));
await app.close();
```

Schedule `egypay:reconcile` and `egypay:outbox` (every few minutes) and `egypay:webhooks:retry`.

## Tenancy

```ts
EgypayModule.forRoot({
  knex,
  tenancy: { tenant: (ctx, id) => tenants.egypayData(id), tenants: () => tenants.ids() },
  tenantOf: (request) => (request as { tenantId?: string }).tenantId,
});
```

A tenant's webhooks and returns carry it in the URL (`/egypay/webhooks/paymob/acme`); payment URLs
sent to providers include it. Each tenant's credentials come from its egypay data and never fall back
to the central account (`credentials: new TenantCredentials(resolver, true)` to share it). Commands
take `--tenant`, `--central` and `--all-tenants`.

## Testing

`@eng-abdelrahman-mostafa/egypay/testing` has the fake driver configuration and test databases:

```ts
import { config, testdb } from '@eng-abdelrahman-mostafa/egypay/testing';

const db = await testdb.freshDatabase('sqlite');
const app = await NestFactory.create(
  /* a module with */ EgypayModule.forRoot({ config: config(), knex: db.knex, migrate: true }),
  { rawBody: true },
);
```

`config()` makes the `fake` driver the default; its webhooks are signed with HMAC-SHA256 of the body
(`x-egypay-fake-signature`) using `env().EGYPAY_FAKE_SECRET`.

## License

MIT
