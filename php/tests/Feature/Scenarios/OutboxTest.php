<?php

declare(strict_types=1);

use Egypay\Checkout\CheckoutRequest;
use Egypay\Events\PaymentSucceeded;
use Egypay\Money\Money;
use Egypay\PaymentStatus;
use Egypay\Tests\Support\Runtime;
use Egypay\Tests\Support\Tenants;
use Illuminate\Support\Facades\Event;

// The area setup: tenancy on one shared database.
beforeEach(function () {
    Runtime::boot();
    Tenants::install();
});
afterEach(fn () => Runtime::shutdown());

scenario('S-BEHALF-003', 'A failing listener is retried from the outbox', function () {
    $seen = [];
    $failOnce = null;
    Event::listen(PaymentSucceeded::class, function (PaymentSucceeded $event) use (&$seen, &$failOnce): void {
        if ($failOnce === $event->payment->reference) {
            $failOnce = null;

            throw new RuntimeException('the listener is down');
        }
        $seen[] = $event->payment->reference;
    });
    $fake = Runtime::fake();
    $payments = Runtime::payments();
    $reference = $payments->checkout('fake', CheckoutRequest::make(Money::egp(6000)))->payment->reference;
    $fake->setStatus($reference, PaymentStatus::Paid);

    $failOnce = $reference;
    $payments->sync($reference);
    // The change is committed; its delivery failed and waits.
    $outbox = $payments->outbox($reference);
    expect($payments->findOrFail($reference)->status)->toBe(PaymentStatus::Paid)
        ->and($outbox)->toHaveCount(1)
        ->and($outbox[0]->status)->toBe('pending')
        ->and($outbox[0]->lastError)->not->toBeNull()
        ->and($seen)->toBeEmpty();

    expect($payments->deliverOutbox(-60, 10))->toBe([1, 1])
        ->and($seen)->toBe([$reference])
        ->and($payments->outbox($reference)[0]->status)->toBe('delivered');

    // Delivered rows are not delivered again.
    expect($payments->deliverOutbox(-60, 10)[0])->toBe(0)
        ->and($seen)->toBe([$reference]);
});
