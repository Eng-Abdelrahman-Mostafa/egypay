# The gateway interface

Requirements: R1, R4–R9, R18, R41.

## One interface (R1)

Every driver implements the same operations, each taking the driver's config
([`driver-config`](../schemas/driver-config.schema.json): name, built-in driver, mode, string
credentials and options) per call. A driver holds no state and never touches the database.

| Operation | Vector operation |
|---|---|
| start a checkout | `gateway.checkout` |
| inquire a payment | `gateway.inquire` |
| refund (full or partial) | `gateway.refund` |
| void an authorization or an unsettled payment | `gateway.void` |
| capture an authorization | `gateway.capture` |
| cancel an unpaid payment | `gateway.cancel` |
| complete a payer-approved payment (R71) | `gateway.complete` |
| charge a saved card (R62) | `gateway.charge_saved` |
| list the provider's methods for an amount (R67) | `gateway.provider_methods` |
| parse and verify a webhook | `gateway.parse_webhook`, `gateway.verify_webhook` (asynchronous, R72) |
| verify a browser return | `gateway.verify_return` |
| claim a delivery on the single URL (R55) | `gateway.claims_webhook` |
| declare itself | `gateway.capabilities` |

An operation a provider has no API for returns `unsupported`. What each driver declares (config
keys, operations, methods, whether its signature covers the outcome, signed timestamps, currencies
and minimums, the webhook tolerance and acknowledgement) is pinned per driver by
`egypay.driver.capabilities.<driver>`; a port's driver with the same name declares the same.

## Mode and URLs (R4)

`sandbox` or `live` selects the provider's base URLs. Every host and path can be overridden by an
option. The recorded driver suites pin the sandbox URLs.

## Statuses (R5)

Ten statuses: `pending`, `requires_action`, `authorized`, `paid`, `partially_refunded`,
`refunded`, `voided`, `failed`, `expired`, `cancelled`. Allowed transitions
(`egypay.status.transition.*`, all 100 pairs):

| From | To |
|---|---|
| pending | every other status |
| requires_action | authorized, paid, partially_refunded, refunded, voided, failed, expired, cancelled |
| authorized | paid, partially_refunded, refunded, voided, failed, expired, cancelled |
| paid | partially_refunded, refunded, voided |
| partially_refunded | refunded, voided |
| failed, expired, cancelled | authorized, paid (late money is recorded and flagged for review, R50) |
| refunded, voided | nothing |

`egypay.status.flags.*` pins which statuses count as paid, open and unsuccessful. Each driver
maps its provider's statuses with the tables in `egypay.status_map.<driver>.*`.

## Methods (R6) and checkout actions (R7)

Methods are tagged objects ([`payment-method`](../schemas/payment-method.schema.json)):
`{"type": "wallet", "provider": "vodafone_cash"}`. A checkout returns exactly one action the
frontend takes ([`checkout`](../schemas/checkout.schema.json)): `redirect`, `iframe`,
`hosted_session`, `lightbox`, `reference_code` or `await_approval`.

## Redaction (R9, R41)

Raw provider payloads are kept on results and stored, redacted first: values under sensitive keys
(compared lower case without `_` and `-`) and any string containing one of the driver's own
secrets (`egypay.secret.*`). Secrets never appear in logs, errors or serialized configs.

## The fake driver (R18)

`fake` is a built-in driver for application tests: deterministic checkouts, scripted statuses and
webhooks signed with its secret (HMAC-SHA256 hex of the body in `x-egypay-fake-signature`). Scenarios
use it wherever the provider doesn't matter.
