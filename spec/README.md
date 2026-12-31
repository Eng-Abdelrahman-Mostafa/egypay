# egypay specification

The language-neutral contract every egypay implementation (Rust, PHP, Go, Node.js, Java, .NET, Python) follows. An
implementation is correct when it passes every conformance id here, or names the ids it doesn't
pass yet in `parity/<language>.yaml` with a reason.

Version: see [`SPEC_VERSION`](SPEC_VERSION). The spec is tagged `spec/vX.Y.Z`; each implementation
declares the spec version it implements (Rust: `[package.metadata.spec]` in `rust/Cargo.toml`;
PHP: `extra.egypay.spec` in `php/composer.json`; Go: `SpecVersion` in `go/egypay.go`; Node.js: `SPEC_VERSION`; Java: `Egypay.SPEC_VERSION`;
.NET: `EgypayInfo.SpecVersion`; Python: `egypay.SPEC_VERSION`).

| Path | What it is |
|---|---|
| [`requirements.yaml`](requirements.yaml) | Every requirement (R1–R81, R17a, R17b) with its area, profile and the vectors that pin it. The prose is [`docs/REQUIREMENTS.md`](../docs/REQUIREMENTS.md). |
| [`behaviour/`](behaviour/) | The behaviour, area by area, keyed to the requirement ids. Start with [`behaviour/README.md`](behaviour/README.md). |
| [`schema.yaml`](schema.yaml) | The database tables, columns and indexes, engine-neutral and identical in every language, so apps in different languages can share one database. Generated from the golden snapshots. |
| [`vectors/egypay/`](vectors/egypay/) | Conformance vectors: JSON input → expected output cases, one suite per file, dispatched by `operation` ([`behaviour/operations.md`](behaviour/operations.md)). |
| [`vectors/egypay/schema/`](vectors/egypay/schema/) | The golden schema snapshots per engine (SQLite, PostgreSQL, MySQL). |
| [`scenarios/`](scenarios/) | Database-level scenarios (concurrency, exactly-once settlement, the outbox, tenancy…) every implementation proves with its own tests. |
| [`schemas/`](schemas/) | JSON Schemas for the vector files and every data shape in them. |
| [`fixtures/`](fixtures/) | Provider responses and webhooks from the providers' documentation, the PayPal test certificate, and Laravel `Crypt` payloads made by PHP. |
| [`data/`](data/) | Reference data (country → currency). |
| [`parity/`](parity/) | Exemptions per implementation and the generated [`PARITY.md`](parity/PARITY.md). |
| [`tools/`](tools/) | `parity/parity.py` (the CI gate), `schema.py`, `catalogue.py` (writes `behaviour/operations.md`), `sync.py` (copies fixtures and data into each package), `generate_vectors.py` (the hand-written routing and FX suites). |

## Profiles

- **core**: a port is usable once every core id passes: one gateway at a time, webhooks that fail
  closed and settle exactly once, refunds, idempotency, the shared schema, tenant scoping, and the
  Paymob, Fawry and Kashier drivers.
- **extended**: the rest of a full port: the other drivers, routing and rules, FX, fees, saved
  cards, payouts, settings-table credentials, collecting on a tenant's behalf.
- **platform**: specific to one implementation's framework; not checked across languages.

## Running the gate

```sh
pip install -r .github/requirements/parity.txt   # PyYAML and jsonschema, pinned
python3 spec/tools/parity/parity.py validate
python3 spec/tools/parity/parity.py check --report rust=rust/target/conformance
python3 spec/tools/parity/parity.py render --report rust=rust/target/conformance   # PARITY.md
```

See [`CONTRIBUTING.md`](../CONTRIBUTING.md) for how a change lands: spec first, then each language.
