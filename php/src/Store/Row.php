<?php

declare(strict_types=1);

namespace Egypay\Store;

use Illuminate\Support\Carbon;

/** Reading database rows the same way on every engine. */
final class Row
{
    /**
     * @param  object|array<string, mixed>  $row
     * @return array<string, mixed>
     */
    public static function of(object|array $row): array
    {
        return (array) $row;
    }

    /** @param  array<string, mixed>  $row */
    public static function str(array $row, string $key): string
    {
        return (string) ($row[$key] ?? '');
    }

    /** @param  array<string, mixed>  $row */
    public static function optStr(array $row, string $key): ?string
    {
        $value = $row[$key] ?? null;

        return $value === null ? null : (string) $value;
    }

    /** @param  array<string, mixed>  $row */
    public static function int(array $row, string $key): int
    {
        return (int) ($row[$key] ?? 0);
    }

    /** @param  array<string, mixed>  $row */
    public static function optInt(array $row, string $key): ?int
    {
        $value = $row[$key] ?? null;

        return $value === null ? null : (int) $value;
    }

    /** @param  array<string, mixed>  $row */
    public static function bool(array $row, string $key): bool
    {
        $value = $row[$key] ?? false;

        return $value === true || $value === 1 || $value === '1' || $value === 't' || $value === 'true';
    }

    /** @param  array<string, mixed>  $row */
    public static function time(array $row, string $key): ?Carbon
    {
        $value = $row[$key] ?? null;

        return $value === null ? null : Carbon::parse((string) $value);
    }

    /**
     * JSON text decoded as arrays; null when absent or invalid.
     *
     * @param  array<string, mixed>  $row
     */
    public static function json(array $row, string $key): mixed
    {
        $value = $row[$key] ?? null;
        if (! is_string($value) || $value === '') {
            return null;
        }
        try {
            return json_decode($value, true, 512, JSON_THROW_ON_ERROR);
        } catch (\JsonException) {
            return null;
        }
    }
}
