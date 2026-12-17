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
