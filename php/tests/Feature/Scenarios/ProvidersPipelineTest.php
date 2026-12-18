<?php

declare(strict_types=1);

use Egypay\Checkout\CheckoutRequest;
use Egypay\Checkout\Customer;
use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\IncomingRequest;
use Egypay\Money\Money;
use Egypay\Payments;
use Egypay\PaymentStatus;
use Egypay\Tests\Support\Providers;
use Egypay\Tests\Support\Runtime;
use Egypay\Webhooks\Webhooks;
use Illuminate\Http\Client\Request;
use Illuminate\Support\Facades\DB;
use Illuminate\Support\Facades\Http;
use Illuminate\Testing\TestResponse;

/*
 * Every real driver through the stored pipeline: the checkout against the provider's recorded
 * answers, then the provider's signed webhook posted to the route. Drivers whose signature doesn't
 * cover the outcome must not settle when their inquiry says the payment isn't paid.
 */

afterEach(fn () => Runtime::shutdown());

/** POST a provider's webhook to `/egypay/webhooks/{driver}`, exact body bytes and headers. */
function providerPost(object $test, string $driver, IncomingRequest $request): TestResponse
{
    $uri = "/egypay/webhooks/{$driver}";
    if ($request->query !== []) {
        $uri .= '?'.implode('&', array_map(fn (array $pair) => urlencode($pair[0]).'='.urlencode($pair[1]), $request->query));
    }
    $server = [];
    foreach ($request->headers as $name => $value) {
        $key = strtoupper(str_replace('-', '_', $name));
        $server[in_array($key, ['CONTENT_TYPE', 'CONTENT_LENGTH'], true) ? $key : "HTTP_{$key}"] = $value;
    }

    return $test->call('POST', $uri, [], [], [], $server, $request->body);
}

/** The pipeline checkout: 100.00 EGP, reference pay_fixture. */
function providerStart(string $driver, ?Customer $customer = null, bool $saveCard = false): string
{
    $request = CheckoutRequest::make(Money::egp(10000))->reference('pay_fixture')
        ->customer($customer ?? new Customer('Test', 'Customer', 'customer@example.com', '01234567891'));
    if ($saveCard) {
        $request->saveCard();
    }

    return Runtime::payments()->checkout($driver, $request)->payment->reference;
}

function providerStatus(string $reference): PaymentStatus
{
    return Runtime::payments()->findOrFail($reference)->status;
}

/** @param  array<string, string>  $options */
function providerWebhook(string $driver, array $options = [], ?array $payload = null): IncomingRequest
{
    $folder = $driver === 'paymob_legacy' ? 'paymob' : $driver;

    return Providers::signedWebhook(Providers::testConfig($driver, $options), $payload ?? providerFixture("{$folder}/webhook_paid.json"));
}

/** @return array<string, mixed> */
function providerFixture(string $path): array
{
    return (array) json_decode(Providers::text($path), true, 512, JSON_THROW_ON_ERROR);
}

/**
 * The checkout against the recorded answers, then the provider's own signed paid webhook: the
 * payment settles, and a replay leaves it paid.
 *
 * @param  array<string, string>  $options
 */
function providerSettles(object $test, string $driver, array $options = []): void
{
    Runtime::boot(Providers::env($driver, $options));
    Providers::fake($driver);
    $reference = providerStart($driver);
    expect(providerStatus($reference))->toBe(PaymentStatus::Pending);

    $request = providerWebhook($driver, $options);
    $response = providerPost($test, $driver, $request);
    $errors = DB::table('payment_webhook_receipts')->pluck('last_error')->all();
    expect($response->status())->toBe(200, "{$driver}: ".json_encode($errors).' '.$response->getContent())
        ->and(providerStatus($reference))->toBe(PaymentStatus::Paid);

    // The provider retries: still paid, acknowledged.
    expect(providerPost($test, $driver, $request)->status())->toBe(200)
        ->and(providerStatus($reference))->toBe(PaymentStatus::Paid);
    Runtime::shutdown();
}

/** The webhook says paid but the inquiry doesn't: nothing settles. */
function providerWaitsForTheInquiry(object $test, string $driver, string $inquiry, string $from, string $to): void
{
    Runtime::boot(Providers::env($driver));
    expect(Providers::text($inquiry))->toContain($from);
    $pattern = '';
    foreach (Providers::fixtures() as [$path, $candidate]) {
        if ($path === $inquiry) {
            $pattern = $candidate;
        }
    }
    Providers::fake($driver, [], [$pattern => Providers::json(str_replace($from, $to, Providers::text($inquiry)))]);
    $reference = providerStart($driver);
    $response = providerPost($test, $driver, providerWebhook($driver));
    expect($response->status())->toBe(200, (string) $response->getContent())
        ->and(providerStatus($reference))->toBe(PaymentStatus::Pending, "{$driver}: a webhook alone must not settle");
    Runtime::shutdown();
}

