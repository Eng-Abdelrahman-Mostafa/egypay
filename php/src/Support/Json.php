<?php

declare(strict_types=1);

namespace Egypay\Support;

use Egypay\Exceptions\EgypayException;
use JsonException;
use stdClass;

/**
 * JSON the way egypay writes it: slashes and non-ASCII characters are not escaped, empty
 * objects stay objects, and decoding keeps objects apart from lists.
 */
final class Json
{
    public const FLAGS = JSON_UNESCAPED_SLASHES | JSON_UNESCAPED_UNICODE | JSON_PRESERVE_ZERO_FRACTION | JSON_THROW_ON_ERROR;

    public static function encode(mixed $value): string
    {
        return json_encode($value, self::FLAGS);
    }

    /** Decode to arrays (objects become associative arrays). */
    public static function decode(string $text): mixed
    {
        return json_decode($text, true, 512, JSON_THROW_ON_ERROR | JSON_BIGINT_AS_STRING);
    }

    /** Decode, or null when the text is not JSON. */
    public static function tryDecode(string $text): mixed
    {
        try {
            return self::decode($text);
        } catch (JsonException) {
            return null;
        }
    }

    /** Decode keeping objects as stdClass, so `{}` and `[]` stay apart. */
    public static function decodeObjects(string $text): mixed
    {
        return json_decode($text, false, 512, JSON_THROW_ON_ERROR | JSON_BIGINT_AS_STRING);
    }

    /**
     * Decode a JSON object for a driver, or throw `decode`.
     *
     * @return array<array-key, mixed>
     */
    public static function object(string $driver, string $text, string $what = 'the response'): array
    {
        try {
            $value = self::decode($text);
        } catch (JsonException $error) {
            throw EgypayException::decode($driver, "{$what} is not JSON: {$error->getMessage()}");
        }
        if (! is_array($value)) {
            throw EgypayException::decode($driver, "{$what} is not a JSON object");
        }

        return $value;
    }

    /** An empty JSON object. */
    public static function emptyObject(): stdClass
    {
        return new stdClass;
    }

    /**
     * A map that encodes as a JSON object even when empty.
     *
     * @param  array<array-key, mixed>  $value
     * @return array<array-key, mixed>|stdClass
     */
    public static function map(array $value): array|stdClass
    {
        return $value === [] ? new stdClass : $value;
    }

    /** Whether an array is a list (`[...]`) rather than a map. */
    public static function isList(mixed $value): bool
    {
        return is_array($value) && array_is_list($value);
    }

    /**
     * The value at a JSON pointer (`/a/0/b`), or null.
     *
     * @param  array<mixed>|mixed  $value
     */
    public static function at(mixed $value, string $pointer): mixed
    {
        if ($pointer === '') {
            return $value;
        }
        foreach (explode('/', ltrim($pointer, '/')) as $part) {
            $part = str_replace(['~1', '~0'], ['/', '~'], $part);
            if (is_array($value) && array_key_exists($part, $value)) {
                $value = $value[$part];
            } elseif (is_array($value) && ctype_digit($part) && array_key_exists((int) $part, $value)) {
                $value = $value[(int) $part];
            } else {
                return null;
            }
        }

        return $value;
    }

    /** A pointer's value as text: non-empty strings, numbers and booleans (like serde's `text`). */
    public static function text(mixed $value, string $pointer): ?string
    {
        $found = self::at($value, $pointer);

        return match (true) {
            is_string($found) && $found !== '' => $found,
            is_int($found) => (string) $found,
            is_float($found) => self::number($found),
            is_bool($found) => $found ? 'true' : 'false',
            default => null,
        };
    }

    /** @param  list<string>  $pointers */
    public static function firstText(mixed $value, array $pointers): ?string
    {
        foreach ($pointers as $pointer) {
            $text = self::text($value, $pointer);
            if ($text !== null) {
                return $text;
            }
        }

        return null;
    }

    /** A float as JSON writes it (shortest round trip, `1.0` for whole numbers like serde). */
    public static function number(float $value): string
    {
        return json_encode($value, self::FLAGS);
    }

    /** A JSON value as text: strings as they are, null as '', anything else as JSON. */
    public static function valueText(mixed $value): string
    {
        return match (true) {
            is_string($value) => $value,
            $value === null => '',
            default => self::encode($value),
        };
    }
}
