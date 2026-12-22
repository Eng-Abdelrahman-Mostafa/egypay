# egypay for AdonisJS

[![npm](https://img.shields.io/npm/v/@eng-abdelrahman-mostafa/egypay-adonis.svg)](https://www.npmjs.com/package/@eng-abdelrahman-mostafa/egypay-adonis)
[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/LICENSE)

AdonisJS 7 integration for [egypay](https://www.npmjs.com/package/@eng-abdelrahman-mostafa/egypay): a service provider with the `Egypay` manager in the
container, `config/egypay.ts`, the webhook and callback routes, Ace commands and egypay's events on the
application's emitter. Requires Node.js 24 or later and `@adonisjs/core` 7.

## Install

```sh
npm i @eng-abdelrahman-mostafa/egypay-adonis
node ace configure @eng-abdelrahman-mostafa/egypay-adonis
```

`configure` writes `config/egypay.ts`, adds `@eng-abdelrahman-mostafa/egypay-adonis/egypay_provider` to the providers and
`@eng-abdelrahman-mostafa/egypay-adonis/commands` to the commands in `adonisrc.ts`, and sets `EGYPAY_DEFAULT` and `EGYPAY_MODE` in
`.env`. Then create egypay's tables:

```sh
node ace egypay:migrate
```

## Configure

The gateways come from the `EGYPAY_*` environment variables, as in every egypay port
(`EGYPAY_DEFAULT`, `EGYPAY_MODE`, `EGYPAY_PAYMOB_API_KEY`, `APP_URL`…). `config/egypay.ts` decides how
egypay plugs into the application:

```ts
import { defineConfig } from '@eng-abdelrahman-mostafa/egypay-adonis'

export default defineConfig({
  // Lucid's default connection when @adonisjs/lucid is installed; or { connection: 'pg' },
  // or { knex: { client: 'pg', connection: … } } for a Knex of egypay's own, or false.
  database: {},
  events: true, // egypay's events on the emitter
  logger: true, // egypay's logs on the application logger
  routes: {
    admin: { authorize: async (ctx) => ((await ctx.auth.check()) ? ctx.auth.user!.email : null) },
  },
  // config: (env) => fromEnv(env) — a Config of your own
  // tenancy, currentTenant, credentials, queue: see below
  // configure: (egypay, app) => { egypay.extend(myDriver) },
})
```

Use the manager anywhere:

```ts
import egypay from '@eng-abdelrahman-mostafa/egypay-adonis/services/main'
import { newCheckoutRequest } from '@eng-abdelrahman-mostafa/egypay'

const started = await egypay.payments().checkout('', newCheckoutRequest({ minor: 15000n, currency: 'EGP' }))
return started.frontend()
```

or inject it: `await app.container.make('egypay')` (also bound to the `Egypay` class).

To join a Lucid transaction (egypay's writes commit or roll back with yours; provider calls are refused
inside it):

```ts
import { withinLucidTransaction } from '@eng-abdelrahman-mostafa/egypay-adonis'

await db.transaction(async (trx) => {
  await Order.create({ reference, status: 'paid' }, { client: trx })
  await withinLucidTransaction(egypay, trx, () => egypay.payments().mark(reference, 'paid', 'paid at the counter'))
})
```

## Routes

The provider mounts egypay's routes under `/{EGYPAY_PREFIX}` (default `/egypay`) unless
`EGYPAY_ROUTES=false` or `routes: false`:

| Method | Path | Name |
| --- | --- | --- |
| any | `/egypay/webhooks/:driver/:tenant?` | `egypay.webhook` |
| any | `/egypay/callback/:tenant?` (the single callback URL) | `egypay.callback` |
| GET, POST | `/egypay/return/:driver/:tenant?` | `egypay.return` |
| GET | `/egypay/transactions/:reference/:tenant?` (with `EGYPAY_STATUS_ROUTE=true`) | `egypay.status` |

With `routes: false`, mount them yourself (with middleware of your own, for example). `prefix` mounts
them at another path and `as` changes the route names' prefix; the webhook and return URLs egypay sends
providers still use `APP_URL` and `EGYPAY_PREFIX`, so mount elsewhere only behind a matching rewrite:

```ts
import router from '@adonisjs/core/services/router'
import { registerEgypayRoutes } from '@eng-abdelrahman-mostafa/egypay-adonis'

registerEgypayRoutes(router, { middleware: [throttle], admin: { authorize: (ctx) => … } })
```

Exempt the prefix from CSRF protection (`exceptRoutes` in `config/shield.ts`): providers post without a
token.

**Raw bodies.** Webhook signatures cover the exact bytes the provider sent. Adonis' bodyparser reads the
body before any route runs and keeps it as `request.raw()`, a string decoded as UTF-8 (or the parser's
configured encoding); egypay encodes it back, which gives the same bytes for every valid UTF-8 body
without a byte order mark. When the bodyparser leaves the body alone (a content type it doesn't parse,
or no bodyparser), the adapter reads the stream itself. A body that isn't valid UTF-8, starts with a byte
order mark, or arrives as multipart does not round-trip, so its signature fails: egypay rejects it, it
never accepts it. `rawBody(ctx)` is exported for routes of your own.

**Routing admin routes.** With `EGYPAY_ROUTING_ADMIN_ROUTES=true`, the provider also mounts
`POST routing/simulate`, `POST routing/validate`, `GET routing/rules` and `PUT routing/rules/:id` (each
with an optional `/:tenant`). Every request runs `routes.admin.middleware` (an auth guard, for example),
then `routes.admin.authorize(ctx, request)`, which returns the actor's name or `null`; `null`, or no
`authorize` at all, answers 403 before egypay sees the request. egypay's own admin gate admits the actor
`authorize` named.

## Commands

One Ace command per egypay console command, with the same flags:

| Command | |
| --- | --- |
| `egypay:drivers` | the gateways, their configuration and capabilities |
| `egypay:reconcile [--older-than M] [--limit N]` | inquire open payments the provider never confirmed |
| `egypay:webhooks:retry [--older-than M] [--limit N] [--max-attempts N]` | process failed webhooks again |
| `egypay:outbox [--older-than M] [--limit N]` | deliver events whose delivery failed |
| `egypay:migrate` | run egypay's migrations on its database |

The scoped commands take `--tenant ID` (repeatable), `--central` and `--all-tenants`. Commands the core
adds later (the routing commands) appear without an adapter update. Schedule `egypay:reconcile`,
`egypay:webhooks:retry` and `egypay:outbox` every few minutes.

## Events

Each egypay event is emitted under its class:

```ts
import emitter from '@adonisjs/core/services/emitter'
import { PaymentSucceeded } from '@eng-abdelrahman-mostafa/egypay-adonis'

emitter.on(PaymentSucceeded, async ({ payment }) => {
  await Order.query().where('reference', payment.reference).update({ paid: true })
})
```

The classes: `PaymentSucceeded`, `PaymentAuthorized`, `PaymentFailed`, `PaymentExpired`,
`PaymentCancelled`, `PaymentVoided`, `PaymentRefunded`, `PaymentStatusChanged`, `AmountMismatch`,
`PaymentNeedsReview`, `PaymentDisputed`, `WebhookReceived`, `WebhookRejected` (the same classes as
`egypay`'s). A listener that throws leaves the event in egypay's outbox, and `egypay:outbox` delivers it
again. An `emitter.onError` handler swallows listener errors, so with one every event counts as delivered.

## Tenancy

```ts
export default defineConfig({
  tenancy: {
    tenant: async (_ctx, id) => (await Tenant.find(id))?.egypay ?? undefined, // undefined: no such tenant
    tenants: async () => (await Tenant.all()).map((t) => t.id),
  },
  currentTenant: (ctx) => ctx.params.tenant ?? null,
})
```

`tenancy` (a `TenantResolver`) enables tenants: the routes take the tenant as their last segment and each
tenant's credentials come from its egypay data, never from the central account. `currentTenant` names the
tenant an HTTP request runs as; `egypayContext(ctx)` turns it into the context egypay's calls take
(`egypay.payments().checkout('', request, await egypayContext(ctx))`). `credentials` replaces how
gateway configs are resolved; `queue` (a `JobDispatcher`) moves webhook processing to a queue.

## Testing

Use egypay's test helpers (`@eng-abdelrahman-mostafa/egypay/testing`) with the fake driver: set `EGYPAY_DEFAULT=fake` and
`EGYPAY_FAKE_SECRET`, sign webhook bodies with `signature.hmacSha256Hex(secret, bytes)` in the
`x-egypay-fake-signature` header and post them to `/egypay/webhooks/fake` or `/egypay/callback`. This
package's own tests boot a real AdonisJS application with Ignitor on SQLite through Lucid and do exactly
that (`test/adonis.test.ts`).

## License

MIT
