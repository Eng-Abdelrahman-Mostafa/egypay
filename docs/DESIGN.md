# egypay — design

## Layers

```
            ┌────────────────────────────── application ──────────────────────────────┐
            │  Payments::checkout / refund / void / sync     egypay::routes(router)    │
            └───────────────┬─────────────────────────────────────────┬───────────────┘
                            │                                         │
              Payments (database)                          webhook / return handlers
   idempotency, state machine, refunds,           verify raw bytes → dedupe receipt →
   status history, events, reconcile              confirm (inquiry) → apply → events
                            │                                         │
                            └──────────────┬──────────────────────────┘
                                           │
                     Egypay manager: driver(name) / default / extend
                 CredentialsResolver (config, per tenant, custom) + Mode
                                           │
         Gateway trait  ── paymob · paymob_legacy · fawry · kashier · geidea · paysky
                           opay · fawaterak · paytabs · xpay · fake · (custom via extend)
                                           │
                      HTTP client (framework `laravel::http::client`)
```

- **Gateway layer** (`gateway.rs`, `drivers/*`) is stateless: a driver gets its `DriverConfig` (credentials +
  mode + overrides) per call and talks to the provider. It knows nothing about the database. Usable on its own
  (`Egypay::driver("paymob")?.checkout(&request).await`).
- **Payments layer** (`payments.rs`, `store.rs`) adds persistence and the rules that make payments safe:
  idempotency (R32), monotonic status transitions under a row lock (R26), amount/currency checks (R23), refund
  bookkeeping (R33), status history, events (R27).
- **Webhook layer** (`webhook.rs`, `routes.rs`) is the only public entry point for provider callbacks (R20-R30).

## Requirement map

