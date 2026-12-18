<?php

declare(strict_types=1);

use Egypay\Checkout\Checkout;
use Egypay\Checkout\CheckoutRequest;
use Egypay\Checkout\Customer;
use Egypay\Config\DriverConfig;
use Egypay\Drivers\FakeGateway;
use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\CardToken;
use Egypay\Gateway\IncomingRequest;
use Egypay\Gateway\Inquiry;
use Egypay\Gateway\OperationResult;
use Egypay\Gateway\PaymentRef;
use Egypay\Gateway\RefundRequest;
use Egypay\Money\Money;
use Egypay\PaymentStatus;
use Egypay\Payouts\FakePayouts;
use Egypay\Payouts\PayoutRequest;
use Egypay\Payouts\PayoutStatus;
use Egypay\Store\Store;
use Egypay\Support\Json;
use Egypay\Tests\Support\Pipeline;
use Egypay\Tests\Support\Runtime;
use Egypay\Webhooks\Webhooks;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Queue;
use Illuminate\Testing\TestResponse;

/*
 * Hardening: forged webhooks are refused before any lookup, and no provider is ever called
 * inside one of egypay's database transactions.
 */

afterEach(fn () => Runtime::shutdown());

/** The fake driver, recording every provider call it receives. */
final class SecuritySpyGateway extends FakeGateway
{
    /** @var list<string> */
    public array $calls = [];

    public function inquire(DriverConfig $config, PaymentRef $payment): Inquiry
    {
        $this->calls[] = 'inquire';

        return parent::inquire($config, $payment);
    }

    public function refund(DriverConfig $config, PaymentRef $payment, RefundRequest $request): OperationResult
    {
        $this->calls[] = 'refund';

        return parent::refund($config, $payment, $request);
    }

    public function void(DriverConfig $config, PaymentRef $payment): OperationResult
    {
        $this->calls[] = 'void';

        return parent::void($config, $payment);
    }

    public function capture(DriverConfig $config, PaymentRef $payment, Money $amount): OperationResult
    {
        $this->calls[] = 'capture';

        return parent::capture($config, $payment, $amount);
    }

    public function cancel(DriverConfig $config, PaymentRef $payment): OperationResult
    {
        $this->calls[] = 'cancel';

        return parent::cancel($config, $payment);
    }

    public function complete(DriverConfig $config, PaymentRef $payment): Inquiry
    {
        $this->calls[] = 'complete';

        return parent::inquire($config, $payment);
    }

    public function chargeSavedCard(DriverConfig $config, CheckoutRequest $request, string $token): Checkout
    {
        $this->calls[] = 'charge_saved_card';

        return parent::chargeSavedCard($config, $request, $token);
    }

    public function chargeSaved(DriverConfig $config, CheckoutRequest $request, CardToken $card): Checkout
    {
        $this->calls[] = 'charge_saved';

        return parent::chargeSavedCard($config, $request, $card->token);
    }
}

/** POST a provider's request (query, headers, raw body) to the driver's webhook route. */
function securityPost(object $test, string $driver, IncomingRequest $request): TestResponse
{
    $uri = "/egypay/webhooks/{$driver}";
    if ($request->query !== []) {
        $uri .= '?'.implode('&', array_map(fn (array $pair) => rawurlencode($pair[0]).'='.rawurlencode($pair[1]), $request->query));
    }
    $server = [];
    foreach ($request->headers as $name => $value) {
        $key = strtoupper(str_replace('-', '_', $name));
        $server[in_array($key, ['CONTENT_TYPE', 'CONTENT_LENGTH'], true) ? $key : "HTTP_{$key}"] = $value;
    }

    return $test->call('POST', $uri, [], [], [], $server, $request->body);
}

function securityReceipts(): int
{
    return DB::table('payment_webhook_receipts')->count();
}

/** `$payload` as the provider would post it, with no signature at all. */
function securityUnsigned(mixed $payload): IncomingRequest
{
    return IncomingRequest::post(Json::encode($payload))->header('content-type', 'application/json');
}

/** A test config for `$driver` whose every secret is wrong. */
function securityForgedConfig(string $driver): DriverConfig
{
    $config = Pipeline::testConfig($driver);
    foreach (array_keys($config->credentials) as $key) {
        $config->credential((string) $key, "forged-{$key}");
    }

    return $config;
}

/**
 * The same forgery naming an existing payment and a payment that doesn't exist answers 401 both
 * times (the signature is checked before any lookup), stores no receipt and queues nothing; a
 * genuine signature for the unknown payment is answered differently.
 *
 * @param  array{0: string, 1: IncomingRequest, 2: IncomingRequest}  ...$forgeries  (label, naming the existing payment, naming a missing one)
 */
