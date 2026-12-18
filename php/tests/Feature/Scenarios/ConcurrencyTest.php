<?php

declare(strict_types=1);

use Egypay\Checkout\CheckoutRequest;
use Egypay\Drivers\FakeGateway;
use Egypay\Events\PaymentStatusChanged;
use Egypay\Events\PaymentSucceeded;
use Egypay\Events\WebhookRejected;
use Egypay\Gateway\IncomingRequest;
use Egypay\Gateway\RefundRequest;
use Egypay\Money\Money;
use Egypay\PaymentStatus;
use Egypay\Tests\Support\Parallel;
use Egypay\Tests\Support\Runtime;
use Egypay\Webhooks\Webhooks;
use Illuminate\Support\Carbon;
use Illuminate\Support\Facades\DB;

/*
 * Concurrency: every operation runs in its own OS process (tests/Support/worker.php) against a
 * fresh MySQL or Postgres database; a scenario is reported once it passed on both engines.
 */

/** Boot on `$engine` (skipped, or failed under EGYPAY_TEST_STRICT, without its server). @param  array<string, string>  $env */
function concurrent(string $engine, array $env = []): string
{
    Parallel::requireEngine($engine);
    Parallel::reset();

    return Runtime::boot($env, $engine);
}

function startOn(int $minor, string $provider = 'fake'): string
{
    return Runtime::payments()->checkout($provider, CheckoutRequest::make(Money::egp($minor)))->payment->reference;
}

function paidSigned(string $reference, int $minor, string $eventId, string $status = 'paid'): IncomingRequest
{
    return FakeGateway::webhook(FakeGateway::TEST_SECRET, ['event_id' => $eventId, 'reference' => $reference, 'status' => $status, 'amount_minor' => $minor, 'currency' => 'EGP']);
}

function transitionsTo(int $id, string $status): int
{
    return DB::table('payment_transaction_events')->where('payment_transaction_id', $id)
        ->where('to_status', $status)->where('from_status', '!=', $status)->count();
}

function outboxRows(int $id, string $kind): int
{
    return DB::table('payment_outbox')->where('payment_transaction_id', $id)->where('kind', $kind)->count();
}

/** @param  list<array<string, mixed>>  $results */
function allAnswered200(array $results): void
{
    expect(array_column($results, 'status'))->each->toBe(200)
        ->and(count(array_column($results, 'status')))->toBe(count($results));
}

afterEach(function () {
    Carbon::setTestNow();
    Parallel::reset();
    Runtime::shutdown();
});

test('S-CONC-001: Identical webhooks delivered in parallel settle once', function (string $engine) {
    $connection = concurrent($engine);
    Runtime::fake();
    $reference = startOn(12000);
    $request = FakeGateway::paidWebhook($reference, Money::egp(12000));

    allAnswered200(Parallel::run($connection, array_fill(0, 12, Parallel::webhook('fake', $request))));
    $payment = Runtime::payments()->findOrFail($reference);
    expect($payment->status)->toBe(PaymentStatus::Paid)
        ->and(transitionsTo($payment->id, 'paid'))->toBe(1)
        ->and(outboxRows($payment->id, 'status_changed'))->toBe(1)
        ->and(Parallel::dispatched(PaymentSucceeded::class))->toBe(1)
        ->and(DB::table('payment_webhook_receipts')->count())->toBe(1);
    Parallel::passedOn('S-CONC-001', $engine);
})->with(Parallel::ENGINES);

test('S-CONC-002: Distinct events racing to paid, with an inquiry, settle once', function (string $engine) {
    $connection = concurrent($engine);
    Runtime::fake();
    $reference = startOn(13000);
    $operations = [Parallel::sync($reference, 'paid')];
    foreach (range(0, 11) as $n) {
        $operations[] = Parallel::webhook('fake', paidSigned($reference, 13000, "evt_{$n}"));
    }

    allAnswered200(Parallel::run($connection, $operations));
    $payment = Runtime::payments()->findOrFail($reference);
    expect($payment->status)->toBe(PaymentStatus::Paid)
        ->and(transitionsTo($payment->id, 'paid'))->toBe(1)
        ->and(outboxRows($payment->id, 'status_changed'))->toBe(1)
        ->and(Parallel::dispatched(PaymentSucceeded::class))->toBe(1);
    Parallel::passedOn('S-CONC-002', $engine);
})->with(Parallel::ENGINES);