| Req | Where |
|---|---|
| R1 | `gateway::Gateway` (async trait): `checkout`, `inquire`, `refund`, `void`, `capture`, `cancel`, `parse_webhook`, `verify_return`, `capabilities`, `webhook_ack`. Defaults return `Error::Unsupported`. |
| R2 | `manager::Egypay` (`driver`, `default_driver`, `extend`, `drivers`), registered as a singleton by `EgypayServiceProvider`; `egypay::driver(name)` helper. |
| R3, R38 | `config::DriverConfig` (`Secret` values), `credentials::CredentialsResolver` (`ConfigCredentials` default; `tenancy::TenantCredentials` with feature `tenancy`). |
| R4 | `config::Mode` + per-driver `base_url`/`checkout_url`/path overrides in `DriverConfig::option`. |
| R5 | `status::PaymentStatus` + `PaymentStatus::can_transition_to`. |
| R6 | `method::PaymentMethod`, `WalletProvider`, `KioskNetwork`, `BnplProvider`. |
| R7 | `checkout::CheckoutAction` (`Redirect`, `Iframe`, `HostedSession`, `Lightbox`, `ReferenceCode`, `AwaitApproval`) + `Checkout::link()`. |
| R8 | `money::{Money, Currency}`. |
| R9, R41 | `secret::{Secret, redact}`; every driver redacts with its own secrets before returning `raw`. |
| R10–R18 | `drivers/{paymob,paymob_legacy,fawry,kashier,geidea,paysky,opay,fawaterak,paytabs,xpay,fake}.rs`. |
| R19 | `docs/PROVIDERS.md`. |
| R20 | `routes::routes(router)` / `EgypayServiceProvider` (`routing().routes(..)`, no middleware group); handlers take `axum::body::Bytes`. |
| R21 | `webhook::verify` → driver `parse_webhook` must return `MissingSignature`/`InvalidSignature`; empty secrets fail as `NotConfigured`; `signature::constant_time_eq`. |
| R22 | `Capabilities::signature_covers_outcome`; when false (and for refund/void events of drivers that can inquire) `webhook::process_inner` runs `Payments::sync_payment` and applies the inquiry. Only signed fields locate a payment (`store::find_for_provider`). |
| R23 | `payments::apply_locked` compares `amount`/`currency` before any paid/authorised transition; a webhook or inquiry without an amount settles nothing; both record `AmountMismatch`. |
| R24 | Route `/{prefix}/webhooks/{driver}/{tenant?}`; credentials resolved inside that tenant; `store` queries always filter `(tenant_id, provider)`. |
| R25 | `payment_webhook_receipts` unique `(provider, tenant_key, event_key)`; `WebhookEvent::event_key`; `webhook.tolerance` for signed timestamps. |
| R26 | `payments::apply_locked` inside `store::transaction` after `store::lock` (`SELECT … FOR UPDATE` on PostgreSQL/MySQL; SQLite serialises writers). |
| R27 | `events.rs`, dispatched after commit (`laravel::event::dispatch`). |
| R28 | `jobs::ProcessWebhook` (`#[job(tries = 5, backoff = …)]`) when `webhook.queue` is on; `egypay:webhooks:retry`. |
| R29 | `Gateway::webhook_ack`. |
| R30 | `GET|POST /{prefix}/return/{driver}/{tenant?}` → `verify_return` → `Payments::sync_payment` → 303 to `returns.{success,failure,pending}_url?reference=&status=`. |
| R31 | `database/migrations/*`. |
| R32 | `Payments::checkout` looks up `(tenant, idempotency_key)` first; fingerprint mismatch → `IdempotencyConflict`. |
| R33 | `Payments::refund` reserves the amount under the row lock (pending refunds count), calls the driver, then `finish_refund`; ambiguous failures (`Error::is_ambiguous`) stay pending until `complete_refund`. |
| R34 | `Payments::reconcile` + `egypay:reconcile`: least recently checked first (`store::stale_open` orders by `updated_at`, each check touches it), up to `reconcile_max_age_days`. |
| R35 | `GET /{prefix}/transactions/{reference}/{tenant?}` behind `EGYPAY_STATUS_ROUTE=true`; references `pay_` + 24 random base32 chars. |
| R36 | `fees::{FeeRule, FeeSchedule, FeeBreakdown, FeeTotals}`. |
| R37 | `money` feature: `TryFrom` both ways in `money.rs` (`interop`), checking minor units. |
| R38 | `tenancy` feature: `tenancy::TenantCredentials` (no central fallback unless opted in), `tenant_key` on every row via `credentials::current_scope`, `scope::in_tenant` for routes, jobs and commands, `--tenant`/`--all-tenants` on the commands. |
| R39 | `commands.rs`. |
| R40 | `testing.rs` (`fake_provider`, `signed_webhook`, `fixture`, `test_config`) + `fixtures/<provider>/*.json` (derived from the providers' documentation), `drivers::fake::FakeGateway`. |
| R42 | `http::Client` wrapper: timeouts, retry only for `inquire`, typed provider errors, redacted messages. |

## Status machine

```
pending ─► requires_action ─► authorized ─► paid ─► partially_refunded ─► refunded
   │              │                │          │
   └──────────────┴──► failed / expired / cancelled      └─► voided (from authorized or paid)
```

Terminal: `refunded`, `voided`, `failed`, `expired`, `cancelled` — except that `failed`/`expired`/`cancelled` may still
become `paid` (a late successful callback after an expiry is money received and must be recorded). `paid` never moves
back to `pending`, `requires_action`, `authorized`, `failed`, `expired` or `cancelled`.

## Webhook pipeline

1. Route resolves `driver` (unknown → 404) and the optional tenant segment (feature `tenancy`; unknown tenant → 404),
   enters the tenant scope.
2. Credentials for that driver in that scope (missing → 401, never "skip verification").
3. `driver.parse_webhook(&IncomingRequest)` verifies the signature over the raw bytes and returns a
   `WebhookEvent { reference, provider_reference, status, amount, event_key, signed_at, raw }`.
4. Timestamp tolerance (when signed) → `StaleCallback`.
5. Insert receipt `(provider, tenant_key, event_key)`; a duplicate returns the driver's ack without processing.
6. Process now, or dispatch `ProcessWebhook` (queue on). Processing = find transaction `(tenant, provider, reference)`
   → if the signature doesn't cover the outcome (or it is a refund/void event), store the callback's signed ids and
   `inquire` → `apply_locked` (amount/currency check, transition under lock,
   history row, events after commit) → receipt `processed`. Errors → receipt `failed` with the error, retried by the job
   or `egypay:webhooks:retry`.
7. Respond with `driver.webhook_ack()`.
