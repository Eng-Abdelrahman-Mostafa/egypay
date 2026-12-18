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
                           opay · fawaterak · paytabs · xpay · myfatoorah · fake
                           (custom via extend)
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
| R10–R18 | `drivers/{paymob,paymob_legacy,fawry,kashier,geidea,paysky,opay,fawaterak,paytabs,xpay,myfatoorah,fake}.rs`. |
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

---

# 0.2.0: routing, intents, scopes, settings, exactly-once settlement

## New modules

| Module | What |
|---|---|
| `scope` | `Scope` (`Current`, `Central`, `Tenant(id)`) and `Owner`, the shared idiom of the Laravel Rust packages; `scope.run(fut)` runs on the owner's connection. |
| `overrides` | `SettingsProvider`, `SettingsProviders`, `StaticSettings`, `EnvSettings`, `TenantDataSettings`, `DatabaseSettings` (spatie table), `CachedSettings`: the shared per-owner settings layers. |
| `settings` | `EgypaySettings::resolve(&Scope)`: the `egypay` group (default gateway, route, mode, currency, per-gateway `enabled`/methods/limits) layered over the config section. |
| `crypt` | Laravel `Crypt` compatibility: the framework's `Encrypter` (AES-256-CBC envelope, MAC) plus PHP `serialize`/`unserialize` of scalars, several keys (current + previous). |
| `settings_credentials` | `SettingsCredentials`: driver credentials from a spatie-compatible table through a `CredentialMap` ((group, name) → driver key, encrypted flag, mode field, enabled field), separately for central and tenant owners. |
| `routing` | `Route` (primary + fallbacks), `GatewayOption` (picker rows), `Availability`, `CircuitBreaker`, and the failover predicate `Error::allows_failover`. |
| `intents` | `PaymentIntent` and the two-step flow: `create_intent`, `options`, `execute`; `checkout_routed` (one intent, attempts per gateway). |
| `outbox` | Events and mirror syncs written in the settlement transaction, delivered after commit, re-delivered by `DeliverOutbox` / `egypay:outbox`. |
| `cards` | Saved cards: `tokenize`, `charge_saved_card`, list/delete; tokens encrypted with the application key. |
| `payouts` | `PayoutGateway` trait, `Payouts` store (idempotent `send`, `sync`), the fake payout driver. |

## Owners, storage and connections

- Every table has `tenant_id` (`''` = central). 0.1's `tenant_key` columns are renamed by a migration
  (`2026_12_18_000001`), which keeps the indexes (every engine renames indexed columns in place).
- `Payments` carries a `Scope`. Each public operation computes `owner = scope.owner()` **first**, then runs
  every statement inside `storage_scope(owner).run(..)`:
  - `Storage::Central` (default, 0.1 behaviour): `Scope::Central`, so a tenant's rows live in the central
    database with its `tenant_id`, in every tenancy layout;
  - `Storage::Scoped`: `Scope::from(owner)`, so with one database per tenant a tenant's rows live in its
    own database and the central application's centrally (`migrations::tenant()` in `tenants:migrate`).
- This replaces 0.1's pinned `EGYPAY_DB_CONNECTION` (removed): no store names a connection; the scope makes
  the right connection the default. It answers 0.1.3's open question explicitly with `EGYPAY_STORAGE`.
- Events are dispatched in the **owner's** scope (`Scope::from(owner).run(dispatch)`), so a listener runs
  in the tenant whose payment changed, whatever the storage.
- Credentials are resolved for an explicit owner: `CredentialsResolver::resolve(&Owner, name, &config)`.

| Layout | `Storage::Central` | `Storage::Scoped` |
|---|---|---|
| no tenancy / one database | `migrate`: `central()` | same |
| database per tenant, tenant payments only | `migrate`: `central()` | `tenants:migrate`: `tenant()`, provider `without_migrations()` |
| database per tenant, central + tenant | `migrate`: `central()` | `migrate`: `central()` and `tenants:migrate`: `tenant()` |

