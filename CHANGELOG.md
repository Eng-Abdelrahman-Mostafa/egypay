# Changelog

All notable changes to this project are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and the project uses
[Semantic Versioning](https://semver.org/).

## [Unreleased]

## [0.2.1] - 2026-12-18

A MyFatoorah driver and saved cards on Kashier. No breaking changes; no migrations.

### Added

- **MyFatoorah** (`myfatoorah`): the v3 payment page (`POST /v3/payments`, all methods or card,
  Apple Pay, Google Pay, KNET), invoice inquiry by invoice id or, when the create answer was lost,
  by the reference sent as `ExternalIdentifier`, partial refunds (`POST /v3/refunds`, pending until
  MyFatoorah approves them) and refund totals from `GetRefundStatus`. Version 2 webhooks are
  verified (`MyFatoorah-Signature`, Base64 HMAC-SHA256 over the event's fields, pinned to MyFatoorah's
  official PHP library); the amount isn't signed, so a webhook only locates the invoice and the
  inquiry settles it. Hosts per country (`country`, default `EGY`: `api-eg.myfatoorah.com`; test
  `apitest.myfatoorah.com`). Credentials `api_key`, `webhook_secret`.
- **Gateway-listed methods in the picker**: `Gateway::provider_methods` (default: none) and
  `ProviderMethod`. MyFatoorah lists the methods `InitiatePayment` returns for the amount;
  `Payments::options` uses them, with the gateway's charge in `GatewayOption::provider_charge` and
  its label in `provider_label` (`provider_method` names the method).
- **Kashier saved cards**: a checkout with `save_card()` and a customer id asks the payment session
  to save the card (`saveCard`, `forced` or `optional` via `save_card_mode`). The token is never
  taken from Kashier's webhook (it isn't signed there): after the payment is paid, the inquiry reads
  it from Kashier's transaction record and keeps it only if it is in that customer's saved-card
  list. `charge_saved_card` uses Kashier's pay-with-token API (`Kashier-Hash` keyed with the Payment
  API key, `interactionSource` `MOTO` by default via `token_interaction_source`, optional 3-D
  Secure). A charge settles on creation when Kashier captured it; a lost answer stays pending and
  is resolved by inquiry through the transactions search, never resent.
- `PaymentRef::save_card_for`: the customer a payment saves its card for, available to drivers.

### Changed

- A paid payment that asked to save its card, settled by a signed webhook without a card, gets
  one best-effort inquiry to fetch the card; the settlement itself is unchanged.
- A card reported by an inquiry for an already paid payment is stored (once per token), not only
  on the transition to paid.

## [0.2.0] - 2026-12-17

