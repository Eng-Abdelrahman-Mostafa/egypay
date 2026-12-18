<?php

declare(strict_types=1);

use Egypay\Checkout\CheckoutRequest;
use Egypay\Drivers\FakeGateway;
use Egypay\Events\PaymentNeedsReview;
use Egypay\Events\PaymentSucceeded;
use Egypay\Exceptions\EgypayException;
use Egypay\Fees\FeeRule;
use Egypay\Fees\FeeSchedule;
use Egypay\Gateway\IncomingRequest;
use Egypay\Money\Money;
use Egypay\PaymentMethod;
use Egypay\PaymentStatus;
use Egypay\Routing\Route;
use Egypay\Routing\Selection;
use Egypay\Tests\Support\Runtime;
use Illuminate\Support\Carbon;
use Illuminate\Testing\TestResponse;

/** Three fake gateways, `fake` (primary), `backup` and `spare`, routed in that order. @param  array<string, string>  $extra */
function rtArea(array $extra = []): void
{
    Runtime::boot($extra + [
        'EGYPAY_DRIVERS' => 'backup,spare',
        'EGYPAY_BACKUP_DRIVER' => 'fake',
        'EGYPAY_BACKUP_SECRET' => FakeGateway::TEST_SECRET,
        'EGYPAY_BACKUP_LABEL' => 'Backup cards',
        'EGYPAY_BACKUP_LOGO' => 'backup',
        'EGYPAY_SPARE_DRIVER' => 'fake',
        'EGYPAY_SPARE_SECRET' => FakeGateway::TEST_SECRET,
        'EGYPAY_ROUTE' => 'fake,backup,spare',
    ]);
    Runtime::fake('fake');
    Runtime::fake('backup');
    Runtime::fake('spare');
}

function rtOrder(int $minor): CheckoutRequest
{
    return CheckoutRequest::make(Money::egp($minor));
}

function rtPost(object $test, string $uri, IncomingRequest $request): TestResponse
{
    $server = [];
    foreach ($request->headers as $name => $value) {
        $key = strtoupper(str_replace('-', '_', $name));
        $server[in_array($key, ['CONTENT_TYPE', 'CONTENT_LENGTH'], true) ? $key : "HTTP_{$key}"] = $value;
    }

    return $test->call('POST', $uri, [], [], [], $server, $request->body);
}

afterEach(function () {
    Runtime::shutdown();
    Carbon::setTestNow();
});

scenario('S-ROUTE-001', 'The primary takes the payment when it can', function () {
    rtArea();
    $started = Runtime::payments()->checkoutRouted(rtOrder(10000));
    expect($started->payment->provider)->toBe('fake')
        ->and($started->skipped)->toBe([])
        ->and($started->intent)->not->toBeNull();
    Runtime::fake('fake')->assertCheckoutCount(1);
    Runtime::fake('backup')->assertCheckoutCount(0);
});

scenario('S-ROUTE-002', 'A refused connection fails over and is reported', function () {
    rtArea();
    Runtime::fake('fake')->failCheckouts(EgypayException::connectionRefused('fake'));
    $payments = Runtime::payments();
    $started = $payments->checkoutRouted(rtOrder(10000));
    expect($started->payment->provider)->toBe('backup')
        ->and($started->skipped)->toHaveCount(1)
        ->and($started->skipped[0]['gateway'])->toBe('fake');
    // The refused attempt is stored as failed: the provider never saw it.
    $failed = $started->skipped[0]['reference'];
    expect($failed)->not->toBeNull()
        ->and($payments->findOrFail($failed)->status)->toBe(PaymentStatus::Failed);
    Runtime::fake('backup')->assertCheckoutCount(1);
    Runtime::fake('spare')->assertCheckoutCount(0);
    // Both attempts belong to the same intent.
    expect($payments->attempts($started->intent->reference))->toHaveCount(2);
});