const EGYPAY_PIPELINE_PAYSKY_OPTIONS = ['merchant_id' => '45374', 'terminal_id' => '84949616'];

scenario('S-PIPE-005', 'Geidea settles by inquiry, never by the webhook alone', function () {
    providerSettles($this, 'geidea');
    providerWaitsForTheInquiry($this, 'geidea', 'geidea/order.json', '"detailedStatus": "Paid"', '"detailedStatus": "Pending"');
});

scenario('S-PIPE-006', 'PaySky settles by inquiry', fn () => providerSettles($this, 'paysky', EGYPAY_PIPELINE_PAYSKY_OPTIONS));

scenario('S-PIPE-007', 'PaySky waits for the inquiry', function () {
    Runtime::boot(Providers::env('paysky', EGYPAY_PIPELINE_PAYSKY_OPTIONS));
    // The inquiry finds no transaction yet.
    Providers::fake('paysky', [], ['*/FilterTransactions*' => Providers::json(['Success' => true, 'Message' => '', 'TotalCountAllTransaction' => 0, 'Transactions' => []])]);
    $reference = providerStart('paysky');
    $response = providerPost($this, 'paysky', providerWebhook('paysky', EGYPAY_PIPELINE_PAYSKY_OPTIONS));
    expect($response->status())->toBe(200, (string) $response->getContent())
        ->and(providerStatus($reference))->toBe(PaymentStatus::Pending);
});

scenario('S-PIPE-008', 'OPay settles', fn () => providerSettles($this, 'opay'));

scenario('S-PIPE-009', 'Fawaterak settles by inquiry, never by the webhook alone', function () {
    providerSettles($this, 'fawaterak');
    providerWaitsForTheInquiry($this, 'fawaterak', 'fawaterak/invoice_data.json', '"paid": 1', '"paid": 0');
});

scenario('S-PIPE-010', 'PayTabs settles', fn () => providerSettles($this, 'paytabs', ['profile_id' => '12345']));

scenario('S-PIPE-011', 'XPay settles', fn () => providerSettles($this, 'xpay'));

scenario('S-PIPE-012', 'XPay returns find the payment by session; refund webhooks are accepted', function () {
    Runtime::boot(Providers::env('xpay'));
    Providers::fake('xpay');
    $reference = providerStart('xpay');

    // XPay fills in the session id; the return route inquires and settles from the answer.
    $this->get('/egypay/return/xpay?session_id=cs_test_a1b2c3d4e5f6')->assertStatus(303);
    expect(providerStatus($reference))->toBe(PaymentStatus::Paid);

    // A refund event carries only the payment intent: located by it, confirmed by inquiry.
    $refund = [
        'id' => 'evt_test_refund_1',
        'object' => 'event',
        'api_version' => '2026-12-10',
        'created' => '2026-12-17T11:00:00.000Z',
        'type' => 'charge.refunded',
        'livemode' => false,
        'data' => ['object' => [
            'id' => 'ch_test_1a2b3c4d', 'object' => 'charge', 'amount' => 10000,
            'amountRefunded' => 2500, 'currency' => 'EGP', 'refunded' => false,
            'paymentIntentId' => 'pi_test_9f8e7d6c5b4a',
        ]],
        'request' => null,
    ];
    $response = providerPost($this, 'xpay', Providers::signedWebhook(Providers::testConfig('xpay'), $refund));
    expect($response->status())->toBe(200, (string) $response->getContent())
        // The inquiry fixture shows no refund yet, so nothing changes.
        ->and(providerStatus($reference))->toBe(PaymentStatus::Paid);
});

scenario('S-PIPE-013', 'MyFatoorah settles by inquiry, never by the webhook alone', function () {
    providerSettles($this, 'myfatoorah');
    providerWaitsForTheInquiry($this, 'myfatoorah', 'myfatoorah/invoice.json', '"Status": "SUCCESS"', '"Status": "INPROGRESS"');
});

scenario('S-PIPE-014', 'MyFatoorah returns settle by reference; refund webhooks are accepted', function () {
    Runtime::boot(Providers::env('myfatoorah'));
    Providers::fake('myfatoorah');
    $reference = providerStart('myfatoorah');
    // MyFatoorah appends its unsigned `paymentId`; the reference only triggers the inquiry.
    $this->get('/egypay/return/myfatoorah?reference=pay_fixture&paymentId=07077323798392274173')->assertStatus(303);
    expect(providerStatus($reference))->toBe(PaymentStatus::Paid);

    // A refund event: located by the signed referenced invoice, confirmed by inquiry (the refund
    // status fixture shows no refund yet, so nothing changes).
    $request = Providers::signedWebhook(Providers::testConfig('myfatoorah'), providerFixture('myfatoorah/webhook_refund.json'));
    $response = providerPost($this, 'myfatoorah', $request);
    expect($response->status())->toBe(200, (string) $response->getContent())
        ->and(providerStatus($reference))->toBe(PaymentStatus::Paid);
});

