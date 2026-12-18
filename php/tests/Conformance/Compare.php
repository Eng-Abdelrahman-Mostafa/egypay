<?php

declare(strict_types=1);

namespace Egypay\Tests\Conformance;

use Egypay\Support\Json;
use stdClass;

/** JSON-value comparison: object key order is irrelevant, arrays are ordered, scalars exact. */
final class Compare
{
    /** Re-read a PHP value as JSON so `{}` (stdClass / empty map marker) and `[]` stay apart. */
    public static function normalize(mixed $value): mixed
    {
        return json_decode(Json::encode($value), false, 512, JSON_THROW_ON_ERROR | JSON_BIGINT_AS_STRING);
    }

    /** The first difference as a path, or null when equal. */
    public static function diff(mixed $actual, mixed $expected, string $path = '$'): ?string
    {
        if ($expected instanceof stdClass) {
            if (! $actual instanceof stdClass) {
                return "{$path}: expected an object, got ".self::show($actual);
            }
            $a = get_object_vars($actual);
            $e = get_object_vars($expected);
            foreach ($e as $key => $value) {
                if (! array_key_exists($key, $a)) {
                    return "{$path}.{$key}: missing (expected ".self::show($value).')';
                }
                $diff = self::diff($a[$key], $value, "{$path}.{$key}");
                if ($diff !== null) {
                    return $diff;
                }
            }
            foreach ($a as $key => $value) {
                if (! array_key_exists($key, $e)) {
                    return "{$path}.{$key}: unexpected ".self::show($value);
                }
            }

            return null;
        }
        if (is_array($expected)) {
            if (! is_array($actual)) {
                return "{$path}: expected an array, got ".self::show($actual);
            }
            if (count($actual) !== count($expected)) {
                return "{$path}: expected ".count($expected).' items, got '.count($actual).': '.self::show($actual);
            }
            foreach ($expected as $index => $value) {
                $diff = self::diff($actual[$index], $value, "{$path}[{$index}]");
                if ($diff !== null) {
                    return $diff;
                }
            }

            return null;
        }
        if ((is_int($expected) || is_float($expected)) && (is_int($actual) || is_float($actual))) {
            return $actual == $expected ? null : "{$path}: expected {$expected}, got {$actual}";
        }

        return $actual === $expected ? null : "{$path}: expected ".self::show($expected).', got '.self::show($actual);
    }

    private static function show(mixed $value): string
    {
        $text = Json::encode($value);

        return strlen($text) > 400 ? substr($text, 0, 400).'…' : $text;
    }
}
