<?php

declare(strict_types=1);

namespace Egypay\Tests\Support;

use Egypay\Config\DriverConfig;
use Egypay\Drivers\Drivers;
use Egypay\Drivers\FakeGateway;
use Egypay\Drivers\Fawaterak;
use Egypay\Drivers\Geidea;
use Egypay\Drivers\MyFatoorah;
use Egypay\Drivers\OPay;
use Egypay\Drivers\PaySky;
use Egypay\Drivers\PayTabs;
use Egypay\Drivers\Stripe\StripeSignature;
use Egypay\Drivers\XPay;
use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\Gateway;
use Egypay\Gateway\IncomingRequest;
use Egypay\Gateway\KeyStore;
use Egypay\Signature\Signature;
use Egypay\Support\Json;
use Illuminate\Http\Client\Factory;
use Illuminate\Http\Client\Request;
use Illuminate\Support\Carbon;
use Illuminate\Support\Facades\Http;
use InvalidArgumentException;

/**
 * Every real driver's recorded provider answers, test credentials and provider-signed webhooks
 * (the port of the reference implementation's testing helpers), for the provider scenarios.
 */
final class Providers
{
    /** (fixture, URL pattern): more specific patterns first, the first match answers. */
    public const FIXTURES = [
        ['geidea/session.json', '*/payment-intent/api/v2/direct/session'],
        ['geidea/order.json', '*/pgw/api/v1/direct/order/*'],
        ['geidea/refund.json', '*/pgw/api/v2/direct/refund'],
        ['geidea/void.json', '*/pgw/api/v3/direct/void'],
        ['geidea/cancel.json', '*/pgw/api/v1/direct/cancel'],
        ['paysky/filter_transactions.json', '*/FilterTransactions*'],
        ['opay/create.json', '*/api/v1/international/cashier/create'],
        ['opay/status.json', '*/api/v1/international/cashier/status'],
        ['opay/refund.json', '*/api/v1/international/payment/refund/create'],
        ['fawaterak/invoice_init_pay.json', '*/api/v2/invoiceInitPay'],
        ['fawaterak/invoice_data.json', '*/api/v2/getInvoiceData/*'],
        ['paytabs/request.json', '*/payment/request'],
        ['paytabs/query.json', '*/payment/query'],
        ['xpay/checkout_session_paid.json', '*/checkout/sessions/*'],
        ['xpay/checkout_session.json', '*/checkout/sessions'],
        ['xpay/refund.json', '*/refunds'],
        ['xpay/cancel.json', '*/payment-intents/*/cancel'],
        ['myfatoorah/payment.json', '*/v3/payments'],
        ['myfatoorah/invoice.json', '*/v3/invoices/*'],
        ['myfatoorah/refund.json', '*/v3/refunds'],
        ['myfatoorah/initiate_payment.json', '*/v2/InitiatePayment'],
        ['myfatoorah/refund_status.json', '*/v2/GetRefundStatus'],
        ['stripe/payment_intent_cancel.json', '*/v1/payment_intents/*/cancel'],
        ['stripe/payment_intent.json', '*/v1/payment_intents'],
        ['stripe/checkout_session_paid.json', '*/v1/checkout/sessions/*'],
        ['stripe/checkout_session.json', '*/v1/checkout/sessions'],
        ['stripe/refund.json', '*/v1/refunds'],
        ['paypal/oauth_token.json', '*/v1/oauth2/token'],
        ['paypal/order_capture.json', '*/v2/checkout/orders/*/capture'],
        ['paypal/order.json', '*/v2/checkout/orders/*'],
        ['paypal/order_create.json', '*/v2/checkout/orders'],
        ['paypal/refund.json', '*/v2/payments/captures/*/refund'],
    ];

    /** The certificate URL the recorded PayPal deliveries name. */
    public const PAYPAL_TEST_CERT_URL = 'https://api.sandbox.paypal.com/v1/notifications/certs/CERT-egypay-test';

    /** The webhook id the recorded PayPal deliveries are signed for. */
    public const PAYPAL_TEST_WEBHOOK_ID = '1JE4291016473214C';

    /** The reference the recorded PayPal capture carries (order `5O190127TN364715T`, USD 20.73). */
    public const PAYPAL_TEST_REFERENCE = 'pay_ABCDEFGHJKMNPQRSTVWXYZ23';