function refusedBeforeLookup(object $test, string $driver, string $reference, IncomingRequest $genuineMissing, array ...$forgeries): void
{
    Queue::fake();
    foreach ($forgeries as [$label, $existing, $missing]) {
        $forExisting = securityPost($test, $driver, $existing)->status();
        $forMissing = securityPost($test, $driver, $missing)->status();
        expect($forExisting)->toBe(401, "{$driver} {$label}, existing payment")
            ->and($forMissing)->toBe($forExisting, "{$driver} {$label}, missing payment");
    }
    expect(securityReceipts())->toBe(0, "{$driver}: a forged webhook was stored")
        ->and(Runtime::payments()->findOrFail($reference)->status)->toBe(PaymentStatus::Pending);
    Queue::assertNothingPushed();

    // The control: a genuine signature for the same unknown payment gets past verification.
    expect(securityPost($test, $driver, $genuineMissing)->status())->not->toBe(401);
}

test('a forged fake webhook is refused the same for an existing and a missing payment', function () {
    Runtime::boot();
    Runtime::fake();
    $reference = Runtime::payments()->checkout('fake', CheckoutRequest::make(Money::egp(10000)))->payment->reference;
    $payload = fn (string $reference) => [
        'amount_minor' => 10000,
        'currency' => 'EGP',
        'event_id' => "evt_{$reference}_paid",
        'reference' => $reference,
        'status' => 'paid',
        'transaction_id' => "txn_{$reference}",
    ];

    refusedBeforeLookup(
        $this,
        'fake',
        $reference,
        FakeGateway::paidWebhook('pay_does_not_exist', Money::egp(10000)),
        ['unsigned', securityUnsigned($payload($reference)), securityUnsigned($payload('pay_does_not_exist'))],
        ['wrong secret', FakeGateway::webhook('not-the-secret', $payload($reference)), FakeGateway::webhook('not-the-secret', $payload('pay_does_not_exist'))],
    );
});

/** The paid fixture of `$driver`, changed to name a payment no one started. */
function securityMissingPayload(string $driver, array $payload): array
{
    switch ($driver) {
        case 'paymob':
            $payload['obj']['order']['id'] = 999000111;
            $payload['obj']['order']['merchant_order_id'] = 'pay_does_not_exist';
            $payload['obj']['id'] = 999000222;
            break;
        case 'fawry':
            $payload['merchantRefNumber'] = 'pay_does_not_exist';
            $payload['fawryRefNumber'] = '999000111';
            break;
        case 'kashier':
            $payload['data']['merchantOrderId'] = 'pay_does_not_exist';
            $payload['data']['kashierOrderId'] = '00000000-0000-4000-8000-000000000000';
            $payload['data']['transactionId'] = 'TX-999000111';
            break;
    }

    return $payload;
}

test('a forged provider webhook is refused the same for an existing and a missing payment', function (string $driver) {
    Runtime::boot(Pipeline::env($driver));
    Pipeline::fakeProvider($driver);
    $reference = Runtime::payments()->checkout($driver, CheckoutRequest::make(Money::egp(10000))
        ->reference('pay_fixture')
        ->customer(new Customer('Test', 'Customer', 'customer@example.com', '01234567891')))->payment->reference;

    $existing = Pipeline::fixture("{$driver}/webhook_paid.json");
    expect($existing)->toBeArray();
    $missing = securityMissingPayload($driver, $existing);
    $forged = securityForgedConfig($driver);

    refusedBeforeLookup(
        $this,
        $driver,
        $reference,
        Pipeline::signedWebhook(Pipeline::testConfig($driver), $missing),
        ['unsigned', securityUnsigned($existing), securityUnsigned($missing)],
        ['wrong secret', Pipeline::signedWebhook($forged, $existing), Pipeline::signedWebhook($forged, $missing)],
    );
})->with(['paymob', 'fawry', 'kashier']);

/** The spy standing in for the `fake` gateway, on a fresh database. */
function securitySpy(): SecuritySpyGateway
{
    Runtime::boot();
    $spy = new SecuritySpyGateway;
    Runtime::egypay()->fake('fake', $spy);

    return $spy;
}

/** A payment of 100.00 through the spy, brought to `$status` by a sync outside any transaction. */
function securityPayment(SecuritySpyGateway $spy, PaymentStatus $status): string
{
    $reference = Runtime::payments()->checkout('fake', CheckoutRequest::make(Money::egp(10000)))->payment->reference;
    if ($status !== PaymentStatus::Pending) {
        $spy->setStatus($reference, $status);
        expect(Runtime::payments()->sync($reference)->status)->toBe($status);
    }
    $spy->calls = [];

    return $reference;
}

/** `$call` inside egypay's own transaction is refused with `framework` before the provider is called. */
function securityRefusedInTransaction(SecuritySpyGateway $spy, callable $call): void
{
    $error = Runtime::fails('framework', fn () => Store::transaction($call));
    expect($error->getMessage())->toContain('inside a database transaction')
        ->and($spy->calls)->toBe([]);
}

test('inquire (sync) is refused inside an egypay transaction', function () {
    $spy = securitySpy();
    $reference = securityPayment($spy, PaymentStatus::Pending);
    securityRefusedInTransaction($spy, fn () => Runtime::payments()->sync($reference));

    expect($spy->inquiries())->toBe([]);
    Runtime::payments()->sync($reference);
    expect($spy->calls)->toBe(['inquire']);
});

