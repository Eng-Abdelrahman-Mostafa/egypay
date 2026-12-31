# Changelog

All notable changes to the npm package `@eng-abdelrahman-mostafa/egypay`. Releases are tagged `node/vX.Y.Z` together with
`@eng-abdelrahman-mostafa/egypay-adonis` and `@eng-abdelrahman-mostafa/egypay-nestjs`; the packages follow Semantic Versioning.

## Unreleased

### Security

- Paymob (`paymob`, `paymob_legacy`): security fix. Webhook status flags (`success`, `pending`,
  `is_auth`, `is_capture`, `is_voided`, `is_refunded`) are read with the same rule the HMAC signs them
  with: only JSON `true` is true. A string such as `"true"` used to read as true while signing as false,
  so a body could claim a different outcome than the one the signature covered. Pinned by
  `egypay.webhooks.paymob_flags.*`.

## 0.1.1

The first version on npm. npm refused the unscoped name `egypay` (too close to an existing package), so the
packages are published under the `@eng-abdelrahman-mostafa` scope: `@eng-abdelrahman-mostafa/egypay`, `@eng-abdelrahman-mostafa/egypay-adonis` and
`@eng-abdelrahman-mostafa/egypay-nestjs`. Import from the scoped names (`import { … } from '@eng-abdelrahman-mostafa/egypay'`,
`'@eng-abdelrahman-mostafa/egypay/testing'`). No code changes; 0.1.0 was tagged but never published.

## 0.1.0

The first release. Every id of the egypay specification 1.0.1 passes: 456 core, 554 extended, with no
exemptions, on SQLite, MySQL and PostgreSQL, on Node.js 22 and 24.

- Every driver of the specification: Paymob (Intention and legacy), Fawry, Kashier, Geidea, PaySky, OPay,
  Fawaterak, PayTabs, XPay, MyFatoorah, Stripe, PayPal, and the `fake` test driver.
- Payments: idempotent checkout, inquiry, refunds reserved under a row lock, voids, captures, cancels,
  manual marks and reconciliation; provider calls are refused inside a database transaction.
- Webhooks verified on the raw body before any lookup, the single callback URL, replay windows, strict
  amount and currency checks, one settlement per event under a row lock; forged webhooks are rejected and
  never queued.
- An outbox written in the settlement transaction and delivered after the caller's commit.
- Routed checkout with failover, payment intents with the two-step picker, routing rules from the
  environment, a file, the rules table and owners' settings, routing admin routes behind a gate.
- Multi-currency with locked rates, fees and surcharges, saved cards, idempotent payouts, a circuit
  breaker per gateway.
- Tenancy (central or per-tenant storage, collecting on behalf of a tenant), credentials from the
  spatie/laravel-settings table (Laravel `Crypt` and PHP serialization).
- Migrations that create exactly the shared schema on SQLite, MySQL and PostgreSQL, recorded in a
  Laravel-shaped `migrations` table; `@eng-abdelrahman-mostafa/egypay/testing` test helpers.
