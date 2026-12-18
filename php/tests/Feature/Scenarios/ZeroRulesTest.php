<?php

declare(strict_types=1);

use Egypay\Checkout\CheckoutRequest;
use Egypay\Drivers\FakeGateway;
use Egypay\Exceptions\EgypayException;
use Egypay\Fees\FeeRule;
use Egypay\Fees\FeeSchedule;
use Egypay\Money\Currency;
use Egypay\Money\Money;
use Egypay\PaymentMethod;
use Egypay\Payments;
use Egypay\Payments\StartedPayment;
use Egypay\Routing\GatewayOption;
use Egypay\Routing\Selection;
use Egypay\Tests\Support\Runtime;
use Illuminate\Support\Carbon;

/** The record of a routed checkout or an execute, as the 0.2 pin has it. @return array<string, mixed> */
function zrStarted(Payments $payments, Closure $call): array
{
    try {
        /** @var StartedPayment $started */
        $started = $call();
    } catch (EgypayException $error) {
        return ['error' => $error->getMessage()];
    }

    return [
        'provider' => $started->payment->provider,
        'amount' => $started->payment->amount->toArray(),
        'method' => $started->payment->method?->toArray(),
        'replayed' => $started->replayed,
        'skipped' => array_map(fn (array $skipped) => [
            'gateway' => $skipped['gateway'],
            'reason' => $skipped['reason'],
            'stored' => $skipped['reference'] !== null,
        ], $started->skipped),
    ];
}

/** @return list<array<string, mixed>> */
function zrOptions(Payments $payments, Money $amount): array
{
    $intent = $payments->createIntent(CheckoutRequest::make($amount));

    return array_map(fn (GatewayOption $option) => $option->toArray(), $payments->options($intent->reference));
}

afterEach(function () {
    Runtime::shutdown();
    Carbon::setTestNow();
});

scenario('S-RULE-013', 'Zero rules reproduce the 0.2 picker and routing', function () {
    Runtime::boot([
        'EGYPAY_DRIVERS' => 'backup,spare,extra',
        'EGYPAY_BACKUP_DRIVER' => 'fake',
        'EGYPAY_BACKUP_SECRET' => FakeGateway::TEST_SECRET,
        'EGYPAY_BACKUP_LABEL' => 'Backup cards',
        'EGYPAY_BACKUP_MAX_MINOR' => '30000',
        'EGYPAY_SPARE_DRIVER' => 'fake',
        'EGYPAY_SPARE_SECRET' => FakeGateway::TEST_SECRET,
        'EGYPAY_SPARE_ENABLED' => 'false',
        'EGYPAY_EXTRA_DRIVER' => 'fake',
        'EGYPAY_EXTRA_SECRET' => FakeGateway::TEST_SECRET,
        'EGYPAY_EXTRA_METHODS' => 'card',
        'EGYPAY_ROUTE' => 'fake,backup',
    ]);
    $primary = Runtime::fake('fake');
    foreach (['backup', 'spare', 'extra'] as $name) {
        Runtime::fake($name);
    }
    Runtime::egypay()->setFees(FeeSchedule::new()
        ->surcharge(FeeRule::fixed(500)->provider('backup')->method('card'))
        ->gateway(FeeRule::percentBps(200)->named('card processing')));
    $payments = Runtime::payments();
    $usd = new Money(1000, Currency::of('USD'));

    $record = [
        'picker_200' => zrOptions($payments, Money::egp(20000)),
        'picker_500' => zrOptions($payments, Money::egp(50000)),
        'picker_usd' => zrOptions($payments, $usd),
        'routed' => zrStarted($payments, fn () => $payments->checkoutRouted(CheckoutRequest::make(Money::egp(10000)))),
        'routed_usd' => zrStarted($payments, fn () => $payments->checkoutRouted(CheckoutRequest::make($usd))),
    ];
    $primary->failCheckouts(EgypayException::connectionRefused('fake'));
    $record['routed_failover'] = zrStarted($payments, fn () => $payments->checkoutRouted(CheckoutRequest::make(Money::egp(12000))));
    $record['routed_over_max'] = zrStarted($payments, fn () => $payments->checkoutRouted(CheckoutRequest::make(Money::egp(40000))));

    $record['execute'] = [];
    foreach ([
        Selection::of('backup')->method(PaymentMethod::card()),
        Selection::of('extra'),
        Selection::of('extra')->method(PaymentMethod::card()),
        Selection::of('spare'),
        Selection::of('paymob'),
        Selection::of('nope'),
    ] as $selection) {
        $intent = $payments->createIntent(CheckoutRequest::make(Money::egp(20000)));
        $record['execute'][] = zrStarted($payments, fn () => $payments->execute($intent->reference, $selection));
    }

    $pin = json_decode((string) file_get_contents(dirname(__DIR__, 4).'/rust/tests/fixtures/zero_rules_0_2.json'), true);
    expect(json_decode(json_encode($record, JSON_THROW_ON_ERROR), true))->toBe($pin);
});
