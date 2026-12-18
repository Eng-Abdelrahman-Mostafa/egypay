<?php

declare(strict_types=1);

use Egypay\Checkout\CheckoutRequest;
use Egypay\Checkout\Customer;
use Egypay\Gateway\IncomingRequest;
use Egypay\Money\Money;
use Egypay\PaymentStatus;
use Egypay\Tests\Support\Pipeline;
use Egypay\Tests\Support\Runtime;
use Illuminate\Support\Facades\DB;
use Illuminate\Testing\TestResponse;

afterEach(fn () => Runtime::shutdown());

function postProviderWebhook(object $test, string $driver, IncomingRequest $request): TestResponse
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

/**
 * The checkout against the recorded provider answers, then the provider's own signed paid
 * webhook: the payment settles, and a replay leaves it paid.
 *
 * @param  array<string, string>  $options
 */
function settles(object $test, string $driver, array $options = []): void
{
    Runtime::boot(Pipeline::env($driver, $options));
    Pipeline::fakeProvider($driver);
    $payments = Runtime::payments();
    $reference = $payments->checkout($driver, CheckoutRequest::make(Money::egp(10000))
        ->reference('pay_fixture')
        ->customer(new Customer('Test', 'Customer', 'customer@example.com', '01234567891')))->payment->reference;
    expect($payments->findOrFail($reference)->status)->toBe(PaymentStatus::Pending);

    $folder = $driver === 'paymob_legacy' ? 'paymob' : $driver;
    $request = Pipeline::signedWebhook(Pipeline::testConfig($driver, $options), Pipeline::fixture("{$folder}/webhook_paid.json"));
    $response = postProviderWebhook($test, $driver, $request);
    $errors = DB::table('payment_webhook_receipts')->pluck('last_error')->all();
    expect($response->status())->toBe(200, "{$driver}: ".json_encode($errors).' '.$response->getContent())
        ->and($payments->findOrFail($reference)->status)->toBe(PaymentStatus::Paid);

    expect(postProviderWebhook($test, $driver, $request)->status())->toBe(200)
        ->and($payments->findOrFail($reference)->status)->toBe(PaymentStatus::Paid);
}

scenario('S-PIPE-001', 'Paymob settles by the signed order id', fn () => settles($this, 'paymob'));

scenario('S-PIPE-002', 'Paymob (legacy) settles by the signed order id', fn () => settles($this, 'paymob_legacy', ['integration_ids' => 'card=4097558', 'iframe_id' => '830123']));

scenario('S-PIPE-003', 'Fawry settles', fn () => settles($this, 'fawry'));

scenario('S-PIPE-004', 'Kashier settles', fn () => settles($this, 'kashier'));
