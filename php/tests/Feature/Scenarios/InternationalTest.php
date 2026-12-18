<?php

declare(strict_types=1);

use Egypay\Checkout\CheckoutRequest;
use Egypay\Checkout\Customer;
use Egypay\Drivers\PayPal\PayPalTransmission;
use Egypay\Drivers\Stripe\StripeSignature;
use Egypay\Events\PaymentDisputed;
use Egypay\Events\PaymentSucceeded;
use Egypay\Gateway\IncomingRequest;
use Egypay\Gateway\RefundRequest;
use Egypay\Money\Currency;
use Egypay\Money\Money;
use Egypay\Payments\IntentRouting;
use Egypay\PaymentStatus;
use Egypay\Tests\Support\Parallel;
use Egypay\Tests\Support\ProviderRace;
use Egypay\Tests\Support\Providers;
use Egypay\Tests\Support\Runtime;
use Egypay\Webhooks\Webhooks;
use Illuminate\Support\Facades\DB;

/*
 * Stripe and PayPal: signed webhooks delivered many times at once (each in its own OS process,
 * on MySQL and Postgres), duplicates, disputes, saved cards, and PayPal's capture-once
 * completion.
 */

afterEach(function () {
    ProviderRace::reset();
    Runtime::shutdown();
});

function intlUsd(int $minor): Money
{
    return new Money($minor, Currency::of('USD'));
}

/** Boot `$driver` with its test credentials (and `$env`) on `$engine`, ready to race. @param  array<string, string>  $env */
function intlBoot(string $engine, string $driver, array $env = []): string
{
    Parallel::requireEngine($engine);
    $connection = Runtime::boot($env + Providers::env($driver), $engine);
    ProviderRace::begin();

    return $connection;
}

/** @param  list<array<string, mixed>>  $results */
function intlAnswered(array $results): void
{
    expect(array_column($results, 'status'))->each->toBe(200)
        ->and(count(array_column($results, 'status')))->toBe(count($results), json_encode($results));
}

/** Paid, with one transition to paid and one `status_changed` outbox row. */
function intlPaidOnce(string $reference): void
{
    $payment = Runtime::payments()->findOrFail($reference);
    expect($payment->status)->toBe(PaymentStatus::Paid)
        ->and(DB::table('payment_transaction_events')->where('payment_transaction_id', $payment->id)
            ->where('to_status', 'paid')->where('from_status', '!=', 'paid')->count())->toBe(1)
        ->and(DB::table('payment_outbox')->where('payment_transaction_id', $payment->id)->where('kind', 'status_changed')->count())->toBe(1);
}

/** @return array<string, mixed> */
function intlFixture(string $path): array
{
    return (array) json_decode(Providers::text($path), true, 512, JSON_THROW_ON_ERROR);
}

function intlHandle(string $driver, IncomingRequest $request): int
{
    return (new Webhooks(Runtime::payments()))->handle($driver, $request)->status;
}

/** The PayPal checkout of the recorded deliveries (USD 20.73), started. */
function intlStartPayPal(): void
{
    $started = Runtime::payments()->checkout('paypal', CheckoutRequest::make(intlUsd(2073))
        ->reference(Providers::PAYPAL_TEST_REFERENCE)->returnUrl('https://shop.example/return'));
    expect($started->checkout->link())->toBe('https://www.sandbox.paypal.com/checkoutnow?token=5O190127TN364715T');
}

/** @return list<array{method: string, url: string, headers: array<string, string>, body: string}> */
function intlCaptures(): array
{
    return ProviderRace::sent(fn (string $url) => str_ends_with($url, '/capture'));
}

