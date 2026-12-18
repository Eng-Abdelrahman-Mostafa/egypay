# Scopes, settings and credentials

Requirements: R3, R24, R38, R57–R60.

## Scopes and owners (R57)

Every API takes a scope: `current`, `central` or `tenant:<id>` (`egypay.scope.parse.*`). The owner
of a row is stored in `tenant_id`: `''` for central, the tenant id otherwise. Storage is an
explicit choice:

- **central** (default): every owner's rows live in the central database, distinguished by
  `tenant_id`;
- **scoped**: each owner's rows live on its own connection (a database per tenant), migrated with
  the tenant migration set.

Every query filters on the owner (and on the provider where it applies). Events are dispatched in
the owner's scope, so a tenant's listeners run in that tenant. Scenarios: `S-TEN-*`.

## Credentials (R3, R24, R38)

A driver's config is resolved for an explicit owner, per call: from configuration and environment
(`EGYPAY_<GATEWAY>_<KEY>`, the gateway segment by `egypay.config.env_name.*`), from tenant data,
or from a settings table. A tenant never falls back to the central account unless the application
opts in. Webhooks for a tenant are verified with that tenant's secret only.

## Settings table credentials (R59)

Credentials can come from a spatie/laravel-settings `settings` table, central and per tenant
(`egypay.settings.credentials.*`):

- a map names, per gateway, the settings group and which property fills which credential or
  option;
- a field is `option` or `secret` (plain), `encrypted` (Laravel `Crypt::encrypt`: AES-256-CBC
  envelope over a PHP-serialized value, `egypay.crypt.decrypt.*`, `egypay.php.*`) or
  `maybe_encrypted` (decrypted when it looks like a `Crypt` payload,
  `egypay.settings.looks_encrypted.*`);
- the mode property maps `live|production|prod` to live and `test|sandbox|staging|testing` to
  sandbox; anything else is `config`, never live;
- the enabled property is truthy unless empty, `0`, `false`, `no` or `off`;
- empty and null values are skipped; a value that doesn't decrypt with the application key (or a
  previous key) is `config`, never used as a key.

Scenarios: `S-SET-*` (reading the table on a real database).

## egypay's own settings (R58)

The `egypay` settings group (default gateway, route, mode, currency, per-gateway enabled, methods,
currencies, limits, label, logo, amount policy) is layered: configuration, then central values,
then the tenant's, except keys the central owner locked.

## On behalf of a tenant (R60)

The central account can collect a tenant's payment: the central row carries `beneficiary_id`; a
mirror row (`collector = 'central'`, `mirror_of` = the central reference) appears in the tenant's
scope and follows the central status through a retried outbox entry, never a cross-database
transaction. Mirror rows are never reached by webhooks or inquiries. Scenarios: `S-BEHALF-*`.