test('S-CONC-003: Out-of-order webhooks never move a payment backwards', function (string $engine) {
    concurrent($engine);
    Runtime::fake();
    $reference = startOn(14000);
    $webhooks = new Webhooks(Runtime::payments());
    foreach ([['paid', 1], ['pending', 2], ['failed', 3]] as [$status, $n]) {
        expect($webhooks->handle('fake', paidSigned($reference, 14000, "evt_{$status}_{$n}", $status))->status)->toBe(200);
    }
    expect(Runtime::payments()->findOrFail($reference)->status)->toBe(PaymentStatus::Paid)
        ->and(Runtime::dispatched(PaymentStatusChanged::class))->toHaveCount(1);
    Parallel::passedOn('S-CONC-003', $engine);
})->with(Parallel::ENGINES);

test('S-CONC-004: Forged webhooks are rejected and never stored', function (string $engine) {
    $connection = concurrent($engine);
    Runtime::fake();
    $reference = startOn(15000);
    $body = ['reference' => $reference, 'status' => 'paid', 'amount_minor' => 15000, 'currency' => 'EGP'];
    $forged = FakeGateway::webhook('not-the-secret', $body);
    $tampered = FakeGateway::paidWebhook($reference, Money::egp(100));
    $tampered->body = json_encode($body, JSON_THROW_ON_ERROR);
    $unsigned = IncomingRequest::post(json_encode($body, JSON_THROW_ON_ERROR))->header('content-type', 'application/json');
    $garbage = IncomingRequest::post(json_encode($body, JSON_THROW_ON_ERROR))->header(FakeGateway::SIGNATURE_HEADER, 'zz');

    $results = Parallel::run($connection, array_map(fn ($request) => Parallel::webhook('fake', $request), [$forged, $tampered, $unsigned, $garbage]));
    expect(array_column($results, 'status'))->toBe([401, 401, 401, 401])
        ->and(DB::table('payment_webhook_receipts')->count())->toBe(0)
        ->and(Runtime::payments()->findOrFail($reference)->status)->toBe(PaymentStatus::Pending)
        ->and(Parallel::dispatched(WebhookRejected::class))->toBe(4)
        ->and(Parallel::dispatched(PaymentSucceeded::class))->toBe(0);
    Parallel::passedOn('S-CONC-004', $engine);
})->with(Parallel::ENGINES);

test("S-CONC-005: A webhook for another gateway's payment is ignored", function (string $engine) {
    $connection = concurrent($engine, ['EGYPAY_DRIVERS' => 'backup', 'EGYPAY_BACKUP_DRIVER' => 'fake', 'EGYPAY_BACKUP_SECRET' => FakeGateway::TEST_SECRET]);
    Runtime::fake('fake');
    Runtime::fake('backup');
    $reference = startOn(16000);

    $results = Parallel::run($connection, array_fill(0, 4, Parallel::webhook('backup', FakeGateway::paidWebhook($reference, Money::egp(16000)), ['fake', 'backup'])));
    allAnswered200($results);
    expect(Runtime::payments()->findOrFail($reference)->status)->toBe(PaymentStatus::Pending);
    Parallel::passedOn('S-CONC-005', $engine);
})->with(Parallel::ENGINES);

test('S-CONC-006: The single callback URL identifies the gateway by signature', function (string $engine) {
    concurrent($engine, ['EGYPAY_DRIVERS' => 'backup', 'EGYPAY_BACKUP_DRIVER' => 'fake', 'EGYPAY_BACKUP_SECRET' => 'backup-secret', 'EGYPAY_CALLBACK_GATEWAYS' => 'fake,backup']);
    Runtime::fake('fake');
    Runtime::fake('backup');
    $reference = startOn(17000, 'backup');
    $body = ['reference' => $reference, 'status' => 'paid', 'amount_minor' => 17000, 'currency' => 'EGP'];
    $webhooks = new Webhooks(Runtime::payments());

    expect($webhooks->handleAny(FakeGateway::webhook(FakeGateway::TEST_SECRET, $body))->status)->toBe(200)
        ->and(Runtime::payments()->findOrFail($reference)->status)->toBe(PaymentStatus::Pending)
        ->and($webhooks->handleAny(FakeGateway::webhook('nobody', $body))->status)->toBe(401)
        ->and($webhooks->handleAny(FakeGateway::webhook('backup-secret', $body))->status)->toBe(200)
        ->and(Runtime::payments()->findOrFail($reference)->status)->toBe(PaymentStatus::Paid);
    Parallel::passedOn('S-CONC-006', $engine);
})->with(Parallel::ENGINES);

