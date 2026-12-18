<?php

declare(strict_types=1);

use Egypay\Checkout\CheckoutRequest;
use Egypay\Config\EgypayConfig;
use Egypay\Drivers\FakeGateway;
use Egypay\Egypay;
use Egypay\Events\PaymentNeedsReview;
use Egypay\Gateway\IncomingRequest;
use Egypay\Money\Money;
use Egypay\Payments;
use Egypay\PaymentStatus;
use Egypay\Tenancy\Scope;
use Egypay\Tests\Support\Runtime;
use Illuminate\Testing\TestResponse;

/** The routing area: `fake`, plus `backup` and `spare` on the fake driver. @param  array<string, string>  $extra */
function routingArea(array $extra = []): void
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

function postSigned(object $test, string $uri, IncomingRequest $request): TestResponse
{
    $server = [];
    foreach ($request->headers as $name => $value) {
        $key = strtoupper(str_replace('-', '_', $name));
        $server[in_array($key, ['CONTENT_TYPE', 'CONTENT_LENGTH'], true) ? $key : "HTTP_{$key}"] = $value;
    }

    return $test->call('POST', $uri, [], [], [], $server, $request->body);
}

afterEach(fn () => Runtime::shutdown());

scenario('S-ROUTE-007', 'A disabled gateway still settles what it created', function () {
    routingArea(['EGYPAY_BACKUP_ENABLED' => 'false']);
    $payments = Runtime::payments();

    // The payment was created while `backup` was enabled.
    $config = config('egypay');
    $config['drivers']['backup']['options']['enabled'] = 'true';
    $enabled = new Egypay(EgypayConfig::fromArray($config));
    $enabled->fake('backup');
    $started = (new Payments($enabled, Scope::current()))->checkout('backup', CheckoutRequest::make(Money::egp(4000)));

    Runtime::fails('unavailable', fn () => $payments->checkout('backup', CheckoutRequest::make(Money::egp(4000))));
    postSigned($this, '/egypay/webhooks/backup', FakeGateway::paidWebhook($started->payment->reference, Money::egp(4000)))->assertStatus(200);
    expect($payments->findOrFail($started->payment->reference)->status)->toBe(PaymentStatus::Paid);
});

scenario('S-ROUTE-011', 'A payment after failure needs review', function () {
    routingArea();
    $payments = Runtime::payments();
    $reference = $payments->checkout('fake', CheckoutRequest::make(Money::egp(2500)))->payment->reference;
    Runtime::fake('fake')->setStatus($reference, PaymentStatus::Expired);
    expect($payments->sync($reference)->status)->toBe(PaymentStatus::Expired);

    postSigned($this, '/egypay/webhooks/fake', FakeGateway::paidWebhook($reference, Money::egp(2500)))->assertStatus(200);
    $payment = $payments->findOrFail($reference);
    expect($payment->status)->toBe(PaymentStatus::Paid)
        ->and($payment->needsReview)->toBeTrue()
        ->and(Runtime::dispatched(PaymentNeedsReview::class))->toHaveCount(1);
});
