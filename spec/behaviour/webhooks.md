# Webhooks, settlement and returns

Requirements: R20–R30, R48–R55, R72, R81.

## Routes (R20, R24, R55, R30)

- `POST {prefix}/webhooks/{driver}` and `POST {prefix}/webhooks/{driver}/{tenant}`: one driver's
  deliveries, in the central scope or in a tenant's.
- `ANY {prefix}/callback` and `ANY {prefix}/callback/{tenant}` (R55, opt-in): one URL for every
  gateway. Each candidate driver that claims the delivery by shape
  (`egypay.webhook.claims.*`) verifies the raw request with its own secret in that scope; exactly
  one must verify, otherwise 401. The payload is never read to choose.
- `GET|POST {prefix}/return/{driver}[/{tenant}]` (R30): browser returns.
- `GET {prefix}/transactions/{reference}[/{tenant}]` (R35, opt-in): polling.

The raw body bytes reach the driver untouched: no CSRF or body-transforming middleware.

## Pipeline (R21–R26, R48–R53)

1. Resolve the driver (unknown: 404) and the tenant segment (unknown tenant: 404); run the rest in
   that scope.
2. Resolve the driver's credentials **in that scope** (missing: 401). There is no switch that
   disables verification. A tenant's secret can never settle another owner's payment (R24).
3. Verify the signature over the raw bytes, with constant-time comparison, before reading
   anything (R48). Missing, invalid, or (for drivers that sign a time) stale outside the driver's
   tolerance in either direction: reject with 401, store nothing, report `WebhookRejected` (R53).
   Drivers that fetch a certificate verify asynchronously; a failed fetch answers 503 and never
   accepts (R72).
4. Insert the receipt into `payment_webhook_receipts`, unique on (`provider`, `tenant_id`,
   `event_key`). A duplicate is acknowledged without processing (R25).
5. Claim the receipt (`received|failed → processing`, a conditional update; one request wins).
6. Locate the payment only from signed fields, only among this owner's payments of this provider
   (R48). Every field that decides the outcome is read with the same rule the signer renders it
   with: Paymob signs a boolean flag as `true` only for JSON `true`, so its status reader treats a
   string `"true"` (or a number, or null) as `false` (`egypay.webhooks.paymob_flags.*`). When the signature doesn't cover the outcome, store the signed ids and inquire the
   provider (outside any transaction) instead of trusting the payload (R22).
7. Apply under a row lock **and** a conditional update on the status read (R26, R50): check the
   amount and currency against the attempt with the gateway's amount policy (R23, R49: `exact`, or
   `at_least` for providers that add a surcharge on their page; the paid amount is recorded either
   way; a mismatch is recorded as `AmountMismatch` and never settles); move forward only (the
   transition table in [interface.md](interface.md)); write a `payment_transaction_events` row and
   the outbox rows in the same transaction (R51).
8. After commit, deliver the outbox (events in the owner's scope).
9. Answer with the driver's acknowledgement (R29, `capabilities.webhook_ack`: PaySky's JSON body,
   `{"received":true}` elsewhere).

Errors after step 4 mark the receipt `failed` with the error; a queued job or the retry command
processes it again (R28).

## Exactly once (R50)

N identical deliveries in parallel produce one receipt, one transition, one history row, one
outbox row per event and one `PaymentSucceeded`. Distinct events racing to `paid` settle once. A
`paid` payment never returns to pending, failed or cancelled. A payment reported paid after it
failed, expired or was cancelled is recorded (the money arrived) and flagged `needs_review`. A
second paid attempt of an intent is flagged `needs_review`. Disputes and reversals (R81) dispatch
`PaymentDisputed` once per provider event and flag the payment without changing its status.

Scenarios: `S-WH-*`, `S-CONC-*` and the per-driver pipelines `S-PIPE-*`.

## Disabled is not deaf (R54)

Disabling a gateway stops new checkouts only. Its credentials still verify and settle late
webhooks, returns and reconciliation of the payments it created.

## Returns (R30)

A return never settles. The driver verifies what it can (`egypay.return.*`: Paymob signs its
return query), the payment is inquired, and the browser is redirected (303) to the configured
success, failure or pending page with the reference and status.

## Events (R27)

`PaymentSucceeded`, `PaymentFailed`, `PaymentStatusChanged`, `PaymentRefunded`, `PaymentVoided`,
`PaymentExpired`, `PaymentNeedsReview`, `PaymentDisputed`, `WebhookReceived`, `WebhookRejected`,
`AmountMismatch`: written to the outbox in the settlement transaction, delivered after commit,
at least once (listeners are idempotent on the payment reference).