test('S-INTL-001: Stripe: parallel webhooks settle once, disputes fire once, refunds are counted once', function (string $engine) {
    $connection = intlBoot($engine, 'stripe');
    ProviderRace::fake('stripe');
    $started = Runtime::payments()->checkout('stripe', CheckoutRequest::make(intlUsd(2073))->reference('pay_fixture')->returnUrl('https://shop.example/return'));
    expect($started->checkout->link())->toBe('https://checkout.stripe.com/c/pay/cs_test_fixture');
    $create = ProviderRace::requests()[0];
    expect($create['headers']['stripe-version'] ?? null)->toBe('2026-12-16.endive')
        ->and($create['headers']['idempotency-key'] ?? null)->toBe('egypay:pay_fixture:checkout');

    $config = Providers::testConfig('stripe');
    $paid = intlFixture('stripe/webhook_paid.json');
    $request = Providers::signedWebhook($config, $paid);
    intlAnswered(ProviderRace::raceWebhooks($connection, 'stripe', $request, 'pay_fixture'));
    intlPaidOnce('pay_fixture');
    // A later redelivery is acknowledged and changes nothing.
    expect(intlHandle('stripe', $request))->toBe(200);
    intlPaidOnce('pay_fixture');
    expect(ProviderRace::dispatched(PaymentSucceeded::class))->toBe(1);
    $payment = Runtime::payments()->findOrFail('pay_fixture');
    expect($payment->amount->minor)->toBe(2073)
        ->and($payment->amount->currency->code)->toBe('USD');

    // A dispute, delivered many times at once: one event.
    $dispute = Providers::signedWebhook($config, intlFixture('stripe/webhook_dispute.json'));
    intlAnswered(ProviderRace::run($connection, array_fill(0, 16, ProviderRace::webhook('stripe', $dispute))));
    expect(ProviderRace::dispatched(PaymentDisputed::class))->toBe(1);

    // A forged delivery is refused before anything is looked up.
    $forged = IncomingRequest::post(json_encode($paid, JSON_THROW_ON_ERROR | JSON_UNESCAPED_SLASHES))
        ->header('Stripe-Signature', StripeSignature::header('whsec_other', 1, '{}'));
    expect(intlHandle('stripe', $forged))->toBe(401);

    $refund = Runtime::payments()->refund('pay_fixture', new RefundRequest(intlUsd(500), null, 'rf_stripe'));
    expect($refund->status)->toBe('succeeded');
    $refunds = ProviderRace::sent(fn (string $url) => str_ends_with($url, '/v1/refunds'));
    expect($refunds)->not->toBe([])
        ->and($refunds[0]['headers']['idempotency-key'] ?? null)->toBe('egypay:rf_stripe:refund');

    // Stripe's own refund event, delivered many times at once, counts nothing twice: the refunded
    // total stays the refund egypay made.
    $refunded = [
        'id' => 'evt_test_fixture_refunded', 'object' => 'event',
        'api_version' => '2026-12-16.endive', 'type' => 'charge.refunded',
        'data' => ['object' => ['id' => 'ch_test_fixture', 'object' => 'charge', 'amount' => 2073,
            'amount_refunded' => 500, 'currency' => 'usd', 'payment_intent' => 'pi_test_fixture',
            'metadata' => ['egypay_reference' => 'pay_fixture']]],
    ];
    intlAnswered(ProviderRace::raceWebhooks($connection, 'stripe', Providers::signedWebhook($config, $refunded), 'pay_fixture'));
    $payment = Runtime::payments()->findOrFail('pay_fixture');
    expect($payment->status)->toBe(PaymentStatus::PartiallyRefunded)
        ->and($payment->refunded->minor)->toBe(500);
    Parallel::passedOn('S-INTL-001', $engine);
})->with(Parallel::ENGINES);

scenario('S-INTL-002', 'Stripe: a card saved from the webhook alone is charged off-session', function () {
    Runtime::boot(Providers::env('stripe'));
    Providers::fake('stripe');
    $payments = Runtime::payments();
    $customer = new Customer('Test', 'Customer', 'c@example.com', '0123', 'cust-1');
    $payments->checkout('stripe', CheckoutRequest::make(intlUsd(2073))->reference('pay_fixture')->customer($customer)
        ->returnUrl('https://shop.example/return')->saveCard());
    $form = Providers::sent(fn () => true)[0]->body();
    expect($form)->toContain('customer_creation=always')
        ->and($form)->toContain('payment_intent_data%5Bsetup_future_usage%5D=off_session');

    // Only the signed webhook arrives: the card comes from the inquiry it triggers.
    $request = Providers::signedWebhook(Providers::testConfig('stripe'), intlFixture('stripe/webhook_paid.json'));
    expect(intlHandle('stripe', $request))->toBe(200);
    intlPaidOnce('pay_fixture');
    $inquiries = Providers::sent(fn ($r) => $r->method() === 'GET');
    expect($inquiries)->not->toBe([]);
    foreach (['expand%5B%5D=payment_intent', 'expand%5B%5D=payment_intent.latest_charge.balance_transaction', 'expand%5B%5D=payment_intent.payment_method'] as $expand) {
        expect($inquiries[0]->url())->toContain($expand);
    }
    $payment = $payments->findOrFail('pay_fixture');
    expect($payment->payerCountry)->toBe('DE')
        ->and($payment->settled?->minor)->toBe(1983)
        ->and($payment->settled?->currency->code)->toBe('USD');
    $cards = $payments->savedCards('cust-1');
    expect($cards)->toHaveCount(1)
        ->and($cards[0]->providerCustomer)->toBe('cus_test_fixture')
        ->and($cards[0]->lastFour)->toBe('4242');

    $charged = $payments->chargeSavedCard($cards[0]->id, CheckoutRequest::make(intlUsd(2073))->reference('pay_charge')->customer($customer));
    expect($charged->payment->status)->toBe(PaymentStatus::Paid);
    $charge = Providers::sent(fn ($r) => str_ends_with($r->url(), '/v1/payment_intents'));
    expect($charge)->not->toBe([]);
    foreach (['customer=cus_test_fixture', 'payment_method=pm_test_fixture', 'off_session=true', 'confirm=true'] as $field) {
        expect($charge[0]->body())->toContain($field);
    }
    expect($charge[0]->header('Idempotency-Key')[0] ?? null)->toBe('egypay:pay_charge:charge');
});