test('refund is refused inside an egypay transaction', function () {
    $spy = securitySpy();
    $reference = securityPayment($spy, PaymentStatus::Paid);
    securityRefusedInTransaction($spy, fn () => Runtime::payments()->refund($reference, new RefundRequest(Money::egp(1000))));

    expect($spy->refunds())->toBe([])
        ->and(Runtime::payments()->refunds($reference))->toBe([])
        ->and(Runtime::payments()->findOrFail($reference)->refunded->minor)->toBe(0);
    Runtime::payments()->refund($reference, new RefundRequest(Money::egp(1000)));
    expect($spy->calls)->toBe(['refund']);
});

test('void, capture and cancel are refused inside an egypay transaction', function () {
    $spy = securitySpy();
    $authorized = securityPayment($spy, PaymentStatus::Authorized);
    securityRefusedInTransaction($spy, fn () => Runtime::payments()->void($authorized));
    securityRefusedInTransaction($spy, fn () => Runtime::payments()->capture($authorized));
    expect($spy->voids())->toBe([])
        ->and(Runtime::payments()->findOrFail($authorized)->status)->toBe(PaymentStatus::Authorized);

    $pending = securityPayment($spy, PaymentStatus::Pending);
    securityRefusedInTransaction($spy, fn () => Runtime::payments()->cancel($pending));
    expect(Runtime::payments()->findOrFail($pending)->status)->toBe(PaymentStatus::Pending);

    Runtime::payments()->capture($authorized);
    Runtime::payments()->cancel($pending);
    expect($spy->calls)->toBe(['capture', 'cancel']);
});

test('the completion call is refused inside an egypay transaction', function () {
    $spy = securitySpy();
    $reference = securityPayment($spy, PaymentStatus::Pending);
    $payment = Runtime::payments()->findOrFail($reference)->paymentRef();
    $driver = Runtime::egypay()->driver('fake');
    securityRefusedInTransaction($spy, fn () => $driver->complete($payment));

    $driver->complete($payment);
    expect($spy->calls)->toBe(['complete']);
});

test('charging a saved card is refused inside an egypay transaction', function () {
    $spy = securitySpy();
    $payments = Runtime::payments();
    $customer = new Customer('Mona', 'Adel', 'mona@example.test', '+201000000000', 'cust-1');
    $saving = $payments->checkout('fake', CheckoutRequest::make(Money::egp(1000))->customer($customer)->saveCard())->payment->reference;
    $webhook = FakeGateway::webhook(FakeGateway::TEST_SECRET, [
        'reference' => $saving,
        'status' => 'paid',
        'amount_minor' => 1000,
        'currency' => 'EGP',
        'card_token' => FakeGateway::tokenFor($saving),
        'card_last_four' => '4242',
        'card_brand' => 'visa',
    ]);
    expect((new Webhooks($payments))->handle('fake', $webhook)->status)->toBe(200);
    $card = $payments->savedCards('cust-1')[0]->id;
    $spy->calls = [];
    $before = DB::table('payment_transactions')->count();

    securityRefusedInTransaction($spy, fn () => $payments->chargeSavedCard($card, CheckoutRequest::make(Money::egp(5000))->customer($customer)));
    expect($spy->savedCardCharges())->toBe([])
        ->and(DB::table('payment_transactions')->count())->toBe($before);

    $payments->chargeSavedCard($card, CheckoutRequest::make(Money::egp(5000))->customer($customer));
    expect($spy->savedCardCharges())->toHaveCount(1);
});

test('payouts are refused inside an egypay transaction', function () {
    $spy = securitySpy();
    $fake = new FakePayouts;
    Runtime::egypay()->extendPayouts($fake);
    $payouts = Runtime::payments()->payouts();
    $request = fn (string $key) => PayoutRequest::make(Money::egp(25000), 'wallet', '01012345678', $key);

    securityRefusedInTransaction($spy, fn () => $payouts->send('fake', $request('payout-1')));
    expect($fake->sent())->toBe([])
        ->and(DB::table('payment_payouts')->count())->toBe(0);

    // A pending payout (the outcome of the first send was unknown) is not synced inside one either.
    $fake->failNext(EgypayException::timedOut('fake'));
    Runtime::fails('http', fn () => $payouts->send('fake', $request('payout-2')));
    $pending = $payouts->send('fake', $request('payout-2'));
    expect($pending->payoutStatus())->toBe(PayoutStatus::Pending);
    $fake->setStatus($pending->reference, PayoutStatus::Succeeded);
    securityRefusedInTransaction($spy, fn () => $payouts->sync($pending->reference));
    expect($payouts->find($pending->reference)?->payoutStatus())->toBe(PayoutStatus::Pending)
        ->and($payouts->sync($pending->reference)->payoutStatus())->toBe(PayoutStatus::Succeeded);
});