## Intents and attempts

```
payment_intents (pi_…)  1 ──── n  payment_transactions (pay_…)  ── one per gateway attempt
   amount, currency, idempotency key, customer, items        provider pinned, own reference
   status open → paid | cancelled                            status machine below
```

- `checkout_routed(request, route)` creates (or, for a repeated idempotency key, finds) the intent and
  walks the candidates. `execute(intent, selection)` runs one chosen gateway and method (two-step and
  picker flows). Both lock the intent row and refuse a paid or cancelled intent.
- An attempt's provider never changes, and only that provider's verified callbacks or inquiries reach it.
- When an attempt is paid, the intent becomes `paid` (with `paid_transaction_id`); another attempt paid
  later is recorded, flagged `needs_review` and reported (`PaymentNeedsReview`): the customer paid twice.

## Routing and failover

1. Candidates: the route's gateways (primary, then fallbacks; default: the scope's `route` setting, else
   `EGYPAY_ROUTE`, else the default driver), each kept only if `Availability` holds: enabled, configured in
   the owner's scope, circuit closed, method/currency/amount within its declared limits.
2. Attempt the first candidate. On error:
   - `Error::allows_failover()` — `UnknownDriver`, `NotConfigured`, `Unsupported`, `InvalidRequest` (before
     sending), `CircuitOpen`, `Http { connected: false }` (refused, DNS: nothing was sent), `Provider` with
     a 4xx other than 408/409 — the attempt is `failed` and the next candidate runs;
   - anything else (timeout, reset after sending, 5xx, unreadable answer) — the attempt **stays pending**
     with the error, no other gateway is tried, and reconciliation inquires it later. The caller gets the
     error. Tested: an ambiguous failure of the primary leaves the fallback with zero checkouts.
3. The circuit breaker counts transport failures and 5xx per (owner, gateway); `threshold` consecutive
   ones open it for `cooldown`; a success closes it. It lives in the manager (per process).

## Settlement, exactly once

```
webhook ─► verify raw bytes (driver secret of the scope in the URL) ─► receipt INSERT (unique
           provider+tenant+event key) ─► claim: UPDATE receipts SET status='processing'
           WHERE id=? AND status IN ('received','failed')  (1 row = this request processes)
        ─► find payment by signed ids (tenant + provider + own payments only)
        ─► [signature doesn't cover outcome] inquiry (outside any transaction)
        ─► transaction: SELECT … FOR UPDATE; check amount policy; UPDATE … WHERE id=? AND
           status=<read status> (0 rows = someone else won: no-op); history row; outbox rows
        ─► commit ─► deliver outbox rows (claimed one by one) in the owner's scope
```

- Forward-only machine (0.1) plus: a transition from `failed`/`expired`/`cancelled` to `paid` sets
  `needs_review`; a paid attempt of an already-paid intent sets `needs_review`.
- Amount policy per gateway (`amount_policy=exact|at_least`): `at_least` accepts a larger paid amount in
  the same currency (gateways that add their fee on the hosted page); `paid_minor` records what was paid.
- `store::transaction` marks the task; `Driver` refuses provider calls made inside it
  (`Error::Framework("… inside a database transaction")`).
- Outbox rows: `(tenant_id, dedupe_key)` unique; `dedupe_key` is the history row id of the change, so a
  change has exactly one outbox row. Delivery claims a row (`pending → delivering`), dispatches, marks it
  `delivered`; a listener error leaves it `pending` with the error for `DeliverOutbox`
  (tries + backoff) or `egypay:outbox`. Delivery is at-least-once; listeners should be idempotent on
  `payment.reference`.

## On behalf of a tenant

- `Payments::scope(Scope::Central).checkout(..)` with `CheckoutRequest::on_behalf_of(tenant)`: the central
  account's credentials create the attempt; the central row carries `beneficiary_id`.