test('S-INTL-004: PayPal: parallel webhooks settle once; a forged delivery is refused', function (string $engine) {
    $connection = intlBoot($engine, 'paypal', ['EGYPAY_PAYPAL_WEBHOOK_TOLERANCE' => '0']);
    ProviderRace::fake('paypal');
    ProviderRace::paypalKeys();
    intlStartPayPal();
    $reference = Providers::PAYPAL_TEST_REFERENCE;
    $request = Providers::paypalDelivery('capture_completed');
    intlAnswered(ProviderRace::raceWebhooks($connection, 'paypal', $request, $reference));
    intlPaidOnce($reference);
    expect(intlHandle('paypal', $request))->toBe(200);
    intlPaidOnce($reference);
    expect(ProviderRace::dispatched(PaymentSucceeded::class))->toBe(1);

    // One changed byte and the signature no longer holds.
    $body = $request->body;
    $at = strlen($body) - 10;
    $body[$at] = chr(ord($body[$at]) ^ 1);
    $forged = IncomingRequest::post($body);
    foreach (PayPalTransmission::HEADERS as $name) {
        $forged->header($name, (string) $request->headerValue($name));
    }
    expect(intlHandle('paypal', $forged))->toBe(401);
    Parallel::passedOn('S-INTL-004', $engine);
})->with(Parallel::ENGINES);

test('S-INTL-005: PayPal: an approved order is captured once; refunds and reversals', function (string $engine) {
    $connection = intlBoot($engine, 'paypal', ['EGYPAY_PAYPAL_WEBHOOK_TOLERANCE' => '0']);
    ProviderRace::fake('paypal');
    ProviderRace::paypalKeys();
    intlStartPayPal();
    $reference = Providers::PAYPAL_TEST_REFERENCE;

    // The return, the approval webhook and reconciliation all reach the order at once.
    ProviderRace::run($connection, array_fill(0, 16, ProviderRace::sync($reference)));
    intlPaidOnce($reference);
    expect(intlCaptures())->toHaveCount(1)
        ->and(intlCaptures()[0]['headers']['paypal-request-id'] ?? null)->toBe("egypay:{$reference}:complete")
        ->and(ProviderRace::dispatched(PaymentSucceeded::class))->toBe(1);
    $payment = Runtime::payments()->findOrFail($reference);
    expect($payment->payerCountry)->toBe('DE')
        ->and($payment->settled?->minor)->toBe(1970)
        ->and($payment->settled?->currency->code)->toBe('USD')
        ->and($payment->transactionId)->toBe('2GG279541U471931P');

    // From now on PayPal reports the captured order.
    $captured = Providers::text('paypal/order_capture.json');
    ProviderRace::fake('paypal', [], ['*/v2/checkout/orders/*/capture' => [200, $captured], '*/v2/checkout/orders/*' => [200, $captured]]);
    $refund = Runtime::payments()->refund($reference, new RefundRequest(intlUsd(500), null, 'rf_paypal'));
    expect($refund->status)->toBe('succeeded');
    $refunds = ProviderRace::sent(fn (string $url) => str_ends_with($url, '/v2/payments/captures/2GG279541U471931P/refund'));
    expect($refunds)->not->toBe([])
        ->and($refunds[0]['headers']['paypal-request-id'] ?? null)->toBe('egypay:rf_paypal:refund');

    // PayPal's own refund event, many times at once: the total stays 5.00.
    intlAnswered(ProviderRace::raceWebhooks($connection, 'paypal', Providers::paypalDelivery('capture_refunded'), $reference));
    $payment = Runtime::payments()->findOrFail($reference);
    expect($payment->status)->toBe(PaymentStatus::PartiallyRefunded)
        ->and($payment->refunded->minor)->toBe(500);

    // A reversal is a dispute: one event, however often it arrives.
    intlAnswered(ProviderRace::run($connection, array_fill(0, 16, ProviderRace::webhook('paypal', Providers::paypalDelivery('capture_reversed')))));
    expect(ProviderRace::dispatched(PaymentDisputed::class))->toBe(1)
        // One token for everything, in every process (the shared cache).
        ->and(count(ProviderRace::sent(fn (string $url) => str_ends_with($url, '/v1/oauth2/token'))))->toBeLessThanOrEqual(1);
    Parallel::passedOn('S-INTL-005', $engine);
})->with(Parallel::ENGINES);

