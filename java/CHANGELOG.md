# Changelog

All notable changes to the Maven artifacts `io.github.eng-abdelrahman-mostafa:egypay-core`,
`egypay-spring-boot-autoconfigure` and `egypay-spring-boot-starter`. Releases are tagged `java/vX.Y.Z`, every
artifact with the same version; they follow Semantic Versioning.

## Unreleased

### Security

- Paymob (`paymob`, `paymob_legacy`): security fix. Webhook status flags (`success`, `pending`,
  `is_auth`, `is_capture`, `is_voided`, `is_refunded`) are read with the same rule the HMAC signs them
  with: only JSON `true` is true. A string such as `"true"` used to read as true while signing as false,
  so a body could claim a different outcome than the one the signature covered. Pinned by
  `egypay.webhooks.paymob_flags.*`.

## 0.1.0

The first release. Every id of the egypay specification 1.0.1 passes: 456 core, 554 extended, with no
exemptions, on SQLite, MySQL and PostgreSQL, on Java 21 and 25.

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
  environment, from spatie/laravel-settings rows (Laravel `Crypt` and PHP-serialized values) and from
  owners' data, with locked central values.
- Plain JDBC on any `DataSource` (SQLite, MySQL, PostgreSQL), joining the application's transaction when
  asked; egypay's own migration runner, producing the specification's schema and upgrading earlier
  databases.
- The console commands, the routes as a framework-neutral handler, and a testing harness.
- The Spring Boot starter (Spring Boot 4; Spring Boot 3.5 without the health indicator): auto-configured
  beans on the application's `DataSource`, `egypay.*` properties mirroring the `EGYPAY_*` variables,
  raw-body webhook routes left out of Spring Security, `@Transactional` integration, egypay events as
  Spring application events, a scheduled outbox, an Actuator health indicator, a tenant resolver hook,
  routing admin routes behind a Spring Security authority, and console commands through
  `--egypay.command`.