scenario('S-ROUTE-003', 'An explicit refusal fails over but a timeout never does', function () {
    rtArea();
    $payments = Runtime::payments();
    // A 4xx refusal proves the provider holds nothing.
    Runtime::fake('fake')->failCheckouts(EgypayException::provider('fake', 422, null, 'merchant disabled'));
    expect($payments->checkoutRouted(rtOrder(5000))->payment->provider)->toBe('backup');
    // A timeout may hide a payment the provider created: routing stops.
    Runtime::fake('fake')->failCheckouts(EgypayException::timedOut('fake'));
    $timedOut = Runtime::fails('http', fn () => $payments->checkoutRouted(rtOrder(6000)));
    expect($timedOut->details['timeout'])->toBeTrue();
    Runtime::fake('backup')->assertCheckoutCount(1);
    // So does a server error.
    Runtime::fake('fake')->failCheckouts(EgypayException::provider('fake', 503, null, 'unavailable'));
    Runtime::fails('provider', fn () => $payments->checkoutRouted(rtOrder(7000)));
    Runtime::fake('backup')->assertCheckoutCount(1);
});

scenario('S-ROUTE-004', 'A retry after an unknown outcome never starts a second attempt', function () {
    rtArea();
    $payments = Runtime::payments();
    $request = fn () => rtOrder(8000)->idempotencyKey('order-80');
    Runtime::fake('fake')->failCheckouts(EgypayException::timedOut('fake'));
    expect(fn () => $payments->checkoutRouted($request()))->toThrow(EgypayException::class);
    Runtime::fake('fake')->clearCheckoutFailures();
    // Same key again: the first attempt may still be paid at the provider.
    Runtime::fails('invalid_state', fn () => $payments->checkoutRouted($request()));
    Runtime::fake('backup')->assertCheckoutCount(0);
    Runtime::fake('fake')->assertCheckoutCount(0);
    // Once reconciliation learns the provider never took it, a new attempt may start.
    $attempts = $payments->attempts($payments->createIntent($request())->reference);
    $stuck = $attempts[0];
    Runtime::fake('fake')->setStatus($stuck->reference, PaymentStatus::Failed);
    $payments->sync($stuck->reference);
    $retried = $payments->checkoutRouted($request());
    expect($retried->replayed)->toBeFalse()
        ->and($retried->payment->provider)->toBe('fake');
});

scenario('S-ROUTE-005', 'A repeated routed checkout returns the open attempt', function () {
    rtArea();
    $payments = Runtime::payments();
    $request = fn () => rtOrder(9000)->idempotencyKey('order-90');
    $first = $payments->checkoutRouted($request());
    $again = $payments->checkoutRouted($request());
    expect($again->replayed)->toBeTrue()
        ->and($again->payment->reference)->toBe($first->payment->reference);
    Runtime::fake('fake')->assertCheckoutCount(1);
    Runtime::fails('idempotency_conflict', fn () => $payments->checkoutRouted(rtOrder(9100)->idempotencyKey('order-90')));
});

scenario('S-ROUTE-006', 'Unavailable gateways are skipped without a call', function () {
    rtArea(['EGYPAY_FAKE_ENABLED' => 'false', 'EGYPAY_BACKUP_MAX_MINOR' => '10000']);
    $payments = Runtime::payments();
    $started = $payments->checkoutRouted(rtOrder(15000));
    expect($started->payment->provider)->toBe('spare')
        ->and(array_column($started->skipped, 'gateway'))->toBe(['fake', 'backup']);
    Runtime::fake('fake')->assertCheckoutCount(0);
    Runtime::fake('backup')->assertCheckoutCount(0);
    Runtime::fake('spare')->assertCheckoutCount(1);
    // A plain checkout on a disabled gateway is refused.
    Runtime::fails('unavailable', fn () => $payments->checkout('fake', rtOrder(1000)));
    // An explicit route wins over the configured one.
    expect($payments->checkoutRouted(rtOrder(2000), Route::primary('backup'))->payment->provider)->toBe('backup');
});

