# egypay — requirements

What a multi-tenant Laravel-style application selling online in Egypt (courses, subscriptions, a store,
wallet top-ups) needs from a payment package, and what the best PHP/Laravel payment packages do that we
want too. Every numbered requirement below is implemented and tested; `docs/DESIGN.md` maps each one to
code.

## 1. The problem

### 1.1 Two payment modes

- **Merchant per tenant**: each tenant (a school, an academy, a shop) has its own merchant account with one
  of several gateways; the credentials live in that tenant's settings and the tenant picks which gateway is
  active.
- **Platform merchant**: the platform's own merchant account collects on the tenant's behalf and owes it the
  amount minus a commission. The same gateway can therefore hold both platform and tenant credentials, and a
  callback signed with one tenant's key must never be able to settle another tenant's (or the platform's)
  payment.

### 1.2 One interface

- A typical hand-written integration grows one service class per gateway with a slightly different shape
  each: create a payment link, handle a webhook, fetch the settlement, re-query and settle only when paid
  and the amount + currency match. Optional operations checked with `method_exists`-style tests make the
  callers fragile. One trait with every operation on every driver (typed `Unsupported` where the provider
  has no API) avoids that.
- The gateway that created a payment is the one that must verify and settle it, so the gateway is recorded
  on the payment, not inferred from the callback's shape.

### 1.3 Gateways

| Gateway | What the integration uses |
|---|---|
| Paymob | Intention API (`POST /v1/intention/`, amount in minor units, unified checkout URL with the public key and client secret), intention/transaction inquiry, regional hosts (Egypt, KSA, UAE, Oman), HMAC-SHA512 transaction callback; refund and void |
| Kashier | payment sessions (`POST /v3/payment/sessions`), session payment inquiry, `x-kashier-signature` webhook over the sorted `signatureKeys`, iframe/hosted page order hash |
| Fawaterak | payment methods, `invoiceInitPay` (redirect, or Fawry / Meeza / Aman / Masary codes shown to the customer), invoice lookup, hash-keyed webhook |
| Fawry, Geidea, PaySky, OPay, PayTabs Egypt, XPay | asked for by merchants; ValU, Aman, Masary and Meeza mostly reach a merchant as methods of an aggregator |

### 1.4 Webhooks and their security

- Callbacks arrive per tenant and per gateway, plus browser return URLs (success / fail / pending) that must
  never be trusted to settle a payment.
- Webhooks must **fail closed**. The classic ways a payment webhook can be faked are all things to rule
  out by design: a signature check that is skipped when the signature (or the secret) is missing; a legacy
  branch that trusts a `success` flag in the body; a signature that covers only ids, not the status or the
  amount, treated as proof of payment; settlement without an amount check or a re-query; an unsigned field
  used to locate the payment; a lookup by provider id that is not scoped to the tenant whose key verified
  the call (sequential provider ids make that guessable); gateway secrets stored in plaintext.
- Failed webhooks must be stored and retried; processing must be idempotent per event and per payment
  (a double click reuses the unpaid payment; a repeated callback is a no-op).
- After a payment succeeds, the application reacts through events (enrol the student, update a CRM,
  analytics), never through the redirect.

### 1.5 Money, tables, fees

- Amounts are stored as integers in minor units with the currency's real exponent (EGP 2, KWD/OMR/BHD 3);
  decimal major units only exist on the wire for gateways that want them. Never floats.
- Statuses need more than unpaid / pending / paid / cancelled: authorised, refunded, partially refunded,
  voided, failed and expired all occur.
- Refunds should be sent to the gateway where it has an API, not only recorded.
- Platform fees: rules `{name, type: percentage|fixed, value, currency?, gateway?}` with optional
  `min_fee`/`max_fee`, computed per transaction, grouped per currency and never summed across currencies;
  `profit = commission + other revenue − gateway cost`; payments from an internal balance cost nothing.

### 1.6 Frontends

| Flow | What the frontend reads |
|---|---|
| Cart checkout, course purchase, wallet top-up | one URL to open (`link`) |
| Store purchase | a URL loaded in an **iframe** (`allow="payment"`) |
| Billing page | a `redirect_url` for `window.location.assign` |
| Subscription renewal from an admin panel | a URL opened in a new tab |
| Reference-code methods (Fawry, Meeza, Aman, Masary) | the code, network, expiry and optional QR to show |

Frontends rarely poll; an optional status endpoint lets them.

## 2. Best-in-class features from the PHP/Laravel ecosystem

- **Laravel Manager pattern** (`Illuminate\Support\Manager`): `driver($name)`, default driver from config, `extend()`
  for custom drivers — as in `nafezly/payments` (Egyptian multi-gateway: Paymob, Fawry, Kashier, OPay, …) and
  Omnipay's gateway factory.
- **spatie/laravel-webhook-client**: one route macro, a `SignatureValidator` per provider, every call stored
  (`webhook_calls`), processing in a queued job, failed calls retryable.
- **Laravel Cashier**: webhook signature middleware, events per lifecycle step, `Cashier::fake`-style testing, amounts in
  minor units.
- **Omnipay**: normalised purchase/completePurchase/refund/void messages and `isSuccessful()/isRedirect()` responses.

## 3. Requirements

### Core interface

- **R1** One driver interface (`Gateway`) for every provider: create checkout, inquire, refund (full/partial), void,
  verify + parse webhook, capabilities. No `method_exists`-style optional entry points: every operation exists on every
  driver and returns a typed `Unsupported` error where the provider has no API.
- **R2** Manager: `Egypay::driver("paymob")`, `Egypay::default_driver()` from config, `extend(name, factory)` for custom
  drivers, built-in drivers registered by name.
- **R3** Credentials per driver from config/env, with a pluggable `CredentialsResolver` (per tenant, per call);
  secrets in a `Secret` type that never prints.
- **R4** Sandbox/live mode per driver selecting the base URLs; every host/path overridable (unverified ones especially).
- **R5** Normalised `PaymentStatus` (pending, requires_action, authorized, paid, partially_refunded, refunded, voided,
  failed, expired, cancelled) with a monotonic transition rule; the provider's raw status is kept.
- **R6** Normalised `PaymentMethod`: card, wallet (Vodafone Cash, Orange Cash, Etisalat Cash, WE Pay, generic), Fawry
  reference, kiosk (Aman, Masary, generic), ValU, bank installments, BNPL (Souhoola, Shahry, …), Meeza (card + QR),
  Apple Pay, InstaPay, other(raw).
- **R7** Checkout result the frontends can use directly: one `CheckoutAction` among redirect URL, iframe URL, hosted
  session (Paymob client secret / Geidea session / Kashier session), lightbox parameters (PaySky), reference code to show
  (code, network, expiry, optional QR); `link()` returns the single URL a frontend opens (as a link, a redirect or an
  iframe). Serialisable to JSON.
- **R8** Amounts in integer minor units with ISO-4217 currency and correct exponent (EGP 2, KWD/OMR/BHD/JOD 3, …);
  conversion to the provider's wire unit (piasters vs decimal string) inside each driver; never floats.
- **R9** Raw request/response/payload kept on every result, with secrets redacted (by key name and by secret value).

### Providers (each with fixtures-based tests, no real credentials)

- **R10 Paymob** Intention API (unified checkout, wallets, kiosk, ValU via integration ids), inquiry, refund, void,
  HMAC-SHA512 transaction callback; **legacy Accept** API (auth token → order → payment key → iframe; wallet pay →
  redirect URL; kiosk → bill reference).
- **R11 Fawry** FawryPay: charge with reference code (PAYATFAWRY), card/wallet hosted checkout, status v2, refund,
  cancel unpaid reference, signed server notification V2.
- **R12 Kashier** hosted payment (sessions API and hosted page URL with order hash), inquiry, refund, webhook
  `x-kashier-signature`.
- **R13 Geidea** session v2 + HPP, order inquiry, refund, void, cancel, signed callback.
- **R14 PaySky** lightbox parameters + SecureHash, signed notification with the PaySky ack body, inquiry; refund/void
  `Unsupported`.
- **R15 OPay** cashier create, signed status, refund, callback HMAC-SHA3-512.
- **R16 Fawaterak**: payment methods, `invoiceInitPay` (redirect or Fawry / Meeza / Aman /
  Masary codes), invoice lookup, hashKey webhook (paid and expired shapes); refund/void `Unsupported`.
- **R17 PayTabs Egypt** create, query, refund, void, capture, IPN signature, return signature.
- **R17a XPay** Checkout Sessions, session inquiry, refund, void (cancel an uncaptured payment), `XPay-Signature`
  webhook with a signed timestamp and replay window.
- **R17b MyFatoorah** (0.2.1) v3 payment page, invoice inquiry (by invoice id or by the reference), refund,
  `InitiatePayment` methods and service charges for the picker, version 2 `MyFatoorah-Signature` webhooks settled by
  inquiry; the Egypt host by default, the other countries' hosts by option.
- **R18 Fake driver** for application tests: deterministic checkout, scripted statuses, signed fake webhooks, recorded
  calls with assertions.
- **R19** Providers without public docs (ValU, Aman, Masary direct, Moyasar for EG, Easykash, Khazna) are documented,
  not guessed; their methods are reachable through aggregators (R6).

### Webhooks (fail closed)

- **R20** Routes registered with one line (`egypay::routes(router)` or automatically by the service provider), raw body
  bytes verified before any parsing, no CSRF/body-transforming middleware.
- **R21** Fail closed: unknown driver, missing credentials/secret, missing signature, bad signature → reject (401/404),
  constant-time comparisons, nothing settled; there is no switch that disables verification.
- **R22** A valid signature is not proof of payment: drivers declare whether their signature covers status + amount;
  when it doesn't (Fawaterak, PaySky) the pipeline confirms with an inquiry before settling.
- **R23** Settlement always checks amount + currency against the stored transaction; mismatches are recorded and
  reported, never settled.
- **R24** Tenant scoping: the webhook URL carries the tenant; credentials and the transaction lookup are both scoped to
  that tenant + provider, so one tenant's key can never settle another tenant's (or the platform's) transaction.
- **R25** Replay protection: every verified event is stored under a unique (provider, tenant, event key); a repeat is
  acknowledged without reprocessing; optional timestamp tolerance where providers sign a timestamp.
- **R26** Idempotent processing: status transitions under a row lock, monotonic (a paid transaction never goes back to
  pending/failed), duplicates are no-ops.
- **R27** Events through the framework bus after commit: `PaymentSucceeded`, `PaymentFailed`, `PaymentStatusChanged`,
  `PaymentRefunded`, `PaymentVoided`, `PaymentExpired`, `WebhookReceived`, `WebhookRejected`, `AmountMismatch`.
- **R28** Queue-safe: optional queued processing job with tries/backoff; failures are stored and retryable
  (`egypay:webhooks:retry`).
- **R29** The driver owns the acknowledgement body (PaySky's JSON ack, plain 200 elsewhere).
- **R30** Return/redirect URLs never settle: the return route verifies what can be verified, runs an inquiry, then
  redirects the browser to the configured success / failure / pending page with the reference.

### Persistence

- **R31** Migrations: `payment_transactions` (tenant, provider, reference, provider references, idempotency key, amount
  + refunded in minor units, currency, status, raw status, method, action, customer, metadata, redacted raw
  request/response, timestamps per state), `payment_transaction_events` (status history), `payment_refunds`,
  `payment_webhook_receipts`.
- **R32** Idempotent create: the same idempotency key returns the stored checkout without calling the provider again
  (double-click), and a key reused with a different amount/currency is a conflict. Same for refunds.
- **R33** Refund bookkeeping: partial and full refunds, never above the paid amount, status becomes
  partially_refunded / refunded.
- **R34** Reconciliation: `egypay:reconcile` inquires pending transactions older than a threshold and applies the result
  (one place for "verify and settle" instead of ad-hoc re-queries).
- **R35** Status endpoint for polling (opt-in): `GET …/transactions/{reference}` returns status, amount, currency and
  the action, nothing secret; references are random and unguessable.

### Money, fees, tenancy

- **R36** Fee rules (percentage in basis points or fixed minor amount, min/max, filters by provider, currency and
  method), per-transaction gateway cost, commission and net settlement, results grouped per currency, never summed
  across currencies; free for balance-paid transactions.
- **R37** `money` feature: conversion between `egypay::Money` and the `laravel-rust-moneyable` type.
- **R38** `tenancy` feature (`laravel-rust-tenants` 0.4): per-tenant credentials from the tenant's data, tenant id on
  every transaction, tenant-aware webhook URLs and handler that runs inside the tenant scope.

### Operations and testing

- **R39** Commands: `egypay:drivers` (drivers, capabilities, configured or not), `egypay:reconcile`,
  `egypay:webhooks:retry`.
- **R40** Testing utilities: fake driver (R18), HTTP fixtures per provider replayed through the framework's HTTP fake,
  helpers to sign webhook payloads for any driver.
- **R41** Secrets never logged: `Secret` redacts in `Debug`/`Display`/serde, raw payloads redacted before storage,
  tracing fields never carry credentials.
- **R42** HTTP behaviour: timeouts on every call, retries only for read-only inquiries, provider errors mapped to a typed
  `Error` with the provider's code/message.

## 4. Requirements added in 0.2.0

What a multi-tenant platform needs once it collects through several gateways at once, for itself and for
its tenants: a platform selling plans to tenants, a tenant (a school, an academy, a shop) selling to its own
customers, and a platform collecting on a tenant's behalf. Everything below is implemented and tested on
SQLite, MySQL and PostgreSQL; `docs/DESIGN.md` maps each item to code.

### Gateway routing

- **R43 Availability.** A gateway is a candidate for a new checkout only when it is enabled, configured
  (its required credentials resolve in the payer's scope), its circuit is closed, and it supports the
  requested method, currency and amount (per-gateway `methods`, `currencies`, `min`/`max`).
- **R44 Failover.** A routing policy names a primary and an ordered fallback list. The next candidate is
  tried only when the previous attempt certainly did not reach the provider or was certainly refused:
  disabled, not configured, unsupported, circuit open, a connection that was never established, or an
  explicit 4xx refusal (except 408/409). A timeout, a 5xx, an unreadable answer or any error after the
  request may have been accepted **never** fails over: that attempt stays open and is reconciled, so the
  customer can't be charged twice.
- **R45 Circuit breaker.** Consecutive failover-eligible failures of one gateway in one scope open its
  circuit for a cool-down; a success closes it.
- **R46 Picker.** List every active gateway × method for an amount (name, logo key, method, fee or
  surcharge, min/max, whether it is embeddable) so the application shows a picker; checkout runs with the
  chosen gateway and method.
- **R47 Two-step checkout.** Create a payment intent (amount, customer, items, idempotency key), list the
  options for it, then execute one (card, wallet with phone number, Fawry/Aman/Masary reference, Meeza QR,
  valU, InstaPay, Apple Pay). Every execution is an attempt pinned to its gateway; each attempt is settled
  only by the gateway that created it. A second paid attempt of a paid intent is flagged for review.

### Webhook security

- **R48 Verify, then look up.** The raw body is verified before anything is read; the payment is located
  only from signed fields, or re-queried when the signature does not cover status and amount. A signed
  field is read exactly as the signature renders it: a value the signer renders as `false` or empty (a
  string `"true"` in a boolean flag, say) is never read as `true` or as an id.
- **R49 Amount policy.** Settlement needs the exact amount and currency, or (per gateway, for providers that
  add a surcharge on their page) at least the expected amount; the paid amount is recorded either way.
- **R50 Exactly-once settlement.** One receipt per provider event (unique index) makes duplicates no-ops;
  settlement is a forward-only state machine applied under a row lock **and** a conditional update, so N
  identical concurrent webhooks settle once. A paid payment never returns to pending, failed or cancelled;
  refunded only follows paid. A payment reported paid after it failed, expired or was cancelled is recorded
  (the money arrived) and flagged `needs_review`.
- **R51 Events through an outbox.** Every status change writes its events into an outbox row inside the
  settlement transaction (unique per change), delivered after commit and re-delivered by a job if delivery
  failed: recorded exactly once, delivered at least once.
- **R52 No provider calls inside a database transaction.** Enforced: a provider call made inside an egypay
  transaction is refused with an error.
- **R53 Rejections.** Forged, unsigned or stale callbacks are rejected, logged and reported
  (`WebhookRejected`) but never stored as receipts and never replayed.
- **R54 Disabled is not deaf.** Disabling a gateway stops new checkouts only; its credentials are still used
  to verify and settle late webhooks, returns and reconciliation of payments it created.
- **R55 Single webhook URL.** An optional route without the driver segment identifies the provider
  signature-first: each candidate gateway verifies the raw request with its own secret, exactly one must
  verify, and the payload is never used to guess.
- **R56 Reconciliation everywhere.** `egypay:reconcile` re-queries open payments of every driver that can
  inquire, in every scope (`--all-tenants`, `--central`).

### Settings, credentials and scopes

- **R57 Scopes.** Every API takes the shared `Scope` (`Current`, `Central`, `Tenant(id)`); every table has a
  `tenant_id` column; `Storage::Central` (all rows in the central database) or `Storage::Scoped` (each
  owner's rows on its own connection) is an explicit choice.
- **R58 Settings providers.** egypay's own settings (`egypay` group: default gateway, routing, mode,
  currency) come from the shared `SettingsProvider` layers: code, environment, tenant data, a
  spatie/laravel-settings table, with central locks.
- **R59 Credentials from a settings table.** An adapter reads driver credentials from a
  spatie/laravel-settings–compatible table in the central and the tenant scope, with a configurable map from
  (group, name) to driver keys, a per-field "encrypted" flag, values encrypted by Laravel's `Crypt`
  (AES-256-CBC envelope over PHP-serialized strings, `APP_KEY` and previous keys), an environment field
  mapped to sandbox/live that rejects unknown values, and an enabled flag.
- **R60 On behalf of a tenant.** The platform can collect a tenant's payment with the central account:
  the central payment carries the beneficiary tenant, a mirror payment appears in the tenant's scope, and
  the mirror is kept in sync by a retried outbox entry rather than a cross-database transaction.
- **R61 Migrations per layout.** `migrations::central()`, `migrations::tenant()`, `migrations::all()`,
  `settings_table()`; the provider registers the central set unless `without_migrations()`.

### More capabilities

- **R62 Saved cards.** Tokenize (a save-card session), charge a saved token (a new attempt with its own
  provider id), list and delete saved cards per customer; tokens stored encrypted.
- **R63 Payouts.** A `PayoutGateway` interface (send with a caller-supplied idempotency key, status inquiry,
  supported destinations: bank account, mobile wallet, InstaPay) with stored payouts and a fake driver; real
  drivers only where the provider documents the API publicly.
- **R64 Fee rules.** Named rules, a gateway scope, min/max, a named breakdown, and payer surcharges shown in
  the picker.
- **R65 New gateways** only where official public documentation and official signature code can be
  verified (see `docs/PROVIDERS.md` for what was and wasn't possible).

## 5. Requirements added in 0.2.1

- **R66 MyFatoorah** (R17b). The webhook signature doesn't cover the amount, so a verified webhook only locates the
  invoice and the inquiry settles it.
- **R67 Gateway-listed methods.** `Gateway::provider_methods` lets a driver list the methods (and their service
  charges) the provider offers for an amount; the picker uses them instead of the driver's static method list and
  shows the provider's charge.
- **R68 Kashier saved cards** (R62 on a real gateway). Save at checkout (`saveCard` with the customer id), keep a
  token only when it comes from Kashier's server-to-server answers (never from the unsigned webhook field) and is in
  that customer's list, charge it with the pay-with-token API signed with the Payment API key; a lost answer stays
  pending and is resolved by inquiry, never resent.

## 6. Requirements added in 0.3.0

International gateways and rule-based routing. The language-neutral parts are pinned by the JSON Schemas in
`spec/schemas/` and the conformance vectors in `spec/vectors/egypay/`, which other implementations run as is.

- **R69 Stripe.** Checkout Sessions (hosted or embedded), inquiry, refund, void (cancel or expire), manual capture,
  saved cards (Stripe customer + payment method) and off-session charges; `Stripe-Signature` verified with a
  tolerance in both directions and several secrets while rolling; a pinned `Stripe-Version`; deterministic
  `Idempotency-Key`s; snapshot events only (thin events and other API release trains are refused).
- **R70 PayPal.** Orders v2 with capture, an OAuth token cache, `PayPal-Request-Id` on every mutating call, webhook
  verification done locally (CRC-32 of the body, RSA-SHA256 with the certificate) or by PayPal's verify API,
  refunds through Payments v2, vaulting behind an option.
- **R71 Completion step.** A payer-approved payment that needs a merchant call (PayPal's capture) is completed once:
  a conditional claim, outside database transactions, with a deterministic idempotency key, from the return, webhook
  or reconcile path, and never for an intent already paid.
- **R72 Asynchronous verification.** A signature that needs a network fetch is verified on the asynchronous path;
  certificates are fetched only from allow-listed URLs; a failed fetch answers 503 (the provider retries) and never
  accepts.
- **R73 Routing rules.** `route` and `constrain` rules over the documented attributes and operators; a pure
  evaluation (first matching route, every matching constraint); a default route that reproduces 0.2; an attribute
  that isn't known makes every operator false except `missing`. Without rules, routing is exactly 0.2's.
- **R74 Rule sources and layering.** Rules from code, the environment, the `routing_rules` setting and the
  `payment_routing_rules` table; locked central rules, then the tenant's rules, then unlocked central rules; tenants
  may replace or disable unlocked rules only; a canonical hash of the merged rules.
- **R75 Decision snapshot.** The decision and its trace are stored on the intent; `execute` refuses a selection the
  decision doesn't allow; a decision is refreshed only when no attempt is in doubt.
- **R76 Multi-currency.** The base amount on the intent and a presentment amount on each attempt; exact conversion
  with one rounding (half-up by default) to the gateway's step; a quote locked per intent and currency for a TTL
  (30 minutes by default) with an optional per-rule spread; a conversion that rounds to zero is an error; refunds
  through the locked quote; the settled and customer-paid amounts recorded.
- **R77 Currency-aware limits and fees.** Limits in a named currency; documented provider minimums applied; fixed
  fees name their currency.
- **R78 Country signals.** Explicit, billing, phone and IP signals with a precedence; an edge's country header only
  from a declared edge; `XX` unknown and `T1` anonymous; a card country that contradicts a `country_sensitive`
  route flags the payment for review.
- **R79 Validation and simulation.** Validation errors and warnings against the live gateways; a simulation that
  writes nothing; console commands and opt-in admin routes refused until the application installs a gate.
- **R80 Framework.** laravel-rust 0.4, laravel-rust-moneyable 0.2 under `money`, laravel-rust-tenants 0.5 under
  `tenancy`; saved cards carry the provider's customer and kind; additive migrations from 0.2.
- **R81 Disputes.** Stripe disputes and PayPal disputes and reversals dispatch `PaymentDisputed` once per provider
  event and flag the payment for review without changing its status.
