<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Egypay\Exceptions\EgypayException;
use Egypay\Support\Json;
use stdClass;

/**
 * Strict reading of rule documents: JSON values decoded with objects as `stdClass`, typed the way
 * the rule schema types them (required fields, no unknown fields, no type coercion).
 *
 * @internal
 */
final class Decoder
{
    /** A JSON value with every object as `stdClass` (PHP arrays are re-read through JSON). */
    public static function value(mixed $value): mixed
    {
        if (is_array($value)) {
            return Json::decodeObjects(Json::encode($value));
        }

        return $value;
    }

    /** The failure every malformed document raises. */
    public static function fail(string $message): EgypayException
    {
        return EgypayException::config("invalid routing rules: {$message}");
    }

    /**
     * An object's fields, refusing fields outside `$allowed` (an empty PHP array counts as `{}`).
     *
     * @param  list<string>|null  $allowed  null: any field
     * @return array<string, mixed>
     */
    public static function object(mixed $value, string $what, ?array $allowed = null): array
    {
        if ($value === []) {
            return [];
        }
        if (! $value instanceof stdClass) {
            throw self::fail("{$what} must be an object");
        }
        $fields = [];
        foreach (get_object_vars($value) as $key => $field) {
            $key = (string) $key;
            if ($allowed !== null && ! in_array($key, $allowed, true)) {
                throw self::fail("unknown field `{$key}` in {$what}");
            }
            $fields[$key] = $field;
        }

        return $fields;
    }

    /** @param  array<string, mixed>  $fields */
    public static function required(array $fields, string $key, string $what): mixed
    {
        if (! array_key_exists($key, $fields)) {
            throw self::fail("missing field `{$key}` in {$what}");
        }

        return $fields[$key];
    }

    public static function string(mixed $value, string $what): string
    {
        if (! is_string($value)) {
            throw self::fail("{$what} must be a string");
        }

        return $value;
    }

    /**
     * An optional string field: absent or null is null.
     *
     * @param  array<string, mixed>  $fields
     */
    public static function optionalString(array $fields, string $key, string $what): ?string
    {
        $value = $fields[$key] ?? null;

        return $value === null ? null : self::string($value, "{$what}.{$key}");
    }

    /**
     * A boolean field with a default (null is refused).
     *
     * @param  array<string, mixed>  $fields
     */
    public static function bool(array $fields, string $key, bool $default, string $what): bool
    {
        if (! array_key_exists($key, $fields)) {
            return $default;
        }
        if (! is_bool($fields[$key])) {
            throw self::fail("{$what}.{$key} must be a boolean");
        }

        return $fields[$key];
    }

    /** @return list<string> */
    public static function strings(mixed $value, string $what): array
    {
        if (! is_array($value) || ! array_is_list($value)) {
            throw self::fail("{$what} must be an array");
        }
        $out = [];
        foreach ($value as $index => $item) {
            $out[] = self::string($item, "{$what}[{$index}]");
        }

        return $out;
    }

    /**
     * An optional list of strings: absent or null is null.
     *
     * @param  array<string, mixed>  $fields
     * @return list<string>|null
     */
    public static function optionalStrings(array $fields, string $key, string $what): ?array
    {
        $value = $fields[$key] ?? null;

        return $value === null ? null : self::strings($value, "{$what}.{$key}");
    }

    /**
     * A list of strings defaulting to empty when absent (null is refused).
     *
     * @param  array<string, mixed>  $fields
     * @return list<string>
     */
    public static function defaultStrings(array $fields, string $key, string $what): array
    {
        return array_key_exists($key, $fields) ? self::strings($fields[$key], "{$what}.{$key}") : [];
    }

    /** @return list<mixed> */
    public static function list(mixed $value, string $what): array
    {
        if (! is_array($value) || ! array_is_list($value)) {
            throw self::fail("{$what} must be an array");
        }

        return $value;
    }

    /**
     * A decimal integer string as Rust's `str::parse::<i64>` reads it (optional sign, digits).
     */
    public static function parseInt(string $text): ?int
    {
        if (preg_match('/^([+-]?)(\d+)$/', $text, $match) !== 1) {
            return null;
        }
        $digits = ltrim($match[2], '0');
        if ($digits === '') {
            return 0;
        }
        $negative = $match[1] === '-';
        $limit = $negative ? '9223372036854775808' : '9223372036854775807';
        if (strlen($digits) > 19 || (strlen($digits) === 19 && strcmp($digits, $limit) > 0)) {
            return null;
        }
        if ($negative && $digits === '9223372036854775808') {
            return PHP_INT_MIN;
        }
        $value = (int) $digits;

        return $negative ? -$value : $value;
    }

    /** An unsigned 32-bit integer string (Rust `str::parse::<u32>`). */
    public static function parseU32(string $text): ?int
    {
        if (str_starts_with($text, '-')) {
            return null;
        }
        $value = self::parseInt($text);

        return $value !== null && $value <= 0xFFFFFFFF ? $value : null;
    }
}
