# Behaviour

What every egypay implementation does, area by area. Each page names the requirements it covers
(the ids of [`docs/REQUIREMENTS.md`](../../docs/REQUIREMENTS.md), listed with their profile in
[`requirements.yaml`](../requirements.yaml)) and the conformance ids that pin them: vector suites
under [`vectors/egypay/`](../vectors/egypay/) and scenarios under [`scenarios/`](../scenarios/).
Where a page and a vector disagree, the vector wins and the page is a bug.

| Page | Requirements |
|---|---|
| [vectors.md](vectors.md) | How to read and run the vectors: the file format, the encodings, the runner contract. |
| [operations.md](operations.md) | Every vector operation: its input, its expected output, its suites. |
| [errors.md](errors.md) | The closed error vocabulary and how each error drives failover, ambiguity and webhook answers (R42, R44). |
| [interface.md](interface.md) | The gateway interface, statuses, methods, checkout actions, redaction (R1–R9, R41). |
| [money.md](money.md) | Minor units, currencies, fees, multi-currency (R8, R36, R64, R76, R77). |
| [drivers.md](drivers.md) | The built-in drivers and what each must send and accept (R10–R19, R65–R71). Provider details: [`docs/PROVIDERS.md`](../../docs/PROVIDERS.md). |
| [webhooks.md](webhooks.md) | Verification, settlement exactly once, returns, the single URL (R20–R30, R48–R55, R72, R81). |
| [persistence.md](persistence.md) | The shared schema, idempotency, refunds, reconciliation, the outbox (R31–R35, R51, R56, R61). |
| [tenancy.md](tenancy.md) | Scopes, owners, storage, settings and credentials, on-behalf collection (R3, R24, R38, R57–R60). |
| [routing.md](routing.md) | Availability, failover, the circuit breaker, the picker, intents, rules (R43–R47, R73–R79). Rule reference: [`docs/ROUTING.md`](../../docs/ROUTING.md). |
| [cards.md](cards.md) | Saved cards and payouts (R62, R63, R68). |
| [tooling.md](tooling.md) | Commands, routes, testing helpers, HTTP behaviour (R39, R40, R42). |

The language-specific API shape (R2, R37, R80) and documentation policy (R19, R65) are `platform`:
each implementation follows its framework's conventions there.
