<?php

declare(strict_types=1);

namespace Egypay\Tests\Support;

use Illuminate\Database\Connection;
use Illuminate\Support\Facades\Artisan;
use Illuminate\Support\Facades\DB;

/** Fresh databases on each engine, migrated with egypay's migrations, and their catalogue. */
final class Schema
{
    private static int $next = 0;

    /** The server URL of an engine, from the environment. */
    public static function url(string $engine): ?string
    {
        $url = match ($engine) {
            'mysql' => getenv('EGYPAY_TEST_MYSQL_URL'),
            'postgres' => getenv('EGYPAY_TEST_POSTGRES_URL'),
            default => false,
        };

        return is_string($url) && $url !== '' ? $url : null;
    }

    public static function reachable(string $engine): bool
    {
        return $engine === 'sqlite' || self::url($engine) !== null;
    }

    /** Laravel connection settings for an engine URL (`mysql://user:pass@host:port/db`). */
    public static function connection(string $engine, ?string $database = null): array
    {
        if ($engine === 'sqlite') {
            return ['driver' => 'sqlite', 'database' => $database ?? ':memory:', 'prefix' => '', 'foreign_key_constraints' => true];
        }
        $parts = parse_url((string) self::url($engine));
        $config = [
            'driver' => $engine === 'postgres' ? 'pgsql' : 'mysql',
            'host' => $parts['host'] ?? '127.0.0.1',
            'port' => $parts['port'] ?? ($engine === 'postgres' ? 5432 : 3306),
            'database' => $database ?? ltrim($parts['path'] ?? '', '/'),
            'username' => urldecode($parts['user'] ?? 'root'),
            'password' => urldecode($parts['pass'] ?? ''),
            'prefix' => '',
        ];
        if ($engine === 'postgres') {
            $config += ['charset' => 'utf8', 'search_path' => 'public', 'sslmode' => 'disable'];
        } else {
            $config += ['charset' => 'utf8mb4', 'collation' => 'utf8mb4_unicode_ci', 'strict' => true, 'engine' => null];
        }

        return $config;
    }

    /** Create a throwaway database; returns the connection name registered for it. */
    public static function create(string $engine): string
    {
        $name = 'egypay_t_'.getmypid().'_'.(self::$next++);
        if ($engine === 'sqlite') {
            $file = sys_get_temp_dir()."/{$name}.sqlite";
            @unlink($file);
            touch($file);
            config(["database.connections.{$name}" => self::connection('sqlite', $file)]);

            return $name;
        }
        config(['database.connections.egypay_admin' => self::connection($engine)]);
        DB::purge('egypay_admin');
        DB::connection('egypay_admin')->statement("CREATE DATABASE {$name}");
        DB::purge('egypay_admin');
        config(["database.connections.{$name}" => self::connection($engine, $name)]);

        return $name;
    }

    public static function drop(string $engine, string $name): void
    {
        DB::purge($name);
        if ($engine === 'sqlite') {
            @unlink(sys_get_temp_dir()."/{$name}.sqlite");

            return;
        }
        config(['database.connections.egypay_admin' => self::connection($engine)]);
        DB::connection('egypay_admin')->statement($engine === 'postgres' ? "DROP DATABASE IF EXISTS {$name} WITH (FORCE)" : "DROP DATABASE IF EXISTS {$name}");
        DB::purge('egypay_admin');
    }

    /** Run egypay's migrations on a connection. */
    public static function migrate(string $connection): void
    {
        $default = config('database.default');
        config(['database.default' => $connection]);
        try {
            Artisan::call('migrate', ['--database' => $connection, '--path' => [Paths::package().'/database/settings', Paths::package().'/database/migrations'], '--realpath' => true, '--force' => true]);
        } finally {
            config(['database.default' => $default]);
        }
    }

    public static function snapshot(string $engine): array
    {
        $name = self::create($engine);
        try {
            self::migrate($name);

            return self::read($engine, DB::connection($name), $name);
        } finally {
            self::drop($engine, $name);
        }
    }

    /** @return list<list<?string>> */
    private static function rows(Connection $db, string $sql): array
    {
        return array_map(
            fn ($row) => array_map(fn ($value) => $value === null ? null : (is_bool($value) ? ($value ? 'true' : 'false') : (string) $value), array_values((array) $row)),
            $db->select($sql),
        );
    }