- Each change of such a row writes a `mirror` outbox entry. Delivering it enters the tenant
  (`Scope::Tenant(id)`) and upserts a mirror row there (`tenant_id = id`, `collector = 'central'`,
  `mirror_of = <central reference>`, same reference), applying the status forward-only, which raises the
  tenant-side events in the tenant's scope. A failure stays pending and is retried; nothing spans two
  databases in one transaction.
- Webhooks for it arrive on the central URL and are verified with the central secret. Mirror rows are never
  reachable by a webhook or an inquiry (`collector = ''` filter): they change only through the sync.

## Settings and credentials

- `EgypaySettings::resolve(&Scope)`: config section, then every provider's central values, then the
  tenant's (except centrally locked keys). Keys: `default`, `route` (array or CSV), `mode`, `currency`,
  `gateways` (object of per-gateway `enabled`, `methods`, `currencies`, `min_minor`, `max_minor`, `label`,
  `logo`, `amount_policy`).
- `SettingsCredentials` loads one group per driver for exactly the owner asked (a tenant never inherits the
  central secrets unless `inherit_central` is set), maps names to driver keys, decrypts fields flagged
  `encrypted` (`maybe_encrypted` tolerates plaintext during a migration), maps the mode field
  (`test|sandbox → sandbox`, `live|production → live`, anything else is an error, never live), and reads the
  enabled field. It wraps any `SettingsProvider`, normally `DatabaseSettings` (spatie table, central rows
  centrally, tenant rows in the tenant database or under `tenant:{id}:{group}`).

## Single webhook URL

`ANY /{prefix}/callback/{tenant?}`: for each candidate gateway of the scope (`EGYPAY_CALLBACK_GATEWAYS`, else
every configured one), resolve its credentials and run its `parse_webhook` on the raw request. Exactly one
must verify; none → 401, several → 401 (ambiguous). The payload is never inspected to choose.

---

# 0.2.1: MyFatoorah and Kashier saved cards

- `drivers/myfatoorah.rs`: v3 payments, invoices and refunds; v2 `InitiatePayment` (picker) and `GetRefundStatus`
  (refund totals on inquiry); webhook v2 verification. `signature_covers_outcome` is false, so the webhook pipeline
  stores the signed invoice id and settles from `inquire`.
- `Gateway::provider_methods` (default: none) → `Payments::options` lists the provider's methods for the amount, with
  `GatewayOption::{provider_method, provider_charge, provider_label}`; a failing call falls back to the static list.
- `PaymentRef::save_card_for` carries the customer a payment saves its card for, so a driver's `inquire` can look the
  card up. In the webhook pipeline, a paid save-card payment whose signed webhook settled it (Kashier) gets one
  best-effort `sync_payment` to fetch the card; the settlement itself is unchanged and never waits for it. `apply`
  stores a card reported for a payment that is paid (not only on the transition), once per token.
- `drivers/kashier.rs`: sessions vs token charges are told apart by the provider reference's shape (a 24-hex session
  id vs a UUID order id); a payment without a session is inquired through the transactions search.

# 0.3.0: Stripe, PayPal, routing rules and multi-currency

## New modules

