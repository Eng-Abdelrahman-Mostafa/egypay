<?php

declare(strict_types=1);

namespace Egypay\Tests\Support;

use Egypay\Config\DriverConfig;
use Egypay\Drivers\Drivers;
use Egypay\Drivers\Fawry;
use Egypay\Drivers\Kashier;
use Egypay\Drivers\Paymob\Accept;
use Egypay\Gateway\Gateway;
use Egypay\Gateway\IncomingRequest;
use Egypay\Signature\Signature;
use Egypay\Support\Json;
use Illuminate\Support\Facades\Http;
use InvalidArgumentException;

/** Recorded provider answers, test credentials and provider-signed webhooks for the pipeline scenarios. */
final class Pipeline
{
    /** (fixture, URL pattern): more specific patterns first, the first match answers. */
    public const FIXTURES = [
        ['paymob/auth_tokens.json', '*/api/auth/tokens'],
        ['paymob/intention.json', '*/v1/intention/'],
        ['paymob/transaction_inquiry.json', '*/api/ecommerce/orders/transaction_inquiry'],
        ['paymob/orders.json', '*/api/ecommerce/orders'],
        ['paymob/payment_keys.json', '*/api/acceptance/payment_keys'],
        ['paymob/pay.json', '*/api/acceptance/payments/pay'],
        ['paymob/refund.json', '*/api/acceptance/void_refund/refund'],
        ['paymob/void.json', '*/api/acceptance/void_refund/void'],
        ['fawry/charge.json', '*/ECommerceWeb/Fawry/payments/charge'],
        ['fawry/status.json', '*/ECommerceWeb/Fawry/payments/status/v2*'],
        ['fawry/refund.json', '*/ECommerceWeb/Fawry/payments/refund'],
        ['fawry/cancel.json', '*/ECommerceWeb/api/orders/cancel-unpaid-order'],
        ['fawry/init.json', '*/fawrypay-api/api/payments/init'],
        ['kashier/session_payment.json', '*/v3/payment/sessions/*/payment'],
        ['kashier/session.json', '*/v3/payment/sessions'],
        ['kashier/refund.json', '*/v3/orders/*'],
        ['kashier/pay_with_token.json', '*/v3/orders'],
        ['kashier/transactions.json', '*/v2/aggregator/transactions*'],
        ['kashier/cards_customer.json', '*/v3/cards/customer*'],
    ];

    public static function fixture(string $path): mixed
    {
        return Json::decode(Paths::fixture($path));
    }

    /** Answer the provider's API with its recorded fixtures; any other request fails. */
    public static function fakeProvider(string $driver): void
    {
        $folder = $driver === 'paymob_legacy' ? 'paymob' : $driver;
        $stubs = [];
        foreach (self::FIXTURES as [$path, $pattern]) {
            if (str_starts_with($path, "{$folder}/")) {
                $stubs[$pattern] = Http::response(Paths::fixture($path), 200, ['Content-Type' => 'application/json']);
            }
        }
        Http::preventStrayRequests();
        Http::fake($stubs);
    }

    /** A config for a built-in driver with placeholder credentials (sandbox mode). @param  array<string, string>  $options */
    public static function testConfig(string $driver, array $options = []): DriverConfig
    {
        $config = new DriverConfig($driver, $driver);
        $keys = self::gateway($driver)->configKeys();
        foreach ($keys->secrets as $key) {
            $config->credential($key, "test-{$key}");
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

    /** @return array<string, string> the environment that configures `$driver` like {@see testConfig()} */
    public static function env(string $driver, array $options = []): array
    {
        $config = self::testConfig($driver, $options);
        $prefix = 'EGYPAY_'.strtoupper($driver).'_';
        $env = [];
        foreach ($config->credentials as $key => $value) {
            $env[$prefix.strtoupper($key)] = (string) $value;
        }
        foreach ($config->options as $key => $value) {
            $env[$prefix.strtoupper($key)] = (string) $value;
        }

        return $env;
    }

    /** `$payload` signed the way the driver's provider signs webhooks. */
    public static function signedWebhook(DriverConfig $config, mixed $payload): IncomingRequest
    {
        $secret = fn (string $key): string => (string) $config->credentials[$key];
        $jsonPost = fn (mixed $body) => IncomingRequest::post(Json::encode($body))->header('content-type', 'application/json');

        return match ($config->driver) {
            'paymob', 'paymob_legacy' => $jsonPost($payload)->queryParam('hmac', Signature::hmacSha512Hex($secret('hmac_secret'), Accept::transactionHmacString($payload['obj']))),
            'fawry' => $jsonPost(array_merge($payload, ['messageSignature' => Signature::sha256Hex(Fawry::notificationString($payload).$secret('secure_key'))])),
            'kashier' => $jsonPost($payload)->header(Kashier::SIGNATURE_HEADER, Signature::hmacSha256Hex($secret('api_key'), Kashier::webhookSignatureString($payload['data']))),
            default => throw new InvalidArgumentException("no webhook signing helper for `{$config->driver}`"),
        };
    }

    private static function gateway(string $driver): Gateway
    {
        $class = Drivers::BUILT_IN[$driver] ?? throw new InvalidArgumentException("unknown driver `{$driver}`");

        return new $class;
    }
}