    /** @return list<array{0: string, 1: string}> (fixture path, URL pattern) of every driver */
    public static function fixtures(): array
    {
        return array_merge(Pipeline::FIXTURES, self::FIXTURES);
    }

    /** A fixture's text. */
    public static function text(string $path): string
    {
        return Paths::fixture($path);
    }

    /**
     * The provider's recorded answers, with `$replace` applied to the bodies of the fixtures it
     * names (fixture path => [search => replace]) and the patterns of `$answers` (pattern =>
     * response) registered first, so they win.
     *
     * @param  array<string, array<string, string>>  $replace
     * @param  array<string, mixed>  $answers
     * @return array<string, mixed> URL pattern => fake response
     */
    public static function stubs(string $driver, array $replace = [], array $answers = []): array
    {
        $folder = $driver === 'paymob_legacy' ? 'paymob' : $driver;
        $stubs = $answers;
        foreach (self::fixtures() as [$path, $pattern]) {
            if (! str_starts_with($path, "{$folder}/") || array_key_exists($pattern, $stubs)) {
                continue;
            }
            $body = strtr(self::text($path), $replace[$path] ?? []);
            $stubs[$pattern] = Http::response($body, 200, ['Content-Type' => 'application/json']);
        }

        return $stubs;
    }

    /**
     * Answer the provider's API from its fixtures (see {@see stubs()}); any other request fails.
     *
     * @param  array<string, array<string, string>>  $replace
     * @param  array<string, mixed>  $answers
     */
    public static function fake(string $driver, array $replace = [], array $answers = []): void
    {
        // A fresh fake: answers and recordings of an earlier fake don't carry over.
        Http::swap(new Factory(app('events')));
        Http::preventStrayRequests();
        Http::fake(self::stubs($driver, $replace, $answers));
    }

    /** A JSON fake answer. */
    public static function json(mixed $body, int $status = 200): mixed
    {
        return Http::response(is_string($body) ? $body : Json::encode($body), $status, ['Content-Type' => 'application/json']);
    }

    /** @return list<Request> the requests sent so far whose URL satisfies `$match` */
    public static function sent(callable $match): array
    {
        return array_values(array_map(fn (array $pair) => $pair[0], Http::recorded(fn (Request $request) => $match($request))->all()));
    }

    /**
     * A test config for a built-in driver with placeholder credentials (sandbox mode).
     *
     * @param  array<string, string>  $options
     */
    public static function testConfig(string $driver, array $options = []): DriverConfig
    {
        $config = new DriverConfig($driver, $driver);
        $keys = self::gateway($driver)->configKeys();
        foreach ($keys->secrets as $key) {
            $config->credential($key, match (true) {
                $driver === 'paysky' => '74657374',
                $driver === 'fake' && $key === 'secret' => FakeGateway::TEST_SECRET,
                $driver === 'stripe' && $key === 'secret_key' => 'sk_test_egypay',
                $driver === 'stripe' && $key === 'webhook_secret' => 'whsec_test_secret',
                default => "test-{$key}",
            });
        }
        if ($driver === 'paypal') {
            $config->option('webhook_id', self::PAYPAL_TEST_WEBHOOK_ID);
        }
        foreach ($keys->required as $key) {
            if ($config->get($key) === null && ! $config->hasSecret($key)) {
                $config->option($key, "test-{$key}");
            }
        }
        foreach ($options as $key => $value) {
            $config->option($key, $value);
        }

        return $config;
    }

    /**
     * The environment configuring `$driver` like {@see testConfig()}.
     *
     * @param  array<string, string>  $options
     * @return array<string, string>
     */
    public static function env(string $driver, array $options = []): array
    {
        $config = self::testConfig($driver, $options);
        $prefix = 'EGYPAY_'.strtoupper($driver).'_';
        $env = [];
        foreach ($config->credentials as $key => $value) {
            $env[$prefix.strtoupper((string) $key)] = (string) $value;
        }
        foreach ($config->options as $key => $value) {
            $env[$prefix.strtoupper((string) $key)] = (string) $value;
        }

        return $env;
    }