scenario('S-PIPE-020', 'The single callback URL tells MyFatoorah from Kashier', function () {
    Runtime::boot(['EGYPAY_CALLBACK_GATEWAYS' => 'kashier,myfatoorah'] + Providers::env('kashier') + Providers::env('myfatoorah'));
    Providers::fake('myfatoorah');
    $reference = providerStart('myfatoorah');
    $webhooks = new Webhooks(Payments::current());
    $payload = providerFixture('myfatoorah/webhook_paid.json');
    $response = $webhooks->handleAny(Providers::signedWebhook(Providers::testConfig('myfatoorah'), $payload));
    expect($response->status)->toBe(200)
        ->and(providerStatus($reference))->toBe(PaymentStatus::Paid);

    // Signed with another secret: nobody verifies it.
    $forgedConfig = Providers::testConfig('myfatoorah')->credential('webhook_secret', 'not-the-secret');
    expect($webhooks->handleAny(Providers::signedWebhook($forgedConfig, $payload))->status)->toBe(401);
});

/** Kashier's fixtures, with the transaction record moved to `$reference`; `$answers` win. @param  array<string, mixed>  $answers */
function kashierFake(string $reference, array $answers = []): void
{
    Providers::fake('kashier', ['kashier/transactions.json' => ['"0000000000"' => "\"{$reference}\""]], $answers);
}

function kashierCustomer(string $id = '01000000000', string $phone = '01234567891'): Customer
{
    return new Customer('Test', 'Customer', 'customer@example.com', $phone, $id);
}

/** The saved-card checkout, then Kashier's signed paid webhook (it carries no card). */
function kashierSaveCard(object $test, ?Customer $customer = null): void
{
    providerStart('kashier', $customer ?? kashierCustomer(), true);
    $response = providerPost($test, 'kashier', providerWebhook('kashier'));
    expect($response->status())->toBe(200, (string) $response->getContent());
}

/** @return list<Request> */
function kashierOrders(): array
{
    return Providers::sent(fn ($request) => $request->url() === 'https://test-fep.kashier.io/v3/orders');
}

scenario('S-PIPE-015', 'Kashier saves the card from its records, then charges it', function () {
    Runtime::boot(Providers::env('kashier'));
    kashierFake('pay_fixture');
    $payments = Runtime::payments();
    providerStart('kashier', kashierCustomer(), true);

    // The signed webhook carries no card: the payment settles from the inquiry, which finds the
    // card on Kashier's records and in the customer's saved list.
    $request = providerWebhook('kashier');
    expect(providerPost($this, 'kashier', $request)->status())->toBe(200)
        ->and(providerStatus('pay_fixture'))->toBe(PaymentStatus::Paid)
        ->and(Providers::sent(fn ($r) => str_contains($r->url(), '/v3/cards/customer')))->not->toBe([]);
    $cards = $payments->savedCards('01000000000');
    expect($cards)->toHaveCount(1)
        ->and($cards[0]->provider)->toBe('kashier')
        ->and($cards[0]->lastFour)->toBe('2346');
    // The provider retries: one card.
    expect(providerPost($this, 'kashier', $request)->status())->toBe(200)
        ->and($payments->savedCards('01000000000'))->toHaveCount(1);

    // Charging it settles on creation, from what Kashier says it charged.
    $charged = $payments->chargeSavedCard($cards[0]->id, CheckoutRequest::make(Money::egp(10000))->reference('pay_charge')->customer(kashierCustomer()));
    expect($charged->payment->status)->toBe(PaymentStatus::Paid)
        ->and($charged->payment->providerReference)->toBe('00000000-0000-4000-8000-000000000008');
    $tokens = array_map(fn ($r) => $r->data()['paymentMethod']['card']['cardToken'] ?? null, kashierOrders());
    expect($tokens)->toContain('00000000-0000-4000-8000-000000000001');
});

scenario('S-PIPE-016', "Kashier does not keep a card missing from the customer's list", function () {
    Runtime::boot(Providers::env('kashier'));
    kashierFake('pay_fixture');
    kashierSaveCard($this, kashierCustomer('another-customer', '0123'));
    expect(providerStatus('pay_fixture'))->toBe(PaymentStatus::Paid)
        ->and(Runtime::payments()->savedCards('another-customer'))->toBe([]);
});