scenario('S-ROUTE-008', 'The circuit opens after repeated outages and routing moves on', function () {
    rtArea(['EGYPAY_CIRCUIT_THRESHOLD' => '2']);
    Runtime::fake('fake')->failCheckouts(EgypayException::connectionRefused('fake'));
    $payments = Runtime::payments();
    for ($i = 0; $i < 2; $i++) {
        expect($payments->checkoutRouted(rtOrder(1000))->skipped[0]['reference'])->not->toBeNull();
    }
    // Open: the primary isn't tried at all now (no attempt is stored for it).
    $started = $payments->checkoutRouted(rtOrder(1000));
    expect($started->payment->provider)->toBe('backup')
        ->and($started->skipped[0]['reason'])->toContain('circuit')
        ->and($started->skipped[0]['reference'])->toBeNull();
    Runtime::fake('backup')->assertCheckoutCount(3);
});

scenario('S-ROUTE-009', 'The picker lists gateways and methods with surcharges', function () {
    rtArea(['EGYPAY_SPARE_ENABLED' => 'false']);
    Runtime::egypay()->setFees(FeeSchedule::new()
        ->surcharge(FeeRule::fixed(500)->provider('backup')->method('card'))
        ->gateway(FeeRule::percentBps(200)->named('card processing')));
    $payments = Runtime::payments();
    $intent = $payments->createIntent(rtOrder(20000));
    $options = $payments->options($intent->reference);
    $card = array_values(array_filter($options, fn ($o) => $o->gateway === 'backup' && $o->method === 'card'))[0];
    expect($card->available)->toBeTrue()
        ->and($card->label)->toBe('Backup cards')
        ->and($card->logo)->toBe('backup')
        ->and($card->surcharge)->toEqual(Money::egp(500))
        ->and($card->total)->toEqual(Money::egp(20500))
        ->and($card->fees->rules)->toBe(['card processing']);
    $spare = array_values(array_filter($options, fn ($o) => $o->gateway === 'spare'))[0];
    expect($spare->available)->toBeFalse()
        ->and($spare->reason)->toContain('disabled');
    // Gateways this owner has no credentials for aren't options.
    foreach ($options as $option) {
        expect($option->gateway)->not->toBeIn(['paymob', 'kashier']);
    }
    // The choice runs on that gateway, with the surcharge added.
    $choice = Selection::of('backup')->method(PaymentMethod::card());
    $started = $payments->execute($intent->reference, $choice);
    expect($started->payment->provider)->toBe('backup')
        ->and($started->payment->amount)->toEqual(Money::egp(20500));
    // The same choice again returns the same attempt.
    $again = $payments->execute($intent->reference, Selection::of('backup')->method(PaymentMethod::card()));
    expect($again->replayed)->toBeTrue()
        ->and($again->payment->reference)->toBe($started->payment->reference);
});

scenario('S-ROUTE-010', 'A second paid attempt of an intent is flagged for review', function () {
    rtArea();
    $payments = Runtime::payments();
    $intent = $payments->createIntent(rtOrder(30000));
    $first = $payments->execute($intent->reference, Selection::of('fake'));
    $second = $payments->execute($intent->reference, Selection::of('backup'));
    foreach (['fake' => $first, 'backup' => $second] as $gateway => $started) {
        rtPost($this, "/egypay/webhooks/{$gateway}", FakeGateway::paidWebhook($started->payment->reference, Money::egp(30000)))->assertStatus(200);
    }
    $paid = $payments->intent($intent->reference);
    expect($paid->status)->toBe('paid')
        ->and($paid->paidTransactionId)->toBe($first->payment->id);
    $secondPayment = $payments->findOrFail($second->payment->reference);
    expect($secondPayment->status)->toBe(PaymentStatus::Paid)
        ->and($secondPayment->needsReview)->toBeTrue()
        ->and(Runtime::dispatched(PaymentSucceeded::class))->toHaveCount(2)
        ->and(Runtime::dispatched(PaymentNeedsReview::class))->toHaveCount(1);
    // A paid intent takes no new attempts.
    Runtime::fails('invalid_state', fn () => $payments->execute($intent->reference, Selection::of('spare')));
});
