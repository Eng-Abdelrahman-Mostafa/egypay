# Errors

Requirements: R21, R42, R44, R45. Vectors: `egypay.error.classify.*`.

Every error an implementation surfaces maps to exactly one code. Vectors compare codes, never
messages.

| Code | Meaning |
|---|---|
| `unknown_driver` | No driver or configured gateway by that name. |
| `not_configured` | A required credential or option is missing (`missing` names it). |
| `invalid_request` | The request can't be sent as is (an unknown method, a missing provider id, too many decimals). Nothing was sent. |
| `unsupported` | The driver has no API for this operation (`operation` names it). |
| `provider` | The provider answered and refused (`status` is its HTTP status, when known). |
| `http` | The provider could not be reached or did not answer: refused, DNS, timeout, reset. |
| `circuit_open` | The gateway's circuit is open in this scope. |
| `unavailable` | The gateway is disabled, or doesn't take this method, currency or amount. |
| `decode` | The provider's answer could not be read. |
| `missing_signature` | A callback without the signature it must carry. |
| `invalid_signature` | A callback whose signature doesn't verify. |
| `stale_callback` | A callback whose signed time is outside the tolerance (either direction). |
| `not_found` | No payment by that reference in this scope. |
| `idempotency_conflict` | An idempotency key reused for a different request. |
| `refund_exceeds_paid` | A refund above what is still refundable. |
| `invalid_state` | The operation isn't allowed in the payment's status. |
| `config` | egypay's own configuration is wrong (an undecryptable settings value, an unknown mode, unreadable rules). |
| `fx:<code>` | A conversion failed (`fx:no_rate`, `fx:amount_too_small`, …; see the FX suites). |
| `not_allowed` | The routing decision doesn't allow this gateway. |
| `no_gateway` | No gateway can take the payment under the routing rules. |
| `framework` | The host framework failed (including a provider call made inside a database transaction, R52). |
| `database` | The database failed. |

## Classification

For each error, `error.classify` pins four predicates and the HTTP status a webhook delivery is
answered with:

- **allows_failover** (R44): the attempt certainly did not reach the provider or was certainly
  refused, so the next gateway may be tried: `unknown_driver`, `not_configured`, `unsupported`,
  `invalid_request`, `circuit_open`, `unavailable`, `fx`, `http` when the connection was never
  established, and `provider` with a 4xx status other than 408, 409, 425 and 429.
- **is_ambiguous**: the provider may have acted, so the attempt stays open and is inquired, never
  retried elsewhere: `decode`, `http` after connecting or on a timeout, and `provider` with a 5xx
  or 408/409/425/429.
- **is_outage** (R45, counts toward the circuit): `http`, and `provider` with a 5xx.
- **is_signature_failure**: `missing_signature`, `invalid_signature`, `stale_callback`.
- **webhook_status**: 404 for `unknown_driver` and `not_found`; 401 for signature failures and
  `not_configured`; 400 for `invalid_request`, `decode`, `unsupported`, `unavailable`; 503 for
  `circuit_open` and `http` (the provider retries); 422 for `fx` and `no_gateway`; 403 for
  `not_allowed`; 409 for `idempotency_conflict` and `invalid_state`; 500 otherwise.
