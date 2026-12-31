# Changelog

All notable changes to the Go module `github.com/eng-abdelrahman-mostafa/egypay/go`. Releases are tagged
`go/vX.Y.Z`; the module follows Semantic Versioning.

## Unreleased

### Security

- Paymob (`paymob`, `paymob_legacy`): security fix. Webhook status flags (`success`, `pending`,
  `is_auth`, `is_capture`, `is_voided`, `is_refunded`) are read with the same rule the HMAC signs them
  with: only JSON `true` is true. A string such as `"true"` used to read as true while signing as false,
  so a body could claim a different outcome than the one the signature covered. Pinned by
  `egypay.webhooks.paymob_flags.*`.

## 0.2.1

Every id of the egypay specification 1.0.1 passes: 456 core, 554 extended, with no exemptions, on SQLite,
MySQL and PostgreSQL.

- `Payouts.Send` and `Payouts.Sync` refuse to call the payout gateway inside a database transaction
  (`framework`), as every payment provider call does (R52, scenario `S-CARD-004`). They used to call it
  outside the transaction instead. A refused send stores no payout: the check runs after the
  idempotency-key lookup and before the insert.
- `SpecVersion` is `1.0.1`. The lock order it specifies (the attempt's row before its intent's) is the
  one settlement and the completion claim already used.

## 0.2.0

Every id of the egypay specification 1.0.0 passes: 456 core, 553 extended (platform included), with no
exemptions, on SQLite, MySQL and PostgreSQL.

- Routed checkout with failover (only when the previous gateway surely did nothing), payment intents with
  the two-step picker (`CreateIntent`, `Options`, `Execute`), and an intent that is never paid twice.
- Routing rules from the environment, a file, the `payment_routing_rules` table and each owner's settings;
  `egypay:routing:validate`, `simulate` and `export`; opt-in admin routes behind a gate.
- Multi-currency: locked exchange rates, both amounts stored, proportional refunds (`RefundInBase`), fees
  and surcharges.
- Saved cards (encrypted tokens, charged only on their own gateway for their own customer) and idempotent
  payouts that are never resent when their outcome is unknown.
- Credentials and the routing order from the spatie/laravel-settings `settings` table, with Laravel
  encryption and PHP serialization, central and per tenant.
- Scoped storage (each tenant's rows in its own database), collection on behalf of a tenant, and upgrades
  from 0.1 and 0.2 databases.
- Every driver's recorded webhook pipeline, the queued webhook job with retries, and the status route.

## 0.1.0

The first release: every core id of the egypay specification 1.0.0 passes (456/456), on SQLite, MySQL and
PostgreSQL.

- All fourteen drivers: Paymob (Intention API and legacy), Fawry, Kashier, Geidea, PaySky, OPay, Fawaterak,
  PayTabs, XPay, MyFatoorah, Stripe, PayPal and the fake gateway, with their signatures, status maps,
  webhooks and return verification.
- Migrations that create exactly the tables of `spec/schema.yaml` on SQLite, MySQL and PostgreSQL, sharing
  the `migrations` table with Laravel.
- Payments: checkout with idempotency keys and request fingerprints, sync, refunds (partial and complete),
  void, capture, cancel, manual marks and reconcile; forward-only status changes under row locks; no
  provider call inside a database transaction; no failover after a gateway may have acted.
- Webhooks: signature verified on the raw body before any lookup, payments located only from signed data,
  unique event keys, replay windows, strict amount and currency checks (or `at_least`), a single callback
  URL that finds the gateway by signature; forged webhooks are rejected and never stored or queued.
- A transactional outbox for events, delivered after commit and retried; typed events through the
  application's dispatcher.
- Central and tenant scopes through a small `TenantResolver` interface, tenant webhook URLs and per-tenant
  credentials.
- Routes (webhooks, callback, return, status), console commands (`egypay:drivers`, `egypay:reconcile`,
  `egypay:webhooks:retry`, `egypay:outbox`) and a queued webhook job.
- Routing rules, exchange rates, fees and the circuit breaker as pure packages; Laravel encryption, PHP
  serialization and the settings credentials reader.