test('S-CONC-007: Parallel webhooks and inquiries settle exactly once (own pool)', function (string $engine) {
    $connection = concurrent($engine);
    Runtime::fake();
    $reference = startOn(50000);
    $operations = [];
    foreach (range(0, 15) as $n) {
        $operations[] = match ($n % 3) {
            0 => Parallel::webhook('fake', FakeGateway::paidWebhook($reference, Money::egp(50000))),
            1 => Parallel::webhook('fake', paidSigned($reference, 50000, "evt_{$n}")),
            default => Parallel::sync($reference, 'paid'),
        };
    }

    allAnswered200(Parallel::run($connection, $operations));
    $payment = Runtime::payments()->findOrFail($reference);
    expect($payment->status)->toBe(PaymentStatus::Paid)
        ->and(transitionsTo($payment->id, 'paid'))->toBe(1)
        ->and(outboxRows($payment->id, 'status_changed'))->toBe(1)
        ->and(Parallel::dispatched(PaymentSucceeded::class))->toBe(1);
    Parallel::passedOn('S-CONC-007', $engine);
})->with(Parallel::ENGINES);

test('S-CONC-008: Parallel refunds never exceed the payment', function (string $engine) {
    $connection = concurrent($engine);
    $fake = Runtime::fake();
    $reference = startOn(10000);
    $fake->setStatus($reference, PaymentStatus::Paid);
    Runtime::payments()->sync($reference);

    $operations = array_map(fn (int $n) => Parallel::refund($reference, 3000, "refund-{$n}"), range(0, 15));
    $results = Parallel::run($connection, $operations);
    $succeeded = array_filter($results, fn (array $result) => ($result['ok'] ?? false) === true);
    $losers = array_values(array_filter($results, fn (array $result) => ($result['ok'] ?? false) !== true));
    $payment = Runtime::payments()->findOrFail($reference);
    expect($succeeded)->toHaveCount(3)
        ->and(array_map(fn (array $result) => $result['error'] ?? json_encode($result), $losers))->toBe(array_fill(0, 13, 'refund_exceeds_paid'))
        ->and($payment->refunded->minor)->toBe(9000)
        ->and($payment->status)->toBe(PaymentStatus::PartiallyRefunded);
    Parallel::passedOn('S-CONC-008', $engine);
})->with(Parallel::ENGINES);

/** S-DB-001 / S-DB-002: the whole flow on one server engine. */
function serverFlow(object $test, string $engine): void
{
    concurrent($engine);
    $fake = Runtime::fake();
    $payments = Runtime::payments();
    $started = $payments->checkout('fake', CheckoutRequest::make(Money::egp(12000))->idempotencyKey('pg-1'));
    $reference = $started->payment->reference;
    expect($payments->checkout('fake', CheckoutRequest::make(Money::egp(12000))->idempotencyKey('pg-1'))->replayed)->toBeTrue();

    $webhook = FakeGateway::paidWebhook($reference, Money::egp(12000));
    $server = ['CONTENT_TYPE' => 'application/json'];
    foreach ($webhook->headers as $name => $value) {
        $server['HTTP_'.strtoupper(str_replace('-', '_', $name))] = $value;
    }
    foreach ([1, 2] as $_) {
        $test->call('POST', '/egypay/webhooks/fake', [], [], [], $server, $webhook->body)->assertStatus(200);
    }
    expect($payments->findOrFail($reference)->status)->toBe(PaymentStatus::Paid);

    $fake->setStatus($reference, PaymentStatus::Paid);
    $payments->refund($reference, new RefundRequest(Money::egp(10000)));
    Runtime::fails('refund_exceeds_paid', fn () => $payments->refund($reference, new RefundRequest(Money::egp(2001))));
    $payment = $payments->findOrFail($reference);
    expect($payment->status)->toBe(PaymentStatus::PartiallyRefunded)
        ->and($payment->refunded->minor)->toBe(10000)
        ->and($payments->history($reference))->toHaveCount(3);

    Carbon::setTestNow(Carbon::now()->addMinutes(30));
    $open = startOn(500);
    $fake->setStatus($open, PaymentStatus::Expired);
    Carbon::setTestNow(Carbon::now()->addMinutes(30));
    $report = $payments->reconcile(15 * 60, 10);
    Carbon::setTestNow();
    expect([$report->checked, $report->changed])->toBe([1, 1]);
}

scenario('S-DB-001', 'Payments, refunds, webhooks and reconcile on PostgreSQL', fn () => serverFlow($this, 'postgres'));

scenario('S-DB-002', 'Payments, refunds, webhooks and reconcile on MySQL', fn () => serverFlow($this, 'mysql'));