scenario('S-PIPE-017', 'Kashier settles from the signed webhook even when the card lookup fails', function () {
    foreach ([Providers::json(['message' => 'down'], 500), Providers::json(['body' => []])] as $answer) {
        Runtime::boot(Providers::env('kashier'));
        kashierFake('pay_fixture', ['*/v3/payment/sessions/*/payment' => $answer, '*/v2/aggregator/transactions*' => $answer]);
        kashierSaveCard($this);
        // The signed outcome settles it, exactly as without a saved card.
        expect(providerStatus('pay_fixture'))->toBe(PaymentStatus::Paid)
            ->and(Runtime::payments()->savedCards('01000000000'))->toBe([])
            ->and(Providers::sent(fn ($r) => str_contains($r->url(), '/v3/cards/customer')))->toBe([]);
        Runtime::shutdown();
    }
});

scenario('S-PIPE-018', 'An ambiguous token charge stays pending and is never sent twice', function () {
    Runtime::boot(Providers::env('kashier'));
    kashierFake('pay_fixture');
    $payments = Runtime::payments();
    kashierSaveCard($this);
    $card = $payments->savedCards('01000000000')[0]->id;

    // The pay-with-token call breaks after it was sent: Kashier may have charged (its records
    // show the charge, for the amount asked).
    $records = providerFixture('kashier/transactions.json');
    $records['body'][0]['merchantOrderId'] = 'pay_charge';
    $records['body'][0]['totalAuthorizedAmount'] = '100';
    $records['body'][0]['totalCapturedAmount'] = '100';
    kashierFake('pay_charge', [
        '*/v3/orders' => Http::response('bad gateway', 502),
        '*/v2/aggregator/transactions*' => Providers::json($records),
    ]);
    $charge = fn () => CheckoutRequest::make(Money::egp(10000))->reference('pay_charge')->customer(kashierCustomer());
    $error = null;
    try {
        $payments->chargeSavedCard($card, $charge());
    } catch (EgypayException $caught) {
        $error = $caught;
    }
    expect($error)->not->toBeNull()
        ->and($error->isAmbiguous())->toBeTrue((string) $error?->getMessage())
        ->and($error->allowsFailover())->toBeFalse();
    $payment = $payments->findOrFail('pay_charge');
    expect($payment->status)->toBe(PaymentStatus::Pending)
        ->and($payment->providerReference)->toBeNull();
    // Retrying the same reference doesn't charge again.
    try {
        $payments->chargeSavedCard($card, $charge());
    } catch (EgypayException) {
    }
    expect(kashierOrders())->toHaveCount(1);

    // Kashier's records show it went through: the sync settles it by the reference.
    $synced = $payments->sync('pay_charge');
    expect($synced->status)->toBe(PaymentStatus::Paid)
        ->and($synced->providerReference)->toBe('00000000-0000-4000-8000-000000000002')
        ->and(Providers::sent(fn ($r) => str_contains($r->url(), '/v2/aggregator/transactions') && str_contains($r->url(), 'search=pay_charge')))->not->toBe([])
        ->and(Providers::sent(fn ($r) => str_contains($r->url(), '/v3/payment/sessions/')))->toBe([]);
});

scenario('S-PIPE-019', 'A token charge awaiting 3-D Secure settles from its webhook, once', function () {
    Runtime::boot(Providers::env('kashier'));
    kashierFake('pay_fixture');
    $payments = Runtime::payments();
    kashierSaveCard($this);
    $card = $payments->savedCards('01000000000')[0]->id;

    $pending = providerFixture('kashier/pay_with_token.json');
    $pending['response']['status'] = 'AUTHENTICATION_INITIATED';
    $pending['response']['authentication'] = ['redirectUrl' => 'https://test-fep.kashier.io/3ds/abc'];
    kashierFake('pay_3ds', ['*/v3/orders' => Providers::json($pending)]);
    $started = $payments->chargeSavedCard($card, CheckoutRequest::make(Money::egp(10000))->reference('pay_3ds')->customer(kashierCustomer('01000000000', '0123')));
    expect($started->payment->status)->toBe(PaymentStatus::RequiresAction);

    // The customer passes 3-D Secure; Kashier's signed webhook arrives, twice.
    $paid = providerFixture('kashier/webhook_paid.json');
    $paid['data']['merchantOrderId'] = 'pay_3ds';
    $paid['data']['kashierOrderId'] = '00000000-0000-4000-8000-000000000008';
    $paid['data']['transactionId'] = 'TX-3DS';
    $request = providerWebhook('kashier', [], $paid);
    expect(providerPost($this, 'kashier', $request)->status())->toBe(200)
        ->and(providerPost($this, 'kashier', $request)->status())->toBe(200)
        ->and(providerStatus('pay_3ds'))->toBe(PaymentStatus::Paid)
        ->and(DB::table('payment_transaction_events')->where('payment_transaction_id', $started->payment->id)->where('to_status', 'paid')->count())->toBe(1);
});
