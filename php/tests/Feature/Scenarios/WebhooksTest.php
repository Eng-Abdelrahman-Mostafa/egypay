<?php

declare(strict_types=1);

use Egypay\Checkout\CheckoutRequest;
use Egypay\Drivers\FakeGateway;
use Egypay\Events\AmountMismatch;
use Egypay\Events\PaymentRefunded;
use Egypay\Events\PaymentSucceeded;
use Egypay\Events\WebhookReceived;
use Egypay\Events\WebhookRejected;
use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\IncomingRequest;
use Egypay\Gateway\RefundRequest;
use Egypay\Money\Money;
use Egypay\PaymentStatus;
use Egypay\Tests\Support\Runtime;
use Illuminate\Support\Carbon;
use Illuminate\Support\Facades\DB;
use Illuminate\Testing\TestResponse;

beforeEach(fn () => Runtime::boot());
afterEach(function () {
    Carbon::setTestNow();
    Runtime::shutdown();
});

/** Send an incoming request (headers and raw body) to a route. */
function sendWebhook(object $test, string $uri, IncomingRequest $request, string $method = 'POST'): TestResponse
{
    $server = [];
    foreach ($request->headers as $name => $value) {
        $key = strtoupper(str_replace('-', '_', $name));
        $server[in_array($key, ['CONTENT_TYPE', 'CONTENT_LENGTH'], true) ? $key : "HTTP_{$key}"] = $value;
    }

    return $test->call($method, $uri, [], [], [], $server, $request->body);
}

function startPayment(int $amount): string
{
    return Runtime::payments()->checkout('fake', CheckoutRequest::make(Money::egp($amount)))->payment->reference;
}

function statusOf(string $reference): PaymentStatus
{
    return Runtime::payments()->findOrFail($reference)->status;
}

/** @return list<array{0: string, 1: int}> (status, attempts) of every receipt */
function receipts(): array
{
    return DB::table('payment_webhook_receipts')->orderBy('id')->get()
        ->map(fn ($row) => [(string) $row->status, (int) $row->attempts])->all();
}

scenario('S-WH-001', 'A signed webhook settles once and replays are acknowledged', function () {
    Runtime::fake();
    $reference = startPayment(25000);

    sendWebhook($this, '/egypay/webhooks/fake', FakeGateway::paidWebhook($reference, Money::egp(25000)))->assertStatus(200);
    expect(statusOf($reference))->toBe(PaymentStatus::Paid)
        ->and(Runtime::dispatched(PaymentSucceeded::class))->toHaveCount(1);

    sendWebhook($this, '/egypay/webhooks/fake', FakeGateway::paidWebhook($reference, Money::egp(25000)))->assertStatus(200);
    $duplicates = array_filter(Runtime::dispatched(WebhookReceived::class), fn (WebhookReceived $event) => $event->duplicate);
    expect(Runtime::dispatched(PaymentSucceeded::class))->toHaveCount(1)
        ->and($duplicates)->not->toBeEmpty()
        ->and(receipts())->toBe([['processed', 1]]);

    sendWebhook($this, '/egypay/webhooks/fake', FakeGateway::paidWebhook($reference, Money::egp(25000)), 'GET')->assertStatus(200);
});

scenario('S-WH-002', 'Forged, unsigned and unknown-driver webhooks are refused', function () {
    Runtime::fake();
    $reference = startPayment(10000);
    $body = ['event_id' => 'e1', 'reference' => $reference, 'status' => 'paid', 'amount_minor' => 10000, 'currency' => 'EGP'];

    $this->postJson('/egypay/webhooks/fake', $body)->assertStatus(401);
    sendWebhook($this, '/egypay/webhooks/fake', FakeGateway::webhook('not-the-secret', $body))->assertStatus(401);
    $signed = FakeGateway::paidWebhook($reference, Money::egp(10000));
    $tampered = clone $signed;
    $tampered->body = str_replace('10000', '1', $signed->body);
    sendWebhook($this, '/egypay/webhooks/fake', $tampered)->assertStatus(401);
    sendWebhook($this, '/egypay/webhooks/nope', $signed)->assertStatus(404);
    sendWebhook($this, '/egypay/webhooks/paymob', $signed)->assertStatus(401);

    $rejected = Runtime::dispatched(WebhookRejected::class);
    $invalid = array_filter($rejected, fn (WebhookRejected $event) => $event->reason === 'invalid signature' && $event->status === 401);
    expect(statusOf($reference))->toBe(PaymentStatus::Pending)
        ->and(receipts())->toBeEmpty()
        ->and($rejected)->toHaveCount(5)
        ->and($invalid)->not->toBeEmpty()
        ->and(Runtime::dispatched(PaymentSucceeded::class))->toBeEmpty();
});

scenario('S-WH-003', 'Amounts must match; unknown payments are acknowledged and ignored', function () {
    Runtime::fake();
    $reference = startPayment(30000);

    sendWebhook($this, '/egypay/webhooks/fake', FakeGateway::paidWebhook($reference, Money::egp(300)))->assertStatus(200);
    expect(statusOf($reference))->toBe(PaymentStatus::Pending)
        ->and(Runtime::dispatched(AmountMismatch::class))->toHaveCount(1);

    $noAmount = FakeGateway::webhook(FakeGateway::TEST_SECRET, ['event_id' => 'e-no-amount', 'reference' => $reference, 'status' => 'paid']);
    sendWebhook($this, '/egypay/webhooks/fake', $noAmount)->assertStatus(200);
    $missing = array_filter(Runtime::dispatched(AmountMismatch::class), fn (AmountMismatch $event) => $event->received === null);
    expect(statusOf($reference))->toBe(PaymentStatus::Pending)
        ->and($missing)->toHaveCount(1);

    sendWebhook($this, '/egypay/webhooks/fake', FakeGateway::paidWebhook('pay_unknown', Money::egp(100)))->assertStatus(200);
    $stored = receipts();
    expect(end($stored)[0])->toBe('ignored');
});

