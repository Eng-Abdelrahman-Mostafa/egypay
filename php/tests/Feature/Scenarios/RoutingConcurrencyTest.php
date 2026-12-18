<?php

declare(strict_types=1);

use Egypay\Checkout\CheckoutRequest;
use Egypay\Drivers\FakeGateway;
use Egypay\Money\Money;
use Egypay\PaymentStatus;
use Egypay\Routing\Selection;
use Egypay\Tests\Support\Parallel;
use Egypay\Tests\Support\Runtime;
use Illuminate\Support\Carbon;

/*
 * Two attempts of one intent paid at once, each delivery in its own OS process against a fresh
 * MySQL or Postgres database; reported once it passed on both engines.
 */

afterEach(function () {
    Carbon::setTestNow();
    Parallel::reset();
    Runtime::shutdown();
});

test('S-CONC-009: Two paid attempts of one intent pay it once; the other is flagged', function (string $engine) {
    Parallel::requireEngine($engine);
    Parallel::reset();
    $connection = Runtime::boot([
        'EGYPAY_DRIVERS' => 'backup',
        'EGYPAY_BACKUP_DRIVER' => 'fake',
        'EGYPAY_BACKUP_SECRET' => FakeGateway::TEST_SECRET,
    ], $engine);
    Runtime::fake('fake');
    Runtime::fake('backup');
    $payments = Runtime::payments();
    $intent = $payments->createIntent(CheckoutRequest::make(Money::egp(7000)));
    $first = $payments->execute($intent->reference, Selection::of('fake'));
    $second = $payments->execute($intent->reference, Selection::of('backup'));

    // 8 paid webhooks per attempt, 16 processes released together.
    $operations = [];
    foreach (['fake' => $first, 'backup' => $second] as $gateway => $started) {
        $request = FakeGateway::paidWebhook($started->payment->reference, Money::egp(7000));
        for ($i = 0; $i < 8; $i++) {
            $operations[] = Parallel::webhook($gateway, $request, ['fake', 'backup']);
        }
    }
    $results = Parallel::run($connection, $operations);
    expect(array_column($results, 'status'))->toHaveCount(16)->each->toBe(200);

    $attempts = $payments->attempts($intent->reference);
    expect($attempts)->toHaveCount(2);
    foreach ($attempts as $attempt) {
        expect($attempt->status)->toBe(PaymentStatus::Paid);
    }
    $paid = $payments->intent($intent->reference);
    expect($paid->status)->toBe('paid')
        ->and($paid->paidTransactionId)->not->toBeNull();
    $flagged = array_values(array_filter($attempts, fn ($attempt) => $attempt->needsReview));
    expect($flagged)->toHaveCount(1)
        ->and($flagged[0]->id)->not->toBe($paid->paidTransactionId);
    Parallel::passedOn('S-CONC-009', $engine);
})->with(Parallel::ENGINES);
