<?php

declare(strict_types=1);

namespace Egypay\Routing;

use Egypay\Support\Json;
use stdClass;

/** Canonical JSON text: object keys sorted by their UTF-8 bytes, no whitespace, numbers as strings. */
final class Canonical
{
    private const FLAGS = JSON_UNESCAPED_SLASHES | JSON_UNESCAPED_UNICODE | JSON_UNESCAPED_LINE_TERMINATORS | JSON_THROW_ON_ERROR;

    /** @param  mixed  $value  a JSON value (objects as `stdClass` or string-keyed arrays) */
    public static function encode(mixed $value): string
    {
        return match (true) {
            $value === null => 'null',
            is_bool($value) => $value ? 'true' : 'false',
            is_int($value) => self::string((string) $value),
            is_float($value) => self::string(Json::number($value)),
            is_string($value) => self::string($value),
            $value instanceof stdClass => self::object(get_object_vars($value)),
            is_array($value) && array_is_list($value) => '['.implode(',', array_map(self::encode(...), $value)).']',
            is_array($value) => self::object($value),
            default => self::string((string) json_encode($value, self::FLAGS)),
        };
    }

    /** @param  array<int|string, mixed>  $fields */
    private static function object(array $fields): string
    {
        $keys = array_map('strval', array_keys($fields));
        sort($keys, SORT_STRING);
        $parts = [];
        foreach ($keys as $key) {
            $parts[] = self::string($key).':'.self::encode($fields[$key]);
        }

        return '{'.implode(',', $parts).'}';
    }

    private static function string(string $text): string
    {
        return json_encode($text, self::FLAGS);
    }
}