Routing with safe failover, a payment picker, exactly-once webhooks, scopes (central, tenant, on
behalf of a tenant) and settings-table credentials. Breaking; see
[Upgrading from 0.1](#upgrading-from-01).

### Added

- **Routing**: `Payments::checkout_routed(request, route)` tries a primary gateway then ordered
  fallbacks (`Route`, `EGYPAY_ROUTE`, or the owner's `route` setting). A gateway is skipped when
  disabled, not configured, unavailable for the method, currency or amount
  (`EGYPAY_<DRIVER>_ENABLED`, `_METHODS`, `_CURRENCIES`, `_MIN_MINOR`, `_MAX_MINOR`), or when its
  circuit is open (`EGYPAY_CIRCUIT_THRESHOLD`, `EGYPAY_CIRCUIT_COOLDOWN`). Failover happens only
  when the provider certainly holds nothing (connection refused, a 4xx refusal); never after a
  timeout, a 5xx or an unreadable answer.
- **Payment intents and the picker**: `create_intent`, `options` (every gateway × method with
  label, logo key, surcharge, fee estimate, minimum and maximum, availability and reason),
  `execute(intent, Selection)`, `intent`, `attempts`, `cancel_intent`. Each attempt is settled only
  by the gateway that created it; a second paid attempt of one intent is flagged for review.
- **Webhook hardening**: one callback URL for every gateway (`/egypay/callback/{tenant?}`,
  `webhook::handle_any`) that identifies the provider by whose signature verifies; receipts are
  claimed before processing (stale claims are retried); settlement is a conditional update under a
  row lock; per-gateway amount policy (`exact` or `at_least`, recorded); `PaymentNeedsReview` for a
  payment paid after it failed, expired or was cancelled.
- **Event outbox**: every change writes its events in the same transaction; they are dispatched
  after the commit in the owner's scope and retried by `egypay:outbox` (at-least-once delivery,
  written exactly once).
- **Scopes**: `Scope` (`Current`, `Central`, `Tenant`) and `Owner` on every API
  (`Payments::scope`), the same shapes as the sibling laravel-rust crates; `EGYPAY_STORAGE`
  (`central` or `scoped`); `--central` on the commands.
- **On behalf of a tenant**: `CheckoutRequest::on_behalf_of(tenant)` from the central
  application; the payment is mirrored read-only into the tenant's payments and kept in sync
  through the outbox.
- **Settings**: `EgypayServiceProvider::settings(provider)` layers per-owner settings (`default`,
  `route`, `mode`, `gateways`) over the environment; `DatabaseSettings` reads a
  `spatie/laravel-settings` table, central and per tenant; `SettingsCredentials` + `CredentialMap`
  map settings groups to driver credentials with plaintext, encrypted or maybe-encrypted fields;
  `LaravelCrypt` decrypts Laravel `Crypt` values (tested against values produced by PHP).
- **Saved cards**: `CheckoutRequest::save_card`, `saved_cards`, `charge_saved_card`,
  `delete_saved_card`; tokens are kept only from verified sources, encrypted, and charged only on
  the saving gateway for the same customer. Real drivers return `Unsupported` for now.
- **Payouts**: the `PayoutGateway` trait, `Payouts` (idempotent, destination encrypted, unknown
  outcomes kept pending) and `FakePayouts`.
- **Fees**: named fee rules, a breakdown of the rules applied, and customer surcharges
  (`FeeSchedule::surcharge`) used by the picker.
- `egypay:outbox` command and a queued `Reconcile` job; `Error::Database { retryable }`;
  `Error::CircuitOpen`, `Error::Unavailable`.
- Tests: failover, the picker, parallel identical and distinct webhooks, out-of-order and forged
  webhooks, races on real connection pools (SQLite, MySQL, PostgreSQL), PHP-generated Crypt
  values, settings-table credentials, on-behalf-of mirrors, saved cards, payouts, and a 0.1
  database upgraded in place.

### Changed

- `tenant_key` is `tenant_id` everywhere (columns, fields, events). A migration renames the
  column.
- `CredentialsResolver::resolve(owner, name, base)` takes the owner.
- `Error::Http` has a `connected` field: `false` means the request never reached the provider.
- 425 and 429 answers count as "the provider may have acted" (like 408 and 409): money-moving
  calls stay pending and routing doesn't fail over.
- A checkout that fails ambiguously (timeout, 5xx, unreadable answer) stays `pending` for
  reconciliation instead of `failed`, and the same idempotency key is refused (`InvalidState`)
  until it settles, so a retry can't charge twice.
- Events are delivered from the outbox after the commit, in the payment owner's scope.
- Database transactions retry on deadlocks and serialization failures.

### Removed

- `EGYPAY_DB_CONNECTION` (a warning is logged when it is set). Use `EGYPAY_STORAGE`.

## Upgrading from 0.1

1. Bump the dependency to `0.2` and run `migrate` (and the tenant migrations if your tables are in
   each tenant's database). The new migrations rename `tenant_key` to `tenant_id`, add the routing
   columns, and create `payment_intents`, `payment_outbox`, `payment_saved_cards` and
   `payment_payouts`. Existing rows keep working: open 0.1 payments settle normally.
2. Replace `EGYPAY_DB_CONNECTION` with `EGYPAY_STORAGE`: `central` (default) keeps every owner's
   rows in the central database; `scoped` keeps each tenant's rows in its own database. A provider
   registered `without_migrations()` and no `EGYPAY_STORAGE` keeps 0.1's behaviour (`scoped`).
3. Rename `tenant_key` to `tenant_id` in your code (`PaymentTransaction`, `WebhookReceived`,
   `WebhookRejected`, receipts, refunds).
4. A custom `CredentialsResolver` gains an `owner: &Owner` argument; `credentials::from_fn`
   closures receive `(owner, name, base)`. Use `owner` instead of reading the current tenant.
5. Code that builds `Error::Http` adds `connected` (or uses `Error::timed_out(driver)`).
6. If you relied on a timed-out checkout becoming `failed` and retrying with the same idempotency
   key, reconcile it first (`egypay:reconcile` or `payments.sync(reference)`): a retry is refused
   while the first attempt may still be paid.
7. Schedule `egypay:outbox` next to `egypay:reconcile`, and make listeners idempotent: an event
   whose listener failed is delivered again.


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
