<p align="center">
  <img src="https://raw.githubusercontent.com/Eng-Abdelrahman-Mostafa/egypay/main/assets/cover.png" alt="egypay cover" width="640">
</p>

# egypay for Laravel

[![License: MIT](https://img.shields.io/badge/license-MIT-blue.svg)](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/LICENSE)

The PHP implementation of [egypay](https://github.com/Eng-Abdelrahman-Mostafa/egypay): Egyptian and
international payment gateways for Laravel 12 and 13 (PHP 8.3+), built on Laravel's HTTP client with no
provider SDKs.

It implements the same [specification](https://github.com/Eng-Abdelrahman-Mostafa/egypay/tree/main/spec)
as the Rust and Go packages and creates the same [database tables](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/spec/schema.yaml),
so a Laravel app and a Rust or Go service can share one database. Progress per feature:
[PARITY.md](https://github.com/Eng-Abdelrahman-Mostafa/egypay/blob/main/spec/parity/PARITY.md).

```sh
composer require eng-abdelrahman-mostafa/egypay
php artisan vendor:publish --tag=egypay-config   # optional
php artisan migrate
```

## Gateways

Paymob (`paymob`, and `paymob_legacy` for the Accept API), Fawry, Kashier, Geidea, PaySky, OPay,
Fawaterak, PayTabs, XPay, MyFatoorah, Stripe and PayPal, plus `fake` for tests. Each is configured
from the environment, `EGYPAY_<GATEWAY>_<KEY>`:

```env
EGYPAY_DEFAULT=paymob
EGYPAY_MODE=sandbox
EGYPAY_PAYMOB_SECRET_KEY=...
EGYPAY_PAYMOB_PUBLIC_KEY=...
EGYPAY_PAYMOB_HMAC_SECRET=...
EGYPAY_PAYMOB_INTEGRATION_IDS=card=123,wallet=456
```

`php artisan egypay:drivers` lists every gateway, what it needs and what is missing.

## Taking a payment

```php
use Egypay\Checkout\CheckoutRequest;
use Egypay\Checkout\Customer;
use Egypay\Facades\Egypay;
use Egypay\Money\Money;

$started = Egypay::payments()->checkout('paymob', CheckoutRequest::make(Money::of(15050, 'EGP'))
    ->customer(new Customer(firstName: 'Mona', lastName: 'Adel', email: 'mona@example.com', phone: '+201000000000'))
    ->idempotencyKey("order-{$order->id}"));

$started->payment->reference;   // pay_..., stored as `pending` with its history
return response()->json($started->toFrontend());   // the redirect / iframe / reference code
```

The payment settles from the gateway's webhook (or an inquiry): register
`route('egypay.callback')` (or `route('egypay.webhook', 'paymob')`) as the callback URL. Listen for
`Egypay\Events\PaymentSucceeded`, `PaymentFailed`, `PaymentRefunded`, `PaymentNeedsReview`, … or
for the outbox (`egypay:outbox`) when a listener must never miss one.

```php
use Egypay\Gateway\RefundRequest;

$payments = Egypay::payments();
$payments->refund($reference, new RefundRequest(Money::of(5000, 'EGP'), 'damaged'));
$payments->sync($reference);          // inquire the gateway now
$payments->void($reference);
$payments->capture($reference);
```

`php artisan egypay:reconcile` (schedule it) inquires payments left open; `egypay:webhooks:retry`
retries queued webhooks that failed.

## Security

- Webhook signatures are verified on the raw body **before** any lookup, with constant-time
  comparisons and replay windows; the payment is found only from signed data.
- Amounts and currencies must match exactly (or, with `AMOUNT_POLICY=at_least`, cover the payment);
  a mismatch is recorded and never settles.
- Each event is applied once (unique event keys), under row locks, and a payment never moves
  backwards.
- Provider calls never run inside egypay's own database transactions, and a call whose outcome is
  unknown is never retried on another gateway.
- Forged, unsigned and stale webhooks are refused and never stored or queued.

## Multi-tenancy

With [stancl/tenancy](https://tenancyforlaravel.com) installed, each tenant has its own gateway
accounts (environment, config, or the spatie `settings` table) and sees only its own payments; a
tenant without an account never falls back to the central one. `EGYPAY_STORAGE` chooses the
central tables (default) or tables that follow the tenant connection (a database per tenant). A
central application can also collect on behalf of a tenant: the payment is mirrored and announced
in the tenant's scope. The settings table migration is opt-in:
`php artisan vendor:publish --tag=egypay-settings-migration` (skip it if you use spatie's own).

## Routing, intents and currencies

A payment intent can be routed across several gateways: the configured order, or rules
(`EGYPAY_ROUTING_RULES`, a JSON file, the `payment_routing_rules` table or the settings table) that
pick gateways by country, currency, amount and method. A refused connection or an explicit refusal
fails over to the next gateway; a timeout or a 5xx never does. A circuit breaker skips gateways in
an outage, FX quotes lock the rate on the intent, and fees and surcharges are quoted per gateway.
`php artisan egypay:routing:simulate`, `egypay:routing:validate` and `egypay:routing:export`
explain, check and export the rules; the admin routes (`EGYPAY_ROUTING_ADMIN_ROUTES`) are opt-in.

## Saved cards and payouts

Kashier, Stripe and PayPal payment methods can be saved from a successful payment and charged later for the same
customer (with 3-D Secure completion); payouts are idempotent and never resent when their outcome
is unknown.

## Testing

```php
$fake = Egypay::fake('paymob');           // a scripted gateway in place of the real one
$fake->setStatus($reference, PaymentStatus::Paid);   // the next inquiry reports it paid
```

The package's own tests run every conformance vector and scenario of the specification:

```sh
composer test
EGYPAY_TEST_MYSQL_URL=mysql://root@127.0.0.1:3306/egypay_test \
EGYPAY_TEST_POSTGRES_URL=postgres://postgres@127.0.0.1:5432/egypay_test composer test
```

## Support

egypay is free and MIT-licensed. If it saves you time, you can support its development:

- [One-time contribution](https://mostafawave675.gumroad.com/l/hodmrb): pay what you want.
- [Monthly sponsorship](https://mostafawave675.gumroad.com/l/avbnlr): Supporter $5, Backer $15 or Sponsor $50 a month.

## Contributing

This repository is a read-only split of the `php/` directory of
[Eng-Abdelrahman-Mostafa/egypay](https://github.com/Eng-Abdelrahman-Mostafa/egypay). Please open issues and
pull requests there.

## License

MIT
