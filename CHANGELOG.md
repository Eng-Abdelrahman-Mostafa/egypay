# Changelog

All notable changes to this project are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and the project uses
[Semantic Versioning](https://semver.org/).

## [Unreleased]

## [0.1.3] - 2026-12-17

### Fixed

- The migrations run on MySQL. The conventional name of the `payment_transactions` index on
  `(tenant_key, provider, provider_reference)` is 65 characters, over MySQL's 64-character
  limit, so the first migration failed there. Every index now has an explicit name of at most 45
  characters (fresh installs; PostgreSQL and SQLite databases that already ran the migrations
  keep their index names, which nothing refers to). No key exceeds MySQL's 3072-byte limit with
  utf8mb4.
- With one database per tenant, checkout inside a tenant scope failed with "relation
  payment_transactions does not exist" unless `EGYPAY_DB_CONNECTION` named the central
  connection: the tables are created on the central connection, but the queries followed the
  scope's default connection, which is the tenant's. The service provider now pins the payment
  tables to the central connection (`TENANCY_CENTRAL_CONNECTION`, or the application's default
  connection) when it registers the migrations; `EGYPAY_DB_CONNECTION` still wins. Registered
  `without_migrations()`, for tables in each tenant's database, egypay keeps following the
  scope's connection.

### Changed

- Every test can run on PostgreSQL or MySQL: `EGYPAY_TEST_BACKEND=postgres|mysql` (with
  `EGYPAY_TEST_POSTGRES_URL` / `EGYPAY_TEST_MYSQL_URL`) runs the whole suite on that database
  instead of SQLite, and the server flow runs on both. CI runs a MySQL 8.4 service next to
  PostgreSQL, the whole suite on each, and the `mysql` feature build; `EGYPAY_TEST_STRICT=1`
  fails instead of skipping an unreachable backend.
- Every Rust example in the README is compiled as a doctest.
- The README explains where the payment tables live with one database per tenant and how to keep
  them in each tenant's database instead.

## [0.1.2] - 2026-12-17

Every driver was re-checked against the providers' official documentation and their own
plugin, SDK or sample code; values computed by running that code are now pinned in the tests,
and `docs/PROVIDERS.md` says, per provider, what is confirmed and what is not.

### Added

- XPay driver (`xpay`, xpay.app): hosted Checkout Sessions (cards, Fawry reference,
  valU, Apple Pay), session inquiry, partial and full refunds, cancelling an uncaptured payment,
  and `XPay-Signature` webhooks verified over a signed timestamp and the raw body with a
  configurable replay window (`webhook_tolerance`, default 300 seconds). Fixtures, tests, a
  signing helper in `testing`, and the logo.
- Fawry: `checkout_base_url` option for the hosted checkout.

### Fixed

- Paymob: `null` or missing boolean fields in the callback HMAC string are now `false`, as in
  Paymob's official plugin; such callbacks were refused before.
- Kashier: refunds and voids read the operation's `result`, not the resulting order state, so a
  partial refund or a void is no longer reported as failed; the inquiry reports Kashier's order
  id, and a refund without a transaction id targets the order's pay transaction; a successful
  `reject` event is a failed payment, not a paid one; whole-number amounts sign as `100`, not
  `100.0`; an empty redirect parameter is signed empty, not `null`; no undocumented `reason` on
  voids.
- Geidea: cancel sends a documented `reason` (`CancelledByUser`); void sends only `orderId`.
- Fawry: the hosted checkout uses `https://atfawry.com` in live mode, the host Fawry documents
  for it; the server APIs stay on `https://www.atfawry.com`.
- OPay: signed request bodies are sent with their JSON keys sorted, as the docs require; a refund
  sends the refund amount as `amount` (it sent the original amount); `Refunded` given as a string
  is read.
- Fawaterak: webhooks posted as a form (Fawaterak's default unless the URL contains `_json`) are
  accepted; only JSON was parsed before.
- PayTabs: an IPN for another profile is refused; a card-saving `register` transaction is never
  read as a payment.

### Changed

- README: the Supported gateways grid links OPay to its Egyptian checkout site
  (opaycheckout.com); XPay added.

## [0.1.1] - 2026-12-17

### Changed

- README: cover image, a Support section with one-time and monthly sponsorship links, and a
  "Supported gateways" section with the logo of every gateway and payment method, each linking to
  the company's website; a trademark note at the end. Documentation only; no code changes.

## [0.1.0] - 2026-12-17

### Added

- One `Gateway` interface and the `Egypay` manager: `Egypay::driver`, `egypay::default_driver`,
  `extend`, per-driver sandbox/live mode, every host overridable, pluggable credentials resolvers.
- Drivers: Paymob (Intention API and legacy Accept), Fawry, Kashier, Geidea, PaySky, OPay,
  Fawaterak, PayTabs Egypt, and a scriptable fake.
- Normalised `PaymentStatus`, `PaymentMethod` (cards, wallets, Fawry reference, kiosks, ValU and
  other BNPL, installments, Meeza, Apple Pay, InstaPay) and `CheckoutAction`.
- `Money` in integer minor units with ISO 4217 exponents; `Secret` that never prints.
- Stored payments (`Payments`): idempotent checkout, status history, inquiry sync, partial and
  full refunds with reservations, void, capture, cancel, manual marks, reconciliation.
- Migrations for `payment_transactions`, `payment_transaction_events`, `payment_refunds` and
  `payment_webhook_receipts`.
- Webhook, return and status routes; fail-closed verification per provider; replay-proof
  receipts; settlement by inquiry when a signature doesn't cover the outcome; amount and currency
  checks; optional queued processing (`egypay.process_webhook`).
- Events: `PaymentSucceeded`, `PaymentAuthorized`, `PaymentFailed`, `PaymentExpired`,
  `PaymentCancelled`, `PaymentVoided`, `PaymentRefunded`, `PaymentStatusChanged`, `AmountMismatch`,
  `WebhookReceived`, `WebhookRejected`.
- Commands: `egypay:drivers`, `egypay:reconcile`, `egypay:webhooks:retry`.
- Fee schedules (gateway cost and commission) with per-currency summaries.
- `tenancy` feature: per-tenant credentials, tenant-scoped transactions and webhook URLs.
- `money` feature: conversions with `laravel-rust-moneyable`.
- Testing utilities: provider fixtures replayed through the HTTP fake, signed webhooks for every
  provider, the fake driver.
