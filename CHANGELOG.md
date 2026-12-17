# Changelog

All notable changes to this project are documented here. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and the project uses
[Semantic Versioning](https://semver.org/).

## [Unreleased]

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
