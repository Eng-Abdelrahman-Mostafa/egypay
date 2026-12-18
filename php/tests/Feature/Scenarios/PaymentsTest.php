<?php

declare(strict_types=1);

use Egypay\Checkout\CheckoutRequest;
use Egypay\Drivers\FakeGateway;
use Egypay\Events\AmountMismatch;
use Egypay\Events\PaymentRefunded;
use Egypay\Events\PaymentStatusChanged;
use Egypay\Events\PaymentSucceeded;
use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\RefundRequest;
use Egypay\Money\Money;
use Egypay\OperationStatus;
use Egypay\Payments;
use Egypay\PaymentStatus;
use Egypay\Store\Store;
use Egypay\Tests\Support\Runtime;
use Illuminate\Support\Carbon;

beforeEach(fn () => Runtime::boot());
afterEach(fn () => Runtime::shutdown());

/** A paid payment of `$amount`: checked out, reported paid, synced. */
function paidPayment(Payments $payments, FakeGateway $fake, int $amount): string
{
    $reference = $payments->checkout('fake', CheckoutRequest::make(Money::egp($amount)))->payment->reference;
    $fake->setStatus($reference, PaymentStatus::Paid);
    expect($payments->sync($reference)->status)->toBe(PaymentStatus::Paid);

    return $reference;
}

scenario('S-PAY-001', 'Checkout stores a pending payment with its action and history', function () {
    $fake = Runtime::fake();
    $payments = Runtime::payments();
    $started = $payments->checkout('fake', CheckoutRequest::make(Money::egp(15000))->description('Course')->metadata('order_id', 42));
    $reference = $started->payment->reference;
    expect($started->replayed)->toBeFalse()
        ->and($started->payment->status)->toBe(PaymentStatus::Pending)
        ->and($reference)->toStartWith('pay_')
        ->and($started->payment->providerReference)->toBe("fake_{$reference}")
        ->and($started->payment->metadata['order_id'])->toBe(42)
        ->and($started->toFrontend()['link'])->toBe("https://fake.egypay.test/checkout/{$reference}");

    // The webhook and return URLs default to egypay's routes.
    $sent = $fake->checkouts()[0];
    expect($sent->webhookUrl)->toBe('https://shop.test/egypay/webhooks/fake')
        ->and($sent->returnUrl)->toBe('https://shop.test/egypay/return/fake');

    $found = $payments->findOrFail($reference);
    expect($found->amount->equals(Money::egp(15000)))->toBeTrue();
    $history = $payments->history($reference);
    expect($history)->toHaveCount(1)
        ->and($history[0]->toStatus)->toBe('pending')
        ->and($history[0]->source)->toBe('checkout');
    Runtime::fails('not_found', fn () => $payments->findOrFail('pay_missing'));
});

scenario('S-PAY-002', 'Idempotency keys replay, conflict, and allow a retry only after a clear refusal', function () {
    $fake = Runtime::fake();
    $payments = Runtime::payments();
    $request = fn () => CheckoutRequest::make(Money::egp(9900))->idempotencyKey('order-1');

    $first = $payments->checkout('fake', $request());
    $again = $payments->checkout('fake', $request());
    expect($again->replayed)->toBeTrue()
        ->and($again->payment->reference)->toBe($first->payment->reference)
        ->and($again->checkout->action->toArray())->toBe($first->checkout->action->toArray());
    $fake->assertCheckoutCount(1);

    $conflict = Runtime::fails('idempotency_conflict', fn () => $payments->checkout('fake', CheckoutRequest::make(Money::egp(10000))->idempotencyKey('order-1')));
    expect($conflict->details['key'])->toBe('order-1');

    // A clear refusal leaves a failed row; the same key can try again.
    $fake->failNext(EgypayException::provider('fake', 422, null, 'refused'));
    Runtime::fails('provider', fn () => $payments->checkout('fake', CheckoutRequest::make(Money::egp(1000))->idempotencyKey('order-2')));
    $failedRow = (array) Store::table('payment_transactions')->where('idempotency_key', 'order-2')->first();
    expect($failedRow['status'])->toBe('failed');
    $retried = $payments->checkout('fake', CheckoutRequest::make(Money::egp(1000))->idempotencyKey('order-2'));
    expect($retried->replayed)->toBeFalse()
        ->and($retried->payment->status)->toBe(PaymentStatus::Pending);

    // A server error may hide a payment the provider created: the row stays pending and the key
    // is not retried.
    $fake->failNext(EgypayException::provider('fake', 502, null, 'bad gateway'));
    Runtime::fails('provider', fn () => $payments->checkout('fake', CheckoutRequest::make(Money::egp(1000))->idempotencyKey('order-3')));
    $pendingRow = (array) Store::table('payment_transactions')->where('idempotency_key', 'order-3')->first();
    expect($pendingRow['status'])->toBe('pending');
    $calls = count($fake->checkouts());
    Runtime::fails('invalid_state', fn () => $payments->checkout('fake', CheckoutRequest::make(Money::egp(1000))->idempotencyKey('order-3')));
    expect($fake->checkouts())->toHaveCount($calls);

    Runtime::fails('invalid_request', fn () => $payments->checkout('fake', CheckoutRequest::make(Money::egp(1000))->reference($first->payment->reference)));
});

