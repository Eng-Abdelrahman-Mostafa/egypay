<?php

declare(strict_types=1);

use Egypay\Checkout\CheckoutRequest;
use Egypay\Checkout\Customer;
use Egypay\Events\PaymentSucceeded;
use Egypay\Gateway\RefundRequest;
use Egypay\Money\Money;
use Egypay\OperationStatus;
use Egypay\PaymentStatus;
use Egypay\Tests\Support\Parallel;
use Egypay\Tests\Support\ProviderRace;
use Egypay\Tests\Support\Providers;
use Egypay\Tests\Support\Runtime;
use Egypay\Webhooks\Webhooks;
use Illuminate\Support\Facades\DB;

/*
 * Real drivers raced: each delivery, inquiry or charge runs in its own OS process against a
 * fresh MySQL or Postgres database (row locks, conditional updates and unique keys keep the
 * outcome exactly-once); a scenario is reported once it passed on both engines.
 */

afterEach(function () {
    ProviderRace::reset();
    Runtime::shutdown();
});

/** Boot `$driver` with its test credentials on `$engine`. @param  array<string, string>  $env */
function raceBoot(string $engine, string $driver, array $env = []): string
{
    Parallel::requireEngine($engine);
    $connection = Runtime::boot($env + Providers::env($driver), $engine);
    ProviderRace::begin();

    return $connection;
}

/** @param  list<array<string, mixed>>  $results */
function raceAnswered(array $results): void
{
    expect(array_column($results, 'status'))->each->toBe(200)
        ->and(count(array_column($results, 'status')))->toBe(count($results), json_encode($results));
}

/** Paid, with one transition to paid and one `status_changed` outbox row. */
function racePaidOnce(string $reference): int
{
    $payment = Runtime::payments()->findOrFail($reference);
    expect($payment->status)->toBe(PaymentStatus::Paid)
        ->and(DB::table('payment_transaction_events')->where('payment_transaction_id', $payment->id)
            ->where('to_status', 'paid')->where('from_status', '!=', 'paid')->count())->toBe(1)
        ->and(DB::table('payment_outbox')->where('payment_transaction_id', $payment->id)->where('kind', 'status_changed')->count())->toBe(1);

    return $payment->id;
}

/** @return array<string, mixed> */
function raceFixture(string $path): array
{
    return (array) json_decode(Providers::text($path), true, 512, JSON_THROW_ON_ERROR);
}

function raceCustomer(): Customer
{
    return new Customer('Test', 'Customer', 'c@example.com', '0123', '01000000000');
}

/** A save-card Kashier checkout (pay_fixture), paid by its signed webhook: the card is kept. */
function raceKashierCard(string $connection): int
{
    ProviderRace::fake('kashier', ['kashier/transactions.json' => ['"0000000000"' => '"pay_fixture"', '"105"' => '"100"']]);
    Runtime::payments()->checkout('kashier', CheckoutRequest::make(Money::egp(10000))->reference('pay_fixture')->customer(raceCustomer())->saveCard());
    $request = Providers::signedWebhook(Providers::testConfig('kashier'), raceFixture('kashier/webhook_paid.json'));
    expect((new Webhooks(Runtime::payments()))->handle('kashier', $request)->status)->toBe(200);

    return Runtime::payments()->savedCards('01000000000')[0]->id;
}

test('S-CONC-010: Parallel MyFatoorah webhooks settle exactly once', function (string $engine) {
    $connection = raceBoot($engine, 'myfatoorah');
    ProviderRace::fake('myfatoorah');
    $reference = Runtime::payments()->checkout('myfatoorah', CheckoutRequest::make(Money::egp(10000))->reference('pay_fixture'))->payment->reference;
    $request = Providers::signedWebhook(Providers::testConfig('myfatoorah'), raceFixture('myfatoorah/webhook_paid.json'));

    raceAnswered(ProviderRace::raceWebhooks($connection, 'myfatoorah', $request, $reference));
    racePaidOnce($reference);
    expect(ProviderRace::dispatched(PaymentSucceeded::class))->toBe(1);
    Parallel::passedOn('S-CONC-010', $engine);
})->with(Parallel::ENGINES);

test('S-CONC-011: Parallel Kashier webhooks save one card and settle once; a parallel token charge charges once', function (string $engine) {
    $connection = raceBoot($engine, 'kashier');
    ProviderRace::fake('kashier', ['kashier/transactions.json' => ['"0000000000"' => '"pay_fixture"']]);
    $reference = Runtime::payments()->checkout('kashier', CheckoutRequest::make(Money::egp(10000))->reference('pay_fixture')->customer(raceCustomer())->saveCard())->payment->reference;
    $request = Providers::signedWebhook(Providers::testConfig('kashier'), raceFixture('kashier/webhook_paid.json'));

    raceAnswered(ProviderRace::raceWebhooks($connection, 'kashier', $request, $reference));
    racePaidOnce($reference);
    expect(DB::table('payment_saved_cards')->where('customer', '01000000000')->count())->toBe(1);

    // The saved card's charges, raced: one reference, one charge, settled once.
    $card = Runtime::payments()->savedCards('01000000000')[0]->id;
    $results = ProviderRace::run($connection, array_fill(0, 16, ProviderRace::charge($card, 'pay_charge', Money::egp(10000), raceCustomer())));
    expect(array_filter($results, fn (array $result) => ($result['ok'] ?? false) === true))->not->toBe([]);
    racePaidOnce('pay_charge');
    expect(ProviderRace::sent(fn (string $url, array $r) => $r['method'] === 'POST' && $url === 'https://test-fep.kashier.io/v3/orders'))->toHaveCount(1)
        ->and(ProviderRace::dispatched(PaymentSucceeded::class))->toBe(2);
    Parallel::passedOn('S-CONC-011', $engine);
})->with(Parallel::ENGINES);