scenario('S-WH-004', 'Refund webhooks take the refunded total from the provider', function () {
    $fake = Runtime::fake();
    $payments = Runtime::payments();
    $reference = startPayment(10000);
    sendWebhook($this, '/egypay/webhooks/fake', FakeGateway::paidWebhook($reference, Money::egp(10000)))->assertStatus(200);
    $fake->setStatus($reference, PaymentStatus::Paid);
    $payments->refund($reference, new RefundRequest(Money::egp(3000)));

    $event = FakeGateway::webhook(FakeGateway::TEST_SECRET, ['event_id' => 'r1', 'kind' => 'refund', 'reference' => $reference, 'status' => 'refunded', 'amount_minor' => 3000, 'currency' => 'EGP']);
    sendWebhook($this, '/egypay/webhooks/fake', $event)->assertStatus(200);
    $payment = $payments->findOrFail($reference);
    expect($payment->status)->toBe(PaymentStatus::PartiallyRefunded)
        ->and($payment->refunded->minor)->toBe(3000)
        ->and(Runtime::dispatched(PaymentRefunded::class))->toHaveCount(1);
});

scenario('S-WH-005', 'Queued processing; failed receipts are retried by the command', function () {
    Runtime::configure(['EGYPAY_WEBHOOK_QUEUE' => 'true']);
    $fake = Runtime::fake();
    $reference = startPayment(4000);
    sendWebhook($this, '/egypay/webhooks/fake', FakeGateway::paidWebhook($reference, Money::egp(4000)))->assertStatus(200);
    expect(statusOf($reference))->toBe(PaymentStatus::Paid);

    $fake->failNext(EgypayException::http('fake', 'connection reset', false, true));
    $event = FakeGateway::webhook(FakeGateway::TEST_SECRET, ['event_id' => 'r-down', 'kind' => 'refund', 'reference' => $reference, 'status' => 'refunded']);
    sendWebhook($this, '/egypay/webhooks/fake', $event);
    $stored = receipts();
    expect(end($stored)[0])->toBe('failed');

    Carbon::setTestNow(Carbon::now()->addMinutes(5));
    $this->artisan('egypay:webhooks:retry', ['--older-than' => 1])
        ->expectsOutputToContain('1 retried, 1 processed')
        ->assertSuccessful();
    $stored = receipts();
    expect(end($stored)[0])->toBe('processed');
});

scenario('S-WH-006', 'The return route inquires and never settles from the query', function () {
    $fake = Runtime::fake();
    $reference = startPayment(6000);

    $uri = "/egypay/return/fake?reference={$reference}&status=paid";
    $this->get($uri)->assertStatus(303)->assertRedirect("/pending?reference={$reference}&status=pending");
    expect(statusOf($reference))->toBe(PaymentStatus::Pending)
        ->and($fake->inquiries())->toBe([$reference]);

    $fake->setStatus($reference, PaymentStatus::Paid);
    $this->get($uri)->assertRedirect("/paid?reference={$reference}&status=paid");
    expect(statusOf($reference))->toBe(PaymentStatus::Paid);

    $failed = startPayment(1000);
    $fake->setStatus($failed, PaymentStatus::Failed);
    $this->get("/egypay/return/fake?reference={$failed}")->assertRedirect("/failed?reference={$failed}&status=failed");
    $this->get('/egypay/return/fake?reference=pay_nobody')->assertRedirect('/pending?status=unknown');
});

scenario('S-WH-007', 'The status route is on by default and can be switched off', function () {
    Runtime::fake();
    $reference = startPayment(7000);
    $response = $this->get("/egypay/transactions/{$reference}");
    $response->assertStatus(200);
    // Symfony always marks a response without `public` as `private`; `no-store` is what counts.
    expect((string) $response->headers->get('cache-control'))->toContain('no-store');
    expect($response->json('status'))->toBe('pending')
        ->and($response->json('amount'))->toBe('70.00')
        ->and($response->json('link'))->toBe("https://fake.egypay.test/checkout/{$reference}");
    $this->get('/egypay/transactions/pay_missing')->assertStatus(404);

    Runtime::configure(['EGYPAY_STATUS_ROUTE' => 'false']);
    Runtime::fake();
    $closed = startPayment(7000);
    $this->get("/egypay/transactions/{$closed}")->assertStatus(404);
});

scenario('S-WH-008', 'Tenant URLs without tenancy are not found', function () {
    Runtime::fake();
    $reference = startPayment(1000);
    sendWebhook($this, '/egypay/webhooks/fake/acme', FakeGateway::paidWebhook($reference, Money::egp(1000)))->assertStatus(404);
    expect(statusOf($reference))->toBe(PaymentStatus::Pending);
});

scenario('S-WH-009', 'Commands list drivers and reconcile', function () {
    $fake = Runtime::fake();
    $this->artisan('egypay:drivers')->expectsOutputToContain('fake')->expectsOutputToContain('paymob')->assertSuccessful();

    $reference = startPayment(8000);
    $fake->setStatus($reference, PaymentStatus::Paid);
    Carbon::setTestNow(Carbon::now()->addMinutes(30));
    $this->artisan('egypay:reconcile')->expectsOutputToContain('1 checked, 1 changed')->assertSuccessful();
    expect(statusOf($reference))->toBe(PaymentStatus::Paid);
    $this->artisan('egypay:reconcile')->expectsOutputToContain('0 checked')->assertSuccessful();
});
