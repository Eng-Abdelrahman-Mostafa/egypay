<?php

declare(strict_types=1);

namespace Egypay\Database;

use Illuminate\Database\Query\Expression;
use Illuminate\Database\Schema\Blueprint;
use Illuminate\Database\Schema\ColumnDefinition;
use Illuminate\Support\Facades\DB;

/**
 * Column helpers that make egypay's migrations produce the same catalogue on every engine as the
 * other ports' migrations (`spec/vectors/egypay/schema/*.json`): unquoted numeric and boolean
 * defaults, and `datetime(6)` timestamps.
 */
final class Defaults
{
    /** An integer default written as a literal (`DEFAULT 0`, not `DEFAULT '0'`). */
    public static function int(ColumnDefinition $column, int $value): ColumnDefinition
    {
        return $column->default(new Expression((string) $value));
    }

    /** A boolean default as each engine spells it: `false`/`true` on Postgres, `0`/`1` elsewhere. */
    public static function bool(ColumnDefinition $column, bool $value, ?string $connection = null): ColumnDefinition
    {
        $driver = DB::connection($connection)->getDriverName();
        $literal = $driver === 'pgsql' ? ($value ? 'true' : 'false') : ($value ? '1' : '0');

        return $column->default(new Expression($literal));
    }

    /** A nullable timestamp column with microseconds (`datetime(6)` on MySQL). */
    public static function timestamp(Blueprint $table, string $name): ColumnDefinition
    {
        return $table->dateTime($name, 6)->nullable();
    }

    /** `created_at` and `updated_at`, nullable, with microseconds. */
    public static function timestamps(Blueprint $table): void
    {
        self::timestamp($table, 'created_at');
        self::timestamp($table, 'updated_at');
    }
}
