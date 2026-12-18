# Conformance vectors

## Files

Every file under `spec/vectors/egypay/` is one suite (schema:
[`schemas/vector-file.schema.json`](../schemas/vector-file.schema.json)):

```json
{
  "format": "1",
  "suite": "egypay.driver.paymob",
  "operation": "gateway.checkout",
  "profile": "core",
  "notes": "what the suite pins and how to read it",
  "provenance": {"proof": "recorded", "source": "where the expected values come from"},
  "cases": [
    {"id": "egypay.driver.paymob.checkout.default", "operation": "gateway.checkout",
     "profile": "core", "input": {}, "expected": {}}
  ]
}
```

- `id` is globally unique and starts with the suite name. Ids are never reused for a different
  meaning; a retired case is deleted, and a changed expectation is a spec change (see
  `CONTRIBUTING.md`).
- `operation` names what to run ([operations.md](operations.md)). A case's own `operation`
  overrides the suite's (driver suites mix operations).
- `profile` (suite or case): `core`, `extended` or `platform`.
- `provenance.proof` says how much the expected values prove:
  - `official-code-vector`: produced by the provider's own code or SDK, or by PHP itself
    (Laravel `Crypt`);
  - `known-answer`: a documented sample, or cross-checked by an independent implementation (Python
    `hashlib`/`hmac`, `zlib`);
  - `documented`: written by hand from the provider's documentation;
  - `reference-implementation`: written by hand from this specification;
  - `recorded`: what the Rust implementation does with the providers' documented payloads, checked
    by hand-written assertions in its tests (most driver suites);
  - `self-consistent`: only internal consistency is proven (a signature made and checked by the
    same code).

## Encodings

- **Integers** that can exceed 2^53 (amounts, minor units, timestamps, tolerances, HTTP statuses
  in expected values) are decimal strings: `"10000"`. Small configuration integers inside rule
  documents follow their own schema.
- **Money** is `{"minor": "10050", "currency": "EGP"}`.
- **Bytes** are `{"utf8": "…"}` or `{"base64": "…"}`. Webhook bodies are exact bytes: signatures
  are computed over them, so never re-serialize a body.
- **Errors** are `{"error": "<code>"}` with the closed codes of [errors.md](errors.md), plus
  `missing` (not_configured), `operation` (unsupported) or `status` (provider) when they apply.
  Messages are never compared.
- **Results** are `{"result": …}`. The redacted provider payloads (`raw`, `raw_request`,
  `raw_response`) are left out of results; redaction has its own suite.
- **Clock**: a case that depends on the time has `input.now` (RFC 3339). Run it with the
  implementation's clock frozen at that instant.

## The runner contract

Each implementation has one runner that:

1. walks every `*.json` under `spec/vectors/` (skipping `._*` files);
2. for each case, dispatches on its operation; an unknown operation is a **failure**, never a skip;
3. compares what it produced with `expected` as JSON values (object key order is irrelevant; arrays
   are ordered; strings, numbers, booleans and null compare exactly); a case that throws is a
   failure;
4. writes a report:

```json
{"impl": "php", "impl_version": "0.1.0", "spec": "1.0.0",
 "operations": ["gateway.checkout", "..."],
 "passed": ["egypay.driver.paymob.checkout.default", "..."],
 "failed": [{"id": "…", "message": "…"}]}
```

`operations` lists every operation the dispatcher registers; the parity tool fails when a vector
uses one it lacks. Scenario tests add `{"scenarios_passed": ["S-PAY-001"]}` fragments (a report
may be a directory of fragments, merged).

Locations: Rust `rust/target/conformance/` (`cargo test --all-features`), PHP
`php/build/conformance.json`, Go `go/conformance-report.json`.

## Driver suites

`driver/<name>.json` cases run a gateway operation against canned provider answers:

- `input.config` is the driver config (test credentials, never real ones);
- `input.responses` is the provider's answers by URL pattern, first match wins, `*` matches any
  run of characters; `fixture` names a file under `spec/fixtures/`, `json` is inline; `status`
  defaults to 200. A request that matches no pattern must fail the case (no stray requests);
- `expected.requests` lists the HTTP calls in order: method, full URL, headers (lower-case;
  `user-agent`, `content-length`, `accept-encoding` and `host` are left out), and the body (JSON
  compared as JSON, form bodies as ordered `[name, value]` pairs, anything else as bytes).
  PayPal's OAuth token call is left out because an implementation may cache the token.
- `expected.result` or `expected.error` is what the operation returned.

## Webhook suites

`webhook/<name>.json` cases run `gateway.parse_webhook` (or `gateway.verify_webhook` for the
asynchronous PayPal path) on an exact request. Each driver has `paid` (signed as the provider
signs it), `tampered` (the same bytes with one signed field changed), `unsigned`, `wrong_secret`
and, where the provider signs a timestamp, `stale`. All but `paid` must fail closed.
