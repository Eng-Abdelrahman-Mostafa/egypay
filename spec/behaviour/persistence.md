# Persistence

Requirements: R31–R35, R51, R56, R61.

## One schema for every language (R31, R61)

[`schema.yaml`](../schema.yaml) lists every table, column, type, default and index name. Every
implementation's migrations create exactly that, on SQLite, PostgreSQL and MySQL, so that an
application in one language and a worker in another can share one database. The golden snapshots
(`egypay.db.schema.sqlite|postgres|mysql`) are what the migrations produce on each engine, read
back from the engine's catalogue; a port's migrations pass when its snapshot is equal. See
[Schema snapshots](#schema-snapshots) for how a snapshot is read.

Rules every implementation follows when writing rows:

- `tenant_id` is `''` for central rows and the tenant id otherwise, on every table.
- Amounts are minor units in `bigint` columns, with the currency beside them.
- Timestamps are UTC, written by the application (`timestamp`, no time zone).
- JSON documents (`action`, `customer`, `metadata`, `raw_*`, `payload`, …) are stored as JSON text;
  raw provider payloads are redacted before storage.
- Status values are the lower-case status names of [interface.md](interface.md).
- References: payments `pay_` and refunds `ref_` followed by 24 random characters of the
  lower-case base32 alphabet (`a`–`z`, `2`–`7`); intents `pi_` with the same 24 characters; they are
  unguessable.
- The spatie `settings` table is shared with Laravel as is (`group`, `name`, `locked`, `payload`).

Migration sets: central (every table), tenant (the same set, for a database per tenant), and the
settings table. Scenarios `S-DB-*` run the payment flow on PostgreSQL and MySQL; `S-UPG-*` (platform)
cover upgrading a database created by an earlier release.

## Idempotent create (R32)

The same idempotency key returns the stored checkout without calling the provider again; the same
key with a different amount, currency or request is `idempotency_conflict`. After a failed
attempt, the key may be retried. Refunds take an idempotency key too (the refund reference).

## Refunds (R33)

A refund reserves its amount under the row lock before the provider call (pending refunds count
against what is refundable), never exceeds the paid amount (`refund_exceeds_paid`), and moves the
payment to `partially_refunded` or `refunded`. A refusal releases the reservation; an ambiguous
failure keeps it until an inquiry resolves it. A refund the provider reports again (webhook or
inquiry) is counted once.

Scenarios for idempotency, refunds, voids, captures and reconciliation: `S-PAY-*`.

## Reconciliation (R34, R56)

Reconcile inquires open payments older than a threshold, least recently checked first, in every
scope it is asked for, and applies the result through the same settlement path as webhooks.

## Status endpoint (R35)

Opt-in. Returns status, amount, currency and the action for a reference; nothing secret.

## Outbox (R51)

Each status change writes its outbox rows in the settlement transaction, unique on (`tenant_id`,
`dedupe_key`). Delivery claims a row (`pending → delivering`), dispatches and marks it
`delivered`; a failure leaves it `pending` with the error for a retry. Recorded exactly once,
delivered at least once.

## No provider calls inside a transaction (R52)

A provider call made inside an egypay database transaction is refused with `framework`: payment
operations (`S-PAY-011`) and payouts alike (`S-CARD-004`).

## Lock order (R26, R50)

Implementations in different languages can settle the same payments in one database at the same
time, so every transaction that locks more than one row takes them in one global order:

1. the attempt's `payment_transactions` row;
2. then its intent's `payment_intents` row.

Settlement takes the payment's row first and, when a paid attempt pays its intent, the intent's
row second. A completion call's claim (PayPal's capture, refused while another attempt of the same
intent holds a claim or has paid it) does the same: it locks the attempt's row before it reads the
intent's, so a claim and a settlement of the same attempt wait for each other instead of
deadlocking. A transaction that only needs the intent (cancelling it) locks only the intent.

A transaction the database cancels anyway (a deadlock, a serialization failure, a lock wait
timeout, a busy SQLite database) runs again from the start, a bounded number of times. Nested in
the caller's transaction it runs once: the cancellation rolled back the caller's work too, so only
the outermost transaction can run again.

Outbox rows written inside the caller's transaction are delivered after it commits, and never
when it rolls back (the rollback removes them).

## Schema snapshots

The `db.schema` operation migrates a fresh, empty database (the spatie `settings` table, then the
central set) and reads every table but the migration runner's own `migrations` table back,
sorted by name, as `{"columns": [...], "indexes": [...]}`:

- **SQLite**: columns from `pragma_table_info` in `cid` order: `name`, `type` (as declared, lower
  case), `nullable` (`notnull = 0` and not part of the primary key), `default` (`dflt_value`) and
  `primary`. Indexes from `pragma_index_list` by name, with columns from `pragma_index_info` in
  `seqno` order; an index SQLite made itself is named after its origin (`(pk)`, `(u)`).
- **PostgreSQL**: columns from `information_schema.columns` (schema `public`) in ordinal order:
  `type` is `data_type`, plus `(n)` for `character_maximum_length` or `(p,s)` for `numeric`;
  `nullable` is `is_nullable = 'YES'`; `default` is `column_default` as text. Indexes from
  `pg_index` by name, columns in key order; the primary key is named `(primary)`.
- **MySQL**: columns from `information_schema.COLUMNS` in ordinal order: `type` is `COLUMN_TYPE`,
  `default` is `COLUMN_DEFAULT`, `extra` is `EXTRA`. Indexes from `information_schema.STATISTICS`
  grouped by name, columns in `SEQ_IN_INDEX` order, `unique` is `NON_UNIQUE = 0`; `PRIMARY` is
  named `(primary)`.

The golden snapshots were read on PostgreSQL 17 or later and MySQL 8.4 or later; the fields above
are the same across those versions. The Rust reader is `rust/tests/conformance/schema.rs`.