| Module | Role |
|---|---|
| `drivers/stripe.rs` | Checkout Sessions (form-encoded, pinned `Stripe-Version`), PaymentIntent inquiry, refunds, cancel/expire, capture, off-session charges, `Stripe-Signature` (R69). |
| `drivers/paypal.rs` (feature `paypal`) | Orders v2, OAuth token cache, capture as the completion step, refunds, vault, transmission verification (R70–R72). |
| `keys.rs` | `KeyStore`: fetches and caches signing certificates for asynchronous verification; `StaticKeyStore` for tests. |
| `fx.rs` | Exact conversion (`convert`, `round_to_step`, `refund_share`), `Rate`, `RateSource`, `StaticRates`, `MoneyRates` (feature `money`), `Rates` (R76). |
| `routing/rules.rs` | The rule document (`RuleSet`, `Rule`, `Condition`, `Action`, `RouteEntry`, `DefaultRoute`), parsed with `deny_unknown_fields`, and its canonical hash. |
| `routing/merge.rs` | Layering of central, locked central and tenant rules into `MergedRules` with diagnostics (R74). |
| `routing/context.rs` | `RoutingContext` (the evaluation input), `CountrySignals`, `resolve_country`, `TrustedEdge`, phone calling codes (R78). |
| `routing/evaluate.rs` | The pure `plan` (rules → route + constraints) and `refilter` (route × live `GatewayFacts` → candidates and dropped gateways), the trace (R73). |
| `routing/validate.rs` | `validate` / `validate_json`: the error and warning codes against gateway facts (R79). |
| `routing/sources.rs` | `RulesSource`s: `StaticRules`, `ConfigRules`, `SettingsRules`, `DatabaseRules`; `RulesSources` reads them per owner. |
| `routed.rs` | `Payments` methods for rules: deciding and storing an intent's plan, locking quotes, `checkout_routed_with`, `simulate`, `decision`, `refresh_decision` (R75). |
| `routing_admin.rs` | Opt-in admin routes behind an application-supplied gate; `validate_routing_rules`, `put_routing_rule`, `export_routing_rules`. |

## Gateway trait additions

- `Gateway::complete` (default: unsupported) and `Inquiry::completion`: an inquiry says the payer approved and the
  merchant must act (PayPal `APPROVED` → capture). `Payments::sync_payment` calls `complete_once`: a claim on the
  attempt (`completion_requested_at`, conditional update; refused while another attempt of the intent holds a claim or
  the intent is paid), the provider call outside any transaction with a key derived from the reference, and the
  claim released only when the error proves the provider did nothing (R71).
