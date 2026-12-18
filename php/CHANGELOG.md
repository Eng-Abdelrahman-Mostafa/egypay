# Changelog

All notable changes to the PHP package. It follows the egypay specification; the version it
implements is `Egypay\Egypay::SPEC_VERSION`.

## 0.2.0

Every id of specification 1.0.0: 456 core and 553 extended, with no exemptions.

- Routed checkout across gateways: the configured order or the rules engine, failover only on a
  refused connection or an explicit refusal, availability and the circuit breaker, the gateway
  picker with surcharges, and intents that are paid once (a second paid attempt is flagged).
- Rules from the environment, a file, the `payment_routing_rules` table or the settings table, with
  locked central rules, the `egypay:routing:simulate|validate|export` commands and opt-in admin
  routes. FX quotes lock the rate on the intent; base-currency refunds take the proportional share.
- Saved cards and token charges (Kashier, Stripe, PayPal) including 3-D Secure completion, provider
  customers, and payouts.
- End-to-end pipelines and concurrency tests for every gateway, including Stripe and PayPal.
- Accounts and the routing order held in spatie's `settings` table (central and per tenant), from
  the environment (`EGYPAY__…`) or stancl tenant data, with a cache; database-per-tenant storage.
- Upgrades from 0.1 and 0.2 databases keep their payments and open intents.
- The settings table migration is opt-in (`vendor:publish --tag=egypay-settings-migration`), as in
  the Rust package.
- Payout calls are refused inside egypay's own database transactions, like every other provider
  call.

## 0.1.0

The first release: every `core` id of specification 1.0.0, and every conformance vector.

- Gateways: Paymob (Intention API and legacy Accept), Fawry, Kashier, Geidea, PaySky, OPay,
  Fawaterak, PayTabs, XPay, MyFatoorah, Stripe, PayPal and a `fake` driver for tests, on Laravel's
  HTTP client with no provider SDKs.
- Payments: checkout with idempotency keys, inquiries, refunds (reserved, bounded, idempotent),
  void, capture, cancel, manual marks and reconcile, on a forward-only status machine with row
  locks. Provider calls are refused inside egypay's own database transactions.
- Webhooks: one callback URL plus per-gateway URLs. Signatures are verified on the raw body before
  any lookup, with constant-time comparisons and replay windows; amounts and currencies must match;
  each event is applied once. Forged deliveries are refused and never stored or queued.
- An outbox for listeners that must not miss an event, Laravel events, artisan commands
  (`egypay:drivers`, `egypay:reconcile`, `egypay:outbox`, `egypay:webhooks:retry`), a facade and
  a config file read from the same `EGYPAY_*` variables as the other implementations.
- Migrations that create the same tables, columns and indexes as the Rust and Go packages on
  SQLite, MySQL and PostgreSQL, so an application in any of them can share one database.
- Optional stancl/tenancy: central, tenant or both, each tenant verified with its own account.
- The rules engine (evaluate, merge, validate, country resolution), FX conversion, fees, the
  circuit breaker, Laravel Crypt payloads, PHP serialization and settings-held credentials pass
  their vectors; the routed checkout, intents, saved cards and payouts that build on them come in
  the next release.