    /** `$payload` signed the way the config's driver signs webhooks, as the provider would send it. */
    public static function signedWebhook(DriverConfig $config, mixed $payload): IncomingRequest
    {
        $secret = fn (string $key): string => (string) $config->credentials[$key];
        $jsonPost = fn (mixed $body) => IncomingRequest::post(Json::encode($body))->header('content-type', 'application/json');
        $now = Carbon::now()->getTimestamp();

        switch ($config->driver) {
            case 'geidea':
                $body = $payload;
                $timestamp = Json::valueText($body['timeStamp'] ?? $body['timestamp'] ?? '');
                $body['signature'] = Signature::hmacSha256Base64($secret('api_password'), Geidea::callbackString((string) $config->get('public_key'), $body['order'], $timestamp));

                return $jsonPost($body);
            case 'paysky':
                $fields = [];
                foreach ($payload as $key => $value) {
                    if ($key !== 'SecureHash') {
                        $fields[(string) $key] = Json::valueText($value);
                    }
                }

                return $jsonPost(PaySky::signedNotification($secret('secret_key'), $fields));
            case 'opay':
                $body = $payload;
                $body['sha512'] = Signature::hmacSha3_512Hex($secret('secret_key'), OPay::callbackString($payload['payload']));

                return $jsonPost($body);
            case 'fawaterak':
                $body = $payload;
                $field = fn (string $key): string => array_key_exists($key, $body) ? Json::valueText($body[$key]) : '';
                $message = array_key_exists('invoice_id', $body)
                    ? Fawaterak::paidHashString($field('invoice_id'), $field('invoice_key'), $field('payment_method'))
                    : Fawaterak::expiryHashString($field('referenceId'), array_key_exists('paymentMethod', $body) ? $field('paymentMethod') : $field('payment_method'));
                $body['hashKey'] = Signature::hmacSha256Hex($secret('api_key'), $message);

                return $jsonPost($body);
            case 'paytabs':
                $body = Json::encode($payload);

                return IncomingRequest::post($body)->header('content-type', 'application/json')
                    ->header(PayTabs::SIGNATURE_HEADER, Signature::hmacSha256Hex($secret('server_key'), $body));
            case 'xpay':
                $body = Json::encode($payload);

                return IncomingRequest::post($body)->header('content-type', 'application/json')
                    ->header(XPay::SIGNATURE_HEADER, XPay::signatureHeader($secret('webhook_secret'), $now, $body));
            case 'stripe':
                $body = Json::encode($payload);
                $key = trim(explode(',', $secret('webhook_secret'))[0]);

                return IncomingRequest::post($body)->header('content-type', 'application/json')
                    ->header(StripeSignature::HEADER, StripeSignature::header($key, $now, $body));
            case 'myfatoorah':
                $code = Json::at($payload, '/Event/Code');
                if (! is_int($code)) {
                    throw new InvalidArgumentException('a MyFatoorah webhook needs `Event.Code`');
                }
                $signature = MyFatoorah::webhookSignature($secret('webhook_secret'), $code, $payload['Data'])
                    ?? throw new InvalidArgumentException("no MyFatoorah event code {$code}");

                return $jsonPost($payload)->header(MyFatoorah::SIGNATURE_HEADER, $signature)->header(MyFatoorah::VERSION_HEADER, 'v2');
            case 'paypal':
                throw new InvalidArgumentException('PayPal signs with its own private key: use Providers::paypalDelivery');
            default:
                return Pipeline::signedWebhook($config, $payload);
        }
    }

    /** A recorded PayPal delivery signed for the test certificate, byte for byte. */
    public static function paypalDelivery(string $name): IncomingRequest
    {
        $deliveries = Json::decode(self::text('paypal/deliveries.json'));
        $delivery = $deliveries['deliveries'][$name] ?? throw new InvalidArgumentException("no PayPal delivery `{$name}`");
        $request = IncomingRequest::post((string) $delivery['body'])->header('content-type', 'application/json');
        foreach ($delivery['headers'] as $header => $value) {
            $request->header((string) $header, (string) $value);
        }

        return $request;
    }

    /** A key store serving the test certificate at {@see PAYPAL_TEST_CERT_URL}. */
    public static function paypalTestKeys(): KeyStore
    {
        return new class(self::text('paypal/test-cert.pem')) implements KeyStore
        {
            public function __construct(private readonly string $certificate) {}

            public function fetch(string $url): string
            {
                if ($url !== Providers::PAYPAL_TEST_CERT_URL) {
                    throw EgypayException::unavailable('paypal', "no test key at {$url}");
                }

                return $this->certificate;
            }
        };
    }

    private static function gateway(string $driver): Gateway
    {
        $class = Drivers::BUILT_IN[$driver] ?? throw new InvalidArgumentException("unknown driver `{$driver}`");

        return new $class;
    }
}
