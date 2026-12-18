# Commands, routes and testing

Requirements: R39, R40, R42 (shape per framework; behaviour shared).

## Commands (R39)

| Command | Does |
|---|---|
| `egypay:drivers` | Lists drivers, their capabilities and whether each is configured in a scope. |
| `egypay:reconcile` | Inquires stale open payments (R34, R56); `--central`, `--tenant=`, `--all-tenants`. |
| `egypay:webhooks:retry` | Processes failed webhook receipts again (R28). |
| `egypay:outbox` | Delivers pending outbox rows (R51). |
| routing commands | Simulate, validate and export routing rules (R79). |

Names follow the host framework's conventions (artisan in PHP; the same names in Rust and Go).

## Testing helpers (R40)

Each implementation ships the fake driver, a provider HTTP fake that answers with
`spec/fixtures/<provider>/*` (stray requests fail), a helper that signs a webhook for any driver as
the provider would, and the test config per driver. The fixtures are copied into each package by
`spec/tools/sync.py` and checked in CI.

## HTTP (R42)

Every provider call has a timeout. Only read-only inquiries are retried. Provider errors carry the
provider's HTTP status, code and message (redacted), classified as in [errors.md](errors.md).
