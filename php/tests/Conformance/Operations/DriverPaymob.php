<?php

declare(strict_types=1);

use Egypay\Drivers\Paymob\Accept;
use Egypay\Signature\Signature;

/** `{"message": …}`, plus `{"signature": hex HMAC-SHA512(key, message)}` when the case gives a key. */
$signed = function (string $message, array $input): array {
    $out = ['message' => $message];
    if (isset($input['key']) && is_string($input['key'])) {
        $out['signature'] = Signature::hmacSha512Hex($input['key'], $message);
    }

    return $out;
};

return [
    'signature.paymob' => function (array $input) use ($signed): array {
        return match ($input['function']) {
            'transaction_hmac_string' => $signed(Accept::transactionHmacString($input['obj'] ?? null), $input),
            'return_hmac_string' => $signed(Accept::returnHmacString(array_map(
                fn ($value) => is_string($value) ? $value : throw new RuntimeException('`input.query` values must be strings'),
                (array) $input['query'],
            )), $input),
            default => throw new RuntimeException("unknown signature.paymob function {$input['function']}"),
        };
    },
    'status_map.paymob' => function (array $input): array {
        if ($input['function'] !== 'transaction_status') {
            throw new RuntimeException("unknown status_map.paymob function {$input['function']}");
        }
        [$status, $raw] = Accept::transactionStatus($input['obj'] ?? null);

        return ['status' => $status->value, 'raw' => $raw];
    },
];