- `Gateway::verify_webhook` (async, default: `parse_webhook`), `claims_webhook` (header pre-filter for the single
  callback URL) and `webhook_tolerance` (the driver's default replay window, checked against the signed time). A
  `KeyStore` failure is `Error::Http`, answered 503 (R72).
- `Capabilities::currencies` (`CurrencyFacts`): currencies a driver can present, documented minimums and rounding steps;
  `Inquiry::{settled, customer_paid, payer_country}`; `WebhookKind::{Refund, Dispute}` and `Dispute`.
- `Gateway::charge_saved` (beside `charge_saved_card`) receives the saved card with its provider customer.

## Routing with rules

`checkout_routed`, `options` and `execute` first ask the owner's `RulesSources`. With no rules anywhere, the 0.2
code path runs unchanged (pinned by `tests/zero_rules.rs`). Otherwise, on the first use of an intent:

1. the merged rules and the context (from the request, or `checkout_routed_with`'s) are planned: the route rule,
   the constraints and the resolved country; the plan, `rules_hash` and `country` are stored on the intent
   (`payment_intents.routing_decision`) by a conditional update that only fills an empty decision, then re-read, so
   concurrent callers agree on one plan;
2. every later call reuses the stored plan and re-applies the live facts (`refilter`): configured, enabled,
   circuit, currencies, limits, rates;
3. each candidate's presentment amount comes from a quote row (`payment_fx_quotes`, unique per intent, currency
   and generation), inserted once and re-read by concurrent callers; a quote older than the TTL starts a new
   generation for new attempts only;
4. the attempt records `routing_rule`, `base_amount_minor`/`base_currency` and its `fx_quote_id`; the webhook's
   amount check uses the attempt's own amount (the presentment amount).

`refresh_decision` re-plans only when no attempt is pending or requires action. A payment that settles with a
`payer_country` different from a `country_sensitive` route's country is flagged `needs_review`
(`PaymentNeedsReview`), after settlement and without changing the status.

## Schema (additive, from 0.2)

- `payment_transactions`: `base_amount_minor`, `base_currency`, `fx_quote_id`, `routing_rule`, `payer_country`,
  `settled_minor`/`settled_currency`, `customer_paid_minor`/`customer_paid_currency`, `completion_requested_at`.
- `payment_intents`: `routing_decision`, `rules_hash`, `country`.
- `payment_fx_quotes`, `payment_provider_customers` (a provider's customer id per owner and customer),
  `payment_routing_rules` (one row per rule; `tenant_id` `''` for central; `locked`, `position`, `updated_by`).
- `payment_saved_cards`: `provider_customer`, `kind`.

`tests/upgrade.rs` migrates a 0.2 database with rows in place and checks old payments still settle.

# 0.3.2: lock order, and egypay inside the caller's transaction

## Lock order

Every transaction that locks both rows takes the attempt (`payment_transactions`) before its intent
(`payment_intents`), the order of [`spec/behaviour/persistence.md`](../spec/behaviour/persistence.md#lock-order-r26-r50):

| Transaction | Rows, in order |
|---|---|
| settlement (`apply_locked`) | payment `FOR UPDATE`; when a paid attempt pays its intent, intent `FOR UPDATE`, then the conditional `paid_transaction_id` update |
| completion claim (`complete_once`, PayPal's capture) | payment `FOR UPDATE`, intent `FOR UPDATE`, the intent's other attempts (read), the conditional `completion_requested_at` update |
| refund reservation and completion | payment `FOR UPDATE` only |
| `cancel_intent` | intent `FOR UPDATE` only |

Before 0.3.2 the completion claim locked the intent first and then updated the attempt, while a
settlement of the same attempt (another sync that had already captured) held the attempt and asked
for the intent. On MySQL that is a deadlock (InnoDB cancels one of the two at once); on PostgreSQL
it is a deadlock found after `deadlock_timeout`. The retry below hid it from callers, at the cost of
a cancelled transaction and a second run. `tests/lock_order.rs` races 16 syncs of an approved
attempt over six databases and holds the attempt from an application transaction in the documented
order; it counts the transactions that ran again (`store::transaction_retries`), which must be none
on MySQL and PostgreSQL.

## Retries

`store::transaction` runs a transaction the database cancelled (deadlock, serialization failure,
lock wait timeout, busy SQLite: MySQL 1020/1205/1213) again from the start, up to 8 times with a
short jittered sleep. Nested in egypay's own transaction **or in the caller's** (the framework's
`db::in_transaction()` on the storage connection) it runs once as a savepoint: the cancellation
rolled back the caller's work too, so running the savepoint again can't bring it back, and on MySQL
it would run outside any transaction.

## Outbox delivery inside the caller's transaction

When egypay's transaction was a savepoint of the caller's (same connection), the outbox rows are
delivered from `db::after_commit`: after the caller commits, never after a rollback. Delivering them
inside the caller's transaction marked a row `delivered` while the framework held its listeners
until the commit, so a listener failing then was not retried (and the caller's commit returned an
`AfterCommitError`). A caller's transaction on another connection than egypay's storage doesn't
hold egypay's rows, so those are delivered at once.

## Provider calls inside the caller's transaction

`Driver` refuses provider calls inside egypay's own transactions (R52). A call made from inside
the caller's transaction is allowed, as in 0.3.1: refusing it would break callers that are correct
today, and R52 names egypay's transactions. The Go port refuses it; a rollback of the caller's
transaction can't undo what the provider did, so prefer calling egypay outside your transactions.

## Payouts under R52

`Payouts::send` and `Payouts::sync` check `outside_transaction` before calling the payout gateway,
as `Driver` does for every payment operation: inside an egypay transaction they fail with
`Error::Framework`, and a refused send stores no `payment_payouts` row (the check runs after the
idempotency-key lookup and before the insert). Scenario `S-CARD-004` (spec 1.0.1).
