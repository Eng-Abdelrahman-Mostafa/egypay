# Changelog

All notable changes to the npm package `@eng-abdelrahman-mostafa/egypay-adonis`. The package follows Semantic Versioning.

## 0.1.1

Published as `@eng-abdelrahman-mostafa/egypay-adonis`, on `@eng-abdelrahman-mostafa/egypay` 0.1.1 (the unscoped names were refused by npm).
Update `adonisrc.ts` to `() => import('@eng-abdelrahman-mostafa/egypay-adonis/commands')` and imports to the scoped name. No code changes.

## 0.1.0

First release, for AdonisJS 7 (`@adonisjs/core` 7, Node.js 24 or later) and `egypay` 0.1.

- `@eng-abdelrahman-mostafa/egypay-adonis/egypay_provider` registers the `Egypay` manager as a singleton (container binding
  `egypay`, class `Egypay`) and `@eng-abdelrahman-mostafa/egypay-adonis/services/main` exports it.
- `defineConfig` for `config/egypay.ts`; `node ace configure @eng-abdelrahman-mostafa/egypay-adonis` writes it and registers the
  provider and the commands.
- egypay's tables on a Lucid connection (`db.connection(name).getWriteClient()`; Lucid is an optional
  peer) or on a Knex of their own; `withinLucidTransaction` joins a Lucid transaction.
- The webhook, single callback, return and status routes, mounted by the provider or with
  `registerEgypayRoutes(router, options)`, verifying webhooks against the raw request bytes; the routing
  admin routes behind an `authorize` hook and middleware.
- One Ace command per egypay console command (`egypay:drivers`, `egypay:reconcile`,
  `egypay:webhooks:retry`, `egypay:outbox` and those the core adds) plus `egypay:migrate`.
- egypay's events emitted on the Adonis emitter under their classes; logs on the application logger.
- Tenancy, credentials and queue hooks, and `egypayContext(ctx)` for the tenant a request runs as.
