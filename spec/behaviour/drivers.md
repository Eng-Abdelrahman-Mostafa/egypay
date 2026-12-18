# Drivers

Requirements: R10–R19, R22, R65–R71. Provider facts, documentation links and what is and isn't
confirmed per provider: [`docs/PROVIDERS.md`](../../docs/PROVIDERS.md).

| Driver | Requirement | Profile | Suites |
|---|---|---|---|
| `paymob` (Intention API) | R10 | core | `driver.paymob`, `webhook.paymob`, `signature.paymob`, `status_map.paymob`, `return.paymob` |
| `paymob_legacy` (Accept API) | R10 | core | `driver.paymob_legacy`, `webhook.paymob_legacy` |
| `fawry` | R11 | core | `driver.fawry`, `webhook.fawry`, `signature.fawry`, `status_map.fawry` |
| `kashier` | R12, R68 | core | `driver.kashier`, `webhook.kashier`, `signature.kashier`, `status_map.kashier` |
| `geidea` | R13 | extended | `driver.geidea`, `webhook.geidea`, `signature.geidea`, `status_map.geidea` |
| `paysky` | R14 | extended | `driver.paysky`, `webhook.paysky`, `signature.paysky` |
| `opay` | R15 | extended | `driver.opay`, `webhook.opay`, `signature.opay`, `status_map.opay` |
| `fawaterak` | R16 | extended | `driver.fawaterak`, `webhook.fawaterak`, `signature.fawaterak` |
| `paytabs` | R17 | extended | `driver.paytabs`, `webhook.paytabs`, `signature.paytabs`, `status_map.paytabs` |
| `xpay` | R17a | extended | `driver.xpay`, `webhook.xpay`, `signature.xpay`, `status_map.xpay` |
| `myfatoorah` | R17b, R66 | extended | `driver.myfatoorah`, `webhook.myfatoorah`, `signature.myfatoorah`, `status_map.myfatoorah` |
| `stripe` | R69 | extended | `driver.stripe`, `webhook.stripe`, `signature.stripe` |
| `paypal` | R70–R72 | extended | `driver.paypal`, `webhook.paypal`, `signature.paypal`, `signature.paypal_crc32` |
| `fake` | R18 | core | `driver.capabilities.fake` |

All suites are under `egypay.`. `signature.primitives` pins the shared digests and encodings
(HMAC-SHA256/512, SHA3-512, SHA-256, RFC 3986 and PHP `urlencode` encoding, constant-time
equality) the driver signatures are built from.

## What a driver must reproduce

1. **Requests** (`driver.<name>`): the exact HTTP calls for each operation: method, URL, the
   headers the driver sets, and the body. These are the provider's contract; a port that sends
   something else is talking to a different API.
2. **Normalisation**: the result each operation returns from the provider's documented answers:
   status, provider ids, amounts in minor units, the checkout action.
3. **Signatures** (`signature.<name>`): the string to sign and the digest for every signed
   message, outgoing (order hashes, request signatures) and incoming (webhooks, returns).
4. **Webhooks** (`webhook.<name>`): the parsed event for the documented payload, and fail-closed
   verdicts for tampered, unsigned, wrongly keyed and stale deliveries.
5. **Status maps** (`status_map.<name>`): every provider status the driver knows.

## A valid signature is not proof of payment (R22)

`capabilities.signature_covers_outcome` is false for drivers whose signature doesn't cover status
and amount (Geidea, PaySky, Fawaterak, MyFatoorah). For those, the webhook only
locates the payment and an inquiry decides (R48).

## New drivers (R65)

A driver is added only where the provider's public documentation and official signature code can
be verified; its vectors land in the spec before any implementation ships it.
