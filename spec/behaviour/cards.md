# Saved cards and payouts

Requirements: R62, R63, R68.

## Saved cards (R62, R68)

- A checkout can ask to save the card for a known customer (`checkout.save_card` cases of the
  drivers that support it).
- A token is kept only when it comes from the provider's server-to-server answers (never from an
  unsigned webhook field) and belongs to that customer; tokens are stored encrypted with the
  application key in `payment_saved_cards`, with the provider's customer
  (`payment_provider_customers`) and kind.
- Charging a saved card is a new attempt with its own provider id (`gateway.charge_saved`); an
  ambiguous answer stays pending and is resolved by inquiry, never resent; a charge awaiting 3-D
  Secure settles from its webhook.
- Cards are listed and deleted per customer, only on their own gateway.

Scenarios: `S-CARD-*`, the Kashier and Stripe pipelines.

## Payouts (R63)

A payout is sent with a caller-supplied idempotency key to a bank account, mobile wallet or
InstaPay destination, stored in `payment_payouts`, and inquired for its status. A payout whose
outcome is unknown is never sent again. Real payout drivers exist only where the provider documents
the API publicly; the fake payout driver pins the behaviour. Payout provider calls (sending and
inquiring) are refused inside an egypay database transaction like every other provider call (R52,
`S-CARD-004`); a refused send stores nothing.
