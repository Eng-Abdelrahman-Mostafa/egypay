<?php

declare(strict_types=1);

use Egypay\Checkout\CheckoutRequest;
use Egypay\Config\DriverConfig;
use Egypay\Drivers\Drivers;
use Egypay\Exceptions\EgypayException;
use Egypay\Gateway\CardToken;
use Egypay\Gateway\IncomingRequest;
use Egypay\Gateway\KeyStore;
use Egypay\Gateway\PaymentRef;
use Egypay\Gateway\ProviderMethod;
use Egypay\Gateway\RefundRequest;
use Egypay\Money\Money;
use Egypay\Tests\Conformance\Encode;
use Egypay\Tests\Support\Paths;
use Illuminate\Http\Client\Request;
use Illuminate\Support\Carbon;
use Illuminate\Support\Facades\Http;

/*
 * gateway.* operations: a driver against canned provider answers (`input.responses`), the HTTP
 * calls it made (`expected.requests`), and the webhook / return verification.
 */

$incoming = function (array $value): IncomingRequest {
    $request = new IncomingRequest((string) ($value['method'] ?? 'POST'), [], [], isset($value['body']) ? Encode::bytes($value['body']) : '');
    foreach ($value['headers'] ?? [] as $name => $header) {
        $request->header((string) $name, (string) $header);
    }
    foreach ($value['query'] ?? [] as $pair) {
        $request->queryParam((string) $pair[0], (string) $pair[1]);
    }

    return $request;
};

$freeze = function (array $input): void {
    if (isset($input['now'])) {
        Carbon::setTestNow(Carbon::parse($input['now']));
    }
};

/** `*` matches any run of characters; the whole URL must match. */
$matches = function (string $pattern, string $url): bool {
    $regex = '#^'.str_replace('\*', '.*', preg_quote($pattern, '#')).'$#s';

    return preg_match($regex, $url) === 1 || preg_match($regex, (string) strtok($url, '?')) === 1;
};

$fake = function (array $responses) use ($matches): void {
    Http::preventStrayRequests();
    Http::fake(function (Request $request) use ($responses, $matches) {
        foreach ($responses as $response) {
            if ($matches($response['pattern'], $request->url())) {
                $body = isset($response['fixture']) ? Paths::fixture($response['fixture']) : json_encode($response['json'], JSON_UNESCAPED_SLASHES);
                $status = isset($response['status']) ? (int) $response['status'] : 200;

                return Http::response($body, $status, ['Content-Type' => 'application/json']);
            }
        }

        throw new RuntimeException("no canned response for {$request->method()} {$request->url()}");
    });
};

$sent = function (Request $request): array {
    $headers = [];
    foreach ($request->headers() as $name => $values) {
        $name = strtolower((string) $name);
        if (in_array($name, ['user-agent', 'content-length', 'accept-encoding', 'host'], true)) {
            continue;
        }
        $headers[$name] = implode(', ', (array) $values);
    }
    ksort($headers);
    $body = $request->body();
    $contentType = strtolower($request->header('Content-Type')[0] ?? '');
    $out = ['method' => strtoupper($request->method()), 'url' => $request->url(), 'headers' => $headers === [] ? new stdClass : $headers];
    if ($body === '') {
        return $out;
    }
    if (str_contains($contentType, 'json') && ($json = json_decode($body, false, 512, JSON_BIGINT_AS_STRING)) !== null || $body === 'null') {
        $out['body'] = ['json' => $json ?? null];
    } elseif (str_contains($contentType, 'x-www-form-urlencoded')) {
        $out['body'] = ['form' => IncomingRequest::parsePairs($body)];
    } else {
        $out['body'] = Encode::bytesJson($body);
    }

    return $out;
};