    private static function read(string $engine, Connection $db, string $database): array
    {
        $tables = array_column(self::rows($db, match ($engine) {
            'sqlite' => "SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%' ORDER BY name",
            'postgres' => "SELECT CAST(table_name AS TEXT) FROM information_schema.tables WHERE table_schema = 'public' ORDER BY table_name",
            default => "SELECT CAST(TABLE_NAME AS CHAR) FROM information_schema.TABLES WHERE TABLE_SCHEMA = '{$database}' ORDER BY TABLE_NAME",
        }), 0);
        $out = [];
        foreach ($tables as $table) {
            if ($table === 'migrations') {
                continue;
            }
            $columns = match ($engine) {
                'sqlite' => array_map(fn ($r) => ['name' => $r[0], 'type' => strtolower((string) $r[1]), 'nullable' => $r[2] === '0' && $r[4] === '0', 'default' => $r[3], 'primary' => $r[4] !== '0'],
                    self::rows($db, "SELECT name, type, CAST(\"notnull\" AS TEXT), dflt_value, CAST(pk AS TEXT) FROM pragma_table_info('{$table}') ORDER BY cid")),
                'postgres' => array_map(function ($r) {
                    $kind = (string) $r[1];
                    if ($r[2] !== null) {
                        $kind .= "({$r[2]})";
                    } elseif ($kind === 'numeric' && $r[3] !== null && $r[4] !== null) {
                        $kind = "numeric({$r[3]},{$r[4]})";
                    }

                    return ['name' => $r[0], 'type' => $kind, 'nullable' => $r[5] === 'YES', 'default' => $r[6]];
                }, self::rows($db, "SELECT CAST(column_name AS TEXT), CAST(data_type AS TEXT), CAST(character_maximum_length AS TEXT), CAST(numeric_precision AS TEXT), CAST(numeric_scale AS TEXT), CAST(is_nullable AS TEXT), CAST(column_default AS TEXT) FROM information_schema.columns WHERE table_schema = 'public' AND table_name = '{$table}' ORDER BY ordinal_position")),
                default => array_map(fn ($r) => ['name' => $r[0], 'type' => $r[1], 'nullable' => $r[2] === 'YES', 'default' => $r[3], 'extra' => $r[4] ?? ''],
                    self::rows($db, "SELECT CAST(COLUMN_NAME AS CHAR), CAST(COLUMN_TYPE AS CHAR), CAST(IS_NULLABLE AS CHAR), CAST(COLUMN_DEFAULT AS CHAR), CAST(EXTRA AS CHAR) FROM information_schema.COLUMNS WHERE TABLE_SCHEMA = '{$database}' AND TABLE_NAME = '{$table}' ORDER BY ORDINAL_POSITION")),
            };
            $indexes = match ($engine) {
                'sqlite' => array_map(function ($r) use ($db) {
                    $columns = array_column(self::rows($db, "SELECT name FROM pragma_index_info('{$r[0]}') ORDER BY seqno"), 0);

                    return ['name' => $r[2] === 'c' ? $r[0] : "({$r[2]})", 'columns' => $columns, 'unique' => $r[1] === '1'];
                }, self::rows($db, "SELECT name, CAST(\"unique\" AS TEXT), origin FROM pragma_index_list('{$table}') ORDER BY name")),
                'postgres' => array_map(fn ($r) => ['name' => $r[2] === 'true' ? '(primary)' : $r[0], 'columns' => explode(',', (string) $r[3]), 'unique' => $r[1] === 'true'],
                    self::rows($db, "SELECT CAST(i.relname AS TEXT), CAST(ix.indisunique AS TEXT), CAST(ix.indisprimary AS TEXT), array_to_string(ARRAY(SELECT CAST(a.attname AS TEXT) FROM unnest(ix.indkey) WITH ORDINALITY AS k(attnum, ord) JOIN pg_attribute a ON a.attrelid = t.oid AND a.attnum = k.attnum ORDER BY k.ord), ',') FROM pg_index ix JOIN pg_class t ON t.oid = ix.indrelid JOIN pg_class i ON i.oid = ix.indexrelid JOIN pg_namespace n ON n.oid = t.relnamespace WHERE n.nspname = 'public' AND t.relname = '{$table}' ORDER BY i.relname")),
                default => array_map(fn ($r) => ['name' => $r[0] === 'PRIMARY' ? '(primary)' : $r[0], 'columns' => explode(',', (string) $r[2]), 'unique' => $r[1] === '0'],
                    self::rows($db, "SELECT CAST(INDEX_NAME AS CHAR), CAST(NON_UNIQUE AS CHAR), CAST(GROUP_CONCAT(COLUMN_NAME ORDER BY SEQ_IN_INDEX SEPARATOR ',') AS CHAR) FROM information_schema.STATISTICS WHERE TABLE_SCHEMA = '{$database}' AND TABLE_NAME = '{$table}' GROUP BY INDEX_NAME, NON_UNIQUE ORDER BY INDEX_NAME")),
            };
            $out[$table] = ['columns' => $columns, 'indexes' => $indexes];
        }

        return $out;
    }
}
