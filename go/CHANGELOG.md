# Changelog

All notable changes to the Go module `github.com/eng-abdelrahman-mostafa/egypay/go`. Releases are tagged
`go/vX.Y.Z`; the module follows Semantic Versioning.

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