test('S-CONC-012: Parallel MyFatoorah refund webhooks count the refund once', function (string $engine) {
    $connection = raceBoot($engine, 'myfatoorah');
    $config = Providers::testConfig('myfatoorah');
    $refundStatus = fn (array $results) => ['*/v2/GetRefundStatus' => [200, ['IsSuccess' => true, 'Data' => ['RefundStatusResult' => $results]]]];
    ProviderRace::fake('myfatoorah', [], $refundStatus([]));
    $payments = Runtime::payments();
    $payments->checkout('myfatoorah', CheckoutRequest::make(Money::egp(10000))->reference('pay_fixture'));
    expect((new Webhooks($payments))->handle('myfatoorah', Providers::signedWebhook($config, raceFixture('myfatoorah/webhook_paid.json')))->status)->toBe(200);
    // MyFatoorah takes the refund for review.
    $refund = $payments->refund('pay_fixture', new RefundRequest(Money::egp(2500), null, 'rf_mf'));
    expect($refund->status)->toBe('pending');

    // Approved: the signed refund webhook, delivered many times at once, and the refund status
    // now listing it.
    ProviderRace::fake('myfatoorah', [], $refundStatus([['RefundId' => 309963, 'RefundStatus' => 'Refunded', 'RefundAmount' => 25, 'BaseCurrency' => 'EGP']]));
    $request = Providers::signedWebhook($config, raceFixture('myfatoorah/webhook_refund.json'));
    raceAnswered(ProviderRace::raceWebhooks($connection, 'myfatoorah', $request, 'pay_fixture'));
    $payment = $payments->findOrFail('pay_fixture');
    expect($payment->status)->toBe(PaymentStatus::PartiallyRefunded)
        ->and($payment->refunded->minor)->toBe(2500)
        ->and(DB::table('payment_transaction_events')->where('payment_transaction_id', $payment->id)->where('to_status', 'partially_refunded')->count())->toBe(1);

    // The app records the outcome of its own refund: the total stays 25, not 50.
    $payments->completeRefund('rf_mf', OperationStatus::Succeeded, '309963');
    $payment = $payments->findOrFail('pay_fixture');
    expect($payment->refunded->minor)->toBe(2500)
        ->and($payment->refundable()->minor)->toBe(7500);
    // And no more than what's left can be refunded.
    Runtime::fails('refund_exceeds_paid', fn () => $payments->refund('pay_fixture', new RefundRequest(Money::egp(7501))));
    Parallel::passedOn('S-CONC-012', $engine);
})->with(Parallel::ENGINES);

test('S-CONC-013: Parallel webhooks settle a 3-D Secure token charge once', function (string $engine) {
    $connection = raceBoot($engine, 'kashier');
    $card = raceKashierCard($connection);

    // The charge waits for 3-D Secure.
    $pending = raceFixture('kashier/pay_with_token.json');
    $pending['response']['status'] = 'AUTHENTICATION_INITIATED';
    $pending['response']['authentication'] = ['redirectUrl' => 'https://test-fep.kashier.io/3ds/abc'];
    ProviderRace::fake('kashier', ['kashier/transactions.json' => ['"0000000000"' => '"pay_3ds"', '"105"' => '"100"']], ['*/v3/orders' => [200, $pending]]);
    $started = Runtime::payments()->chargeSavedCard($card, CheckoutRequest::make(Money::egp(10000))->reference('pay_3ds')->customer(raceCustomer()));
    expect($started->payment->status)->toBe(PaymentStatus::RequiresAction);

    $paid = raceFixture('kashier/webhook_paid.json');
    $paid['data']['merchantOrderId'] = 'pay_3ds';
    $paid['data']['kashierOrderId'] = '00000000-0000-4000-8000-000000000008';
    $paid['data']['transactionId'] = 'TX-3DS';
    $request = Providers::signedWebhook(Providers::testConfig('kashier'), $paid);
    raceAnswered(ProviderRace::raceWebhooks($connection, 'kashier', $request, 'pay_3ds'));
    racePaidOnce('pay_3ds');
    expect(ProviderRace::dispatched(PaymentSucceeded::class))->toBe(2);
    Parallel::passedOn('S-CONC-013', $engine);
})->with(Parallel::ENGINES);
