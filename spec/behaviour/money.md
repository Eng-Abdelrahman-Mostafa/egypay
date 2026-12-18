# Money, fees and currencies

Requirements: R8, R36, R64, R76, R77.

## Minor units (R8)

Amounts are 64-bit integers of minor units with an ISO 4217 currency. The exponent is the ISO one
(EGP, USD 2; KWD, BHD, OMR, JOD 3; JPY, KRW 0), pinned by `egypay.money.currency.*`.
Providers that take decimals get the amount rendered with exactly the exponent's digits
(`egypay.money.to_decimal.*`). Decimal input is parsed without rounding: more fraction digits than
the exponent is `invalid_request` (`egypay.money.from_decimal.*`). Amounts are never floats.

## Fees (R36, R64)

A fee rule is `bps` (basis points), `fixed_minor`, optional `min_minor`/`max_minor`, and optional
`provider`, `currency` and `method` filters. One rule's fee is
`round_half_up(gross × bps / 10000) + fixed`, then the minimum and maximum, then clamped to
`0..gross` (`egypay.fees.fee.*`). A schedule picks the most specific matching gateway rule and
commission rule (each filter adds one to the specificity; ties keep the first), computes the net,
and lists the names of the rules used; a balance-paid transaction has no fees. Surcharges are
quoted to the payer separately (`egypay.fees.quote.*`). Totals are grouped per currency and never
summed across currencies.

## Multi-currency (R76, R77)

The intent holds the base amount; each attempt a presentment amount converted with one exact
rounding to the gateway's step (`egypay.fx.convert.*`), through a quote locked per intent and
currency for a TTL. A conversion that rounds to zero is `fx:amount_too_small`. Refunds of a
converted payment take the proportional share in the presentment currency
(`egypay.fx.refund_share.*`). Limits name their currency; documented provider minimums apply
(capabilities). Scenarios `S-INTL-*`. The full reference is [`docs/ROUTING.md`](../../docs/ROUTING.md).
