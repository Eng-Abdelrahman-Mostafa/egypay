<?php

declare(strict_types=1);

namespace Egypay\Tests\Conformance;

use Egypay\Exceptions\EgypayException;
use Egypay\Money\Money;
use stdClass;
use Throwable;

/** The vector encoding of results. */
final class Encode
{
    /** `{"minor": "15025", "currency": "EGP"}`. */
    public static function money(Money $money): array
    {
        return ['minor' => (string) $money->minor, 'currency' => $money->currency->code];
    }

    /**
     * A result array in the vector encoding: money `minor` as a string, and the redacted provider
     * payloads (`raw`, `raw_request`, `raw_response`) left out.
     */
    public static function result(mixed $value): mixed
    {
        if ($value instanceof stdClass) {
            return $value;
        }
        if (! is_array($value)) {
            return $value;
        }
        if (array_is_list($value) && $value !== []) {
            return array_map(self::result(...), $value);
        }
        if ($value === []) {
            return $value;
        }
        foreach (['raw', 'raw_request', 'raw_response'] as $key) {
            unset($value[$key]);
        }
        if (count($value) === 2 && array_key_exists('minor', $value) && is_string($value['currency'] ?? null)) {
            $value['minor'] = is_int($value['minor']) ? (string) $value['minor'] : $value['minor'];

            return $value;
        }

        return array_map(self::result(...), $value);
    }

    /** `{"result": …}` or the error's `{"error": …}`. */
    public static function outcome(callable $run): array
    {
        try {
            $value = $run();

            return ['result' => self::result($value)];
        } catch (EgypayException $error) {
            return $error->toVector();
        }
    }

    /** Bytes from `{"utf8": …}` or `{"base64": …}` (or a bare base64 string). */
    public static function bytes(mixed $value): string
    {
        if (is_string($value)) {
            return (string) base64_decode($value, true);
        }
        if (is_array($value) && isset($value['utf8'])) {
            return (string) $value['utf8'];
        }
        if (is_array($value) && isset($value['base64'])) {
            return (string) base64_decode((string) $value['base64'], true);
        }

        throw new \InvalidArgumentException('bytes need `utf8` or `base64`');
    }

    /** Bytes in the vector encoding: `utf8` when valid UTF-8, `base64` otherwise. */
    public static function bytesJson(string $bytes): array
    {
        return mb_check_encoding($bytes, 'UTF-8') ? ['utf8' => $bytes] : ['base64' => base64_encode($bytes)];
    }

    /** A decimal-string (or number) integer. */
    public static function int(mixed $value): int
    {
        if (is_int($value)) {
            return $value;
        }
        if (is_string($value) && preg_match('/^-?\d+$/', $value)) {
            return (int) $value;
        }

        throw new \InvalidArgumentException('not an integer: '.json_encode($value));
    }

    public static function error(Throwable $error): array
    {
        return EgypayException::from($error)->toVector();
    }
}