$http = function (string $operation, array $input) use ($freeze, $fake, $sent): array {
    $freeze($input);
    $fake($input['responses'] ?? []);
    $config = DriverConfig::fromArray($input['config']);
    $gateway = Drivers::make($config->driver);
    $payment = fn () => PaymentRef::fromArray($input['payment']);
    $result = Encode::outcome(fn () => match ($operation) {
        'gateway.checkout' => $gateway->checkout($config, CheckoutRequest::fromArray($input['request']))->toArray(),
        'gateway.inquire' => $gateway->inquire($config, $payment())->toArray(),
        'gateway.refund' => $gateway->refund($config, $payment(), RefundRequest::fromArray($input['refund']))->toArray(),
        'gateway.void' => $gateway->void($config, $payment())->toArray(),
        'gateway.capture' => $gateway->capture($config, $payment(), Money::fromArray($input['amount']))->toArray(),
        'gateway.cancel' => $gateway->cancel($config, $payment())->toArray(),
        'gateway.complete' => $gateway->complete($config, $payment())->toArray(),
        'gateway.charge_saved' => $gateway->chargeSaved($config, CheckoutRequest::fromArray($input['request']), CardToken::fromArray($input['card']))->toArray(),
        'gateway.provider_methods' => array_map(fn (ProviderMethod $method) => $method->toArray(), $gateway->providerMethods($config, Money::fromArray($input['amount']))),
    });
    $requests = [];
    foreach (Http::recorded() as [$request]) {
        if (str_ends_with($request->url(), '/v1/oauth2/token')) {
            continue;
        }
        $requests[] = $sent($request);
    }
    $result['requests'] = $requests;

    return $result;
};

$operations = [
    'gateway.capabilities' => function (array $input) {
        $gateway = Drivers::make($input['driver']);
        $capabilities = $gateway->capabilities()->toArray();
        foreach (['minimums', 'granularity'] as $key) {
            if (is_array($capabilities['currencies'][$key])) {
                $capabilities['currencies'][$key] = array_map('strval', $capabilities['currencies'][$key]);
            }
        }
        $ack = $gateway->webhookAck();

        return [
            'name' => $gateway->name(),
            'config_keys' => $gateway->configKeys()->toArray(),
            'capabilities' => $capabilities,
            'webhook_tolerance' => (string) $gateway->webhookTolerance(),
            'webhook_ack' => ['status' => (string) $ack->status, 'content_type' => $ack->contentType, 'body' => $ack->body],
        ];
    },
    'gateway.claims_webhook' => function (array $input) use ($incoming) {
        $request = $incoming($input['request']);

        return ['claimed_by' => array_values(array_filter($input['drivers'], fn (string $driver) => Drivers::make($driver)->claimsWebhook($request)))];
    },
    'gateway.parse_webhook' => function (array $input) use ($incoming, $freeze) {
        $freeze($input);
        $config = DriverConfig::fromArray($input['config']);

        return Encode::outcome(fn () => Drivers::make($config->driver)->parseWebhook($config, $incoming($input['request']))->toArray());
    },
    'gateway.verify_webhook' => function (array $input) use ($incoming, $freeze) {
        $freeze($input);
        $config = DriverConfig::fromArray($input['config']);
        $certificates = [];
        foreach ($input['certificates'] ?? [] as $url => $path) {
            $certificates[$url] = Paths::fixture($path);
        }
        $keys = new class($certificates) implements KeyStore
        {
            public function __construct(private array $certificates) {}

            public function fetch(string $url): string
            {
                return $this->certificates[$url] ?? throw EgypayException::http('paypal', "no certificate at {$url}", false, false);
            }
        };

        return Encode::outcome(fn () => Drivers::make($config->driver)->verifyWebhook($config, $incoming($input['request']), $keys)->toArray());
    },
    'gateway.verify_return' => function (array $input) use ($incoming, $freeze) {
        $freeze($input);
        $config = DriverConfig::fromArray($input['config']);

        return Encode::outcome(fn () => Drivers::make($config->driver)->verifyReturn($config, $incoming($input['request']))->toArray());
    },
];

foreach (['gateway.checkout', 'gateway.inquire', 'gateway.refund', 'gateway.void', 'gateway.capture', 'gateway.cancel', 'gateway.complete', 'gateway.charge_saved', 'gateway.provider_methods'] as $operation) {
    $operations[$operation] = fn (array $input) => $http($operation, $input);
}

return $operations;
