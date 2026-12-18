<?php

declare(strict_types=1);

use Egypay\Drivers\Fawaterak;
use Egypay\Drivers\Geidea;
use Egypay\Drivers\OPay;
use Egypay\Drivers\PaySky;
use Egypay\Exceptions\EgypayException;
use Egypay\Signature\Signature;
use Egypay\Support\Json;

/*
 * signature.* and status_map.* for Geidea, PaySky, OPay and Fawaterak: each case names a public
 * function in `input.function`; every output is compared key for key.
 */

$string = function (array $input, string $key): string {
    $value = $input[$key] ?? null;
    if (! is_string($value)) {
        throw new InvalidArgumentException("`input.{$key}` must be a string");
    }

    return $value;
};

/** `{"message": …}`, plus `{"signature": sign(key, message)}` when the case gives a key. */
$signed = function (string $message, array $input, callable $sign): array {
    $out = ['message' => $message];
    if (is_string($input['key'] ?? null)) {
        $out['signature'] = $sign($input['key'], $message);
    }

    return $out;
};

$unknown = fn (string $function) => throw new InvalidArgumentException("no function `{$function}`");

return [
    'signature.geidea' => fn (array $input) => match ($input['function']) {
        'session_signature' => ['signature' => Geidea::sessionSignature(
            $string($input, 'api_password'),
            $string($input, 'public_key'),
            $string($input, 'amount'),
            $string($input, 'currency'),
            $string($input, 'reference'),
            $string($input, 'timestamp'),
        )],
        'callback_string' => $signed(
            Geidea::callbackString($string($input, 'public_key'), $input['order'] ?? null, $string($input, 'timestamp')),
            $input,
            Signature::hmacSha256Base64(...),
        ),
        default => $unknown($input['function']),
    },
    'status_map.geidea' => function (array $input) use ($unknown) {
        if ($input['function'] !== 'status_of') {
            $unknown($input['function']);
        }
        [$status, $raw] = Geidea::statusOf($input['order'] ?? null);

        return ['status' => $status->value, 'raw' => $raw];
    },
    'signature.paysky' => function (array $input) use ($unknown) {
        if ($input['function'] !== 'secure_hash') {
            $unknown($input['function']);
        }
        $fields = array_map(fn ($value) => (string) $value, (array) ($input['fields'] ?? []));
        try {
            return ['signature' => PaySky::secureHash((string) $input['secret_hex'], $fields)];
        } catch (EgypayException $error) {
            return ['error' => $error->code()];
        }
    },
    'signature.opay' => fn (array $input, $inputObjects) => match ($input['function']) {
        'callback_string' => $signed(OPay::callbackString($input['payload'] ?? null), $input, Signature::hmacSha3_512Hex(...)),
        'sorted' => ['json' => Json::encode(OPay::sorted($inputObjects->value ?? null))],
        default => $unknown($input['function']),
    },
    'status_map.opay' => function (array $input) use ($unknown, $string) {
        if ($input['function'] !== 'status_of') {
            $unknown($input['function']);
        }

        return ['status' => OPay::statusOf($string($input, 'raw'))->value];
    },
    'signature.fawaterak' => fn (array $input) => match ($input['function']) {
        'paid_hash_string' => $signed(
            Fawaterak::paidHashString($string($input, 'invoice_id'), $string($input, 'invoice_key'), $string($input, 'payment_method')),
            $input,
            Signature::hmacSha256Hex(...),
        ),
        'expiry_hash_string' => $signed(
            Fawaterak::expiryHashString($string($input, 'reference_id'), $string($input, 'payment_method')),
            $input,
            Signature::hmacSha256Hex(...),
        ),
        default => $unknown($input['function']),
    },
];
