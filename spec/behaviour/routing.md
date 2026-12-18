# Routing

Requirements: R43–R47, R73–R79. The rule language, sources, evaluation and FX are specified in
[`docs/ROUTING.md`](../../docs/ROUTING.md) and pinned by `egypay.routing.*` and `egypay.fx.*`,
with the rule documents' schemas in [`schemas/`](../schemas/).

## Availability (R43)

A gateway is a candidate for a new checkout only when it is enabled, configured in the payer's
scope, its circuit is closed, and it takes the method, currency and amount (its `methods`,
`currencies`, `min_minor`, `max_minor`, and documented provider minimums).

## Failover (R44)

A route is a primary and ordered fallbacks. The next candidate runs only when the error
`allows_failover` ([errors.md](errors.md)); any ambiguous error leaves that attempt open (to be
reconciled) and stops: the customer is never charged twice. A retry after an unknown outcome never
starts a second attempt; a repeated routed checkout returns the open attempt.

## Circuit breaker (R45)

Per owner and gateway: `threshold` consecutive outages open the circuit for the cooldown; a success
or a refusal resets the count; after the cooldown one request is let through and one more outage
reopens it; threshold 0 disables it (`egypay.circuit.sequence.*`).

## Picker and intents (R46, R47, R67)

The picker lists every available gateway × method for an amount with its label, logo key, fee or
surcharge, limits and whether it is embeddable; drivers that list the provider's methods
(`gateway.provider_methods`) replace their static list with the provider's, with its charge.
A two-step checkout creates an intent, lists its options, then executes one; each execution is an
attempt pinned to its gateway, settled only by that gateway; a second paid attempt is flagged for
review. Scenarios: `S-ROUTE-*`.

## Rules (R73–R79)

`route` and `constrain` rules over documented attributes; first matching route, every matching
constraint; layering of locked central, tenant and unlocked central rules with a canonical hash;
the decision stored on the intent and refused selections; country signals with a precedence;
validation and simulation. Without any rule, routing is exactly the rule-less behaviour above
(`S-RULE-*` pins it).