scenario('S-PAY-003', 'Inquiries settle with events and never move a payment backwards', function () {
    $fake = Runtime::fake();
    $payments = Runtime::payments();
    $reference = paidPayment($payments, $fake, 5000);
    expect(Runtime::dispatched(PaymentSucceeded::class))->toHaveCount(1);
    $changes = array_filter(Runtime::dispatched(PaymentStatusChanged::class), fn (PaymentStatusChanged $event) => $event->from === PaymentStatus::Pending && $event->to === PaymentStatus::Paid);
    expect($changes)->toHaveCount(1)
        ->and($payments->findOrFail($reference)->paidAt)->not->toBeNull();

    $fake->setStatus($reference, PaymentStatus::Failed);
    expect($payments->sync($reference)->status)->toBe(PaymentStatus::Paid)
        ->and(Runtime::dispatched(PaymentSucceeded::class))->toHaveCount(1)
        ->and($payments->history($reference))->toHaveCount(2);
});

scenario('S-PAY-004', 'A different amount is recorded and never settled', function () {
    $fake = Runtime::fake();
    $payments = Runtime::payments();
    $reference = $payments->checkout('fake', CheckoutRequest::make(Money::egp(50000)))->payment->reference;
    $fake->setStatus($reference, PaymentStatus::Paid);
    $fake->setAmount($reference, Money::egp(100));
    $payment = $payments->sync($reference);
    expect($payment->status)->toBe(PaymentStatus::Pending)
        ->and($payment->lastError)->toContain('amount mismatch');
    $mismatches = Runtime::dispatched(AmountMismatch::class);
    expect($mismatches)->toHaveCount(1)
        ->and($mismatches[0]->expected->equals(Money::egp(50000)))->toBeTrue()
        ->and($mismatches[0]->received?->equals(Money::egp(100)))->toBeTrue()
        ->and(Runtime::dispatched(PaymentSucceeded::class))->toBeEmpty();
    $history = $payments->history($reference);
    expect(end($history)->note)->toContain('amount mismatch');
});

scenario('S-PAY-005', 'Refunds are reserved, bounded, idempotent and tracked', function () {
    $fake = Runtime::fake();
    $payments = Runtime::payments();
    $reference = paidPayment($payments, $fake, 10000);

    $first = $payments->refund($reference, new RefundRequest(Money::egp(3000), null, 'r-1'));
    expect($first->status)->toBe('succeeded');
    $payment = $payments->findOrFail($reference);
    expect($payment->status)->toBe(PaymentStatus::PartiallyRefunded)
        ->and($payment->refunded->minor)->toBe(3000);
    $fake->assertRefunded($reference, Money::egp(3000));

    $again = $payments->refund($reference, new RefundRequest(Money::egp(3000), null, 'r-1'));
    expect($again->id)->toBe($first->id)
        ->and($fake->refunds())->toHaveCount(1);
    Runtime::fails('idempotency_conflict', fn () => $payments->refund($reference, new RefundRequest(Money::egp(3100), null, 'r-1')));
    Runtime::fails('refund_exceeds_paid', fn () => $payments->refund($reference, new RefundRequest(Money::egp(7001))));
    Runtime::fails('invalid_request', fn () => $payments->refund($reference, new RefundRequest(Money::of(100, 'USD'))));

    $payments->refund($reference, new RefundRequest(Money::egp(2000)));
    $payment = $payments->findOrFail($reference);
    expect($payment->status)->toBe(PaymentStatus::PartiallyRefunded)
        ->and($payment->refunded->minor)->toBe(5000);

    $payments->refund($reference, new RefundRequest(Money::egp(5000)));
    $payment = $payments->findOrFail($reference);
    expect($payment->status)->toBe(PaymentStatus::Refunded)
        ->and($payment->refundable()->minor)->toBe(0)
        ->and($payments->refunds($reference))->toHaveCount(3)
        ->and(Runtime::dispatched(PaymentRefunded::class))->toHaveCount(3);

    Runtime::fails('invalid_state', fn () => $payments->refund($reference, new RefundRequest(Money::egp(1))));
});

scenario('S-PAY-006', 'A refund the provider refuses releases its reservation', function () {
    $fake = Runtime::fake();
    $payments = Runtime::payments();
    $reference = paidPayment($payments, $fake, 10000);
    $fake->failNext(EgypayException::provider('fake', 400, 'refund_rejected', 'rejected'));
    Runtime::fails('provider', fn () => $payments->refund($reference, new RefundRequest(Money::egp(10000))));
    expect($payments->refunds($reference)[0]->status)->toBe('failed');
    $payments->refund($reference, new RefundRequest(Money::egp(10000)));
    expect($payments->findOrFail($reference)->status)->toBe(PaymentStatus::Refunded);
});

