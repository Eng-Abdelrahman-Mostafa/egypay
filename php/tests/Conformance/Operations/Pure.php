<?php

declare(strict_types=1);

use Egypay\Config\AmountPolicy;
use Egypay\Config\DriverConfig;
use Egypay\Config\Mode;
use Egypay\Config\Storage;
use Egypay\Exceptions\EgypayException;
use Egypay\Money\Currency;
use Egypay\Money\Money;
use Egypay\Operation;
use Egypay\PaymentStatus;
use Egypay\Secret\Redactor;
use Egypay\Signature\Signature;
use Egypay\Tenancy\Scope;
use Egypay\Tests\Conformance\Encode;

/** The error `error.classify` builds from `{code, status?, timeout?, connected?, retryable?}`. */
$error = function (array $value): EgypayException {
    $driver = (string) ($value['driver'] ?? 'x');
    $flag = fn (string $key) => ($value[$key] ?? false) === true;

    return match ($value['code']) {
        'unknown_driver' => EgypayException::unknownDriver($driver),
        'not_configured' => EgypayException::notConfigured($driver, 'key'),
        'invalid_request' => EgypayException::invalidRequest('bad'),
        'unsupported' => EgypayException::unsupported($driver, Operation::Refund),
        'provider' => EgypayException::provider($driver, isset($value['status']) ? (int) $value['status'] : null, null, 'refused'),
        'http' => EgypayException::http($driver, 'unreachable', $flag('timeout'), $flag('connected')),
        'circuit_open' => EgypayException::circuitOpen($driver),
        'unavailable' => EgypayException::unavailable($driver, 'off'),
        'decode' => EgypayException::decode($driver, 'not JSON'),
        'missing_signature' => EgypayException::missingSignature($driver),
        'invalid_signature' => EgypayException::invalidSignature($driver),
        'stale_callback' => EgypayException::staleCallback($driver),
        'not_found' => EgypayException::notFound('pay_x'),
        'idempotency_conflict' => EgypayException::idempotencyConflict('key'),
        'refund_exceeds_paid' => EgypayException::refundExceedsPaid('2', '1'),
        'invalid_state' => EgypayException::invalidState('pay_x', 'paid', 'voided'),
        'config' => EgypayException::config('bad'),
        'fx' => EgypayException::fx('no_rate'),
        'not_allowed' => EgypayException::notAllowed($driver),
        'no_gateway' => EgypayException::noGateway(),
        'framework' => EgypayException::framework('boom'),
        'database' => EgypayException::database('boom', $flag('retryable')),
    };
};

return [
    'money.currency' => function (array $input) {
        try {
            $currency = Currency::of($input['code']);

            return [
                'code' => $currency->code,
                'exponent' => (string) $currency->exponent(),
                'numeric' => $currency->numeric() === null ? null : sprintf('%03d', $currency->numeric()),
            ];
        } catch (EgypayException $error) {
            return $error->toVector();
        }
    },
    'money.from_decimal' => fn (array $input) => Encode::outcome(fn () => Money::fromDecimal($input['amount'], Currency::of($input['currency']))->toArray()),
    'money.to_decimal' => fn (array $input) => ['decimal' => Money::fromArray($input['money'])->toDecimal()],
    'status.transition' => fn (array $input) => ['allowed' => PaymentStatus::from($input['from'])->canTransitionTo(PaymentStatus::from($input['to']))],
    'status.flags' => function (array $input) {
        $status = PaymentStatus::from($input['status']);

        return ['is_paid' => $status->isPaid(), 'is_open' => $status->isOpen(), 'is_unsuccessful' => $status->isUnsuccessful()];
    },
    'error.classify' => function (array $input) use ($error) {
        $error = $error($input['error']);

        return [
            'allows_failover' => $error->allowsFailover(),
            'is_ambiguous' => $error->isAmbiguous(),
            'is_outage' => $error->isOutage(),
            'is_signature_failure' => $error->isSignatureFailure(),
            'webhook_status' => (string) $error->webhookStatus(),
        ];
    },
    'scope.parse' => function (array $input) {
        try {
            $scope = Scope::parse($input['value']);

            return ['scope' => (string) $scope, 'owner_key' => $scope->ownerKey()];
        } catch (EgypayException $error) {
            return $error->toVector();
        }
    },
    'secret.redact' => function (array $input, mixed $objects) {
        $secrets = array_values(array_map('strval', $input['secrets'] ?? []));

        return [
            'value' => Redactor::value($objects->value, $secrets),
            'text' => is_string($input['text'] ?? null) ? Redactor::text($input['text'], $secrets) : null,
        ];
    },
    'secret.is_sensitive_key' => fn (array $input) => ['sensitive' => Redactor::isSensitiveKey($input['key'])],
    'config.env_name' => fn (array $input) => ['env' => DriverConfig::envName($input['name'])],
    'config.parse' => fn (array $input) => ['parsed' => match ($input['kind']) {
        'mode' => Mode::tryParse($input['value'])?->value,
        'amount_policy' => AmountPolicy::tryParse($input['value'])?->value,
        'storage' => Storage::tryParse($input['value'])?->value,
    }],
    'signature.primitives' => function (array $input) {
        $bytes = fn (string $key) => Encode::bytes($input[$key]);

        return match ($input['function']) {
            'hmac_sha256_hex' => ['output' => Signature::hmacSha256Hex($bytes('key'), $bytes('message'))],
            'hmac_sha256_base64' => ['output' => Signature::hmacSha256Base64($bytes('key'), $bytes('message'))],
            'hmac_sha512_hex' => ['output' => Signature::hmacSha512Hex($bytes('key'), $bytes('message'))],
            'hmac_sha3_512_hex' => ['output' => Signature::hmacSha3_512Hex($bytes('key'), $bytes('message'))],
            'sha256_hex' => ['output' => Signature::sha256Hex($bytes('message'))],
            'constant_time_eq' => ['equal' => Signature::constantTimeEq($bytes('left'), $bytes('right'))],
            'hex_eq' => ['equal' => Signature::hexEq($input['left'], $input['right'])],
            'exact_eq' => ['equal' => Signature::exactEq($input['left'], $input['right'])],
            'rfc3986' => ['output' => Signature::rfc3986($input['text'])],
            'php_urlencode' => ['output' => Signature::phpUrlencode($input['text'])],
        };
    },
];
