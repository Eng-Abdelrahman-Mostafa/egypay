# Changelog

All notable changes to the .NET packages `Egypay` and `Egypay.AspNetCore`. Releases are tagged
`dotnet/vX.Y.Z`; the packages follow Semantic Versioning.

## Unreleased

### Security

- Paymob (`paymob`, `paymob_legacy`): security fix. Webhook status flags (`success`, `pending`,
  `is_auth`, `is_capture`, `is_voided`, `is_refunded`) are read with the same rule the HMAC signs them
  with: only JSON `true` is true. A string such as `"true"` used to read as true while signing as false,
  so a body could claim a different outcome than the one the signature covered. Pinned by
  `egypay.webhooks.paymob_flags.*`.

## 0.1.0

The first release. Every id of the egypay specification 1.0.1 passes: 456 core, 554 extended, with no
exemptions, on SQLite, MySQL 8.4 and PostgreSQL 17 (`EgypayInfo.SpecVersion` is `1.0.1`).

- `Egypay`: the framework-free core for .NET 10. It has the twelve drivers and the fake, webhooks
  verified on the raw body and settled exactly once, refunds, voids and captures, idempotency and
  failover, the customer picker, routing rules and FX, fees, saved cards and payouts, and settings
  providers (the spatie/laravel-settings table, Laravel `Crypt`, locked central > tenant > central
  layering). It also covers tenant, central and both scopes, collecting on a tenant's behalf, the
  outbox, and the console commands. Data access is ADO.NET over Microsoft.Data.Sqlite,
  MySqlConnector and Npgsql, and the migrations create the spec schema exactly.
- `Egypay.AspNetCore`: `services.AddEgypay(...)` (options from configuration and `EGYPAY_*`
  environment variables), `app.MapEgypay()` minimal-API routes (webhook, callback, return, status;
  raw body), the opt-in routing admin routes behind an authorization policy, events through a
  DI-resolved dispatcher, a hosted outbox service, a health check, a tenant resolver hook, and a CLI
  helper for the console commands.
- SQL Server is not supported yet.
