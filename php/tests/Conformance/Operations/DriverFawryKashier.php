<?php

declare(strict_types=1);

use Egypay\Checkout\Item;
use Egypay\Drivers\Fawry;
use Egypay\Drivers\Kashier;
use Egypay\Exceptions\EgypayException;
use Egypay\Money\Money;
use Egypay\Signature\Signature;

/*
 * signature.fawry / signature.kashier (known-answer signature strings) and status_map.fawry /
 * status_map.kashier: `input.function` names the driver function; every output is compared key
 * for key.
 */

/** `{"message": …}`, plus `{"signature": hmac(key, message)}` when the case gives a key. */
$signed = function (string $message, array $input, callable $sign): array {
    $out = [];
    if (is_string($input['key'] ?? null)) {
        $out['signature'] = $sign($input['key'], $message);
    }
    $out['message'] = $message;

    return $out;
};

$string = function (array $input, string $key): string {
    if (! is_string($input[$key] ?? null)) {
        throw new InvalidArgumentException("`input.{$key}` must be a string");
    }

    return $input[$key];
};

$run = function (callable $function): array {
    try {
        return $function();
    } catch (EgypayException $error) {
        return ['error' => $error->toVector()['error']];
    }
};

return [
    'signature.fawry' => fn (array $input) => $run(fn () => match ($input['function']) {
        'notification_string' => ['message' => Fawry::notificationString($input['payload'] ?? null)],
        'checkout_string' => ['message' => Fawry::checkoutString(
            $string($input, 'merchant_code'),
            $string($input, 'reference'),
            $string($input, 'profile'),
            $string($input, 'return_url'),
            array_map(fn (array $item) => new Item(
                $string($item, 'id'),
                $string($item, 'name'),
                Money::fromArray($item['unit_price']),
                (int) $item['quantity'],
            ), array_values($input['items'])),
        )],
        default => throw new InvalidArgumentException("no function `{$input['function']}`"),
    }),
    'signature.kashier' => fn (array $input) => $run(fn () => match ($input['function']) {
        'order_hash' => ['signature' => Kashier::orderHash(
            $string($input, 'api_key'),
            $string($input, 'merchant_id'),
            $string($input, 'order'),
            $string($input, 'amount'),
            $string($input, 'currency'),
            is_string($input['customer_reference'] ?? null) ? $input['customer_reference'] : null,
        )],
        'tokenization_hash' => ['signature' => Kashier::tokenizationHash(
            $string($input, 'api_key'),
            $string($input, 'merchant_id'),
            $string($input, 'customer_reference'),
        )],
        'webhook_signature_string' => $signed(Kashier::webhookSignatureString($input['data'] ?? null), $input, Signature::hmacSha256Hex(...)),
        default => throw new InvalidArgumentException("no function `{$input['function']}`"),
    }),
    'status_map.fawry' => fn (array $input) => match ($input['function']) {
        'status_of' => ['status' => Fawry::statusOf($string($input, 'raw'))->value],
        default => throw new InvalidArgumentException("no function `{$input['function']}`"),
    },
    'status_map.kashier' => fn (array $input) => match ($input['function']) {
        'status_of' => ['status' => Kashier::statusOf($string($input, 'raw'))->value],
        'operation_status' => ['operation_status' => Kashier::operationStatus($input['body'] ?? null)->value],
        default => throw new InvalidArgumentException("no function `{$input['function']}`"),
    },
];
