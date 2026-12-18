<?php

declare(strict_types=1);

use Egypay\Checkout\CheckoutRequest;
use Egypay\Events\PaymentSucceeded;
use Egypay\Exceptions\EgypayException;
use Egypay\Money\Money;
use Egypay\PaymentStatus;
use Egypay\Store\Store;
use Egypay\Tests\Support\Runtime;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Event;

/*
 * egypay called inside a transaction of the application: its own transaction becomes a savepoint
 * of the caller's, its events wait for the caller's commit (and are never dispatched when the
 * caller rolls back), and a cancelled transaction is not run again inside it.
 */

beforeEach(fn () => Runtime::boot());
afterEach(fn () => Runtime::shutdown());

function pendingPayment(): string
{
    Runtime::fake();

    return Runtime::payments()->checkout('fake', CheckoutRequest::make(Money::egp(7500)))->payment->reference;
}

test('events wait for the caller\'s commit', function () {
    $seen = [];
    Event::listen(PaymentSucceeded::class, function (PaymentSucceeded $event) use (&$seen): void {
        $seen[] = $event->payment->reference;
    });
    $reference = pendingPayment();

    DB::transaction(function () use ($reference, &$seen): void {
        $payment = Runtime::payments()->mark($reference, PaymentStatus::Paid, 'paid at the counter');
        expect($payment->status)->toBe(PaymentStatus::Paid)
            // Not yet: the caller may still roll back.
            ->and($seen)->toBeEmpty();
    });

    expect($seen)->toBe([$reference])
        ->and(Runtime::payments()->findOrFail($reference)->status)->toBe(PaymentStatus::Paid)
        ->and(Runtime::payments()->outbox($reference)[0]->status)->toBe('delivered');
});

test('a rolled back caller dispatches nothing', function () {
    $seen = [];
    Event::listen(PaymentSucceeded::class, function (PaymentSucceeded $event) use (&$seen): void {
        $seen[] = $event->payment->reference;
    });
    $reference = pendingPayment();
    $before = count(Runtime::payments()->outbox($reference));

    $failed = null;
    try {
        DB::transaction(function () use ($reference): void {
            Runtime::payments()->mark($reference, PaymentStatus::Paid, 'paid at the counter');

            throw new RuntimeException('the order could not be saved');
        });
    } catch (RuntimeException $error) {
        $failed = $error;
    }

    expect($failed)->not->toBeNull()
        ->and($seen)->toBeEmpty()
        ->and(Runtime::payments()->findOrFail($reference)->status)->toBe(PaymentStatus::Pending)
        ->and(Runtime::payments()->outbox($reference))->toHaveCount($before);
});

test('a cancelled transaction runs once inside the caller\'s', function () {
    $runs = 0;
    $cancelled = function () use (&$runs): never {
        $runs++;

        throw EgypayException::database('Deadlock found when trying to get lock', true);
    };

    // On its own, egypay runs a cancelled transaction again from the start.
    Runtime::fails('database', fn () => Store::transaction($cancelled));
    expect($runs)->toBeGreaterThan(1);

    // Inside the caller's transaction a deadlock cancelled the caller's work too: running a
    // savepoint again can't bring it back, so the error goes to the caller.
    $runs = 0;
    Runtime::fails('database', fn () => DB::transaction(fn () => Store::transaction($cancelled)));
    expect($runs)->toBe(1);
});

test('a listener failing after the caller\'s commit is retried from the outbox', function () {
    Event::listen(PaymentSucceeded::class, function (): void {
        throw new RuntimeException('the listener is down');
    });
    $reference = pendingPayment();

    DB::transaction(function () use ($reference): void {
        Runtime::payments()->mark($reference, PaymentStatus::Paid, 'paid at the counter');
    });

    $rows = array_values(array_filter(
        Runtime::payments()->outbox($reference),
        fn ($row) => $row->kind === 'status_changed',
    ));
    expect($rows)->toHaveCount(1)
        ->and($rows[0]->status)->toBe('pending')
        ->and($rows[0]->lastError)->toContain('the listener is down');
});
