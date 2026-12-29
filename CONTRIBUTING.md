# Contributing

egypay is one specification ([`spec/`](spec/)) and one implementation per language
([`rust/`](rust/), [`php/`](php/), [`go/`](go/), [`node/`](node/), [`java/`](java/), [`dotnet/`](dotnet/), [`python/`](python/)), in this repository. Issues and pull requests for every
language go here; the PHP mirror [`egypay-php`](https://github.com/Eng-Abdelrahman-Mostafa/egypay-php) is
read-only.

## Spec first

A behaviour change lands in this order:

1. **The spec.** Change the requirement ([`docs/REQUIREMENTS.md`](docs/REQUIREMENTS.md),
   [`spec/requirements.yaml`](spec/requirements.yaml)), the behaviour page
   ([`spec/behaviour/`](spec/behaviour/)), and the conformance ids that pin it: vectors under
   [`spec/vectors/`](spec/vectors/) for anything a pure function or a driver call decides, scenarios under
   [`spec/scenarios/`](spec/scenarios/) for anything that needs a database. Bump
   [`spec/SPEC_VERSION`](spec/SPEC_VERSION).
2. **Each language.** Every implementation either passes the new ids or exempts them in
   `spec/parity/<language>.yaml` with a reason and a status (`todo`, or `n/a` for `extended` and
   `platform` ids only). The parity gate fails a pull request that leaves an id unaccounted for, or that
   keeps an exemption for an id that now passes.

A change that only one language needs (an idiom, a framework integration, a bug that the vectors already
catch) needs no spec change.

### Vectors

- A vector's expected values come from the provider's documentation or official code wherever possible;
  `provenance.proof` says which (see [`spec/behaviour/vectors.md`](spec/behaviour/vectors.md)).
- Never put a real credential in a vector or fixture. Test keys are made up.
- Most Rust-derived vectors are written by the extractor:
  `cd rust && cargo test --all-features --test conformance -- --ignored extract`. Review the diff: a
  changed expected value is a behaviour change.
- An id is never reused for a different meaning.

### Tools

```sh
pip install pyyaml jsonschema
python3 spec/tools/sync.py                  # copy LICENSE, fixtures and data into each package
python3 spec/tools/schema.py                # regenerate spec/schema.yaml from the golden snapshots
python3 spec/tools/catalogue.py             # regenerate spec/behaviour/operations.md
python3 spec/tools/parity/parity.py validate
python3 spec/tools/parity/parity.py check  --report rust=rust/target/conformance
python3 spec/tools/parity/parity.py render --report rust=rust/target/conformance   # PARITY.md
python3 spec/tools/parity/parity.py freeze rust --report rust=rust/target/conformance   # the snapshot
```

Each language's CI builds only its own conformance report, so the last report of every
implementation is committed as a snapshot in [`spec/parity/reports/`](spec/parity/reports/). The gate
checks the other implementations against their snapshots, and fails when a fresh report passes a
different set of ids than the committed snapshot: when your change passes more ids (or fewer), run
`freeze` and commit the snapshot with `PARITY.md`.

## Versions and tags

Each language is versioned on its own, with Semantic Versioning, and declares the spec version it
implements:

| | Version lives in | Declares the spec in | Release tag |
|---|---|---|---|
| Spec | `spec/SPEC_VERSION` | — | `spec/vX.Y.Z` |
| Rust | `rust/Cargo.toml` | `[package.metadata.spec] implements` | `vX.Y.Z` (plain tags, kept from before the monorepo) |
| PHP | the tag | `composer.json` `extra.egypay.spec`, `Egypay::SPEC_VERSION` | `php/vX.Y.Z` (published to the mirror as `vX.Y.Z`) |
| Go | the tag | `egypay.SpecVersion` | `go/vX.Y.Z` (the Go toolchain's convention for a module in a subdirectory) |
| Node.js | `node/packages/*/package.json` (the three packages share one version) | `package.json` `egypay.spec`, `SPEC_VERSION` | `node/vX.Y.Z` (published to npm, see [node/RELEASING.md](node/RELEASING.md)) |
| Java | `java/pom.xml` (every module shares one version) | `egypay.spec` POM property, `Egypay.SPEC_VERSION` | `java/vX.Y.Z` (published to Maven Central, see [java/RELEASING.md](java/RELEASING.md)) |
| .NET | `dotnet/Directory.Build.props` `Version` (both packages share one version) | `EgypayInfo.SpecVersion` | `dotnet/vX.Y.Z` (published to NuGet, see [dotnet/RELEASING.md](dotnet/RELEASING.md)) |
| Python | `python/packages/*/pyproject.toml` (the three packages share one version) | `egypay.SPEC_VERSION` | `python/vX.Y.Z` (published to PyPI, see [python/RELEASING.md](python/RELEASING.md)) |

The spec's major version changes when an implementation that passed it could fail the new one (a
changed expectation, a new core id); a minor version adds extended ids or vectors for behaviour that was
already specified; a patch fixes a vector's notes or provenance.

## Pull requests

- CI runs only the workflows a change touches: `rust/**` → Rust, `php/**` → PHP, `go/**` → Go, `node/**` → Node, `java/**` → Java, `dotnet/**` → .NET, `python/**` → Python; `spec/**`
  runs every language, because a spec change is checked against all of them.
- Run the language's formatter and linter (Rust: `cargo fmt`, `cargo clippy --all-targets --all-features`; Node: `npm run lint` and `npm run typecheck` in `node/`; Java: `./mvnw spotless:apply` in `java/`; .NET: `dotnet format` in `dotnet/`; Python: `uv run ruff format`, `uv run ruff check` and `uv run mypy packages/egypay/src` in `python/`).
- Keep `CHANGELOG.md` of the language you change up to date.

## Security

Report vulnerabilities privately through GitHub's security advisories for this repository, not in an
issue.
