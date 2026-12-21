# Changelog

All notable changes to the npm package `@eng-abdelrahman-mostafa/egypay-nestjs`. The package follows Semantic Versioning.

## 0.1.1

Published as `@eng-abdelrahman-mostafa/egypay-nestjs`, on `@eng-abdelrahman-mostafa/egypay` 0.1.1 (the unscoped names were refused by npm).
Import from the scoped name. No code changes.

## 0.1.0

First release, on `egypay` 0.1.0, for NestJS 11 and 12.

- `EgypayModule.forRoot(options)` and `forRootAsync({ imports, inject, useFactory })`, optionally
  global: the `Egypay` manager (`@InjectEgypay()`), `Payments` (`@InjectPayments()`) and
  `EgypayService` (request contexts, routes, commands, migrations).
- Controllers for egypay's routes under the prefix (webhooks, the single callback URL, return, status)
  served by the core router on the exact request bytes: Nest's `rawBody`, else the unread stream; a
  body consumed without its bytes is refused with a 500 that names `rawBody: true`.
- The routing admin routes behind `EgypayAdminGuard` and the `adminPermission` hook; the admitted actor
  is what egypay's own admin gate sees.
- Events to an `events` callback and, when `@nestjs/event-emitter` is installed, as
  `egypay.<EventName>` through `emitAsync` (a failing listener leaves the event in the outbox).
- Database through a Knex instance or factory, `migrate: true` and `egypay:migrate`; tenancy, a
  request tenant resolver and credentials resolvers; Nest's `Logger`.
- The `@eng-abdelrahman-mostafa/egypay-nestjs` binary and `runEgypayCommand(app, argv)` for egypay's console commands.