test('S-INTL-006: PayPal: parallel approvals capture once', function (string $engine) {
    $connection = intlBoot($engine, 'paypal', ['EGYPAY_PAYPAL_WEBHOOK_TOLERANCE' => '0']);
    ProviderRace::fake('paypal');
    ProviderRace::paypalKeys();
    intlStartPayPal();
    $reference = Providers::PAYPAL_TEST_REFERENCE;
    intlAnswered(ProviderRace::raceWebhooks($connection, 'paypal', Providers::paypalDelivery('order_approved'), $reference));
    intlPaidOnce($reference);
    expect(intlCaptures())->toHaveCount(1)
        ->and(ProviderRace::dispatched(PaymentSucceeded::class))->toBe(1);
    Parallel::passedOn('S-INTL-006', $engine);
})->with(Parallel::ENGINES);

/** The rule `world`: a customer country exists → `$gateway`, country-sensitive. */
function intlWorldRule(string $gateway): string
{
    return json_encode(['version' => '1', 'rules' => [[
        'id' => 'world', 'kind' => 'route',
        'when' => ['all' => [['attr' => 'customer.country', 'op' => 'exists']]],
        'then' => ['gateways' => [['gateway' => $gateway]], 'country_sensitive' => true],
    ]]], JSON_THROW_ON_ERROR);
}

/** A routed checkout of USD 20.73 for a customer in FR (key order-fr). */
function intlRoutedForFrance(): string
{
    $request = CheckoutRequest::make(intlUsd(2073))->idempotencyKey('order-fr')->returnUrl('https://shop.example/return');
    $request->customer->country = 'FR';
    $started = (new IntentRouting(Runtime::payments()))->checkoutRouted($request);
    expect($started->payment->routingRule)->toBe('world');

    return $started->payment->reference;
}

/** Flagged for review once: payer from DE on a route chosen for FR. */
function intlFlaggedOnce(string $reference): void
{
    $payment = Runtime::payments()->findOrFail($reference);
    expect($payment->payerCountry)->toBe('DE')
        ->and($payment->needsReview)->toBeTrue()
        ->and(DB::table('payment_outbox')->where('payment_transaction_id', $payment->id)->where('kind', 'needs_review')->count())->toBe(1);
}

test('S-INTL-003: Stripe: a card from another country flags a payment settled by webhook, once', function (string $engine) {
    // The card (reported only by the follow-up inquiry, after the signed webhook settled the
    // payment) is from DE.
    $connection = intlBoot($engine, 'stripe', ['EGYPAY_ROUTING_RULES' => intlWorldRule('stripe')]);
    ProviderRace::fake('stripe');
    $reference = intlRoutedForFrance();

    $paid = json_decode(str_replace('pay_fixture', $reference, Providers::text('stripe/webhook_paid.json')), true, 512, JSON_THROW_ON_ERROR);
    $request = Providers::signedWebhook(Providers::testConfig('stripe'), $paid);
    // One delivery first, so the webhook (not a racing inquiry) settles it.
    expect(intlHandle('stripe', $request))->toBe(200);
    intlAnswered(ProviderRace::raceWebhooks($connection, 'stripe', $request, $reference));
    intlPaidOnce($reference);
    intlFlaggedOnce($reference);
    Parallel::passedOn('S-INTL-003', $engine);
})->with(Parallel::ENGINES);

test('S-INTL-007: PayPal: a payer from another country is flagged once', function (string $engine) {
    $connection = intlBoot($engine, 'paypal', ['EGYPAY_ROUTING_RULES' => intlWorldRule('paypal')]);
    ProviderRace::fake('paypal');
    ProviderRace::paypalKeys();
    $reference = intlRoutedForFrance();

    // The approved order (payer from DE) is captured by whichever sync gets there first; the
    // others read the approval and store the country before the capture lands.
    $results = ProviderRace::run($connection, array_fill(0, 16, ProviderRace::sync($reference)));
    expect(array_column($results, 'ok'))->toBe(array_fill(0, 16, true), json_encode($results));
    intlPaidOnce($reference);
    expect(intlCaptures())->toHaveCount(1);
    intlFlaggedOnce($reference);
    Parallel::passedOn('S-INTL-007', $engine);
})->with(Parallel::ENGINES);