scenario('S-PAY-007', 'Void, capture, cancel and manual marks follow the status machine', function () {
    $fake = Runtime::fake();
    $payments = Runtime::payments();

    $open = $payments->checkout('fake', CheckoutRequest::make(Money::egp(1000)))->payment->reference;
    Runtime::fails('invalid_state', fn () => $payments->void($open));
    Runtime::fails('invalid_state', fn () => $payments->capture($open));
    $cancelled = $payments->cancel($open);
    expect($cancelled->status)->toBe(PaymentStatus::Cancelled)
        ->and($cancelled->cancelledAt)->not->toBeNull();

    $authorized = $payments->checkout('fake', CheckoutRequest::make(Money::egp(2000)))->payment->reference;
    $fake->setStatus($authorized, PaymentStatus::Authorized);
    $payments->sync($authorized);
    expect($payments->capture($authorized)->status)->toBe(PaymentStatus::Paid)
        ->and($payments->void($authorized)->status)->toBe(PaymentStatus::Voided)
        ->and($fake->voids())->toBe([$authorized]);

    $manual = $payments->checkout('fake', CheckoutRequest::make(Money::egp(3000)))->payment->reference;
    expect($payments->mark($manual, PaymentStatus::Paid, 'paid at the branch')->status)->toBe(PaymentStatus::Paid);
    $history = $payments->history($manual);
    $last = end($history);
    expect($last->note)->toBe('paid at the branch')
        ->and($last->source)->toBe('manual');
    Runtime::fails('invalid_state', fn () => $payments->mark($manual, PaymentStatus::Pending, 'undo'));
});

scenario('S-PAY-008', 'Reconcile inquires stale open payments only', function () {
    $fake = Runtime::fake();
    $payments = Runtime::payments();
    $a = $payments->checkout('fake', CheckoutRequest::make(Money::egp(1000)))->payment->reference;
    $b = $payments->checkout('fake', CheckoutRequest::make(Money::egp(2000)))->payment->reference;
    $fake->setStatus($a, PaymentStatus::Paid);
    $fake->setStatus($b, PaymentStatus::Expired);

    expect($payments->reconcile(15 * 60, 100)->checked)->toBe(0);

    Carbon::setTestNow(Carbon::now()->addMinutes(20));
    try {
        $report = $payments->reconcile(15 * 60, 100);
    } finally {
        Carbon::setTestNow();
    }
    expect([$report->checked, $report->changed])->toBe([2, 2])
        ->and($payments->findOrFail($a)->status)->toBe(PaymentStatus::Paid)
        ->and($payments->findOrFail($b)->status)->toBe(PaymentStatus::Expired);
});

scenario('S-PAY-009', 'An ambiguous refund failure keeps the reservation until the provider confirms', function () {
    $fake = Runtime::fake();
    $payments = Runtime::payments();
    $reference = paidPayment($payments, $fake, 10000);
    $fake->failNext(EgypayException::http('fake', 'timed out', true, true));
    Runtime::fails('http', fn () => $payments->refund($reference, new RefundRequest(Money::egp(10000), null, 'r-timeout')));
    expect($payments->refunds($reference)[0]->status)->toBe('pending');

    Runtime::fails('refund_exceeds_paid', fn () => $payments->refund($reference, new RefundRequest(Money::egp(100))));

    expect($payments->completeRefund('r-timeout', OperationStatus::Succeeded)->status)->toBe('succeeded')
        ->and($payments->findOrFail($reference)->status)->toBe(PaymentStatus::Refunded);
});

scenario('S-PAY-010', 'A refund an inquiry already counted is not counted twice', function () {
    $fake = Runtime::fake();
    $payments = Runtime::payments();
    $reference = paidPayment($payments, $fake, 10000);
    $fake->failNext(EgypayException::http('fake', 'timed out', true, true));
    Runtime::fails('http', fn () => $payments->refund($reference, new RefundRequest(Money::egp(3000), null, 'r-late')));
    $fake->recordRefund($reference, Money::egp(3000));
    $synced = $payments->sync($reference);
    expect($synced->status)->toBe(PaymentStatus::PartiallyRefunded)
        ->and($synced->refunded->minor)->toBe(3000);

    $payments->completeRefund('r-late', OperationStatus::Succeeded);
    $payment = $payments->findOrFail($reference);
    expect($payment->refunded->minor)->toBe(3000)
        ->and($payment->status)->toBe(PaymentStatus::PartiallyRefunded);
});

scenario('S-PAY-011', 'Provider calls are refused inside a database transaction', function () {
    $fake = Runtime::fake();
    Runtime::fails('framework', fn () => Store::transaction(fn () => Runtime::payments()->checkout('fake', CheckoutRequest::make(Money::egp(10000)))));
    expect($fake->checkouts())->toBeEmpty();

    Runtime::payments()->checkout('fake', CheckoutRequest::make(Money::egp(10000)));
    expect($fake->checkouts())->toHaveCount(1);
});
